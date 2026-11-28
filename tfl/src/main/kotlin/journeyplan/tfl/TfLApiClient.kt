package journeyplan.tfl

import io.ktor.client.HttpClient
import io.ktor.client.call.NoTransformationFoundException
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import kotlin.random.Random

private const val MAX_HTTP_ERROR_BODY_CHARS = 300
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR_THRESHOLD = 500
private const val MAX_BACKOFF_SHIFT = 20
private const val INCLUSIVE_JITTER_BOUND_OFFSET = 1L

data class TfLTimeouts(
    val connectMillis: Long = 5_000,
    val requestMillis: Long = 12_000,
    val socketMillis: Long = 12_000,
)

data class RetryPolicy(
    val maxAttempts: Int = 3,
    val baseDelayMillis: Long = 200,
    val maximumJitterMillis: Long = 150,
)

sealed interface TfLError {
    data class NetworkFailure(
        val path: String,
        val message: String,
    ) : TfLError

    data class HttpFailure(
        val path: String,
        val status: Int,
        val detail: String,
    ) : TfLError

    data class DecodeFailure(
        val path: String,
        val message: String,
    ) : TfLError

    data class InvalidNetwork(
        val detail: String,
    ) : TfLError

    data class SnapshotFailure(
        val message: String,
    ) : TfLError
}

sealed interface TfLResult<out T> {
    data class Success<T>(
        val value: T,
    ) : TfLResult<T>

    data class Failure(
        val error: TfLError,
    ) : TfLResult<Nothing>
}

/** TfL client with explicit timeouts and bounded exponential retry for transient failures. */
class TfLApiClient(
    private val client: HttpClient,
    private val appKey: String? = null,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val baseUrl: String = API_BASE,
) : AutoCloseable {
    init {
        require(retryPolicy.maxAttempts > 0)
        require(retryPolicy.baseDelayMillis >= 0)
        require(retryPolicy.maximumJitterMillis >= 0)
    }

    suspend fun fetchLines(): TfLResult<List<TfLLineDto>> = request("/Line/Mode/tube")

    suspend fun fetchSequence(lineId: String): TfLResult<TfLRouteSequenceDto> =
        request("/Line/${lineId.encodePathPart()}/Route/Sequence/outbound")

    suspend fun fetchTimetable(
        lineId: String,
        fromStopId: String,
        toStopId: String,
    ): TfLResult<TfLTimetableResponseDto> =
        request("/Line/${lineId.encodePathPart()}/Timetable/${fromStopId.encodePathPart()}/to/${toStopId.encodePathPart()}")

    suspend fun fetchStatus(): TfLResult<List<TfLLineStatusDto>> = request("/Line/Mode/tube/Status")

    override fun close() = client.close()

    private suspend inline fun <reified T> request(path: String): TfLResult<T> {
        var lastError: TfLError = TfLError.NetworkFailure(path, "The request did not complete.")
        for (attempt in 1..retryPolicy.maxAttempts) {
            val response =
                try {
                    client.get("$baseUrl$path") {
                        appKey?.takeIf(String::isNotBlank)?.let { parameter("app_key", it) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: HttpRequestTimeoutException) {
                    lastError = TfLError.NetworkFailure(path, failure.message ?: "Network request timed out.")
                    if (attempt < retryPolicy.maxAttempts) waitBeforeRetry(attempt)
                    continue
                } catch (failure: IOException) {
                    lastError = TfLError.NetworkFailure(path, failure.message ?: "Network request failed.")
                    if (attempt < retryPolicy.maxAttempts) waitBeforeRetry(attempt)
                    continue
                }

            if (response.status.isSuccess()) {
                return try {
                    TfLResult.Success(response.body<T>())
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: SerializationException) {
                    TfLResult.Failure(
                        TfLError.DecodeFailure(path, failure.message ?: "Response could not be decoded."),
                    )
                } catch (failure: NoTransformationFoundException) {
                    TfLResult.Failure(
                        TfLError.DecodeFailure(
                            path,
                            failure.message,
                        ),
                    )
                }
            }

            val body = response.bodyAsText().take(MAX_HTTP_ERROR_BODY_CHARS)
            lastError = TfLError.HttpFailure(path, response.status.value, body.ifBlank { response.status.description })
            val transient = response.status.value == HTTP_TOO_MANY_REQUESTS || response.status.value >= HTTP_SERVER_ERROR_THRESHOLD
            if (!transient || attempt == retryPolicy.maxAttempts) return TfLResult.Failure(lastError)
            waitBeforeRetry(attempt)
        }
        return TfLResult.Failure(lastError)
    }

    private suspend fun waitBeforeRetry(attempt: Int) {
        val exponential = retryPolicy.baseDelayMillis * (1L shl (attempt - 1).coerceAtMost(MAX_BACKOFF_SHIFT))
        val jitter =
            if (retryPolicy.maximumJitterMillis == 0L) {
                0L
            } else {
                Random.nextLong(retryPolicy.maximumJitterMillis + INCLUSIVE_JITTER_BOUND_OFFSET)
            }
        delay(exponential + jitter)
    }

    companion object {
        const val API_BASE = "https://api.tfl.gov.uk"

        fun live(
            appKey: String? = System.getenv("TFL_APP_KEY"),
            timeouts: TfLTimeouts = TfLTimeouts(),
            retryPolicy: RetryPolicy = RetryPolicy(),
            baseUrl: String = API_BASE,
        ): TfLApiClient {
            val parser = Json { ignoreUnknownKeys = true }
            val httpClient =
                HttpClient(CIO) {
                    expectSuccess = false
                    install(HttpTimeout) {
                        connectTimeoutMillis = timeouts.connectMillis
                        requestTimeoutMillis = timeouts.requestMillis
                        socketTimeoutMillis = timeouts.socketMillis
                    }
                    install(ContentNegotiation) { json(parser) }
                }
            return TfLApiClient(httpClient, appKey, retryPolicy, baseUrl)
        }
    }
}

private fun String.encodePathPart(): String = replace("%", "%25").replace("/", "%2F").replace(" ", "%20")
