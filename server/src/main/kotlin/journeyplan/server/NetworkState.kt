package journeyplan.server

import journeyplan.core.NetworkStatus
import journeyplan.tfl.LoadedNetwork
import journeyplan.tfl.LoadedStatus
import journeyplan.tfl.NetworkSnapshotStore
import journeyplan.tfl.TfLApiClient
import journeyplan.tfl.TfLError
import journeyplan.tfl.TfLNetworkLoader
import journeyplan.tfl.TfLResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

private const val DEFAULT_NETWORK_REFRESH_HOURS = 6L
private const val DEFAULT_STATUS_REFRESH_SECONDS = 60L

data class RuntimeNetworkState(
    val network: LoadedNetwork,
    val status: LoadedStatus?,
    val networkStatus: NetworkStatus,
    val staleData: Boolean,
    val lastNetworkRefreshError: String? = null,
    val lastSnapshotSaveError: String? = null,
    val lastStatusRefreshError: String? = null,
)

/** A query reads this holder once to capture a consistent graph and status view. */
class NetworkStateHolder(
    initial: RuntimeNetworkState?,
) {
    private val current = AtomicReference(initial)

    fun snapshot(): RuntimeNetworkState? = current.get()

    fun initializeFromSnapshot(network: LoadedNetwork) {
        current.set(
            RuntimeNetworkState(
                network = network,
                status = null,
                networkStatus = NetworkStatus(),
                staleData = true,
            ),
        )
    }

    fun replaceNetwork(network: LoadedNetwork) {
        current.updateAndGet { old ->
            if (old == null) {
                RuntimeNetworkState(network, null, NetworkStatus(), staleData = false)
            } else {
                old.copy(
                    network = network,
                    staleData = false,
                    lastNetworkRefreshError = null,
                    lastSnapshotSaveError = null,
                )
            }
        }
    }

    fun replaceStatus(status: LoadedStatus) {
        current.updateAndGet { old ->
            old?.copy(
                status = status,
                networkStatus = status.networkStatus,
                lastStatusRefreshError = null,
            )
        }
    }

    fun markNetworkRefreshFailed(error: TfLError) {
        current.updateAndGet { old -> old?.copy(staleData = true, lastNetworkRefreshError = error.message()) }
    }

    fun markSnapshotSaveFailed(error: TfLError) {
        current.updateAndGet { old -> old?.copy(lastSnapshotSaveError = error.message()) }
    }

    fun markStatusRefreshFailed(error: TfLError) {
        current.updateAndGet { old -> old?.copy(lastStatusRefreshError = error.message()) }
    }
}

class TfLRefreshLifecycle(
    private val state: NetworkStateHolder,
    private val api: TfLApiClient,
    private val snapshotStore: NetworkSnapshotStore,
    private val networkRefreshInterval: Duration = Duration.ofHours(DEFAULT_NETWORK_REFRESH_HOURS),
    private val statusRefreshInterval: Duration = Duration.ofSeconds(DEFAULT_STATUS_REFRESH_SECONDS),
) : AutoCloseable {
    private val loader = TfLNetworkLoader(api)

    fun initialize(): Boolean {
        val disk = snapshotStore.load()
        val (loaded, source) =
            when (disk) {
                is TfLResult.Success -> disk.value to "disk_snapshot"
                is TfLResult.Failure ->
                    when (val bundled = snapshotStore.loadBundled()) {
                        is TfLResult.Success -> bundled.value to "bundled_snapshot"
                        is TfLResult.Failure -> return false
                    }
            }
        state.initializeFromSnapshot(loaded.copy(source = source))
        return true
    }

    suspend fun refreshNetworkOnce() {
        when (val result = loader.loadNetwork()) {
            is TfLResult.Success -> {
                state.replaceNetwork(result.value)
                when (val saved = snapshotStore.save(result.value)) {
                    is TfLResult.Success -> Unit
                    is TfLResult.Failure -> state.markSnapshotSaveFailed(saved.error)
                }
            }
            is TfLResult.Failure -> state.markNetworkRefreshFailed(result.error)
        }
    }

    suspend fun refreshStatusOnce() {
        val nextVersion = (state.snapshot()?.networkStatus?.version ?: 0L) + 1
        when (val result = loader.loadStatus(nextVersion)) {
            is TfLResult.Success -> state.replaceStatus(result.value)
            is TfLResult.Failure -> state.markStatusRefreshFailed(result.error)
        }
    }

    fun start(scope: CoroutineScope): List<Job> =
        listOf(
            scope.launch {
                while (isActive) {
                    refreshNetworkOnce()
                    delay(networkRefreshInterval.toMillis())
                }
            },
            scope.launch {
                while (isActive) {
                    refreshStatusOnce()
                    delay(statusRefreshInterval.toMillis())
                }
            },
        )

    override fun close() = api.close()
}

private fun TfLError.message(): String =
    when (this) {
        is TfLError.NetworkFailure -> "$path: $message"
        is TfLError.HttpFailure -> "$path returned HTTP $status"
        is TfLError.DecodeFailure -> "$path: $message"
        is TfLError.InvalidNetwork -> detail
        is TfLError.SnapshotFailure -> message
    }
