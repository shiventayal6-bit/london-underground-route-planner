package journeyplan.bench

import journeyplan.core.LineId
import journeyplan.core.Network
import journeyplan.core.NetworkStatus
import journeyplan.core.RouteQuery
import journeyplan.core.RoutingEngine
import journeyplan.core.RoutingOutcome
import journeyplan.core.StationId
import journeyplan.tfl.NetworkSnapshotStore
import journeyplan.tfl.TfLResult
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import java.nio.file.Path
import java.util.PriorityQueue
import java.util.concurrent.TimeUnit

private val representativeJourneys =
    mapOf(
        "kings-cross-victoria" to ("940GZZLUKSX" to "940GZZLUVIC"),
        "holborn-liverpool-street" to ("940GZZLUHBN" to "940GZZLULVT"),
        "waterloo-canary-wharf" to ("940GZZLUWLO" to "940GZZLUCYF"),
        "oxford-circus-bond-street" to ("940GZZLUOXC" to "940GZZLUBND"),
        "south-kensington-north-acton" to ("940GZZLUSKS" to "940GZZLUNAN"),
    )

@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class RoutingBenchmarks {
    @Param(
        value = [
            "kings-cross-victoria",
            "holborn-liverpool-street",
            "waterloo-canary-wharf",
            "oxford-circus-bond-street",
            "south-kensington-north-acton",
        ],
    )
    lateinit var journeyName: String

    private lateinit var network: Network
    private lateinit var status: NetworkStatus
    private lateinit var query: RouteQuery

    @Setup(Level.Trial)
    fun loadFixture() {
        val loaded =
            when (val result = NetworkSnapshotStore(Path.of("unused-benchmark-snapshot.json")).loadBundled()) {
                is TfLResult.Success -> result.value
                is TfLResult.Failure -> error("Bundled TfL snapshot could not be loaded: ${result.error}")
            }
        network = loaded.network
        status = NetworkStatus()
        val endpoints = representativeJourneys.getValue(journeyName)
        query = RouteQuery(StationId(endpoints.first), StationId(endpoints.second), k = 10)
        val expected = RoutingEngine.shortest(network, status, query)
        val baseline = filteredEdgeDijkstra(network, status, query)
        check(expected is RoutingOutcome.Found && expected.journeys.single().totalSeconds == baseline) {
            "Baseline and CSR Dijkstra returned different route costs for $journeyName"
        }
    }

    @Benchmark
    open fun dijkstraCsrPrimitiveArrays(): RoutingOutcome = RoutingEngine.shortest(network, status, query)

    @Benchmark
    open fun yenK3(): RoutingOutcome = RoutingEngine.alternatives(network, status, query.copy(k = 3))

    @Benchmark
    open fun yenK5(): RoutingOutcome = RoutingEngine.alternatives(network, status, query.copy(k = 5))

    @Benchmark
    open fun yenK10(): RoutingOutcome = RoutingEngine.alternatives(network, status, query.copy(k = 10))

    @Benchmark
    open fun paretoTradeoffFront(): RoutingOutcome = RoutingEngine.pareto(network, status, query)

    /** Baseline reproduces the old full-segment scan on every settled arrival-line state. */
    @Benchmark
    open fun baselineDijkstraFilterAllEdges(): Long = filteredEdgeDijkstra(network, status, query)
}

private data class BaselineState(
    val station: StationId,
    val arrivalLine: LineId?,
)

private data class BaselineQueueItem(
    val state: BaselineState,
    val seconds: Long,
)

private fun filteredEdgeDijkstra(
    network: Network,
    status: NetworkStatus,
    query: RouteQuery,
): Long {
    val initial = BaselineState(query.origin, null)
    val distances = mutableMapOf(initial to 0L)
    val queue =
        PriorityQueue(
            compareBy<BaselineQueueItem>(
                { it.seconds },
                { it.state.station.value },
                {
                    it.state.arrivalLine
                        ?.value
                        .orEmpty()
                },
            ),
        )
    queue += BaselineQueueItem(initial, 0L)

    while (queue.isNotEmpty()) {
        val current = queue.poll()
        if (distances[current.state] != current.seconds) continue
        if (current.state.station == query.destination) return current.seconds
        network.edges.filter { it.from == current.state.station }.forEach { edge ->
            if (edge.line in status.suspendedLines || edge.line in query.avoidLines) return@forEach
            if (
                current.state.station in status.closedStations &&
                current.state.arrivalLine != null &&
                edge.line != current.state.arrivalLine
            ) {
                return@forEach
            }
            val transferSeconds =
                if (current.state.arrivalLine != null && edge.line != current.state.arrivalLine) {
                    query.interchangePenaltySeconds.toLong()
                } else {
                    0L
                }
            val next = BaselineState(edge.to, edge.line)
            val nextSeconds = current.seconds + edge.runSeconds + transferSeconds
            if (nextSeconds < distances.getOrDefault(next, Long.MAX_VALUE)) {
                distances[next] = nextSeconds
                queue += BaselineQueueItem(next, nextSeconds)
            }
        }
    }
    return Long.MAX_VALUE
}
