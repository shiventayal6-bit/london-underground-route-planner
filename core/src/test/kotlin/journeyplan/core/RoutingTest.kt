package journeyplan.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

class RoutingTest :
    FunSpec({
        test("network and status snapshots defensively copy their input collections") {
            val lineIds = mutableSetOf(LineId("red"))
            val stationRows = mutableListOf(Station(StationId("A"), "A", 51.5, -0.1, lineIds))
            val lineRows = mutableListOf(Line(LineId("red"), "Red", "#E32017"))
            val edgeRows = mutableListOf(edge("A", "B", "red", 10))
            stationRows += Station(StationId("B"), "B", 51.5, -0.1, lineIds)
            val network = (Network.create(stationRows, lineRows, edgeRows) as NetworkBuildResult.Success).network
            val suspended = mutableSetOf(LineId("red"))
            val status = NetworkStatus(suspendedLines = suspended)

            lineIds.clear()
            stationRows.clear()
            edgeRows.clear()
            suspended.clear()

            network.stations.size shouldBe 2
            network.stations.first().lines shouldBe setOf(LineId("red"))
            network.edges.size shouldBe 1
            status.suspendedLines shouldBe setOf(LineId("red"))
            shouldThrow<UnsupportedOperationException> { (network.stations as MutableList<Station>).clear() }
            shouldThrow<UnsupportedOperationException> { (status.suspendedLines as MutableSet).clear() }
        }

        test("returns no route for disconnected stations") {
            val network = network(listOf("A", "B", "C"), listOf("red"), listOf(edge("A", "B", "red", 10)))

            RoutingEngine.alternatives(network, NetworkStatus(), query("A", "C")) shouldBe
                RoutingOutcome.NoRoute(RoutingStats(RoutingAlgorithm.YEN_K_SHORTEST, 2, 1, 0))
        }

        test("single-path Dijkstra returns the minimum time journey") {
            val network =
                network(
                    listOf("A", "B", "C", "D"),
                    listOf("red"),
                    listOf(
                        edge("A", "B", "red", 8),
                        edge("B", "D", "red", 8),
                        edge("A", "C", "red", 4),
                        edge("C", "D", "red", 4),
                    ),
                )

            val journey = found(RoutingEngine.shortest(network, NetworkStatus(), query("A", "D"))).single()

            journey.totalSeconds shouldBe 8L
            journey.stationIds.map { it.value } shouldContainExactly listOf("A", "C", "D")
        }

        test("origin equal to destination is a zero-time journey") {
            val network = network(listOf("A", "B"), listOf("red"), listOf(edge("A", "B", "red", 10)))

            val result = found(RoutingEngine.pareto(network, NetworkStatus(), query("A", "A")))

            result.single().totalSeconds shouldBe 0L
            result.single().interchanges shouldBe 0
            result.single().stationIds.map { it.value } shouldContainExactly listOf("A")
        }

        test("does not use suspended lines") {
            val network = network(listOf("A", "B"), listOf("red"), listOf(edge("A", "B", "red", 10)))

            val result =
                RoutingEngine.alternatives(
                    network,
                    NetworkStatus(suspendedLines = setOf(LineId("red"))),
                    query("A", "B"),
                )

            check(result is RoutingOutcome.NoRoute)
        }

        test("a closed station blocks a line change") {
            val network =
                network(
                    listOf("A", "B", "C"),
                    listOf("red", "blue"),
                    listOf(edge("A", "B", "red", 10), edge("B", "C", "blue", 10)),
                )

            val result =
                RoutingEngine.alternatives(
                    network,
                    NetworkStatus(closedStations = setOf(StationId("B"))),
                    query("A", "C"),
                )

            check(result is RoutingOutcome.NoRoute)
        }

        test("a closed station still allows same-line pass-through") {
            val network =
                network(
                    listOf("A", "B", "C"),
                    listOf("red"),
                    listOf(edge("A", "B", "red", 10), edge("B", "C", "red", 15)),
                )

            val journey =
                found(
                    RoutingEngine.alternatives(
                        network,
                        NetworkStatus(closedStations = setOf(StationId("B"))),
                        query("A", "C"),
                    ),
                ).single()

            journey.totalSeconds shouldBe 25L
            journey.stationIds.map { it.value } shouldContainExactly listOf("A", "B", "C")
        }

        test("line changes add a configurable transfer penalty") {
            val network =
                network(
                    listOf("A", "B", "C"),
                    listOf("red", "blue"),
                    listOf(edge("A", "B", "red", 10), edge("B", "C", "blue", 20)),
                )

            val journey =
                found(
                    RoutingEngine.alternatives(network, NetworkStatus(), query("A", "C", penalty = 180)),
                ).single()

            journey.totalSeconds shouldBe 210L
            journey.interchanges shouldBe 1
            journey.legs.map { it.durationSeconds } shouldContainExactly listOf(10L, 200L)
        }

        test("equal-cost routes are deterministic and ordered by station id") {
            val network =
                network(
                    listOf("A", "B", "C", "D"),
                    listOf("red"),
                    listOf(
                        edge("A", "B", "red", 10),
                        edge("B", "D", "red", 10),
                        edge("A", "C", "red", 10),
                        edge("C", "D", "red", 10),
                    ),
                )

            val first = found(RoutingEngine.alternatives(network, NetworkStatus(), query("A", "D", k = 2)))
            val second = found(RoutingEngine.alternatives(network, NetworkStatus(), query("A", "D", k = 2)))

            first.map { it.stationIds.map(StationId::value) } shouldContainExactly
                listOf(
                    listOf("A", "B", "D"),
                    listOf("A", "C", "D"),
                )
            second shouldBe first
        }

        test("Yen finds loopless paths after rejecting a cheaper station cycle") {
            val network =
                network(
                    listOf("S0", "S1", "S2", "S3", "S4", "S5"),
                    listOf("L0", "L1"),
                    listOf(
                        edge("S0", "S1", "L0", 60),
                        edge("S0", "S3", "L0", 56),
                        edge("S0", "S4", "L0", 45),
                        edge("S1", "S0", "L0", 22),
                        edge("S1", "S2", "L0", 58),
                        edge("S2", "S0", "L0", 15),
                        edge("S2", "S1", "L0", 22),
                        edge("S2", "S4", "L0", 43),
                        edge("S2", "S5", "L1", 51),
                        edge("S3", "S0", "L0", 7),
                        edge("S3", "S1", "L1", 14),
                        edge("S3", "S4", "L0", 2),
                        edge("S4", "S1", "L1", 22),
                        edge("S4", "S2", "L1", 45),
                        edge("S4", "S3", "L0", 59),
                        edge("S4", "S5", "L0", 60),
                        edge("S5", "S0", "L1", 5),
                        edge("S5", "S3", "L0", 20),
                        edge("S5", "S4", "L1", 41),
                    ),
                )

            val journeys =
                found(
                    RoutingEngine.alternatives(
                        network,
                        NetworkStatus(closedStations = setOf(StationId("S4"))),
                        query("S3", "S1", k = 3, penalty = 23),
                    ),
                )

            journeys.map { it.totalSeconds } shouldContainExactly listOf(14L, 67L, 173L)
            journeys.last().stationIds.map(StationId::value) shouldContainExactly listOf("S3", "S4", "S5", "S0", "S1")
        }

        test("Yen collapses line-only duplicates on shared track") {
            val network =
                network(
                    listOf("A", "B", "C"),
                    listOf("red", "blue"),
                    listOf(
                        edge("A", "B", "red", 10),
                        edge("B", "C", "red", 10),
                        edge("A", "B", "blue", 10),
                        edge("B", "C", "blue", 10),
                    ),
                )

            val journeys = found(RoutingEngine.alternatives(network, NetworkStatus(), query("A", "C", k = 5)))

            journeys.size shouldBe 1
            journeys.single().stationIds.map(StationId::value) shouldContainExactly listOf("A", "B", "C")
        }
    })

private fun found(outcome: RoutingOutcome): List<Journey> =
    when (outcome) {
        is RoutingOutcome.Found -> outcome.journeys
        is RoutingOutcome.NoRoute -> error("Expected a route, got no route: ${outcome.stats}")
        is RoutingOutcome.InvalidQuery -> error("Expected a valid query, got ${outcome.code}: ${outcome.detail}")
    }

private fun query(
    from: String,
    to: String,
    k: Int = 3,
    penalty: Int = 0,
) = RouteQuery(StationId(from), StationId(to), k, penalty)

private fun edge(
    from: String,
    to: String,
    line: String,
    seconds: Long,
) = Edge(StationId(from), StationId(to), LineId(line), seconds, TimeSource.TIMETABLE)

private fun network(
    stations: List<String>,
    lines: List<String>,
    edges: List<Edge>,
): Network {
    val stationValues =
        stations.map { id ->
            Station(StationId(id), id, 51.5, -0.1, lines.map(::LineId).toSet())
        }
    val lineValues = lines.map { id -> Line(LineId(id), id, "#0088CC") }
    return when (val result = Network.create(stationValues, lineValues, edges)) {
        is NetworkBuildResult.Success -> result.network
        is NetworkBuildResult.Failure -> error("Invalid test network: ${result.issues}")
    }
}
