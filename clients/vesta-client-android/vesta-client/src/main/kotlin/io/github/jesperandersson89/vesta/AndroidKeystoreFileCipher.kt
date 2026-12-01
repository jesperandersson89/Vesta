package io.github.jesperandersson89.vesta

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * A [FileCipher] whose AES-256 key lives in the Android Keystore (hardware-backed where the device has it) and
 * never leaves it, so a copied app-data directory cannot be decrypted. Use it with [FileChannelKeyStore]:
 *
 * ```
 * FileChannelKeyStore(File(context.filesDir, "vesta"), AndroidKeystoreFileCipher.create("vesta-channel-keys"))
 * ```
 *
 * The key is created on first use under [alias]. It is gone after an uninstall or a "clear data", like the
 * files it protects.
 */
public object AndroidKeystoreFileCipher {
    private const val PROVIDER: String = "AndroidKeyStore"

    public fun create(alias: String): FileCipher = KeystoreFileCipher { keyFor(alias) }

    /**
     * AES-GCM where the Keystore chooses the nonce: it refuses a caller-supplied one for keys that require
     * randomized encryption (the default, and the right setting), so [AesGcmFileCipher] cannot be used to encrypt
     * here. The stored layout is the same (`nonce || ciphertext || tag`), so decrypting reuses it.
     */
    private class KeystoreFileCipher(private val key: () -> SecretKey) : FileCipher {
        private val reader: AesGcmFileCipher = AesGcmFileCipher(key)

        override fun encrypt(plain: ByteArray): ByteArray {
            val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            return cipher.iv + cipher.doFinal(plain)
        }

        override fun decrypt(stored: ByteArray): ByteArray = reader.decrypt(stored)
    }

    private fun keyFor(alias: String): SecretKey {
        val keyStore: KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator: KeyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}
