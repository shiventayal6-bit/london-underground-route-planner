package journeyplan.core

import java.util.Collections

private const val MAX_LATITUDE = 90.0
private const val MAX_LONGITUDE = 180.0

@JvmInline
value class StationId(
    val value: String,
) : Comparable<StationId> {
    override fun compareTo(other: StationId): Int = value.compareTo(other.value)
}

@JvmInline
value class LineId(
    val value: String,
) : Comparable<LineId> {
    override fun compareTo(other: LineId): Int = value.compareTo(other.value)
}

data class Station(
    val id: StationId,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val lines: Set<LineId>,
)

data class Line(
    val id: LineId,
    val name: String,
    val colour: String,
)

enum class TimeSource {
    TIMETABLE,
    DISTANCE_ESTIMATE,
}

data class Edge(
    val from: StationId,
    val to: StationId,
    val line: LineId,
    val runSeconds: Long,
    val timeSource: TimeSource,
)

sealed interface NetworkBuildResult {
    data class Success(
        val network: Network,
    ) : NetworkBuildResult

    data class Failure(
        val issues: List<NetworkBuildIssue>,
    ) : NetworkBuildResult
}

data class NetworkBuildIssue(
    val code: String,
    val detail: String,
)

/** Immutable, dense-indexed view of a transit graph. Input collections are copied at construction. */
class Network private constructor(
    stations: List<Station>,
    lines: List<Line>,
    edges: List<Edge>,
) {
    val stations: List<Station> = immutableList(stations.map { it.copy(lines = immutableSet(it.lines)) })
    val lines: List<Line> = immutableList(lines)
    val edges: List<Edge> = immutableList(edges)

    private val stationIndices: Map<StationId, Int> =
        this.stations
            .mapIndexed { index, station -> station.id to index }
            .toMap()
    private val lineIndices: Map<LineId, Int> =
        this.lines
            .mapIndexed { index, line -> line.id to index }
            .toMap()

    private val edgeFrom: IntArray =
        IntArray(this.edges.size) { edgeIndex ->
            stationIndices.getValue(this.edges[edgeIndex].from)
        }
    private val edgeTo: IntArray =
        IntArray(this.edges.size) { edgeIndex ->
            stationIndices.getValue(this.edges[edgeIndex].to)
        }
    private val edgeLine: IntArray =
        IntArray(this.edges.size) { edgeIndex ->
            lineIndices.getValue(this.edges[edgeIndex].line)
        }
    private val adjacencyOffsets: IntArray = IntArray(this.stations.size + 1)
    private val adjacencyEdges: IntArray = IntArray(this.edges.size)

    init {
        for (from in edgeFrom) adjacencyOffsets[from + 1]++
        for (index in 1 until adjacencyOffsets.size) adjacencyOffsets[index] += adjacencyOffsets[index - 1]

        val cursors = adjacencyOffsets.copyOf()
        for (edgeIndex in this.edges.indices) {
            adjacencyEdges[cursors[edgeFrom[edgeIndex]]++] = edgeIndex
        }

        for (stationIndex in this.stations.indices) {
            val start = adjacencyOffsets[stationIndex]
            val end = adjacencyOffsets[stationIndex + 1]
            val sorted =
                adjacencyEdges.copyOfRange(start, end).sortedWith(
                    compareBy<Int>(
                        { this.stations[edgeTo[it]].id },
                        { this.lines[edgeLine[it]].id },
                        { this.edges[it].runSeconds },
                        { it },
                    ),
                )
            sorted.forEachIndexed { offset, edgeIndex -> adjacencyEdges[start + offset] = edgeIndex }
        }
    }

    internal fun stationIndex(id: StationId): Int? = stationIndices[id]

    internal fun lineIndex(id: LineId): Int? = lineIndices[id]

    internal fun stationId(index: Int): StationId = stations[index].id

    internal fun edgeFrom(index: Int): Int = edgeFrom[index]

    internal fun edgeTo(index: Int): Int = edgeTo[index]

    internal fun edgeLine(index: Int): Int = edgeLine[index]

    internal fun lineId(index: Int): LineId = lines[index].id

    internal fun outgoingEdgeStart(stationIndex: Int): Int = adjacencyOffsets[stationIndex]

    internal fun outgoingEdgeEnd(stationIndex: Int): Int = adjacencyOffsets[stationIndex + 1]

    internal fun outgoingEdgeAt(adjacencyIndex: Int): Int = adjacencyEdges[adjacencyIndex]

    companion object {
        fun create(
            stations: List<Station>,
            lines: List<Line>,
            edges: List<Edge>,
        ): NetworkBuildResult {
            val issues = mutableListOf<NetworkBuildIssue>()
            val stationIds = stations.map { it.id }
            val lineIds = lines.map { it.id }
            val stationIdSet = stationIds.toSet()
            val lineIdSet = lineIds.toSet()

            if (stationIds.size != stationIdSet.size) issues += NetworkBuildIssue("duplicate_station_id", "Station IDs must be unique.")
            if (lineIds.size != lineIdSet.size) issues += NetworkBuildIssue("duplicate_line_id", "Line IDs must be unique.")

            stations.forEach { station ->
                if (station.id.value.isBlank()) issues += NetworkBuildIssue("blank_station_id", "A station ID is blank.")
                if (station.name.isBlank()) issues += NetworkBuildIssue("blank_station_name", "Station ${station.id.value} has no name.")
                if (!station.latitude.isFinite() ||
                    station.latitude !in -MAX_LATITUDE..MAX_LATITUDE ||
                    !station.longitude.isFinite() ||
                    station.longitude !in -MAX_LONGITUDE..MAX_LONGITUDE
                ) {
                    issues += NetworkBuildIssue("invalid_coordinates", "Station ${station.id.value} has invalid coordinates.")
                }
                (station.lines - lineIdSet).forEach { unknown ->
                    issues +=
                        NetworkBuildIssue("unknown_station_line", "Station ${station.id.value} references unknown line ${unknown.value}.")
                }
            }

            lines.forEach { line ->
                if (line.id.value.isBlank()) issues += NetworkBuildIssue("blank_line_id", "A line ID is blank.")
                if (line.name.isBlank()) issues += NetworkBuildIssue("blank_line_name", "Line ${line.id.value} has no name.")
                if (!line.colour.matches(Regex("#[0-9A-Fa-f]{6}"))) {
                    issues += NetworkBuildIssue("invalid_line_colour", "Line ${line.id.value} has an invalid colour.")
                }
            }

            edges.forEachIndexed { index, edge ->
                if (edge.from !in stationIdSet || edge.to !in stationIdSet) {
                    issues += NetworkBuildIssue("unknown_edge_station", "Edge $index references an unknown station.")
                }
                if (edge.line !in lineIdSet) issues += NetworkBuildIssue("unknown_edge_line", "Edge $index references an unknown line.")
                if (edge.runSeconds <= 0) issues += NetworkBuildIssue("non_positive_run_time", "Edge $index must have a positive run time.")
                if (edge.from == edge.to) issues += NetworkBuildIssue("self_loop", "Edge $index starts and ends at the same station.")
            }

            return if (issues.isEmpty()) {
                val stableStations = stations.sortedBy { it.id }
                val stableLines = lines.sortedBy { it.id }
                NetworkBuildResult.Success(Network(stableStations, stableLines, edges))
            } else {
                NetworkBuildResult.Failure(issues.toList())
            }
        }
    }
}

/** Status is passed to a query as one immutable snapshot; it is never stored on stations or lines. */
class NetworkStatus(
    suspendedLines: Set<LineId> = emptySet(),
    closedStations: Set<StationId> = emptySet(),
    val version: Long = 0,
) {
    val suspendedLines: Set<LineId> = immutableSet(suspendedLines)
    val closedStations: Set<StationId> = immutableSet(closedStations)
}

private fun <T> immutableList(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))

private fun <T> immutableSet(values: Collection<T>): Set<T> = Collections.unmodifiableSet(LinkedHashSet(values))
