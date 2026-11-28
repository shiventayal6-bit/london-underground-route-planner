package journeyplan.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random

class RoutingPropertiesTest :
    StringSpec({
        "Dijkstra cost matches exhaustive simple-path search on 1,000 random graphs" {
            checkAll(1_000, Arb.long()) { seed ->
                val sample = randomCase(seed)
                val allPaths = bruteForce(sample.network, sample.query, sample.status)
                val result = RoutingEngine.alternatives(sample.network, sample.status, sample.query.copy(k = 1))
                val expected = allPaths.minOfOrNull { it.seconds }

                when {
                    expected == null -> check(result is RoutingOutcome.NoRoute)
                    result is RoutingOutcome.Found -> check(result.journeys.firstOrNull()?.totalSeconds == expected)
                    else -> error("Expected a route with cost $expected, got $result")
                }
            }
        }

        "Yen returns the K cheapest station-distinct routes on 1,000 random graphs" {
            checkAll(1_000, Arb.long()) { seed ->
                val sample = randomCase(seed)
                val allPaths = bruteForce(sample.network, sample.query, sample.status)
                val expected =
                    allPaths
                        .groupBy { it.stationIds }
                        .values
                        .map { paths -> paths.minWith(PATH_COMPARATOR) }
                        .sortedWith(PATH_COMPARATOR)
                        .take(sample.query.k)
                val result = RoutingEngine.alternatives(sample.network, sample.status, sample.query)
                val actual = (result as? RoutingOutcome.Found)?.journeys.orEmpty()

                check(actual.map { it.totalSeconds to it.interchanges } == expected.map { it.seconds to it.changes }) {
                    "seed=$seed expected=${expected.map { it.stationIds to (it.seconds to it.changes) }} " +
                        "actual=${actual.map { it.stationIds to (it.totalSeconds to it.interchanges) }} " +
                        "edges=${sample.network.edges} " +
                        "status=${sample.status.suspendedLines}/${sample.status.closedStations} " +
                        "query=${sample.query}"
                }
                actual.forEach { journey ->
                    check(
                        allPaths.any {
                            it.stationIds == journey.stationIds &&
                                it.seconds == journey.totalSeconds &&
                                it.changes == journey.interchanges
                        },
                    ) {
                        "seed=$seed journey was not found by exhaustive search: $journey"
                    }
                }
            }
        }

        "Pareto search matches the exhaustive front on 1,000 random graphs" {
            checkAll(1_000, Arb.long()) { seed ->
                val sample = randomCase(seed)
                val allPaths = bruteForce(sample.network, sample.query, sample.status)
                val expected =
                    allPaths
                        .filter { candidate ->
                            allPaths.none { other ->
                                other !== candidate &&
                                    other.seconds <= candidate.seconds &&
                                    other.changes <= candidate.changes &&
                                    (other.seconds < candidate.seconds || other.changes < candidate.changes)
                            }
                        }.map { it.seconds to it.changes }
                        .toSet()
                val result = RoutingEngine.pareto(sample.network, sample.status, sample.query)
                val actual =
                    (result as? RoutingOutcome.Found)
                        ?.journeys
                        ?.map { it.totalSeconds to it.interchanges }
                        ?.toSet()
                        .orEmpty()

                check(actual == expected) { "seed=$seed expected=$expected actual=$actual" }
            }
        }

        "random-graph journeys are loopless and respect status constraints" {
            checkAll(1_000, Arb.long()) { seed ->
                val sample = randomCase(seed)
                val outcomes =
                    listOf(
                        RoutingEngine.alternatives(sample.network, sample.status, sample.query),
                        RoutingEngine.pareto(sample.network, sample.status, sample.query),
                    )
                val journeys = outcomes.filterIsInstance<RoutingOutcome.Found>().flatMap { it.journeys }

                journeys.forEach { journey ->
                    check(journey.stationIds.size == journey.stationIds.toSet().size) { "seed=$seed loop in $journey" }
                    val edges = journey.edgeIds.map(sample.network.edges::get)
                    check(edges.none { it.line in sample.status.suspendedLines || it.line in sample.query.avoidLines })
                    edges.zipWithNext().forEach { (first, second) ->
                        check(first.to == second.from)
                        if (first.line != second.line) check(first.to !in sample.status.closedStations)
                    }
                }
            }
        }
    })

private data class RandomCase(
    val network: Network,
    val status: NetworkStatus,
    val query: RouteQuery,
)

private data class BrutePath(
    val stationIds: List<StationId>,
    val lineIds: List<LineId>,
    val seconds: Long,
    val changes: Int,
)

private val PATH_COMPARATOR =
    compareBy<BrutePath>({ it.seconds }, { it.changes })
        .thenComparator { first, second -> compareStationIds(first.stationIds, second.stationIds) }
        .thenComparator { first, second -> compareLineIds(first.lineIds, second.lineIds) }

private fun randomCase(seed: Long): RandomCase {
    val random = Random(seed)
    val stationCount = random.nextInt(2, 7)
    val lineCount = random.nextInt(1, 4)
    val stationIds = (0 until stationCount).map { StationId("S$it") }
    val lineIds = (0 until lineCount).map { LineId("L$it") }
    val stations = stationIds.map { Station(it, it.value, 51.5, -0.1, lineIds.toSet()) }
    val lines = lineIds.map { Line(it, it.value, "#0088CC") }
    val edges =
        buildList {
            for (from in stationIds) {
                for (to in stationIds) {
                    if (from == to) continue
                    lineIds.forEach { line ->
                        if (random.nextDouble() < 0.24) {
                            add(Edge(from, to, line, random.nextLong(1, 61), TimeSource.TIMETABLE))
                        }
                    }
                }
            }
        }
    val network =
        when (val result = Network.create(stations, lines, edges)) {
            is NetworkBuildResult.Success -> result.network
            is NetworkBuildResult.Failure -> error("Generated invalid graph: ${result.issues}")
        }
    val originIndex = random.nextInt(stationCount)
    val destinationIndex = random.nextInt(stationCount)
    val suspended = lineIds.filter { random.nextInt(5) == 0 }.toSet()
    val closed = stationIds.filter { random.nextInt(6) == 0 }.toSet()
    val avoided = lineIds.filter { random.nextInt(7) == 0 }.toSet()
    return RandomCase(
        network,
        NetworkStatus(suspended, closed),
        RouteQuery(
            origin = stationIds[originIndex],
            destination = stationIds[destinationIndex],
            k = 3,
            interchangePenaltySeconds = random.nextInt(0, 31),
            maxInterchanges = 4,
            avoidLines = avoided,
        ),
    )
}

private fun bruteForce(
    network: Network,
    query: RouteQuery,
    status: NetworkStatus,
): List<BrutePath> {
    val origin = query.origin
    val destination = query.destination
    if (origin == destination) return listOf(BrutePath(listOf(origin), emptyList(), 0L, 0))
    val found = mutableListOf<BrutePath>()

    fun visit(
        station: StationId,
        arrivalLine: LineId?,
        stations: List<StationId>,
        lines: List<LineId>,
        seconds: Long,
        changes: Int,
    ) {
        if (station == destination) {
            found += BrutePath(stations, lines, seconds, changes)
            return
        }
        network.edges.asSequence().filter { it.from == station }.forEach { edge ->
            if (edge.to in stations || edge.line in status.suspendedLines || edge.line in query.avoidLines) return@forEach
            val changedLine = arrivalLine != null && arrivalLine != edge.line
            if (changedLine && station in status.closedStations) return@forEach
            val newChanges = changes + if (changedLine) 1 else 0
            if (newChanges > query.maxInterchanges) return@forEach
            visit(
                edge.to,
                edge.line,
                stations + edge.to,
                lines + edge.line,
                seconds + edge.runSeconds + if (changedLine) query.interchangePenaltySeconds else 0,
                newChanges,
            )
        }
    }

    visit(origin, null, listOf(origin), emptyList(), 0L, 0)
    return found
}

private fun compareStationIds(
    first: List<StationId>,
    second: List<StationId>,
): Int {
    for (index in 0 until minOf(first.size, second.size)) {
        val result = first[index].compareTo(second[index])
        if (result != 0) return result
    }
    return first.size.compareTo(second.size)
}

private fun compareLineIds(
    first: List<LineId>,
    second: List<LineId>,
): Int {
    for (index in 0 until minOf(first.size, second.size)) {
        val result = first[index].compareTo(second[index])
        if (result != 0) return result
    }
    return first.size.compareTo(second.size)
}
