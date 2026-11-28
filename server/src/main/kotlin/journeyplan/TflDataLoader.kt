package journeyplan

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.serialization.kotlinx.json.json
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// ── TfL API response shapes ───────────────────────────────────────────────────
// ignoreUnknownKeys = true lets us declare only the fields we care about;
// the real API responses contain many more fields that we simply ignore.

@Serializable
data class TflLineDto(val id: String, val name: String)

@Serializable
data class TflStopPointDto(
  val name: String,
  val lat: Double = 0.0,
  val lon: Double = 0.0
)

@Serializable
data class TflStopSequenceDto(
  val stopPoint: List<TflStopPointDto>
)

@Serializable
data class TflRouteSequenceDto(
  val stopPointSequences: List<TflStopSequenceDto>
)

// ── Public entry point ────────────────────────────────────────────────────────

/**
 * Fetches live London Underground data from the TfL Open API and returns a
 * fully populated SubwayMap.
 *
 * No API key is required for these endpoints.
 *
 * Endpoints used:
 *   GET https://api.tfl.gov.uk/Line/Mode/tube
 *       → list of all tube lines (id + name)
 *   GET https://api.tfl.gov.uk/Line/{lineId}/Route/Sequence/outbound
 *       → ordered stop sequences for each line (including branch splits)
 *
 * Journey times are estimated from the straight-line distance between
 * consecutive stop coordinates using the Haversine formula at an average
 * tube speed of 33 km/h. This avoids hundreds of extra API calls while
 * still giving reasonably  realistic timings.
 */
fun londonUnderground(): SubwayMap = runBlocking {
  val jsonParser = Json { ignoreUnknownKeys = true }
  val client = HttpClient(CIO) {
    install(ContentNegotiation) { json(jsonParser) }
  }
  try {
    buildSubwayMap(client)
  } finally {
    client.close()
  }
}

// ── Internal build logic ──────────────────────────────────────────────────────

private suspend fun buildSubwayMap(client: HttpClient): SubwayMap {
  // Step 1 — Fetch all tube line identifiers and display names.
  val tflLines: List<TflLineDto> =
    client.get("https://api.tfl.gov.uk/Line/Mode/tube").body()

  val segments = mutableListOf<Segment>()

  // Shared caches so that identical station/line names map to the same object.
  // This is important: SubwayMap equality checks use reference equality on
  // Station/Line objects, so every occurrence of "Bank" must be the same instance.
  val stationCache = mutableMapOf<String, Station>()
  val lineCache = mutableMapOf<String, Line>()

  // Deduplication key: (fromName, toName, lineId) — prevents adding the same
  // physical segment twice when it appears in multiple branch sequences.
  val addedKeys = mutableSetOf<Triple<String, String, String>>()

  for (tflLine in tflLines) {
    val line = lineCache.getOrPut(tflLine.id) { Line(tflLine.name) }

    // Step 2 — Fetch the ordered stop sequence for this line.
    // Lines with branches (e.g. Central, District) return multiple sequences,
    // one per branch. We process them all.
    val routeSeq: TflRouteSequenceDto = try {
      client.get("https://api.tfl.gov.uk/Line/${tflLine.id}/Route/Sequence/outbound").body()
    } catch (e: Exception) {
      System.err.println("Warning: could not fetch stops for ${tflLine.name}: ${e.message}")
      continue
    }

    for (seq in routeSeq.stopPointSequences) {
      val stops = seq.stopPoint
      for (i in 0 until stops.size - 1) {
        val a = stops[i]
        val b = stops[i + 1]

        val nameA = cleanStationName(a.name)
        val nameB = cleanStationName(b.name)

        val s1 = stationCache.getOrPut(nameA) { Station(nameA, a.lat, a.lon) }
        val s2 = stationCache.getOrPut(nameB) { Station(nameB, b.lat, b.lon) }
        val mins = estimateMinutes(a.lat, a.lon, b.lat, b.lon)

        // Add each direction independently, skipping duplicates.
        if (addedKeys.add(Triple(nameA, nameB, tflLine.id))) {
          segments.add(Segment(s1, s2, line, mins))
        }
        if (addedKeys.add(Triple(nameB, nameA, tflLine.id))) {
          segments.add(Segment(s2, s1, line, mins))
        }
      }
    }
  }

  return SubwayMap(segments)
}

// ── Helper functions ──────────────────────────────────────────────────────────

/**
 * Strips TfL's verbose station name suffixes, e.g.
 *   "King's Cross St. Pancras Underground Station" → "King's Cross St. Pancras"
 */
internal fun cleanStationName(raw: String): String =
  raw
    .removeSuffix(" Underground Station")
    .removeSuffix(" DLR Station")
    .removeSuffix(" Rail Station")
    .removeSuffix(" Overground Station")
    .removeSuffix(" Station")
    .trim()

/**
 * Estimates the journey time in minutes between two geographic coordinates
 * using the Haversine great-circle distance formula and an average tube
 * speed of 33 km/h (includes dwell time at stations).
 *
 * Returns a minimum of 1 minute so no segment has a zero weight.
 */
internal fun estimateMinutes(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Int {
  if (lat1 == 0.0 && lon1 == 0.0) return 2 // missing coords fallback

  val earthRadiusKm = 6371.0
  val dLat = (lat2 - lat1) * PI / 180.0
  val dLon = (lon2 - lon1) * PI / 180.0
  val a =
    sin(dLat / 2).pow(2) +
      cos(lat1 * PI / 180.0) * cos(lat2 * PI / 180.0) * sin(dLon / 2).pow(2)
  val distanceKm = 2 * earthRadiusKm * asin(sqrt(a))

  val avgSpeedKmh = 33.0
  return maxOf(1, (distanceKm / avgSpeedKmh * 60).roundToInt())
}

// ── Live disruption fetching ──────────────────────────────────────────────────

// Internal DTOs for the TfL Line Status API response.
@Serializable
private data class TflStatusItemDto(
  val statusSeverity: Int = 10,
  val statusSeverityDescription: String = "",
  val reason: String = ""
)

@Serializable
private data class TflLineWithStatusDto(
  val id: String = "",
  val name: String = "",
  val lineStatuses: List<TflStatusItemDto> = emptyList()
)

/**
 * Fetches the current status of all tube lines from the TfL API.
 * Returns only lines that are not showing "Good Service".
 * Declared suspend so it can be called directly from a Ktor route coroutine.
 */
suspend fun fetchDisruptions(): List<LineDisruptionDto> {
  val jsonParser = Json { ignoreUnknownKeys = true }
  val client = HttpClient(CIO) {
    install(ContentNegotiation) { json(jsonParser) }
  }
  return try {
    val statuses: List<TflLineWithStatusDto> =
      client.get("https://api.tfl.gov.uk/Line/Mode/tube/Status").body()
    statuses.mapNotNull { line ->
      val worst = line.lineStatuses.minByOrNull { it.statusSeverity }
      if (worst != null && worst.statusSeverityDescription != "Good Service") {
        LineDisruptionDto(
          id = line.id,
          name = line.name,
          severity = worst.statusSeverity,
          description = worst.statusSeverityDescription,
          reason = worst.reason.take(300)
        )
      } else null
    }
  } catch (e: Exception) {
    System.err.println("Could not fetch disruptions: ${e.message}")
    emptyList()
  } finally {
    client.close()
  }
}
