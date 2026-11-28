package journeyplan.tfl

import journeyplan.core.Edge
import journeyplan.core.Line
import journeyplan.core.LineId
import journeyplan.core.Network
import journeyplan.core.NetworkBuildResult
import journeyplan.core.Station
import journeyplan.core.StationId
import journeyplan.core.TimeSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant

@Serializable
private data class NetworkSnapshotDocument(
    val schemaVersion: Int,
    val snapshotAt: String,
    val source: String,
    val stations: List<StationSnapshot>,
    val lines: List<LineSnapshot>,
    val edges: List<EdgeSnapshot>,
)

@Serializable
private data class StationSnapshot(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val lines: List<String>,
)

@Serializable
private data class LineSnapshot(
    val id: String,
    val name: String,
    val colour: String,
)

@Serializable
private data class EdgeSnapshot(
    val from: String,
    val to: String,
    val line: String,
    val runSeconds: Long,
    val timeSource: String,
)

/** Versioned JSON persistence for the last fully validated network. */
class NetworkSnapshotStore(
    private val path: Path,
    private val json: Json = SNAPSHOT_JSON,
) {
    fun save(snapshot: LoadedNetwork): TfLResult<Path> {
        val parent =
            path.toAbsolutePath().parent
                ?: return TfLResult.Failure(TfLError.SnapshotFailure("Snapshot path has no parent directory."))
        var temporary: Path? = null
        return try {
            Files.createDirectories(parent)
            val temporaryPath = Files.createTempFile(parent, "network-snapshot-", ".tmp")
            temporary = temporaryPath
            Files.writeString(temporaryPath, encode(snapshot))
            try {
                Files.move(temporaryPath, path, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporaryPath, path, REPLACE_EXISTING)
            }
            TfLResult.Success(path)
        } catch (failure: IOException) {
            TfLResult.Failure(TfLError.SnapshotFailure(failure.message ?: "Could not save network snapshot."))
        } finally {
            temporary?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    fun load(): TfLResult<LoadedNetwork> =
        try {
            decode(Files.readString(path))
        } catch (failure: IOException) {
            TfLResult.Failure(TfLError.SnapshotFailure(failure.message ?: "Could not read network snapshot."))
        }

    fun loadBundled(resourceName: String = "network-snapshot.json"): TfLResult<LoadedNetwork> {
        val resource =
            javaClass.classLoader.getResourceAsStream(resourceName)
                ?: return TfLResult.Failure(TfLError.SnapshotFailure("Bundled network snapshot '$resourceName' was not found."))
        return resource.bufferedReader().use { reader -> decode(reader.readText()) }
    }

    fun encode(snapshot: LoadedNetwork): String =
        json.encodeToString(
            NetworkSnapshotDocument(
                schemaVersion = SNAPSHOT_SCHEMA_VERSION,
                snapshotAt = snapshot.snapshotAt.toString(),
                source = snapshot.source,
                stations =
                    snapshot.network.stations.map { station ->
                        StationSnapshot(
                            id = station.id.value,
                            name = station.name,
                            latitude = station.latitude,
                            longitude = station.longitude,
                            lines = station.lines.map(LineId::value).sorted(),
                        )
                    },
                lines = snapshot.network.lines.map { line -> LineSnapshot(line.id.value, line.name, line.colour) },
                edges =
                    snapshot.network.edges.map { edge ->
                        EdgeSnapshot(edge.from.value, edge.to.value, edge.line.value, edge.runSeconds, edge.timeSource.name)
                    },
            ),
        )

    fun decode(contents: String): TfLResult<LoadedNetwork> {
        return try {
            val root = json.parseToJsonElement(contents).jsonObject
            val schemaVersion =
                root["schemaVersion"]?.jsonPrimitive?.intOrNull
                    ?: return TfLResult.Failure(TfLError.SnapshotFailure("Snapshot is missing an integer schemaVersion."))
            if (schemaVersion != SNAPSHOT_SCHEMA_VERSION) {
                return TfLResult.Failure(
                    TfLError.SnapshotFailure("Unsupported network snapshot schema $schemaVersion; expected $SNAPSHOT_SCHEMA_VERSION."),
                )
            }
            val document = json.decodeFromJsonElement<NetworkSnapshotDocument>(root)
            val stations =
                document.stations.map { row ->
                    Station(StationId(row.id), row.name, row.latitude, row.longitude, row.lines.map(::LineId).toSet())
                }
            val lines = document.lines.map { row -> Line(LineId(row.id), row.name, row.colour) }
            val edges =
                document.edges.map { row ->
                    Edge(StationId(row.from), StationId(row.to), LineId(row.line), row.runSeconds, TimeSource.valueOf(row.timeSource))
                }
            val network =
                when (val result = Network.create(stations, lines, edges)) {
                    is NetworkBuildResult.Success -> result.network
                    is NetworkBuildResult.Failure -> {
                        val detail = result.issues.joinToString("; ") { "${it.code}: ${it.detail}" }
                        return TfLResult.Failure(TfLError.InvalidNetwork(detail))
                    }
                }
            val report = networkValidationReport(network)
            if (!report.isValid) return TfLResult.Failure(TfLError.InvalidNetwork("Snapshot network validation failed."))
            TfLResult.Success(LoadedNetwork(network, Instant.parse(document.snapshotAt), document.source, report))
        } catch (failure: SerializationException) {
            TfLResult.Failure(TfLError.SnapshotFailure(failure.message ?: "Snapshot JSON could not be decoded."))
        } catch (failure: IllegalArgumentException) {
            TfLResult.Failure(TfLError.SnapshotFailure(failure.message ?: "Snapshot contains an invalid value."))
        } catch (failure: java.time.DateTimeException) {
            TfLResult.Failure(TfLError.SnapshotFailure(failure.message ?: "Snapshot timestamp is invalid."))
        }
    }

    companion object {
        const val SNAPSHOT_SCHEMA_VERSION = 1
        private val SNAPSHOT_JSON =
            Json {
                ignoreUnknownKeys = false
                prettyPrint = true
            }
    }
}
