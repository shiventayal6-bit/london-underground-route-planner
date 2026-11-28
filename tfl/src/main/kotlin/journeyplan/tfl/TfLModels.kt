package journeyplan.tfl

import kotlinx.serialization.Serializable

@Serializable
data class TfLLineDto(
    val id: String,
    val name: String,
)

@Serializable
data class TfLRouteSequenceDto(
    val lineId: String = "",
    val stopPointSequences: List<TfLStopSequenceDto> = emptyList(),
)

@Serializable
data class TfLStopSequenceDto(
    val stopPoint: List<TfLStopPointDto> = emptyList(),
)

@Serializable
data class TfLStopPointDto(
    val id: String = "",
    val stationId: String = "",
    val topMostParentId: String = "",
    val name: String = "",
    val lat: Double = 0.0,
    val lon: Double = 0.0,
)

@Serializable
data class TfLTimetableResponseDto(
    val timetable: TfLTimetableDto? = null,
)

@Serializable
data class TfLTimetableDto(
    val routes: List<TfLTimetableRouteDto> = emptyList(),
)

@Serializable
data class TfLTimetableRouteDto(
    val stationIntervals: List<TfLStationIntervalDto> = emptyList(),
)

@Serializable
data class TfLStationIntervalDto(
    val intervals: List<TfLIntervalDto> = emptyList(),
)

@Serializable
data class TfLIntervalDto(
    val stopId: String = "",
    val timeToArrival: Double = 0.0,
)

@Serializable
data class TfLLineStatusDto(
    val id: String = "",
    val name: String = "",
    val lineStatuses: List<TfLStatusItemDto> = emptyList(),
)

@Serializable
data class TfLStatusItemDto(
    val statusSeverity: Int = 10,
    val statusSeverityDescription: String = "Good Service",
    val reason: String = "",
)
