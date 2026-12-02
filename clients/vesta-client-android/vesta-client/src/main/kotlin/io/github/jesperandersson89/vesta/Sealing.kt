package io.github.jesperandersson89.vesta

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Bytes sealed to one recipient: ephemeral public key, nonce and AES-256-GCM ciphertext (all base64url). */
public data class SealedBox(val epk: String, val n: String, val ct: String) {
    public fun toJson(): JsonObject = JsonObject(mapOf("epk" to JsonPrimitive(epk), "n" to JsonPrimitive(n), "ct" to JsonPrimitive(ct)))

    public companion object {
        /** Parses [toJson] output; throws [ChannelCryptoException] if a field is missing. */
        public fun fromJson(json: JsonElement): SealedBox {
            val obj: JsonObject = json as? JsonObject ?: throw ChannelCryptoException("Malformed sealed box.")
            return SealedBox(
                obj.jsonStringFieldOrNull("epk") ?: throw ChannelCryptoException("Malformed sealed box."),
                obj.jsonStringFieldOrNull("n") ?: throw ChannelCryptoException("Malformed sealed box."),
                obj.jsonStringFieldOrNull("ct") ?: throw ChannelCryptoException("Malformed sealed box."),
            )
        }
    }
}

/**
 * Generic sealed box (PLANNING #35): encrypt arbitrary bytes to one recipient's X25519 public key. The same ECIES
 * construction as [ChannelCrypto.sealKey], generalised to any plaintext and a caller-chosen AAD, with its own HKDF
 * label so a sealed box and a sealed channel key can never be confused: ephemeral X25519 x recipient X25519 ->
 * HKDF-SHA256(salt = epk || recipientPub, info = "vesta-seal-v1") -> AES-256-GCM(plaintext, aad). Byte-compatible
 * with the C# `Sealing`, `sealing.py` and `sealing.ts`; vectors pinned in `SealingTests`.
 *
 * The AAD is not carried in the box: bind the context (ids, purpose, recipient) into it.
 */
public object Sealing {
    private const val TAG_BYTES: Int = 16
    private const val SEAL_INFO: String = "vesta-seal-v1"

    private val secureRandom: SecureRandom = SecureRandom()

    /** Seals [plaintext] to [recipientPublicKey] under [aad] with a fresh ephemeral key and nonce. */
    public fun seal(plaintext: ByteArray, recipientPublicKey: ByteArray, aad: ByteArray): SealedBox =
        seal(plaintext, recipientPublicKey, aad, ChannelKeyPair.generate(), ByteArray(ChannelCrypto.NONCE_BYTES).also { secureRandom.nextBytes(it) })

    internal fun seal(plaintext: ByteArray, recipientPublicKey: ByteArray, aad: ByteArray, ephemeral: ChannelKeyPair, nonce: ByteArray): SealedBox {
        require(recipientPublicKey.size == 32) { "Recipient X25519 public key must be 32 bytes." }
        require(nonce.size == ChannelCrypto.NONCE_BYTES) { "Nonce must be ${ChannelCrypto.NONCE_BYTES} bytes." }
        val epk: ByteArray = ephemeral.publicKey
        val key: ByteArray = ChannelCrypto.hkdf(ephemeral.agree(recipientPublicKey), epk + recipientPublicKey, SEAL_INFO)
        val ct: ByteArray = gcm(Cipher.ENCRYPT_MODE, key, nonce, aad, plaintext)
        return SealedBox(Base64Url.encode(epk), Base64Url.encode(nonce), Base64Url.encode(ct))
    }

    /** Opens a box with the recipient's pair; throws [ChannelCryptoException] on a wrong recipient, AAD or tampering. */
    public fun open(box: SealedBox, recipient: ChannelKeyPair, aad: ByteArray): ByteArray {
        val epk: ByteArray
        val nonce: ByteArray
        val ct: ByteArray
        try {
            epk = Base64Url.decode(box.epk)
            nonce = Base64Url.decode(box.n)
            ct = Base64Url.decode(box.ct)
        } catch (e: IllegalArgumentException) {
            throw ChannelCryptoException("Malformed sealed box.", e)
        }
        if (epk.size != 32 || nonce.size != ChannelCrypto.NONCE_BYTES || ct.size < TAG_BYTES) {
            throw ChannelCryptoException("Malformed sealed box.")
        }
        val key: ByteArray = ChannelCrypto.hkdf(recipient.agree(epk), epk + recipient.publicKey, SEAL_INFO)
        return try {
            gcm(Cipher.DECRYPT_MODE, key, nonce, aad, ct)
        } catch (e: GeneralSecurityException) {
            throw ChannelCryptoException("Sealed box was not sealed to this recipient or AAD.", e)
        }
    }

    private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, input: ByteArray): ByteArray {
        val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(input)
    }
}
