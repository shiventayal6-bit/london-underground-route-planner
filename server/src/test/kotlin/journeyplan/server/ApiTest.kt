package journeyplan.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import journeyplan.core.NetworkStatus
import journeyplan.tfl.LoadedStatus
import journeyplan.tfl.NetworkSnapshotStore
import journeyplan.tfl.TfLLineStatus
import journeyplan.tfl.TfLResult
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ApiTest {
    @Test
    fun `health and metadata expose the loaded snapshot`() =
        testApplication {
            val state = loadedState()
            application { journeyPlannerModule(state, options = testOptions()) }

            val live = client.get("/health/live")
            val ready = client.get("/health/ready")
            val meta = client.get("/api/v1/meta")

            assertEquals(HttpStatusCode.OK, live.status)
            assertEquals(HttpStatusCode.OK, ready.status)
            assertEquals(HttpStatusCode.OK, meta.status)
            assertTrue(meta.bodyAsText().contains("\"stations\":272"))
            assertTrue(meta.bodyAsText().contains("\"stale\":true"))
            assertNotNull(meta.headers[HttpHeaders.XRequestId])
        }

    @Test
    fun `production root serves the bundled web client and precompressed assets`() =
        testApplication {
            application { journeyPlannerModule(loadedState(), options = testOptions()) }

            val home = client.get("/")
            val html = home.bodyAsText()
            val scriptPath =
                Regex("""src="([^"]+\.js)"""").find(html)?.groupValues?.get(1)
                    ?: error("Built frontend script was not referenced in index.html")
            val compressedScript =
                client.get(scriptPath) {
                    header(HttpHeaders.AcceptEncoding, "br, gzip")
                }

            assertEquals(HttpStatusCode.OK, home.status)
            assertTrue(html.contains("Underground — Journey Planner"))
            assertEquals(HttpStatusCode.OK, compressedScript.status)
            assertEquals("br", compressedScript.headers[HttpHeaders.ContentEncoding])
        }

    @Test
    fun `station line and fuzzy-search endpoints return network values`() =
        testApplication {
            application { journeyPlannerModule(loadedState(), options = testOptions()) }

            val stations = client.get("/api/v1/stations")
            val lines = client.get("/api/v1/lines")
            val search = client.get("/api/v1/stations/search?q=Kings%20Cross")
            val emptySearch = client.get("/api/v1/stations/search?q=")

            assertEquals(HttpStatusCode.OK, stations.status)
            assertEquals(272, Json.decodeFromString<List<StationDto>>(stations.bodyAsText()).size)
            assertEquals(11, Json.decodeFromString<List<LineDto>>(lines.bodyAsText()).size)
            val matches = Json.decodeFromString<StationSearchDto>(search.bodyAsText()).stations
            assertEquals("King's Cross St. Pancras", matches.first().station.name)
            assertEquals(HttpStatusCode.BadRequest, emptySearch.status)
            assertTrue(emptySearch.headers[HttpHeaders.ContentType].orEmpty().startsWith("application/problem+json"))
        }

    @Test
    fun `journeys report the direct Victoria route and compute details`() =
        testApplication {
            application { journeyPlannerModule(loadedState(), options = testOptions()) }

            val response =
                client.get(
                    "/api/v1/journeys?from=940GZZLUKSX&to=940GZZLUVIC&mode=pareto",
                )
            val parsed = Json.decodeFromString<JourneysResponseDto>(response.bodyAsText())

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("pareto-label-setting", parsed.stats.algorithm)
            assertEquals(
                "Victoria",
                parsed.journeys
                    .first()
                    .legs
                    .single()
                    .lineName,
            )
            assertEquals(0, parsed.journeys.first().interchanges)
            assertTrue(parsed.stats.computeTimeMicros >= 0)
            assertTrue(parsed.data.stale)
        }

    @Test
    fun `journey query errors use problem details and correct status codes`() =
        testApplication {
            application { journeyPlannerModule(loadedState(), options = testOptions()) }

            val missing = client.get("/api/v1/journeys?to=940GZZLUVIC")
            val unknown = client.get("/api/v1/journeys?from=bad-id&to=940GZZLUVIC")
            val invalidMode = client.get("/api/v1/journeys?from=940GZZLUKSX&to=940GZZLUVIC&mode=fast")
            val invalidPenalty = client.get("/api/v1/journeys?from=940GZZLUKSX&to=940GZZLUVIC&interchangePenalty=nope")
            val unknownLine = client.get("/api/v1/journeys?from=940GZZLUKSX&to=940GZZLUVIC&avoidLines=not-a-line")
            val everyLine =
                listOf(
                    "bakerloo",
                    "central",
                    "circle",
                    "district",
                    "hammersmith-city",
                    "jubilee",
                    "metropolitan",
                    "northern",
                    "piccadilly",
                    "victoria",
                    "waterloo-city",
                ).joinToString("%2C")
            val noRoute =
                client.get("/api/v1/journeys?from=940GZZLUKSX&to=940GZZLUVIC&avoidLines=$everyLine")

            assertProblem(missing, HttpStatusCode.BadRequest)
            assertProblem(unknown, HttpStatusCode.NotFound)
            assertProblem(invalidMode, HttpStatusCode.BadRequest)
            assertProblem(invalidPenalty, HttpStatusCode.BadRequest)
            assertProblem(unknownLine, HttpStatusCode.BadRequest)
            assertProblem(noRoute, HttpStatusCode.UnprocessableEntity)
        }

    @Test
    fun `cache hits are invalidated by a new status version`() =
        testApplication {
            val state = loadedState()
            application { journeyPlannerModule(state, options = testOptions()) }
            val path = "/api/v1/journeys?from=940GZZLUKSX&to=940GZZLUVIC"

            val first = Json.decodeFromString<JourneysResponseDto>(client.get(path).bodyAsText())
            val second = Json.decodeFromString<JourneysResponseDto>(client.get(path).bodyAsText())
            state.replaceStatus(LoadedStatus(emptyList(), NetworkStatus(version = 1), Instant.now()))
            val afterStatus = Json.decodeFromString<JourneysResponseDto>(client.get(path).bodyAsText())

            assertFalse(first.stats.cacheHit)
            assertTrue(second.stats.cacheHit)
            assertFalse(afterStatus.stats.cacheHit)
        }

    @Test
    fun `missing network returns service unavailable`() =
        testApplication {
            application { journeyPlannerModule(NetworkStateHolder(null), options = testOptions()) }

            val ready = client.get("/health/ready")
            val stations = client.get("/api/v1/stations")

            assertEquals(HttpStatusCode.ServiceUnavailable, ready.status)
            assertProblem(stations, HttpStatusCode.ServiceUnavailable)
        }

    @Test
    fun `rate limiter rejects requests above the configured fixed window`() =
        testApplication {
            application {
                journeyPlannerModule(
                    loadedState(),
                    options = testOptions().copy(rateLimitRequests = 1, rateLimitWindowMillis = 60_000),
                )
            }

            assertEquals(HttpStatusCode.OK, client.get("/api/v1/stations").status)
            assertProblem(client.get("/api/v1/stations"), HttpStatusCode.TooManyRequests)
        }

    @Test
    fun `status stream emits the current immutable status snapshot`() =
        testApplication {
            val state = loadedState()
            val network = state.snapshot()?.network ?: error("Expected test network")
            val statuses =
                network.network.lines.map { line ->
                    TfLLineStatus(line.id, line.name, 10, "Good Service", "")
                }
            state.replaceStatus(LoadedStatus(statuses, NetworkStatus(version = 7), Instant.now()))
            application { journeyPlannerModule(state, options = testOptions()) }

            val response = client.get("/api/v1/status/stream?once=true")
            val event = response.bodyAsText()

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(event.contains("line-status"), event)
            assertTrue(event.contains("Victoria"))
        }
}

private fun loadedState(): NetworkStateHolder {
    val loaded =
        when (val result = NetworkSnapshotStore(Path.of("unused.json")).loadBundled()) {
            is TfLResult.Success -> result.value
            is TfLResult.Failure -> error("Test network snapshot could not be loaded: ${result.error}")
        }
    return NetworkStateHolder(
        RuntimeNetworkState(loaded, null, NetworkStatus(), staleData = true),
    )
}

private fun testOptions() = ServerOptions(development = true, rateLimitRequests = 100)

private suspend fun assertProblem(
    response: io.ktor.client.statement.HttpResponse,
    status: HttpStatusCode,
) {
    assertEquals(status, response.status)
    assertTrue(response.headers[HttpHeaders.ContentType].orEmpty().startsWith("application/problem+json"))
    val body = Json.decodeFromString<ProblemDetails>(response.bodyAsText())
    assertEquals(status.value, body.status)
    assertTrue(body.code.isNotBlank())
}
