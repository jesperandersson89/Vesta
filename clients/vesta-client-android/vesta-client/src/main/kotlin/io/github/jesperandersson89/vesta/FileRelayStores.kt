package io.github.jesperandersson89.vesta

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

/** Reads [file] as JSON; null when it is missing, unreadable or corrupt. */
private fun readJsonFile(file: File): JsonElement? = try {
    if (file.isFile) Json.parseToJsonElement(file.readText(Charsets.UTF_8)) else null
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

/** Writes [json] atomically (temp file + rename) so a crash never leaves a half-written store. */
private fun writeJsonFileAtomically(file: File, json: JsonElement) {
    val directory: File = file.absoluteFile.parentFile ?: File(".")
    directory.mkdirs()
    val temp: File = File.createTempFile(file.name, ".tmp", directory)
    try {
        temp.writeText(json.toString(), Charsets.UTF_8)
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } finally {
        temp.delete()
    }
}

/** A JSON-file-backed override store: `{directory}/{appId}.override.json`. A corrupt file reads as "no override". */
public class FileRelayOverrideStore(directory: File, appId: String) : RelayOverrideStore {
    private val file: File = File(directory, "$appId.override.json")

    @Synchronized
    override fun getOverride(): RelayOverride? = RelayOverride.fromJson(readJsonFile(file))

    @Synchronized
    override fun setOverride(override: RelayOverride) {
        writeJsonFileAtomically(file, override.toJson())
    }

    @Synchronized
    override fun clearOverride() {
        file.delete()
    }
}

/** A JSON-file-backed manifest cache: `{directory}/{appId}.manifest.json`. */
public class FileManifestStore(directory: File, appId: String) : ManifestStore {
    private val file: File = File(directory, "$appId.manifest.json")

    @Synchronized
    override fun getCached(): RelayManifest? = RelayManifest.fromJson(readJsonFile(file))

    @Synchronized
    override fun save(manifest: RelayManifest) {
        writeJsonFileAtomically(file, manifest.toJson())
    }
}

/** A JSON-file-backed peer cache: `{directory}/{appId}.peers.json` (at most 64 peers kept). */
public class FilePeerCacheStore(directory: File, appId: String) : PeerCacheStore {
    private val file: File = File(directory, "$appId.peers.json")

    @Synchronized
    override fun load(): List<DiscoveredRelay> =
        (readJsonFile(file) as? JsonArray)?.mapNotNull { DiscoveredRelay.fromJson(it) } ?: emptyList()

    @Synchronized
    override fun save(peers: List<DiscoveredRelay>) {
        writeJsonFileAtomically(file, JsonArray(peers.take(MAX_PEERS).map { it.toJson() }))
    }

    private companion object {
        const val MAX_PEERS: Int = 64
    }
}
