package io.github.jesperandersson89.vesta

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

/** Decryption or unsealing failed: wrong key, wrong recipient, tampered data or malformed input. */
public class ChannelCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A channel's symmetric key for one epoch: 32 random bytes plus the integer [epoch] carried as `kid`. */
public class ChannelKey(public val epoch: Int, key: ByteArray) {
    private val bytes: ByteArray = key.copyOf()

    /** A copy of the 32 raw key bytes. */
    public val key: ByteArray get() = bytes.copyOf()

    override fun equals(other: Any?): Boolean = other is ChannelKey && epoch == other.epoch && MessageDigest.isEqual(bytes, other.bytes)

    override fun hashCode(): Int = 31 * epoch + bytes.contentHashCode()

    /** Never prints key material. */
    override fun toString(): String = "ChannelKey(epoch=$epoch)"
}

/** A channel key sealed to one recipient, as carried inside a `vesta.channel-key` event (all base64url). */
public data class SealedChannelKey(
    val epoch: Int,
    val epk: String,
    val n: String,
    val ct: String,
)

/** A member's X25519 key agreement pair. */
public class ChannelKeyPair private constructor(private val privateKey: X25519PrivateKeyParameters) {
    private val publicBytes: ByteArray = privateKey.generatePublicKey().encoded

    /** The raw 32-byte X25519 public key. */
    public val publicKey: ByteArray get() = publicBytes.copyOf()

    /** The raw 32-byte private scalar. Only needed for tests and key stores. */
    public fun exportPrivateKey(): ByteArray = privateKey.encoded

    /** Raw X25519 shared secret with [peerPublicKey]; throws [ChannelCryptoException] for a low-order point. */
    public fun agree(peerPublicKey: ByteArray): ByteArray {
        require(peerPublicKey.size == 32) { "X25519 public key must be 32 bytes." }
        return try {
            val agreement = X25519Agreement()
            agreement.init(privateKey)
            val secret = ByteArray(agreement.agreementSize)
            agreement.calculateAgreement(X25519PublicKeyParameters(peerPublicKey, 0), secret, 0)
            secret
        } catch (e: IllegalStateException) {
            throw ChannelCryptoException("X25519 key agreement failed.", e)
        }
    }

    public companion object {
        private val secureRandom: SecureRandom = SecureRandom()

        /** Derives the pair from a Vesta identity (its 32-byte Ed25519 seed). */
        public fun fromIdentity(identity: VestaIdentity): ChannelKeyPair = fromSeed(identity.privateKey)

        /** Derives the pair from a raw 32-byte Ed25519 seed: `HKDF-SHA256(seed, salt = "", info = "vesta-x25519-v1")`. */
        public fun fromSeed(seed: ByteArray): ChannelKeyPair {
            require(seed.size == 32) { "Seed must be 32 bytes." }
            return fromPrivateKey(ChannelCrypto.hkdf(seed, ByteArray(0), ChannelCrypto.DERIVATION_INFO))
        }

        /** Wraps a raw 32-byte X25519 private key (ephemeral keys, test vectors). */
        public fun fromPrivateKey(privateKey: ByteArray): ChannelKeyPair {
            require(privateKey.size == 32) { "X25519 private key must be 32 bytes." }
            return ChannelKeyPair(X25519PrivateKeyParameters(privateKey, 0))
        }

        /** A fresh random pair (ephemeral keys for sealing). */
        public fun generate(): ChannelKeyPair = fromPrivateKey(ByteArray(32).also { secureRandom.nextBytes(it) })
    }
}

/**
 * Encryption primitives for end-to-end encrypted channels (see `docs/encryption.md`), byte-compatible with the
 * C#, TypeScript and Python SDKs; the shared vectors are pinned in `ChannelCryptoTests`.
 *
 * - [encryptPayload] / [decryptPayload]: AES-256-GCM over the RFC 8785 canonical JSON of the app payload,
 *   96-bit nonce, AAD `"vesta-enc-v1\n{channelId}\n{eventId}\n{eventType}"`, carried as the
 *   `{ enc: 1, kid, n, ct }` envelope the relay enforces.
 * - [sealKey] / [openKey]: ephemeral X25519 x recipient X25519, HKDF-SHA256 (salt = epk || recipientPub),
 *   AES-256-GCM over the 32-byte key, AAD `"vesta-channel-key-v1\n{channelId}\n{epoch}\n{recipientClientId}"`.
 */
public object ChannelCrypto {
    public const val ENVELOPE_VERSION: Int = 1
    public const val NONCE_BYTES: Int = 12
    public const val KEY_BYTES: Int = 32
    private const val TAG_BYTES: Int = 16
    internal const val DERIVATION_INFO: String = "vesta-x25519-v1"
    private const val PAYLOAD_AAD_PREFIX: String = "vesta-enc-v1"
    private const val SEAL_AAD_PREFIX: String = "vesta-channel-key-v1"
    private const val SEAL_INFO: String = "vesta-channel-key-seal-v1"

    private val secureRandom: SecureRandom = SecureRandom()

    /** A fresh random channel key for [epoch]. */
    public fun generateChannelKey(epoch: Int): ChannelKey {
        require(epoch >= 0) { "Epoch must be a non-negative integer." }
        return ChannelKey(epoch, randomBytes(KEY_BYTES))
    }

    /** Mirror of the relay's shape check: exactly `{ enc: 1, kid: int >= 0, n: b64url(12), ct: b64url(>= 1) }`. */
    public fun isEnvelope(payload: JsonElement): Boolean {
        if (payload !is JsonObject || payload.keys != setOf("enc", "kid", "n", "ct")) return false
        if (integerOf(payload["enc"]) != ENVELOPE_VERSION) return false
        val kid: Int = integerOf(payload["kid"]) ?: return false
        if (kid < 0) return false
        val n: String = stringOf(payload["n"]) ?: return false
        val ct: String = stringOf(payload["ct"]) ?: return false
        return try {
            Base64Url.decode(n).size == NONCE_BYTES && Base64Url.decode(ct).isNotEmpty()
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /** The epoch (`kid`) an envelope was encrypted under, so the caller can pick the key. */
    public fun readEpoch(envelope: JsonElement): Int {
        if (!isEnvelope(envelope)) throw ChannelCryptoException("Payload is not an encrypted envelope.")
        return integerOf((envelope as JsonObject)["kid"])!!
    }

    /** Encrypts an app payload into an envelope under a fresh random nonce. */
    public fun encryptPayload(key: ChannelKey, channelId: String, eventId: String, eventType: String, payload: JsonElement): JsonObject =
        encryptPayload(key, channelId, eventId, eventType, payload, randomBytes(NONCE_BYTES))

    internal fun encryptPayload(
        key: ChannelKey,
        channelId: String,
        eventId: String,
        eventType: String,
        payload: JsonElement,
        nonce: ByteArray,
    ): JsonObject {
        require(nonce.size == NONCE_BYTES) { "Nonce must be $NONCE_BYTES bytes." }
        // Jcs also emits scalars and arrays as their raw (already canonical) JSON text.
        val plaintext: ByteArray = Jcs.canonicalize(payload).toByteArray(Charsets.UTF_8)
        val ct: ByteArray = gcm(true, key.key, nonce, payloadAad(channelId, eventId, eventType), plaintext)
        return JsonObject(
            mapOf(
                "enc" to JsonPrimitive(ENVELOPE_VERSION),
                "kid" to JsonPrimitive(key.epoch),
                "n" to JsonPrimitive(Base64Url.encode(nonce)),
                "ct" to JsonPrimitive(Base64Url.encode(ct)),
            ),
        )
    }

    /** Decrypts an envelope back to the app payload; throws [ChannelCryptoException] on any mismatch. */
    public fun decryptPayload(key: ChannelKey, channelId: String, eventId: String, eventType: String, envelope: JsonElement): JsonElement {
        val epoch: Int = readEpoch(envelope)
        if (epoch != key.epoch) {
            throw ChannelCryptoException("Envelope uses key epoch $epoch, but key epoch ${key.epoch} was supplied.")
        }
        val obj: JsonObject = envelope as JsonObject
        val nonce: ByteArray = Base64Url.decode(stringOf(obj["n"])!!)
        val ct: ByteArray = Base64Url.decode(stringOf(obj["ct"])!!)
        if (ct.size < TAG_BYTES) throw ChannelCryptoException("Ciphertext shorter than the authentication tag.")
        val plaintext: ByteArray = try {
            gcm(false, key.key, nonce, payloadAad(channelId, eventId, eventType), ct)
        } catch (e: GeneralSecurityException) {
            throw ChannelCryptoException("Payload decryption failed.", e)
        }
        return Json.parseToJsonElement(String(plaintext, Charsets.UTF_8))
    }

    /** Seals a channel key to a recipient's X25519 public key under a fresh ephemeral key and nonce. */
    public fun sealKey(key: ChannelKey, channelId: String, recipientClientId: String, recipientPublicKey: ByteArray): SealedChannelKey =
        sealKey(key, channelId, recipientClientId, recipientPublicKey, ChannelKeyPair.generate(), randomBytes(NONCE_BYTES))

    internal fun sealKey(
        key: ChannelKey,
        channelId: String,
        recipientClientId: String,
        recipientPublicKey: ByteArray,
        ephemeral: ChannelKeyPair,
        nonce: ByteArray,
    ): SealedChannelKey {
        require(recipientPublicKey.size == 32) { "Recipient X25519 public key must be 32 bytes." }
        require(nonce.size == NONCE_BYTES) { "Nonce must be $NONCE_BYTES bytes." }
        val epk: ByteArray = ephemeral.publicKey
        val wrapKey: ByteArray = deriveWrapKey(ephemeral.agree(recipientPublicKey), epk, recipientPublicKey)
        val ct: ByteArray = gcm(true, wrapKey, nonce, sealAad(channelId, key.epoch, recipientClientId), key.key)
        return SealedChannelKey(key.epoch, Base64Url.encode(epk), Base64Url.encode(nonce), Base64Url.encode(ct))
    }

    /** Opens a sealed key with the recipient's pair; throws [ChannelCryptoException] if it was sealed to someone else. */
    public fun openKey(sealed: SealedChannelKey, channelId: String, recipientClientId: String, recipient: ChannelKeyPair): ChannelKey {
        val epk: ByteArray
        val nonce: ByteArray
        val ct: ByteArray
        try {
            epk = Base64Url.decode(sealed.epk)
            nonce = Base64Url.decode(sealed.n)
            ct = Base64Url.decode(sealed.ct)
        } catch (e: IllegalArgumentException) {
            throw ChannelCryptoException("Malformed sealed channel key.", e)
        }
        if (epk.size != 32 || nonce.size != NONCE_BYTES || ct.size != KEY_BYTES + TAG_BYTES) {
            throw ChannelCryptoException("Malformed sealed channel key.")
        }
        val wrapKey: ByteArray = deriveWrapKey(recipient.agree(epk), epk, recipient.publicKey)
        return try {
            ChannelKey(sealed.epoch, gcm(false, wrapKey, nonce, sealAad(channelId, sealed.epoch, recipientClientId), ct))
        } catch (e: GeneralSecurityException) {
            throw ChannelCryptoException("Sealed channel key was not sealed to this recipient.", e)
        }
    }

    internal fun hkdf(ikm: ByteArray, salt: ByteArray, info: String): ByteArray {
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(ikm, salt, info.toByteArray(Charsets.UTF_8)))
        return ByteArray(32).also { generator.generateBytes(it, 0, it.size) }
    }

    private fun deriveWrapKey(sharedSecret: ByteArray, ephemeralPublicKey: ByteArray, recipientPublicKey: ByteArray): ByteArray =
        hkdf(sharedSecret, ephemeralPublicKey + recipientPublicKey, SEAL_INFO)

    private fun payloadAad(channelId: String, eventId: String, eventType: String): ByteArray =
        "$PAYLOAD_AAD_PREFIX\n$channelId\n${eventId.lowercase()}\n$eventType".toByteArray(Charsets.UTF_8)

    private fun sealAad(channelId: String, epoch: Int, recipientClientId: String): ByteArray =
        "$SEAL_AAD_PREFIX\n$channelId\n$epoch\n$recipientClientId".toByteArray(Charsets.UTF_8)

    /** AES-256-GCM; the output of encryption is ciphertext || 16-byte tag, as is the input of decryption. */
    private fun gcm(encrypt: Boolean, key: ByteArray, nonce: ByteArray, aad: ByteArray, input: ByteArray): ByteArray {
        require(key.size == KEY_BYTES) { "Channel key must be 32 bytes." }
        val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(TAG_BYTES * 8, nonce),
        )
        cipher.updateAAD(aad)
        return cipher.doFinal(input)
    }

    private fun randomBytes(count: Int): ByteArray = ByteArray(count).also { secureRandom.nextBytes(it) }

    private fun stringOf(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The value of a non-string JSON number that is an integer fitting an `Int`; booleans and strings give null. */
    private fun integerOf(element: JsonElement?): Int? =
        (element as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
}
