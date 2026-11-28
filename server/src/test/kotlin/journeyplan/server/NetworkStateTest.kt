package journeyplan.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import journeyplan.tfl.NetworkSnapshotStore
import journeyplan.tfl.RetryPolicy
import journeyplan.tfl.TfLApiClient
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NetworkStateTest {
    @Test
    fun `offline startup serves bundled snapshot and keeps it ready after refresh failure`() {
        val temporaryDirectory = Files.createTempDirectory("journey-planner-offline")
        val attempts =
            java.util.concurrent.atomic
                .AtomicInteger()
        val httpClient =
            HttpClient(
                MockEngine { _ ->
                    attempts.incrementAndGet()
                    respond("TfL unreachable", status = HttpStatusCode.ServiceUnavailable)
                },
            ) {
                expectSuccess = false
            }
        val state = NetworkStateHolder(null)
        val lifecycle =
            TfLRefreshLifecycle(
                state = state,
                api =
                    TfLApiClient(
                        httpClient,
                        retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMillis = 0, maximumJitterMillis = 0),
                        baseUrl = "https://offline.test",
                    ),
                snapshotStore = NetworkSnapshotStore(temporaryDirectory.resolve("network.json")),
            )

        try {
            assertTrue(lifecycle.initialize())
            val startup = assertNotNull(state.snapshot())
            assertEquals(272, startup.network.report.stations)
            assertTrue(startup.staleData)

            runBlocking { lifecycle.refreshNetworkOnce() }

            val afterFailure = assertNotNull(state.snapshot())
            assertEquals(272, afterFailure.network.report.stations)
            assertTrue(afterFailure.staleData)
            assertNotNull(afterFailure.lastNetworkRefreshError)
            assertEquals(1, attempts.get())
        } finally {
            lifecycle.close()
            Files.deleteIfExists(temporaryDirectory.resolve("network.json"))
            Files.deleteIfExists(temporaryDirectory)
        }
    }
}
