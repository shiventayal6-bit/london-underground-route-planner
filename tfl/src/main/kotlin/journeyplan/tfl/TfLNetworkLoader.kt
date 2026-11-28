package journeyplan.tfl

import journeyplan.core.Edge
import journeyplan.core.Line
import journeyplan.core.LineId
import journeyplan.core.Network
import journeyplan.core.NetworkBuildResult
import journeyplan.core.NetworkStatus
import journeyplan.core.Station
import journeyplan.core.StationId
import journeyplan.core.TimeSource
import java.time.Clock
import java.time.Instant
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

private const val MAX_STATUS_REASON_CHARS = 500
private const val SEVERITY_PART_SUSPENDED_MAX = 3
private const val SEVERITY_SERVICE_CLOSED = 20
private const val UNKNOWN_STOP_TIME_SECONDS = 180L
private const val EARTH_RADIUS_METERS = 6_371_000.0
private const val SECONDS_PER_MINUTE = 60.0
private const val SECONDS_PER_HOUR = 3_600.0
private const val METERS_PER_KILOMETER = 1_000.0
private const val FALLBACK_SPEED_KILOMETERS_PER_HOUR = 33.0
private const val MIN_ESTIMATED_EDGE_SECONDS = 60L
private const val ZERO_COORDINATE = 0.0
private const val DEGREES_TO_RADIANS = PI / 180.0

data class NetworkValidationReport(
    val stations: Int,
    val lines: Int,
    val directedEdges: Int,
    val edgesByLine: Map<String, Int>,
    val fallbackTimeEdges: Int,
    val isolatedStations: List<StationId>,
    val connectedComponents: Int,
) {
    val isValid: Boolean
        get() = stations > 0 && lines > 0 && directedEdges > 0 && isolatedStations.isEmpty() && connectedComponents == 1
}

data class LoadedNetwork(
    val network: Network,
    val snapshotAt: Instant,
    val source: String,
    val report: NetworkValidationReport,
)

data class TfLLineStatus(
    val id: LineId,
    val name: String,
    val severity: Int,
    val description: String,
    val reason: String,
)

data class LoadedStatus(
    val statuses: List<TfLLineStatus>,
    val networkStatus: NetworkStatus,
    val fetchedAt: Instant,
)

/** Builds the domain graph from real TfL IDs and branch-specific ordered sequences. */
class TfLNetworkLoader(
    private val api: TfLApiClient,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun loadNetwork(): TfLResult<LoadedNetwork> {
        val lineDtos =
            when (val result = api.fetchLines()) {
                is TfLResult.Success -> result.value
                is TfLResult.Failure -> return result
            }
        if (lineDtos.isEmpty()) return TfLResult.Failure(TfLError.InvalidNetwork("TfL returned no Tube lines."))

        val lines = lineDtos.map { dto -> Line(LineId(dto.id), dto.name, lineColour(dto.id)) }
        val lineById = lines.associateBy { it.id }
        val stationRows = linkedMapOf<StationId, StationAccumulator>()
        val edgeRows = mutableListOf<Edge>()
        val edgeKeys = mutableSetOf<Triple<StationId, StationId, LineId>>()

        for (lineDto in lineDtos) {
            val lineId = LineId(lineDto.id)
            val sequenceDto =
                when (val result = api.fetchSequence(lineDto.id)) {
                    is TfLResult.Success -> result.value
                    is TfLResult.Failure -> return result
                }
            if (sequenceDto.stopPointSequences.isEmpty()) {
                return TfLResult.Failure(TfLError.InvalidNetwork("TfL returned no ordered sequences for line ${lineDto.id}."))
            }

            for (sequence in sequenceDto.stopPointSequences) {
                val stops = sequence.stopPoint
                if (stops.size < 2 || stops.any { it.id.isBlank() }) {
                    return TfLResult.Failure(TfLError.InvalidNetwork("Line ${lineDto.id} contains an invalid stop sequence."))
                }
                val timetableTimes = loadTimetableTimes(lineDto.id, stops)

                stops.forEach { stop ->
                    val stationId = stationId(stop)
                    val row = stationRows.getOrPut(stationId) { StationAccumulator(stationId, cleanStationName(stop.name)) }
                    row.lineIds += lineId
                    if (row.latitude == null && stop.lat.isFinite() && stop.lon.isFinite()) {
                        row.latitude = stop.lat
                        row.longitude = stop.lon
                    }
                }

                for (index in 0 until stops.lastIndex) {
                    val fromStop = stops[index]
                    val toStop = stops[index + 1]
                    val from = stationId(fromStop)
                    val to = stationId(toStop)
                    if (from == to) continue
                    val timetableSeconds = timetableTimes[fromStop.id to toStop.id]
                    val runSeconds = timetableSeconds ?: estimateRunSeconds(fromStop, toStop)
                    val source = if (timetableSeconds == null) TimeSource.DISTANCE_ESTIMATE else TimeSource.TIMETABLE
                    if (edgeKeys.add(Triple(from, to, lineId))) edgeRows += Edge(from, to, lineId, runSeconds, source)
                    if (edgeKeys.add(Triple(to, from, lineId))) edgeRows += Edge(to, from, lineId, runSeconds, source)
                }
            }
        }

        val stations =
            stationRows.values.map { row ->
                Station(
                    id = row.id,
                    name = row.name,
                    latitude = row.latitude ?: 0.0,
                    longitude = row.longitude ?: 0.0,
                    lines = row.lineIds.toSet(),
                )
            }
        val network =
            when (val result = Network.create(stations, lineById.values.toList(), edgeRows)) {
                is NetworkBuildResult.Success -> result.network
                is NetworkBuildResult.Failure -> {
                    val detail = result.issues.joinToString("; ") { "${it.code}: ${it.detail}" }
                    return TfLResult.Failure(TfLError.InvalidNetwork(detail))
                }
            }
        val report = networkValidationReport(network)
        if (!report.isValid) {
            return TfLResult.Failure(
                TfLError.InvalidNetwork(
                    "Network validation failed: stations=${report.stations}, edges=${report.directedEdges}, " +
                        "isolated=${report.isolatedStations.size}, components=${report.connectedComponents}.",
                ),
            )
        }
        return TfLResult.Success(LoadedNetwork(network, clock.instant(), "tfl_live", report))
    }

    suspend fun loadStatus(version: Long): TfLResult<LoadedStatus> {
        val rows =
            when (val result = api.fetchStatus()) {
                is TfLResult.Success -> result.value
                is TfLResult.Failure -> return result
            }
        val statuses =
            rows.mapNotNull { line ->
                val worst = line.lineStatuses.minByOrNull { it.statusSeverity } ?: return@mapNotNull null
                TfLLineStatus(
                    id = LineId(line.id),
                    name = line.name,
                    severity = worst.statusSeverity,
                    description = worst.statusSeverityDescription,
                    reason = worst.reason.take(MAX_STATUS_REASON_CHARS),
                )
            }
        val suspended =
            statuses
                .filter {
                    it.severity <= SEVERITY_PART_SUSPENDED_MAX ||
                        it.severity == SEVERITY_SERVICE_CLOSED ||
                        it.description.equals("Service Closed", ignoreCase = true)
                }.map { it.id }
                .toSet()
        return TfLResult.Success(
            LoadedStatus(statuses, NetworkStatus(suspendedLines = suspended, version = version), clock.instant()),
        )
    }

    private suspend fun loadTimetableTimes(
        lineId: String,
        stops: List<TfLStopPointDto>,
    ): Map<Pair<String, String>, Long> {
        val first = stops.firstOrNull() ?: return emptyMap()
        val last = stops.lastOrNull() ?: return emptyMap()
        val response =
            when (val result = api.fetchTimetable(lineId, first.id, last.id)) {
                is TfLResult.Success -> result.value.timetable
                is TfLResult.Failure -> null
            } ?: return emptyMap()

        val samples = mutableMapOf<Pair<String, String>, MutableList<Long>>()
        response.routes.forEach { route ->
            route.stationIntervals.forEach { stationInterval ->
                val arrivalMinutes = stationInterval.intervals.associate { it.stopId to it.timeToArrival }
                for (index in 0 until stops.lastIndex) {
                    val fromStop = stops[index]
                    val toStop = stops[index + 1]
                    val toTime = arrivalMinutes[toStop.id] ?: continue
                    val fromTime = arrivalMinutes[fromStop.id] ?: if (index == 0) 0.0 else continue
                    val seconds = ((toTime - fromTime) * SECONDS_PER_MINUTE).roundToLong()
                    if (seconds > 0) samples.getOrPut(fromStop.id to toStop.id) { mutableListOf() } += seconds
                }
            }
        }
        return samples.mapValues { (_, values) -> median(values) }
    }

    private fun stationId(stop: TfLStopPointDto): StationId {
        // NaPTAN station IDs preserve separate facilities such as the two Hammersmith stops;
        // TfL's topMostParentId can group those facilities under one broad hub ID.
        return StationId(stop.stationId.trim().ifBlank { stop.id })
    }

    private fun estimateRunSeconds(
        from: TfLStopPointDto,
        to: TfLStopPointDto,
    ): Long {
        if (
            from.lat == ZERO_COORDINATE &&
            from.lon == ZERO_COORDINATE ||
            to.lat == ZERO_COORDINATE &&
            to.lon == ZERO_COORDINATE
        ) {
            return UNKNOWN_STOP_TIME_SECONDS
        }
        val earthRadiusMeters = EARTH_RADIUS_METERS
        val lat1 = from.lat * DEGREES_TO_RADIANS
        val lat2 = to.lat * DEGREES_TO_RADIANS
        val dLat = lat2 - lat1
        val dLon = (to.lon - from.lon) * DEGREES_TO_RADIANS
        val a = sin(dLat / 2).pow(2) + cos(lat1) * cos(lat2) * sin(dLon / 2).pow(2)
        val meters = 2 * earthRadiusMeters * asin(sqrt(a))
        val averageMetersPerSecond = FALLBACK_SPEED_KILOMETERS_PER_HOUR * METERS_PER_KILOMETER / SECONDS_PER_HOUR
        return maxOf(MIN_ESTIMATED_EDGE_SECONDS, (meters / averageMetersPerSecond).roundToLong())
    }

    private fun lineColour(lineId: String): String =
        when (lineId.lowercase()) {
            "bakerloo" -> "#B36305"
            "central" -> "#E32017"
            "circle" -> "#FFD300"
            "district" -> "#00782A"
            "hammersmith-city" -> "#F3A9BB"
            "jubilee" -> "#A0A5A9"
            "metropolitan" -> "#9B0056"
            "northern" -> "#000000"
            "piccadilly" -> "#003688"
            "victoria" -> "#0098D4"
            "waterloo-city" -> "#95CDBA"
            else -> "#868F98"
        }

    private fun cleanStationName(raw: String): String =
        raw
            .removeSuffix(" Underground Station")
            .removeSuffix(" Rail Station")
            .removeSuffix(" Station")
            .trim()

    private fun median(values: List<Long>): Long {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
    }

    private data class StationAccumulator(
        val id: StationId,
        val name: String,
        var latitude: Double? = null,
        var longitude: Double? = null,
        val lineIds: MutableSet<LineId> = mutableSetOf(),
    )
}

internal fun networkValidationReport(network: Network): NetworkValidationReport {
    val adjacency = network.stations.associate { it.id to mutableSetOf<StationId>() }
    network.edges.forEach { edge ->
        adjacency[edge.from]?.add(edge.to)
        adjacency[edge.to]?.add(edge.from)
    }
    val isolated = adjacency.filterValues { it.isEmpty() }.keys.sorted()
    val unvisited = adjacency.keys.toMutableSet()
    var components = 0
    while (unvisited.isNotEmpty()) {
        components++
        val start = unvisited.first()
        val pending = ArrayDeque<StationId>()
        pending.add(start)
        unvisited.remove(start)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            adjacency[current].orEmpty().forEach { next ->
                if (unvisited.remove(next)) pending.add(next)
            }
        }
    }
    val lineNames = network.lines.associate { it.id to it.name }
    val edgesByLine =
        network.edges
            .groupingBy { lineNames[it.line] ?: it.line.value }
            .eachCount()
            .toSortedMap()
    return NetworkValidationReport(
        stations = network.stations.size,
        lines = network.lines.size,
        directedEdges = network.edges.size,
        edgesByLine = edgesByLine,
        fallbackTimeEdges = network.edges.count { it.timeSource == TimeSource.DISTANCE_ESTIMATE },
        isolatedStations = isolated,
        connectedComponents = components,
    )
}
