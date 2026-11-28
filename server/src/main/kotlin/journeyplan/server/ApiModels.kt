package journeyplan.server

import kotlinx.serialization.Serializable

@Serializable
data class ProblemDetails(
    val type: String = "about:blank",
    val title: String,
    val status: Int,
    val detail: String,
    val instance: String,
    val code: String,
    val requestId: String? = null,
)

@Serializable
data class HealthDto(
    val status: String,
    val stale: Boolean? = null,
)

@Serializable
data class LineReferenceDto(
    val id: String,
    val name: String,
    val colour: String,
)

@Serializable
data class StationDto(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val lines: List<LineReferenceDto>,
)

@Serializable
data class LineDto(
    val id: String,
    val name: String,
    val colour: String,
    val status: String,
    val severity: Int?,
    val reason: String,
)

@Serializable
data class StationSearchDto(
    val stations: List<StationSearchResultDto>,
)

@Serializable
data class StationSearchResultDto(
    val station: StationDto,
    val score: Int,
)

@Serializable
data class JourneyLegDto(
    val lineId: String,
    val lineName: String,
    val colour: String,
    val stationIds: List<String>,
    val stations: List<String>,
    val runSeconds: Long,
    val transferPenaltySeconds: Long,
)

@Serializable
data class JourneyDto(
    val label: String,
    val stationIds: List<String>,
    val totalSeconds: Long,
    val totalMinutes: Double,
    val interchanges: Int,
    val legs: List<JourneyLegDto>,
)

@Serializable
data class JourneyStatsDto(
    val algorithm: String,
    val nodesSettled: Int,
    val dijkstraRuns: Int,
    val generatedCandidates: Int,
    val computeTimeMicros: Long,
    val cacheHit: Boolean,
)

@Serializable
data class DataFreshnessDto(
    val snapshotAt: String,
    val source: String,
    val stale: Boolean,
    val lastRefreshError: String? = null,
)

@Serializable
data class JourneysResponseDto(
    val from: StationDto,
    val to: StationDto,
    val mode: String,
    val journeys: List<JourneyDto>,
    val stats: JourneyStatsDto,
    val data: DataFreshnessDto,
)

@Serializable
data class MetaDto(
    val snapshotAt: String,
    val source: String,
    val stale: Boolean,
    val stations: Int,
    val lines: Int,
    val directedEdges: Int,
    val fallbackTimeEdges: Int,
    val appVersion: String,
    val gitCommit: String,
)

@Serializable
internal data class RequestLogDto(
    val level: String,
    val event: String,
    val requestId: String,
    val method: String,
    val path: String,
    val status: Int,
)
