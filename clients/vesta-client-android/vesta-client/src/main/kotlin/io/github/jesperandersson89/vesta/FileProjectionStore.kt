package io.github.jesperandersson89.vesta

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * A [ProjectionStore] that keeps one small JSON file per `(channelId, projectionId)` under [directory]
 * (created on first save). Files are named after a hash of the key, so any channel id is a valid file name,
 * and are written to a temporary file that is then renamed over the target: a crash never leaves a torn
 * snapshot behind. An unreadable or corrupt file loads as "no snapshot".
 */
public class FileProjectionStore(private val directory: File) : ProjectionStore {
    private val lock = Any()

    override suspend fun save(channelId: String, projectionId: String, snapshot: ProjectionCheckpoint) {
        withContext(Dispatchers.IO) {
            val json: String = JsonObject(
                mapOf(
                    "channelId" to JsonPrimitive(channelId),
                    "projectionId" to JsonPrimitive(projectionId),
                    "lastSequence" to JsonPrimitive(snapshot.lastSequence),
                    "stateJson" to JsonPrimitive(snapshot.stateJson),
                ),
            ).toString()
            synchronized(lock) {
                directory.mkdirs()
                val target: File = fileFor(channelId, projectionId)
                val temp: File = File(directory, target.name + ".tmp")
                try {
                    temp.writeText(json, Charsets.UTF_8)
                    try {
                        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                } finally {
                    temp.delete()
                }
            }
        }
    }

    override suspend fun load(channelId: String, projectionId: String): ProjectionCheckpoint? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val file: File = fileFor(channelId, projectionId)
            if (!file.isFile) return@synchronized null
            try {
                val obj: JsonObject = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
                ProjectionCheckpoint(obj.getValue("lastSequence").jsonPrimitive.long, obj.getValue("stateJson").jsonPrimitive.content)
            } catch (_: Exception) {
                null
            }
        }
    }

    override suspend fun delete(channelId: String, projectionId: String) {
        withContext(Dispatchers.IO) {
            synchronized(lock) { fileFor(channelId, projectionId).delete() }
        }
    }

    private fun fileFor(channelId: String, projectionId: String): File {
        val digest: ByteArray = MessageDigest.getInstance("SHA-256").digest("$channelId\u0000$projectionId".toByteArray(Charsets.UTF_8))
        return File(directory, digest.joinToString("") { "%02x".format(it) } + ".json")
    }
}
