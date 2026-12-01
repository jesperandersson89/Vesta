package io.github.jesperandersson89.vesta

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts and decrypts the bytes of a small on-disk store; [decrypt] throws [GeneralSecurityException] on tampering or a wrong key. */
public interface FileCipher {
    public fun encrypt(plain: ByteArray): ByteArray

    public fun decrypt(stored: ByteArray): ByteArray
}

/** AES-256-GCM with a fresh 96-bit nonce per write; the stored form is `nonce || ciphertext || tag`. */
public class AesGcmFileCipher(private val key: () -> SecretKey) : FileCipher {
    private val random: SecureRandom = SecureRandom()

    public constructor(key: SecretKey) : this({ key })

    override fun encrypt(plain: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, nonce))
        return nonce + cipher.doFinal(plain)
    }

    override fun decrypt(stored: ByteArray): ByteArray {
        if (stored.size < NONCE_BYTES + TAG_BITS / 8) throw GeneralSecurityException("Stored data is too short")
        val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, stored.copyOfRange(0, NONCE_BYTES)))
        return cipher.doFinal(stored, NONCE_BYTES, stored.size - NONCE_BYTES)
    }

    private companion object {
        const val NONCE_BYTES: Int = 12
        const val TAG_BITS: Int = 128
    }
}
