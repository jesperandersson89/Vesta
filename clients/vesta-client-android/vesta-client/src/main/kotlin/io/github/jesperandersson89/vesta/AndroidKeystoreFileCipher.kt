package io.github.jesperandersson89.vesta

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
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

    public fun create(alias: String): FileCipher = AesGcmFileCipher { keyFor(alias) }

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
