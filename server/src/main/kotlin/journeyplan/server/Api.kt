package journeyplan.server

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.http.content.CompressedFileType
import io.ktor.server.http.content.preCompressed
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callId
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.deflate
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import journeyplan.core.Journey
import journeyplan.core.Line
import journeyplan.core.LineId
import journeyplan.core.RouteQuery
import journeyplan.core.RoutingAlgorithm
import journeyplan.core.RoutingEngine
import journeyplan.core.RoutingOutcome
import journeyplan.core.Station
import journeyplan.core.StationId
import journeyplan.tfl.LoadedStatus
import journeyplan.tfl.TfLLineStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private const val DEFAULT_INTERCHANGE_PENALTY_SECONDS = 180
private const val MAX_INTERCHANGE_PENALTY_SECONDS = 1_800
private const val MAX_REQUEST_ID_LENGTH = 100
private const val JOURNEY_CACHE_MAX_SIZE = 10_000L
private const val JOURNEY_CACHE_TTL_MINUTES = 15L
private const val MAX_STATION_SEARCH_LENGTH = 80
private const val MAX_STATION_SEARCH_RESULTS = 10
private const val DEFAULT_ROUTE_K = 3
private const val MAX_ROUTE_K = 10
private const val MAX_AVOID_LINES_LENGTH = 200
private const val STATUS_STREAM_HEARTBEAT_MILLIS = 15_000L
private const val MIN_FUZZY_SEARCH_LENGTH = 3
private const val MAX_FUZZY_DISTANCE = 2
private const val MAX_RATE_LIMITER_KEYS = 10_000

data class ServerOptions(
    val development: Boolean = false,
    val interchangePenaltySeconds: Int = DEFAULT_INTERCHANGE_PENALTY_SECONDS,
    val appVersion: String = System.getenv("APP_VERSION") ?: "2.0.0",
    val gitCommit: String = System.getenv("GIT_COMMIT") ?: "unknown",
    val rateLimitRequests: Int = 120,
    val rateLimitWindowMillis: Long = 60_000,
) {
    init {
        require(interchangePenaltySeconds in 0..MAX_INTERCHANGE_PENALTY_SECONDS)
        require(rateLimitRequests > 0)
        require(rateLimitWindowMillis > 0)
    }
}

class ApiMetrics : AutoCloseable {
    val registry: MeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    val journeyTimer: Timer =
        Timer
            .builder("journeys.compute")
            .description("Journey routing computation time")
            .register(registry)

    override fun close() {
        (registry as? AutoCloseable)?.close()
    }
}

fun Application.journeyPlannerModule(
    state: NetworkStateHolder,
    options: ServerOptions = ServerOptions(),
    metrics: ApiMetrics = ApiMetrics(),
) {
    val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    val rateLimiter = FixedWindowRateLimiter(options.rateLimitRequests, options.rateLimitWindowMillis)
    val requestLogger = log
    val journeyCache =
        Caffeine
            .newBuilder()
            .maximumSize(JOURNEY_CACHE_MAX_SIZE)
            .expireAfterWrite(JOURNEY_CACHE_TTL_MINUTES, TimeUnit.MINUTES)
            .build<String, JourneysResponseDto>()

    install(CallId) {
        retrieveFromHeader(HttpHeaders.XRequestId)
        generate { UUID.randomUUID().toString() }
        verify { value -> value.length in 1..MAX_REQUEST_ID_LENGTH && value.all { it.isLetterOrDigit() || it in "-_." } }
        replyToHeader(HttpHeaders.XRequestId)
    }
    install(CallLogging) {
        format { call ->
            json.encodeToString(
                RequestLogDto(
                    level = "INFO",
                    event = "http_request",
                    requestId = call.callId ?: "missing",
                    method = call.request.local.method.value,
                    path = call.request.local.uri,
                    status = call.response.status()?.value ?: 0,
                ),
            )
        }
    }
    install(ContentNegotiation) { json(json) }
    install(Compression) {
        gzip()
        deflate()
    }
    install(StatusPages) {
        status(HttpStatusCode.NotFound) { call, _ ->
            call.respondProblem(HttpStatusCode.NotFound, "Not Found", "The requested resource does not exist.", "not_found")
        }
        exception<Throwable> { call, cause ->
            requestLogger.error("requestId=${call.callId} unexpected request failure", cause)
            if (!call.response.isCommitted) {
                call.respondProblem(
                    HttpStatusCode.InternalServerError,
                    "Internal Server Error",
                    "The server could not complete the request.",
                    "internal_error",
                )
            }
        }
    }
    if (options.development) {
        install(CORS) {
            allowHost("localhost:5173")
            allowMethod(HttpMethod.Get)
            allowHeader(HttpHeaders.ContentType)
            allowHeader(HttpHeaders.XRequestId)
        }
    }
    install(SSE)

    sendPipeline.intercept(ApplicationSendPipeline.Before) { _ ->
        val requestPath = call.request.local.uri
        if (requestPath.startsWith("/assets/")) {
            call.response.headers.append("Cache-Control", "public, max-age=31536000, immutable")
        }
        call.response.headers.append("X-Content-Type-Options", "nosniff")
        call.response.headers.append("X-Frame-Options", "DENY")
        call.response.headers.append("Referrer-Policy", "strict-origin-when-cross-origin")
        call.response.headers.append("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
        call.response.headers.append(
            "Content-Security-Policy",
            "default-src 'self'; script-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'; " +
                "connect-src 'self' https://api.tfl.gov.uk https://basemaps.cartocdn.com https://*.basemaps.cartocdn.com; " +
                "img-src 'self' data: blob: https://*.basemaps.cartocdn.com; " +
                "worker-src 'self' blob:; " +
                "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com; " +
                "font-src 'self' https://fonts.gstatic.com",
        )
        proceed()
    }

    routing {
        registerHealthRoutes(state, metrics)
        registerStationRoutes(state, rateLimiter)
        registerJourneyRoute(state, options, rateLimiter, journeyCache, metrics)
        registerStatusStream(state, json, rateLimiter)
        registerMetadataRoute(state, options, rateLimiter)
        registerStaticFrontend()
    }
}

private fun Route.registerHealthRoutes(
    state: NetworkStateHolder,
    metrics: ApiMetrics,
) {
    get("/health/live") {
        call.respond(HealthDto("live"))
    }
    get("/health/ready") {
        val snapshot = state.snapshot()
        if (snapshot == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, HealthDto("not_ready"))
        } else {
            call.respond(HealthDto("ready", snapshot.staleData))
        }
    }
    get("/metrics") {
        call.respondText((metrics.registry as PrometheusMeterRegistry).scrape(), ContentType.parse("text/plain; version=0.0.4"))
    }
}

private fun Route.registerStationRoutes(
    state: NetworkStateHolder,
    limiter: FixedWindowRateLimiter,
) {
    get("/api/v1/stations") {
        if (!call.allowRequest(limiter)) return@get
        val snapshot = state.snapshot() ?: return@get call.noNetwork()
        val lineById =
            snapshot.network.network.lines
                .associateBy { it.id }
        call.respond(
            snapshot.network.network.stations
                .map { it.toDto(lineById) },
        )
    }

    get("/api/v1/lines") {
        if (!call.allowRequest(limiter)) return@get
        val snapshot = state.snapshot() ?: return@get call.noNetwork()
        val statusById =
            snapshot.status
                ?.statuses
                .orEmpty()
                .associateBy { it.id }
        call.respond(
            snapshot.network.network.lines.map { line ->
                val status = statusById[line.id]
                LineDto(
                    id = line.id.value,
                    name = line.name,
                    colour = line.colour,
                    status = status?.description ?: "Status unavailable",
                    severity = status?.severity,
                    reason = status?.reason.orEmpty(),
                )
            },
        )
    }

    get("/api/v1/stations/search") {
        if (!call.allowRequest(limiter)) return@get
        val snapshot = state.snapshot() ?: return@get call.noNetwork()
        val query =
            call.request.queryParameters["q"]
                ?.trim()
                .orEmpty()
        if (query.length !in 1..MAX_STATION_SEARCH_LENGTH) {
            return@get call.respondProblem(
                HttpStatusCode.BadRequest,
                "Invalid query",
                "Search parameter q must contain between 1 and 80 characters.",
                "invalid_search_query",
            )
        }
        val linesById =
            snapshot.network.network.lines
                .associateBy { it.id }
        val matches =
            snapshot.network.network.stations
                .mapNotNull { station ->
                    station.searchScore(query)?.let { StationSearchResultDto(station.toDto(linesById), it) }
                }.sortedWith(compareBy<StationSearchResultDto>({ it.score }, { it.station.name }, { it.station.id }))
                .take(MAX_STATION_SEARCH_RESULTS)
        call.respond(StationSearchDto(matches))
    }
}

private fun Route.registerJourneyRoute(
    state: NetworkStateHolder,
    options: ServerOptions,
    limiter: FixedWindowRateLimiter,
    journeyCache: Cache<String, JourneysResponseDto>,
    metrics: ApiMetrics,
) {
    get("/api/v1/journeys") {
        if (!call.allowRequest(limiter)) return@get
        val snapshot = state.snapshot() ?: return@get call.noNetwork()
        val from =
            call.request.queryParameters["from"]
                ?.trim()
                .orEmpty()
        val to =
            call.request.queryParameters["to"]
                ?.trim()
                .orEmpty()
        if (from.isBlank() || to.isBlank()) {
            return@get call.respondProblem(
                HttpStatusCode.BadRequest,
                "Invalid journey query",
                "Both from and to station IDs are required.",
                "missing_station_id",
            )
        }
        val stationById =
            snapshot.network.network.stations
                .associateBy { it.id }
        val origin =
            stationById[StationId(from)]
                ?: return@get call.respondProblem(
                    HttpStatusCode.NotFound,
                    "Unknown station",
                    "Origin station '$from' was not found.",
                    "unknown_origin",
                )
        val destination =
            stationById[StationId(to)]
                ?: return@get call.respondProblem(
                    HttpStatusCode.NotFound,
                    "Unknown station",
                    "Destination station '$to' was not found.",
                    "unknown_destination",
                )
        val mode = call.request.queryParameters["mode"]?.lowercase(Locale.ROOT) ?: "pareto"
        if (mode !in setOf("pareto", "alternatives")) {
            return@get call.respondProblem(
                HttpStatusCode.BadRequest,
                "Invalid mode",
                "mode must be pareto or alternatives.",
                "invalid_mode",
            )
        }
        val rawK = call.request.queryParameters["k"]
        val k = rawK?.toIntOrNull() ?: DEFAULT_ROUTE_K
        if (rawK != null && rawK.toIntOrNull() == null || k !in 1..MAX_ROUTE_K) {
            return@get call.respondProblem(HttpStatusCode.BadRequest, "Invalid k", "k must be between 1 and 10.", "invalid_k")
        }
        val rawPenalty = call.request.queryParameters["interchangePenalty"]
        val penalty = rawPenalty?.toIntOrNull() ?: options.interchangePenaltySeconds
        if (rawPenalty != null && rawPenalty.toIntOrNull() == null || penalty !in 0..MAX_INTERCHANGE_PENALTY_SECONDS) {
            return@get call.respondProblem(
                HttpStatusCode.BadRequest,
                "Invalid interchange penalty",
                "interchangePenalty must be between 0 and 1800 seconds.",
                "invalid_interchange_penalty",
            )
        }
        val rawAvoidLines = call.request.queryParameters["avoidLines"].orEmpty()
        if (rawAvoidLines.length > MAX_AVOID_LINES_LENGTH) {
            return@get call.respondProblem(
                HttpStatusCode.BadRequest,
                "Invalid avoided lines",
                "avoidLines is too long.",
                "invalid_avoid_lines",
            )
        }
        val avoidLineIds =
            rawAvoidLines
                .split(',')
                .map(String::trim)
                .filter(String::isNotBlank)
                .map(::LineId)
                .toSet()
        val query = RouteQuery(origin.id, destination.id, k, penalty, avoidLines = avoidLineIds)
        val cacheKey =
            buildString {
                append(snapshot.network.snapshotAt)
                append('|').append(snapshot.networkStatus.version)
                append('|')
                    .append(mode)
                    .append('|')
                    .append(query.origin.value)
                    .append('|')
                    .append(query.destination.value)
                append('|').append(query.k).append('|').append(query.interchangePenaltySeconds)
                append('|').append(
                    query.avoidLines
                        .map(LineId::value)
                        .sorted()
                        .joinToString(","),
                )
            }
        journeyCache.getIfPresent(cacheKey)?.let { cached ->
            return@get call.respond(cached.copy(stats = cached.stats.copy(cacheHit = true)))
        }

        val startedAt =
            System.nanoTime()
        val outcome =
            withContext(Dispatchers.Default) {
                if (mode == "pareto") {
                    RoutingEngine.pareto(snapshot.network.network, snapshot.networkStatus, query)
                } else {
                    RoutingEngine.alternatives(snapshot.network.network, snapshot.networkStatus, query)
                }
            }
        val elapsedNanos = System.nanoTime() - startedAt
        metrics.journeyTimer.record(elapsedNanos, TimeUnit.NANOSECONDS)
        when (outcome) {
            is RoutingOutcome.InvalidQuery -> {
                val statusCode =
                    if (outcome.code in setOf("unknown_origin", "unknown_destination")) {
                        HttpStatusCode.NotFound
                    } else {
                        HttpStatusCode.BadRequest
                    }
                call.respondProblem(statusCode, "Invalid journey query", outcome.detail, outcome.code)
            }
            is RoutingOutcome.NoRoute ->
                call.respondProblem(
                    HttpStatusCode.UnprocessableEntity,
                    "No journey found",
                    "No route satisfies the selected line status and journey constraints.",
                    "no_route",
                )
            is RoutingOutcome.Found -> {
                val stats = outcome.stats
                val fewestChanges = outcome.journeys.minOfOrNull { it.interchanges }
                val response =
                    JourneysResponseDto(
                        from =
                            origin.toDto(
                                snapshot.network.network.lines
                                    .associateBy { it.id },
                            ),
                        to =
                            destination.toDto(
                                snapshot.network.network.lines
                                    .associateBy { it.id },
                            ),
                        mode = mode,
                        journeys =
                            outcome.journeys.mapIndexed { index, journey ->
                                val fastest = index == 0
                                val fewest = journey.interchanges == fewestChanges
                                val label =
                                    when {
                                        journey.interchanges == 0 -> "Direct"
                                        mode == "alternatives" && fastest -> "Fastest"
                                        mode == "alternatives" -> "Alternative $index"
                                        fastest && fewest -> "Fastest · Fewest changes"
                                        fastest -> "Fastest"
                                        fewest -> "Fewest changes"
                                        else -> "Trade-off"
                                    }
                                journey.toDto(snapshot.network.network, label)
                            },
                        stats =
                            JourneyStatsDto(
                                algorithm =
                                    when (stats.algorithm) {
                                        RoutingAlgorithm.DIJKSTRA -> "dijkstra"
                                        RoutingAlgorithm.PARETO_LABEL_SETTING -> "pareto-label-setting"
                                        RoutingAlgorithm.YEN_K_SHORTEST -> "yen-k-shortest"
                                    },
                                nodesSettled = stats.settledStates,
                                dijkstraRuns = stats.dijkstraRuns,
                                generatedCandidates = stats.generatedCandidates,
                                computeTimeMicros = elapsedNanos / 1_000,
                                cacheHit = false,
                            ),
                        data = snapshot.freshness(),
                    )
                journeyCache.put(cacheKey, response)
                call.respond(response)
            }
        }
    }
}

private fun Route.registerStatusStream(
    state: NetworkStateHolder,
    json: Json,
    limiter: FixedWindowRateLimiter,
) {
    sse("/api/v1/status/stream") {
        if (!call.allowRequest(limiter)) return@sse
        var sentVersion = -1L
        val sendCurrentOnce = call.request.queryParameters["once"] == "true"
        if (sendCurrentOnce) {
            val snapshot = state.snapshot()
            val status = snapshot?.status
            if (status != null) {
                val colours =
                    snapshot.network.network.lines
                        .associate { it.id to it.colour }
                send(
                    ServerSentEvent(
                        data = json.encodeToString(status.toDtos(colours)),
                        event = "line-status",
                        id = status.networkStatus.version.toString(),
                    ),
                )
            }
            return@sse
        }
        while (true) {
            val snapshot = state.snapshot()
            val status = snapshot?.status
            if (status != null && status.networkStatus.version != sentVersion) {
                val colours =
                    snapshot.network.network.lines
                        .associate { it.id to it.colour }
                send(
                    ServerSentEvent(
                        data = json.encodeToString(status.toDtos(colours)),
                        event = "line-status",
                        id = status.networkStatus.version.toString(),
                    ),
                )
                sentVersion = status.networkStatus.version
            } else {
                send(ServerSentEvent(comments = "keep-alive"))
            }
            delay(STATUS_STREAM_HEARTBEAT_MILLIS)
        }
    }
}

private fun Route.registerMetadataRoute(
    state: NetworkStateHolder,
    options: ServerOptions,
    limiter: FixedWindowRateLimiter,
) {
    get("/api/v1/meta") {
        if (!call.allowRequest(limiter)) return@get
        val snapshot = state.snapshot() ?: return@get call.noNetwork()
        call.respond(
            MetaDto(
                snapshotAt = snapshot.network.snapshotAt.toString(),
                source = snapshot.network.source,
                stale = snapshot.staleData,
                stations = snapshot.network.report.stations,
                lines = snapshot.network.report.lines,
                directedEdges = snapshot.network.report.directedEdges,
                fallbackTimeEdges = snapshot.network.report.fallbackTimeEdges,
                appVersion = options.appVersion,
                gitCommit = options.gitCommit,
            ),
        )
    }
}

private fun Route.registerStaticFrontend() {
    staticResources("/", "static") {
        default("index.html")
        preCompressed(CompressedFileType.BROTLI, CompressedFileType.GZIP)
    }
}

private suspend fun ApplicationCall.allowRequest(limiter: FixedWindowRateLimiter): Boolean {
    if (limiter.allow(request.local.remoteHost)) return true
    respondProblem(HttpStatusCode.TooManyRequests, "Rate limit exceeded", "Too many requests. Try again shortly.", "rate_limited")
    return false
}

private suspend fun ApplicationCall.noNetwork() =
    respondProblem(
        HttpStatusCode.ServiceUnavailable,
        "Network data unavailable",
        "No validated Tube network snapshot is available.",
        "network_unavailable",
    )

private suspend fun ApplicationCall.respondProblem(
    status: HttpStatusCode,
    title: String,
    detail: String,
    code: String,
) {
    respondText(
        text =
            kotlinx.serialization.json.Json.encodeToString(
                ProblemDetails(
                    title = title,
                    status = status.value,
                    detail = detail,
                    instance = request.local.uri,
                    code = code,
                    requestId = callId,
                ),
            ),
        contentType = ContentType("application", "problem+json"),
        status = status,
    )
}

private fun Station.toDto(linesById: Map<LineId, Line>): StationDto =
    StationDto(
        id = id.value,
        name = name,
        latitude = latitude,
        longitude = longitude,
        lines =
            lines
                .mapNotNull { lineId ->
                    linesById[lineId]?.let { LineReferenceDto(it.id.value, it.name, it.colour) }
                }.sortedBy { it.name },
    )

private fun Station.searchScore(input: String): Int? {
    val normalizedName = name.normalizeForSearch()
    val normalizedQuery = input.normalizeForSearch()
    return when {
        normalizedName == normalizedQuery -> 0
        normalizedName.startsWith(normalizedQuery) -> 1
        normalizedName.contains(normalizedQuery) -> 2
        else -> {
            val distance = levenshtein(normalizedQuery, normalizedName.take(normalizedQuery.length + 2))
            if (normalizedQuery.length >= MIN_FUZZY_SEARCH_LENGTH && distance <= MAX_FUZZY_DISTANCE) {
                MIN_FUZZY_SEARCH_LENGTH + distance
            } else {
                null
            }
        }
    }
}

private fun String.normalizeForSearch(): String = lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

private fun levenshtein(
    first: String,
    second: String,
): Int {
    var previous = IntArray(second.length + 1) { it }
    first.forEachIndexed { index, firstChar ->
        val current = IntArray(second.length + 1)
        current[0] = index + 1
        second.forEachIndexed { otherIndex, secondChar ->
            current[otherIndex + 1] =
                minOf(
                    current[otherIndex] + 1,
                    previous[otherIndex + 1] + 1,
                    previous[otherIndex] + if (firstChar == secondChar) 0 else 1,
                )
        }
        previous = current
    }
    return previous.last()
}

private fun Journey.toDto(
    network: journeyplan.core.Network,
    label: String,
): JourneyDto {
    val stationById = network.stations.associateBy { it.id }
    val lineById = network.lines.associateBy { it.id }
    return JourneyDto(
        label = label,
        stationIds = stationIds.map(StationId::value),
        totalSeconds = totalSeconds,
        totalMinutes = totalSeconds / 60.0,
        interchanges = interchanges,
        legs =
            legs.map { leg ->
                val line = lineById.getValue(leg.line)
                JourneyLegDto(
                    lineId = line.id.value,
                    lineName = line.name,
                    colour = line.colour,
                    stationIds = leg.stationIds.map(StationId::value),
                    stations = leg.stationIds.map { stationById.getValue(it).name },
                    runSeconds = leg.runSeconds,
                    transferPenaltySeconds = leg.transferPenaltySeconds,
                )
            },
    )
}

private fun RuntimeNetworkState.freshness() =
    DataFreshnessDto(
        snapshotAt = network.snapshotAt.toString(),
        source = network.source,
        stale = staleData,
        lastRefreshError = lastNetworkRefreshError,
    )

private fun LoadedStatus.toDtos(colours: Map<LineId, String>): List<LineDto> = statuses.map { it.toDto(colours[it.id] ?: "#868F98") }

private fun TfLLineStatus.toDto(colour: String): LineDto =
    LineDto(
        id = id.value,
        name = name,
        colour = colour,
        status = description,
        severity = severity,
        reason = reason,
    )

private class FixedWindowRateLimiter(
    private val limit: Int,
    private val windowMillis: Long,
) {
    private data class Window(
        val startedAt: Long,
        var count: Int,
    )

    private val windows = ConcurrentHashMap<String, Window>()

    fun allow(key: String): Boolean {
        val now = System.currentTimeMillis()
        val window =
            windows.compute(key) { _, old ->
                if (old == null || now - old.startedAt >= windowMillis) Window(now, 0) else old
            } ?: return false
        synchronized(window) {
            if (window.count >= limit) return false
            window.count++
        }
        if (windows.size > MAX_RATE_LIMITER_KEYS) windows.entries.removeIf { now - it.value.startedAt >= windowMillis }
        return true
    }
}
