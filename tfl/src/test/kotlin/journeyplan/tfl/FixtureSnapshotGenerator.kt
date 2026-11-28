package journeyplan.tfl

import kotlinx.coroutines.runBlocking
import java.nio.file.Path

fun main(arguments: Array<String>) {
    val output =
        arguments.singleOrNull()?.let(Path::of)
            ?: error("Pass the destination path for the generated network snapshot.")
    val api = recordedFixtureApi()
    val loaded =
        when (val result = runBlocking { TfLNetworkLoader(api, fixtureCaptureClock()).loadNetwork() }) {
            is TfLResult.Success -> result.value
            is TfLResult.Failure -> error("Recorded TfL fixtures could not build a network: ${result.error}")
        }
    try {
        when (val result = NetworkSnapshotStore(output).save(loaded)) {
            is TfLResult.Success ->
                println(
                    "Wrote ${loaded.report.stations} stations, ${loaded.report.lines} lines, " +
                        "${loaded.report.directedEdges} directed edges to ${result.value}",
                )
            is TfLResult.Failure -> error("Network snapshot could not be saved: ${result.error}")
        }
    } finally {
        api.close()
    }
}
