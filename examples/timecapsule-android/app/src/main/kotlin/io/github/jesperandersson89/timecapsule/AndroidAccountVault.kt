package io.github.jesperandersson89.timecapsule

import android.content.Context
import io.github.jesperandersson89.timecapsule.data.Account
import io.github.jesperandersson89.timecapsule.data.AccountVault
import io.github.jesperandersson89.timecapsule.data.Person
import io.github.jesperandersson89.timecapsule.data.string
import io.github.jesperandersson89.vesta.AndroidKeystoreFileCipher
import io.github.jesperandersson89.vesta.Base64Url
import io.github.jesperandersson89.vesta.FileCipher
import io.github.jesperandersson89.vesta.VestaIdentity
import java.io.File
import java.security.GeneralSecurityException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Keeps the account in an app-private file encrypted with an Android Keystore key, so the phone key and the inbox
 * key are never on disk in the clear and a copied data directory is useless.
 */
class AndroidAccountVault(context: Context) : AccountVault {
    private val file: File = File(context.filesDir, "account.bin")
    private val cipher: FileCipher = AndroidKeystoreFileCipher.create("vesta-timecapsule-account")

    override fun load(): Account? {
        if (!file.exists()) return null
        return try {
            val json: JsonObject = Json.parseToJsonElement(String(cipher.decrypt(file.readBytes()), Charsets.UTF_8)).jsonObject
            Account(
                relayUrl = json.string("relayUrl") ?: return null,
                person = (json["person"] as? JsonObject)?.let { Person.fromJson(it) } ?: return null,
                phone = VestaIdentity.fromJson(json.string("phone") ?: return null),
                inboxPrivateKey = Base64Url.decode(json.string("inboxKey") ?: return null),
                card = json.string("card") ?: return null,
            )
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override fun save(account: Account) {
        val json: String = JsonObject(
            mapOf(
                "relayUrl" to JsonPrimitive(account.relayUrl),
                "person" to JsonObject(account.person.toJson()),
                "phone" to JsonPrimitive(account.phone.toJson()),
                "inboxKey" to JsonPrimitive(account.inboxPrivateKeyB64),
                "card" to JsonPrimitive(account.card),
            ),
        ).toString()
        file.writeBytes(cipher.encrypt(json.toByteArray(Charsets.UTF_8)))
    }

    override fun clear() {
        file.delete()
    }
}
