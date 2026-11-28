package journeyplan.tfl

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import journeyplan.core.Journey
import journeyplan.core.NetworkStatus
import journeyplan.core.RouteQuery
import journeyplan.core.RoutingEngine
import journeyplan.core.RoutingOutcome
import journeyplan.core.TimeSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

class TfLIngestionTest :
    FunSpec({
        test("ingestion follows branches, keeps same-name stations distinct, and marks fallback edges") {
            val api =
                TfLApiClient(
                    client { request ->
                        when {
                            request.url.encodedPath.endsWith("/Line/Mode/tube") -> jsonResponse("""[{"id":"line-red","name":"Red"}]""")
                            request.url.encodedPath.endsWith("/Route/Sequence/outbound") -> jsonResponse(SEQUENCE_FIXTURE)
                            request.url.encodedPath.contains("/Timetable/") -> jsonResponse(TIMETABLE_FIXTURE)
                            else -> respond("not found", status = HttpStatusCode.NotFound)
                        }
                    },
                )
            val loader = TfLNetworkLoader(api)

            val loaded =
                when (val result = runBlocking { loader.loadNetwork() }) {
                    is TfLResult.Success -> result.value
                    is TfLResult.Failure -> error("Expected a valid fixture network, got ${result.error}")
                }

            loaded.network.stations
                .map { it.id.value }
                .toSet() shouldBe setOf("P1", "P2", "P4", "P3")
            loaded.network.stations
                .filter { it.name == "Central" }
                .map { it.id.value }
                .toSet() shouldBe setOf("P2", "P4")
            loaded.network.edges.size shouldBe 8
            loaded.network.edges.any { it.from.value == "P2" && it.to.value == "P4" } shouldBe false
            loaded.report.fallbackTimeEdges shouldBe 4
            loaded.report.connectedComponents shouldBe 1
            loaded.report.isolatedStations shouldBe emptyList()
            loaded.network.edges
                .filter { it.from.value == "P2" && it.to.value == "P3" }
                .single()
                .runSeconds shouldBe 60L
            loaded.network.edges
                .filter { it.from.value == "P4" && it.to.value == "P3" }
                .single()
                .timeSource shouldBe TimeSource.DISTANCE_ESTIMATE

            api.close()
        }

        test("client adds the optional app key and retries transient server failures") {
            val attempts = AtomicInteger()
            val httpClient =
                client { request ->
                    request.url.parameters["app_key"] shouldBe "test-key"
                    if (request.url.encodedPath.endsWith("/Line/Mode/tube")) {
                        if (attempts.incrementAndGet() == 1) {
                            respond("temporary failure", status = HttpStatusCode.ServiceUnavailable)
                        } else {
                            jsonResponse("""[{"id":"victoria","name":"Victoria"}]""")
                        }
                    } else {
                        respond("not found", status = HttpStatusCode.NotFound)
                    }
                }
            val api =
                TfLApiClient(
                    httpClient,
                    appKey = "test-key",
                    retryPolicy = RetryPolicy(maxAttempts = 2, baseDelayMillis = 0, maximumJitterMillis = 0),
                )

            val result = runBlocking { api.fetchLines() }

            (result as? TfLResult.Success)?.value?.single()?.id shouldBe "victoria"
            attempts.get() shouldBe 2
            api.close()
        }

        test("client returns a typed error after bounded retries") {
            val attempts = AtomicInteger()
            val httpClient =
                client { _ ->
                    attempts.incrementAndGet()
                    respond("temporarily unavailable", status = HttpStatusCode.ServiceUnavailable)
                }
            val api =
                TfLApiClient(
                    httpClient,
                    retryPolicy = RetryPolicy(maxAttempts = 3, baseDelayMillis = 0, maximumJitterMillis = 0),
                )

            val result = runBlocking { api.fetchLines() }

            (result as? TfLResult.Failure)?.error shouldBe
                TfLError.HttpFailure(
                    "/Line/Mode/tube",
                    503,
                    "temporarily unavailable",
                )
            attempts.get() shouldBe 3
            api.close()
        }

        test("recorded TfL fixture builds a complete connected network and status snapshot offline") {
            val api = recordedFixtureApi()
            val loader = TfLNetworkLoader(api, clock = fixtureCaptureClock())

            val loaded =
                when (val result = runBlocking { loader.loadNetwork() }) {
                    is TfLResult.Success -> result.value
                    is TfLResult.Failure -> error("Recorded TfL fixture failed to load: ${result.error}")
                }
            val status =
                when (val result = runBlocking { loader.loadStatus(version = 1) }) {
                    is TfLResult.Success -> result.value
                    is TfLResult.Failure -> error("Recorded TfL status fixture failed to load: ${result.error}")
                }

            println(
                "FIXTURE_COUNTS stations=${loaded.report.stations} lines=${loaded.report.lines} " +
                    "directedEdges=${loaded.report.directedEdges} fallback=${loaded.report.fallbackTimeEdges} " +
                    "edgesByLine=${loaded.report.edgesByLine} " +
                    "components=${loaded.report.connectedComponents}",
            )
            loaded.report.isValid shouldBe true
            loaded.report.lines shouldBe 11
            loaded.network.stations.size shouldBe loaded.report.stations
            loaded.network.edges.size shouldBe loaded.report.directedEdges
            status.statuses.size shouldBe 11
            status.networkStatus.version shouldBe 1L
            status.networkStatus.suspendedLines
                .map { it.value }
                .toSet() shouldBe
                setOf(
                    "bakerloo",
                    "circle",
                    "district",
                    "hammersmith-city",
                    "metropolitan",
                    "northern",
                    "waterloo-city",
                )

            val temporaryDirectory = Files.createTempDirectory("tfl-network-snapshot-test")
            val snapshotPath = temporaryDirectory.resolve("network.json")
            val store = NetworkSnapshotStore(snapshotPath)
            check(store.save(loaded) is TfLResult.Success)
            val restored =
                when (val result = store.load()) {
                    is TfLResult.Success -> result.value
                    is TfLResult.Failure -> error("Saved snapshot could not be read: ${result.error}")
                }
            restored.network.stations shouldBe loaded.network.stations
            restored.network.lines shouldBe loaded.network.lines
            restored.network.edges shouldBe loaded.network.edges
            restored.snapshotAt shouldBe loaded.snapshotAt
            Files.deleteIfExists(snapshotPath)
            Files.deleteIfExists(temporaryDirectory)
            api.close()
        }

        test("snapshot decoder rejects an unsupported schema version") {
            val temporaryDirectory = Files.createTempDirectory("tfl-invalid-snapshot")
            val result = NetworkSnapshotStore(temporaryDirectory.resolve("unused.json")).decode("""{"schemaVersion":99}""")

            (result as? TfLResult.Failure)?.error shouldBe
                TfLError.SnapshotFailure(
                    "Unsupported network snapshot schema 99; expected 1.",
                )
            Files.deleteIfExists(temporaryDirectory)
        }

        test("bundled real-network snapshot passes golden journeys and disruption constraints") {
            val loaded =
                when (val result = NetworkSnapshotStore(Path.of("unused.json")).loadBundled()) {
                    is TfLResult.Success -> result.value
                    is TfLResult.Failure -> error("Bundled network snapshot could not be loaded: ${result.error}")
                }
            val stationIdsByName = loaded.network.stations.associate { it.name to it.id }
            val lineNames = loaded.network.lines.associate { it.id to it.name }

            loaded.report.stations shouldBe 272
            loaded.report.lines shouldBe 11
            loaded.report.directedEdges shouldBe 756
            loaded.report.fallbackTimeEdges shouldBe 28
            loaded.network.stations
                .filter { it.name.startsWith("Hammersmith") }
                .size shouldBe 2
            loaded.network.stations
                .filter { it.name.startsWith("Edgware Road") }
                .size shouldBe 2

            fun journeys(
                from: String,
                to: String,
                status: NetworkStatus = NetworkStatus(),
            ): List<Journey> =
                when (
                    val result =
                        RoutingEngine.pareto(
                            loaded.network,
                            status,
                            RouteQuery(stationIdsByName.getValue(from), stationIdsByName.getValue(to)),
                        )
                ) {
                    is RoutingOutcome.Found -> result.journeys
                    is RoutingOutcome.NoRoute -> error("No route from $from to $to.")
                    is RoutingOutcome.InvalidQuery -> error("Invalid golden journey query: ${result.code}")
                }

            val kingsCrossToVictoria = journeys("King's Cross St. Pancras", "Victoria").minBy { it.totalSeconds }
            kingsCrossToVictoria.interchanges shouldBe 0
            kingsCrossToVictoria.legs.map { lineNames.getValue(it.line) } shouldBe listOf("Victoria")

            val holbornToLiverpoolStreet = journeys("Holborn", "Liverpool Street").minBy { it.totalSeconds }
            holbornToLiverpoolStreet.interchanges shouldBe 0
            holbornToLiverpoolStreet.legs.map { lineNames.getValue(it.line) } shouldBe listOf("Central")

            val waterlooToCanaryWharf =
                journeys("Waterloo", "Canary Wharf")
                    .minBy { it.totalSeconds }
            waterlooToCanaryWharf.interchanges shouldBe 0
            waterlooToCanaryWharf.legs.map { lineNames.getValue(it.line) } shouldBe listOf("Jubilee")

            val oxfordCircusToBondStreet = journeys("Oxford Circus", "Bond Street").minBy { it.totalSeconds }
            oxfordCircusToBondStreet.interchanges shouldBe 0
            oxfordCircusToBondStreet.legs.map { lineNames.getValue(it.line) } shouldBe listOf("Central")

            journeys("South Kensington", "North Acton").minOf { it.interchanges } shouldBe 1

            val victoriaId =
                loaded.network.lines
                    .single { it.name == "Victoria" }
                    .id
            val withoutVictoria =
                journeys(
                    "King's Cross St. Pancras",
                    "Victoria",
                    NetworkStatus(suspendedLines = setOf(victoriaId)),
                )
            withoutVictoria
                .flatMap { journey -> journey.edgeIds.map(loaded.network.edges::get) }
                .none { it.line == victoriaId } shouldBe true
        }
    })

private fun client(
    handler:
        suspend io.ktor.client.engine.mock.MockRequestHandleScope.(
            io.ktor.client.request.HttpRequestData,
        ) -> io.ktor.client.request.HttpResponseData,
): HttpClient {
    val engine = MockEngine(handler)
    val httpClient =
        HttpClient(engine) {
            expectSuccess = false
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
    return httpClient
}

private fun io.ktor.client.engine.mock.MockRequestHandleScope.jsonResponse(body: String) =
    respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))

internal fun recordedFixtureApi(): TfLApiClient {
    val json = Json { ignoreUnknownKeys = true }
    val linesBody = fixtureText("lines.json")
    val responses = mutableMapOf("/Line/Mode/tube" to linesBody)
    val lines = json.decodeFromString<List<TfLLineDto>>(linesBody)

    lines.forEach { line ->
        val prefix = line.id.replace(Regex("[^a-zA-Z0-9-]"), "_")
        val sequenceBody = fixtureText("$prefix.sequence.json")
        responses["/Line/${line.id}/Route/Sequence/outbound"] = sequenceBody
        val sequence = json.decodeFromString<TfLRouteSequenceDto>(sequenceBody)
        sequence.stopPointSequences.forEachIndexed { index, branch ->
            val stops = branch.stopPoint
            if (stops.size >= 2) {
                val path = "/Line/${line.id}/Timetable/${stops.first().id}/to/${stops.last().id}"
                responses[path] = fixtureText("$prefix.timetable-${index + 1}.json")
            }
        }
    }
    responses["/Line/Mode/tube/Status"] = fixtureText("status.json")
    return TfLApiClient(
        client { request ->
            val body = responses[request.url.encodedPath]
            if (body == null) {
                respond("fixture not found: ${request.url.encodedPath}", status = HttpStatusCode.NotFound)
            } else {
                jsonResponse(body)
            }
        },
        baseUrl = "https://fixture.test",
    )
}

private fun fixtureText(name: String): String =
    checkNotNull(TfLIngestionTest::class.java.getResourceAsStream("/fixtures/live/$name")) {
        "Fixture '$name' is missing."
    }.bufferedReader().use { it.readText() }

internal fun fixtureCaptureClock(): java.time.Clock {
    val manifest = Json.parseToJsonElement(fixtureText("manifest.json")).jsonObject
    val capturedAt = checkNotNull(manifest["capturedAt"]).jsonPrimitive.content
    return java.time.Clock.fixed(Instant.parse(capturedAt), java.time.ZoneOffset.UTC)
}

private const val SEQUENCE_FIXTURE = """
{
  "lineId":"line-red",
  "stopPointSequences":[
    {"stopPoint":[
      {"id":"P1","stationId":"P1","topMostParentId":"HUBA","name":"Alpha Underground Station","lat":51.50,"lon":-0.10},
      {"id":"P2","stationId":"P2","topMostParentId":"HUBCENTRAL","name":"Central Underground Station","lat":51.51,"lon":-0.11},
      {"id":"P3","stationId":"P3","topMostParentId":"P3","name":"Omega Underground Station","lat":51.52,"lon":-0.12}
    ]},
    {"stopPoint":[
      {"id":"P1","stationId":"P1","topMostParentId":"HUBA","name":"Alpha Underground Station","lat":51.50,"lon":-0.10},
      {"id":"P4","stationId":"P4","topMostParentId":"HUBCENTRAL","name":"Central Underground Station","lat":51.51,"lon":-0.09},
      {"id":"P3","stationId":"P3","topMostParentId":"P3","name":"Omega Underground Station","lat":51.52,"lon":-0.12}
    ]}
  ]
}
"""

private const val TIMETABLE_FIXTURE = """
{
  "timetable": {
    "routes": [
      {"stationIntervals":[{"intervals":[{"stopId":"P2","timeToArrival":2},{"stopId":"P3","timeToArrival":3}]}]}
    ]
  }
}
"""
