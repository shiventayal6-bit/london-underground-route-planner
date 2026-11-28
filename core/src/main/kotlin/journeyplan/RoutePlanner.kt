package journeyplan

import journeyplan.core.Edge
import journeyplan.core.LineId
import journeyplan.core.Network
import journeyplan.core.NetworkBuildResult
import journeyplan.core.NetworkStatus
import journeyplan.core.RouteQuery
import journeyplan.core.RoutingEngine
import journeyplan.core.RoutingOutcome
import journeyplan.core.StationId
import journeyplan.core.TimeSource
import java.util.IdentityHashMap
import journeyplan.core.Line as CoreLine
import journeyplan.core.Station as CoreStation

/** Coursework-compatible facade; routing is delegated to the immutable core graph. */
class SubwayMap(
    val segments: List<Segment>,
) {
    fun stations(): Set<Station> = segments.flatMapTo(mutableSetOf()) { listOf(it.station1, it.station2) }

    fun routesFrom(
        origin: Station,
        destination: Station,
        sortBy: (Route) -> Int = { it.totalDuration() },
    ): List<Route> {
        if (origin === destination) return listOf(Route(emptyList()))

        val allStations =
            buildList {
                segments.forEach { segment ->
                    add(segment.station1)
                    add(segment.station2)
                }
                add(origin)
                add(destination)
            }.distinctByIdentity()
        val allLines = segments.map { it.line }.distinctByIdentity()
        val stationIds = IdentityHashMap<Station, StationId>()
        val lineIds = IdentityHashMap<Line, LineId>()
        allStations.forEachIndexed { index, station -> stationIds[station] = StationId("legacy-station-$index") }
        allLines.forEachIndexed { index, line -> lineIds[line] = LineId("legacy-line-$index") }

        val coreStations =
            allStations.map { station ->
                CoreStation(
                    id = stationIds.getValue(station),
                    name = station.name,
                    latitude = station.lat,
                    longitude = station.lon,
                    lines =
                        segments
                            .asSequence()
                            .filter { it.station1 === station || it.station2 === station }
                            .mapNotNull { lineIds[it.line] }
                            .toSet(),
                )
            }
        val coreLines = allLines.map { line -> CoreLine(lineIds.getValue(line), line.linename, "#868F98") }
        val coreEdges =
            segments.map { segment ->
                Edge(
                    from = stationIds.getValue(segment.station1),
                    to = stationIds.getValue(segment.station2),
                    line = lineIds.getValue(segment.line),
                    runSeconds = segment.time.toLong() * 60,
                    timeSource = TimeSource.DISTANCE_ESTIMATE,
                )
            }
        val network =
            (Network.create(coreStations, coreLines, coreEdges) as? NetworkBuildResult.Success)?.network
                ?: return emptyList()
        val status =
            NetworkStatus(
                suspendedLines = allLines.filter { it.isSuspended }.mapNotNull { lineIds[it] }.toSet(),
                closedStations = allStations.filter { it.isClosed }.mapNotNull { stationIds[it] }.toSet(),
            )
        val query =
            RouteQuery(
                origin = stationIds.getValue(origin),
                destination = stationIds.getValue(destination),
                k = 3,
                interchangePenaltySeconds = 0,
            )
        val result = RoutingEngine.alternatives(network, status, query) as? RoutingOutcome.Found ?: return emptyList()
        return result.journeys
            .map { journey -> Route(journey.edgeIds.mapNotNull(segments::getOrNull)) }
            .sortedBy(sortBy)
    }

    private fun <T : Any> Iterable<T>.distinctByIdentity(): List<T> {
        val seen = IdentityHashMap<T, Boolean>()
        return filter { seen.put(it, true) == null }
    }
}

class Route(
    val segments: List<Segment>,
) {
    override fun toString(): String {
        if (segments.isEmpty()) return "No segments (already at destination)"

        val origin = segments.first().station1
        val destination = segments.last().station2
        val header = "$origin to $destination - ${totalDuration()} minutes, ${totalChanges()} changes"
        val groupedLines = mutableListOf<String>()
        var from = segments.first().station1
        var to = segments.first().station2
        var line = segments.first().line

        for (segment in segments.drop(1)) {
            if (line == segment.line) {
                to = segment.station2
            } else {
                groupedLines += "- $from to $to by $line"
                from = segment.station1
                to = segment.station2
                line = segment.line
            }
        }
        groupedLines += "- $from to $to by $line"
        return "$header\n${groupedLines.joinToString("\n")}"
    }

    fun totalDuration(): Int = segments.sumOf { it.time }

    fun totalChanges(): Int = segments.zipWithNext().count { (first, second) -> first.line != second.line }
}
