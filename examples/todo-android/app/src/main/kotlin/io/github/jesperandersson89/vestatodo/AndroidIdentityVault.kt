package io.github.jesperandersson89.vestatodo

import android.content.Context
import io.github.jesperandersson89.vesta.AndroidKeystoreFileCipher
import io.github.jesperandersson89.vesta.FileCipher
import io.github.jesperandersson89.vesta.VestaIdentity
import io.github.jesperandersson89.vestatodo.data.IdentityVault
import io.github.jesperandersson89.vestatodo.data.StoredSession
import java.io.File
import java.security.GeneralSecurityException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Keeps the signed-in session in an app-private file that is encrypted with a key held in the Android Keystore,
 * so the private key is never on disk in the clear and a copied data directory is useless.
 */
class AndroidIdentityVault(context: Context) : IdentityVault {
    private val file: File = File(context.filesDir, "session.bin")
    private val cipher: FileCipher = AndroidKeystoreFileCipher.create("vesta-todo-session")

    override fun load(): StoredSession? {
        if (!file.exists()) return null
        return try {
            val json: JsonObject = Json.parseToJsonElement(String(cipher.decrypt(file.readBytes()), Charsets.UTF_8)).jsonObject
            StoredSession(
                relayUrl = (json["relayUrl"] as? JsonPrimitive)?.contentOrNull ?: return null,
                username = (json["username"] as? JsonPrimitive)?.contentOrNull ?: return null,
                identity = VestaIdentity.fromJson((json["identity"] as? JsonPrimitive)?.contentOrNull ?: return null),
            )
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override fun save(session: StoredSession) {
        val json: String = JsonObject(
            mapOf(
                "relayUrl" to JsonPrimitive(session.relayUrl),
                "username" to JsonPrimitive(session.username),
                "identity" to JsonPrimitive(session.identity.toJson()),
            ),
        ).toString()
        file.writeBytes(cipher.encrypt(json.toByteArray(Charsets.UTF_8)))
    }

    override fun clear() {
        file.delete()
    }
}
