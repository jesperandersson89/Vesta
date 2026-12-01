package io.github.jesperandersson89.vesta

import java.security.MessageDigest
import java.text.Normalizer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * A backup an app can park on a relay so a player who lost every device can recover with just
 * (username, password). The encryption key and the unguessable channel (`vesta/identity-backup/{hex}`) come
 * from one Argon2id run over (app, username, password). Anyone can publish junk to the channel, so [restore]
 * trusts only blobs that decrypt. Interchangeable with the C#, TypeScript and Python `RelayBackup`.
 *
 * Only [derive] is expensive (and therefore `suspend`); everything else reuses the derived key.
 */
public class RelayBackup private constructor(
    private val material: ByteArray,
    private val salt: ByteArray,
    private val cost: BackupCost,
) {
    public val channelId: String = "$CHANNEL_PREFIX${material.copyOfRange(32, 48).joinToString("") { "%02x".format(it) }}"

    /** What an account server verifies instead of the password; one-way, so it reveals neither the key nor the password. */
    public val authSecret: String = Base64Url.encode(
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(material, "HmacSHA256"))
            doFinal("vesta-account-auth-v1".toByteArray(Charsets.UTF_8))
        },
    )

    /** The encrypted identity as a standalone blob (same format as [IdentityBackup.exportIdentity]). */
    public fun exportBlob(identity: VestaIdentity): String = BackupCrypto.seal(identity, material, salt, cost).toString()

    /** Opens a blob made by [exportBlob] for this (app, username, password). Throws [IdentityBackupException]. */
    public fun importBlob(blob: String): VestaIdentity {
        val parsed: ParsedBackup = BackupCrypto.parseText(blob)
        if (!isForThisAccount(parsed)) throw IdentityBackupException("The backup was made for a different account or Argon2id cost.")
        return BackupCrypto.open(parsed, material)
    }

    /** A signed, replace-style event carrying the encrypted identity; publish it on [channelId]. */
    public fun createEvent(identity: VestaIdentity): VestaEvent {
        val payload: JsonObject = BackupCrypto.seal(identity, material, salt, cost)
        return io.github.jesperandersson89.vesta.createEvent(channelId, identity, EVENT_TYPE, payload, replace = true)
    }

    /** The identity from the first event on [channelId] that decrypts under the derived key, or null. */
    public fun restore(events: Iterable<VestaEvent>): VestaIdentity? {
        for (event: VestaEvent in events) {
            if (event.eventType != EVENT_TYPE || event.channelId != channelId) continue
            try {
                val blob: ParsedBackup = BackupCrypto.parse(event.payload)
                if (!isForThisAccount(blob)) continue
                return BackupCrypto.open(blob, material)
            } catch (_: IdentityBackupException) {
                continue
            }
        }
        return null
    }

    private fun isForThisAccount(blob: ParsedBackup): Boolean = blob.salt.contentEquals(salt) && blob.cost == cost

    public companion object {
        /** Event type of the backup event. */
        public const val EVENT_TYPE: String = "vesta.identity-backup"
        private const val CHANNEL_PREFIX: String = "vesta/identity-backup/"

        /** Derives keys and channel. The username is trimmed, NFKC-normalised and lower-cased. */
        public suspend fun derive(
            appId: String,
            username: String,
            password: String,
            options: IdentityBackupOptions = IdentityBackupOptions(),
        ): RelayBackup = withContext(Dispatchers.Default) { deriveBlocking(appId, username, password, options) }

        internal fun deriveBlocking(appId: String, username: String, password: String, options: IdentityBackupOptions): RelayBackup {
            require(appId.isNotEmpty() && username.isNotEmpty()) { "appId and username are required" }
            val cost: BackupCost = BackupCost.resolve(options)
            val normalized: String = Normalizer.normalize(username.trim(), Normalizer.Form.NFKC).lowercase()
            val salt: ByteArray = MessageDigest.getInstance("SHA-256")
                .digest("vesta-backup-v1\n$appId\n$normalized".toByteArray(Charsets.UTF_8))
                .copyOfRange(0, BackupCrypto.SALT_LENGTH)
            return RelayBackup(BackupCrypto.deriveMaterial(password, salt, cost), salt, cost)
        }
    }
}
