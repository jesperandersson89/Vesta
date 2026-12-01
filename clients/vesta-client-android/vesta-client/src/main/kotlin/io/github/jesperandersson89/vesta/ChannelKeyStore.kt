package io.github.jesperandersson89.vesta

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Where a client keeps the channel keys it has received or created, plus (for admins) the X25519 public keys
 * of the members it has seen, so it can seal new epochs to them after a rotation.
 *
 * Keys are stored in the clear by [InMemoryChannelKeyStore] and [FileChannelKeyStore] unless the file store is
 * given a [FileCipher]. **Android apps should pass `AndroidKeystoreFileCipher.create(alias)`**, so the keys on
 * disk are wrapped by a key that never leaves the Android Keystore.
 */
public interface ChannelKeyStore {
    /** Every epoch key known for the channel, any order. */
    public suspend fun loadKeys(channelId: String): List<ChannelKey>

    /** Saves (or overwrites) one epoch key. */
    public suspend fun saveKey(channelId: String, key: ChannelKey)

    /** Members the admin has seen on the channel: client id to X25519 public key. */
    public suspend fun loadMembers(channelId: String): Map<String, ByteArray>

    /** Remembers (or updates) a member's X25519 public key. */
    public suspend fun saveMember(channelId: String, clientId: String, x25519PublicKey: ByteArray)

    /** Forgets a member (after revocation) so the next rotation is not sealed to it. */
    public suspend fun removeMember(channelId: String, clientId: String)
}

/** Volatile store for tests and throwaway sessions; keys are lost when the process ends. */
public class InMemoryChannelKeyStore : ChannelKeyStore {
    private val lock: Mutex = Mutex()
    private val keys: MutableMap<String, MutableMap<Int, ChannelKey>> = mutableMapOf()
    private val members: MutableMap<String, MutableMap<String, ByteArray>> = mutableMapOf()

    override suspend fun loadKeys(channelId: String): List<ChannelKey> =
        lock.withLock { keys[channelId]?.values?.toList() ?: emptyList() }

    override suspend fun saveKey(channelId: String, key: ChannelKey) {
        lock.withLock { keys.getOrPut(channelId) { mutableMapOf() }[key.epoch] = key }
    }

    override suspend fun loadMembers(channelId: String): Map<String, ByteArray> =
        lock.withLock { members[channelId]?.mapValues { it.value.copyOf() } ?: emptyMap() }

    override suspend fun saveMember(channelId: String, clientId: String, x25519PublicKey: ByteArray) {
        lock.withLock { members.getOrPut(channelId) { mutableMapOf() }[clientId] = x25519PublicKey.copyOf() }
    }

    override suspend fun removeMember(channelId: String, clientId: String) {
        lock.withLock { members[channelId]?.remove(clientId) }
    }
}

/**
 * Keeps all channels in one JSON file, `channel-keys.json` inside [directory], in the same layout as the
 * TypeScript and Python file stores: `{ "<channel>": { "keys": { "<epoch>": b64url }, "members": { "<clientId>": b64url } } }`.
 * Every write goes to a temp file that is then renamed over the real one. An unreadable file is treated as empty,
 * like the other SDKs.
 */
public class FileChannelKeyStore(
    private val directory: File,
    /** When set, the file content is encrypted with it (see [AesGcmFileCipher], [AndroidKeystoreFileCipher]). */
    private val cipher: FileCipher? = null,
) : ChannelKeyStore {
    private val lock: Mutex = Mutex()
    private val file: File get() = File(directory, FILE_NAME)

    override suspend fun loadKeys(channelId: String): List<ChannelKey> = lock.withLock {
        read().record(channelId)["keys"].asStringMap().map { (epoch: String, key: String) ->
            ChannelKey(epoch.toInt(), Base64Url.decode(key))
        }
    }

    override suspend fun saveKey(channelId: String, key: ChannelKey) {
        update(channelId, "keys", key.epoch.toString(), Base64Url.encode(key.key))
    }

    override suspend fun loadMembers(channelId: String): Map<String, ByteArray> = lock.withLock {
        read().record(channelId)["members"].asStringMap().mapValues { Base64Url.decode(it.value) }
    }

    override suspend fun saveMember(channelId: String, clientId: String, x25519PublicKey: ByteArray) {
        update(channelId, "members", clientId, Base64Url.encode(x25519PublicKey))
    }

    override suspend fun removeMember(channelId: String, clientId: String) {
        update(channelId, "members", clientId, null)
    }

    private suspend fun update(channelId: String, section: String, name: String, value: String?) {
        lock.withLock {
            val root: JsonObject = read()
            val record: JsonObject = root.record(channelId)
            val entries: MutableMap<String, JsonElement> = record[section].asStringMap()
                .mapValues { JsonPrimitive(it.value) as JsonElement }.toMutableMap()
            if (value == null) entries.remove(name) else entries[name] = JsonPrimitive(value)
            val updatedRecord: Map<String, JsonElement> = record + (section to JsonObject(entries))
            write(JsonObject(root + (channelId to JsonObject(updatedRecord))))
        }
    }

    private suspend fun read(): JsonObject = withContext(Dispatchers.IO) {
        val source: File = file
        if (!source.exists()) return@withContext JsonObject(emptyMap())
        try {
            val bytes: ByteArray = source.readBytes().let { stored: ByteArray -> cipher?.decrypt(stored) ?: stored }
            Json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject ?: JsonObject(emptyMap())
        } catch (_: SerializationException) {
            JsonObject(emptyMap())
        } catch (_: java.security.GeneralSecurityException) {
            JsonObject(emptyMap())
        }
    }

    private suspend fun write(root: JsonObject) {
        withContext(Dispatchers.IO) {
            directory.mkdirs()
            val temp: File = File(directory, "$FILE_NAME.tmp")
            val plain: ByteArray = root.toString().toByteArray(Charsets.UTF_8)
            temp.writeBytes(cipher?.encrypt(plain) ?: plain)
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private fun JsonObject.record(channelId: String): JsonObject = this[channelId] as? JsonObject ?: JsonObject(emptyMap())

    private fun JsonElement?.asStringMap(): Map<String, String> =
        (this as? JsonObject)?.mapNotNull { (name: String, value: JsonElement) ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.let { name to it.content }
        }?.toMap() ?: emptyMap()

    private companion object {
        const val FILE_NAME: String = "channel-keys.json"
    }
}
