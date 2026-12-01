package io.github.jesperandersson89.vesta

import java.security.SecureRandom
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The JSON form of an identity, e.g. the `{appId}.identity.json` file downloaded from Atrium. */
public data class SerializedIdentity(
    val clientId: String,
    /** base64url Ed25519 public key. */
    val publicKey: String,
    /** base64url 32-byte Ed25519 seed. */
    val privateKey: String,
)

/** A self-sovereign Ed25519 identity: the 32-byte [privateKey] seed, its [publicKey] and the derived [clientId]. */
public class VestaIdentity private constructor(
    public val clientId: String,
    public val publicKey: ByteArray,
    public val privateKey: ByteArray,
) {
    public val publicKeyB64: String get() = Base64Url.encode(publicKey)
    public val privateKeyB64: String get() = Base64Url.encode(privateKey)

    public fun toSerialized(): SerializedIdentity = SerializedIdentity(clientId, publicKeyB64, privateKeyB64)

    public fun toJson(): String = JsonObject(
        mapOf(
            "clientId" to JsonPrimitive(clientId),
            "publicKey" to JsonPrimitive(publicKeyB64),
            "privateKey" to JsonPrimitive(privateKeyB64),
        ),
    ).toString()

    override fun equals(other: Any?): Boolean = other is VestaIdentity && privateKey.contentEquals(other.privateKey)

    override fun hashCode(): Int = privateKey.contentHashCode()

    /**
     * Encrypts the seed under [password] (Argon2id + AES-256-GCM) into a versioned JSON blob that any Vesta SDK can
     * open with [importEncrypted]. Memory-hard, so it runs on `Dispatchers.Default`.
     */
    public suspend fun exportEncrypted(password: String, options: IdentityBackupOptions = IdentityBackupOptions()): String =
        IdentityBackup.exportIdentity(this, password, options)

    /** The 24-word BIP-39 recovery phrase for this identity's seed. Anyone who has it owns the identity. */
    public fun toRecoveryPhrase(): String = RecoveryPhrase.fromSeed(privateKey)

    /** Never prints key material. */
    override fun toString(): String = "VestaIdentity(clientId=$clientId)"

    public companion object {
        private val secureRandom = SecureRandom()

        /** Generates a fresh identity from the system CSPRNG. */
        public fun generate(): VestaIdentity = fromPrivateKey(ByteArray(32).also { secureRandom.nextBytes(it) })

        /** Reconstructs an identity from its 32-byte Ed25519 seed. */
        public fun fromPrivateKey(seed: ByteArray): VestaIdentity {
            require(seed.size == 32) { "An Ed25519 seed is 32 bytes, got ${seed.size}" }
            val publicKey: ByteArray = Signing.publicKeyFromSeed(seed)
            return VestaIdentity(Signing.deriveClientId(publicKey), publicKey, seed.copyOf())
        }

        public fun fromSerialized(data: SerializedIdentity): VestaIdentity = fromPrivateKey(Base64Url.decode(data.privateKey))

        /** Restores an identity from [exportEncrypted]; throws [IdentityBackupException] on a wrong password or bad blob. */
        public suspend fun importEncrypted(blob: String, password: String): VestaIdentity =
            IdentityBackup.importIdentity(blob, password)

        /** Restores an identity from [toRecoveryPhrase]; throws [RecoveryPhraseException] on a malformed phrase. */
        public fun fromRecoveryPhrase(phrase: String): VestaIdentity = fromPrivateKey(RecoveryPhrase.toSeed(phrase))

        /** Parses [toJson] output; only `privateKey` is read, the rest is re-derived. */
        public fun fromJson(json: String): VestaIdentity {
            val obj: JsonObject = Json.parseToJsonElement(json).jsonObject
            val privateKey: String = obj["privateKey"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("Identity JSON has no privateKey")
            return fromPrivateKey(Base64Url.decode(privateKey))
        }
    }
}
