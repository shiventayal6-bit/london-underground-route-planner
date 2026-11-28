package journeyplan.server

import com.typesafe.config.ConfigFactory
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import journeyplan.tfl.NetworkSnapshotStore
import journeyplan.tfl.TfLApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Path
import java.time.Duration

fun main() {
    val config = ConfigFactory.load()
    val port = System.getenv("PORT")?.toIntOrNull() ?: config.getInt("ktor.deployment.port")
    val interchangePenalty =
        System.getenv("INTERCHANGE_PENALTY_SECONDS")?.toIntOrNull()
            ?: config.getInt("journeyplanner.interchangePenaltySeconds")
    val snapshotPath = Path.of(System.getenv("SNAPSHOT_PATH") ?: config.getString("journeyplanner.snapshotPath"))
    val state = NetworkStateHolder(null)
    val lifecycle =
        TfLRefreshLifecycle(
            state = state,
            api = TfLApiClient.live(baseUrl = System.getenv("TFL_API_BASE") ?: TfLApiClient.API_BASE),
            snapshotStore = NetworkSnapshotStore(snapshotPath),
            networkRefreshInterval =
                Duration.ofHours(
                    System.getenv("NETWORK_REFRESH_HOURS")?.toLongOrNull()
                        ?: config.getLong("journeyplanner.networkRefreshHours"),
                ),
            statusRefreshInterval =
                Duration.ofSeconds(
                    System.getenv("STATUS_REFRESH_SECONDS")?.toLongOrNull()
                        ?: config.getLong("journeyplanner.statusRefreshSeconds"),
                ),
        )
    check(lifecycle.initialize()) { "Neither the disk nor bundled network snapshot could be loaded." }

    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lifecycle.start(backgroundScope)
    Runtime.getRuntime().addShutdownHook(
        Thread {
            backgroundScope.cancel()
            lifecycle.close()
        },
    )

    embeddedServer(Netty, port = port) {
        journeyPlannerModule(
            state = state,
            options =
                ServerOptions(
                    development = System.getenv("APP_ENV") == "development",
                    interchangePenaltySeconds = interchangePenalty,
                ),
        )
    }.start(wait = true)
}
