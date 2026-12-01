package io.github.jesperandersson89.vesta

import java.io.File
import java.security.GeneralSecurityException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EncryptedFileChannelKeyStoreTests {
    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val cipher: FileCipher = AesGcmFileCipher(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))

    @Test
    fun aesGcmFileCipher_roundTripAndTamper_decryptsOrThrows() {
        val sealed: ByteArray = cipher.encrypt("secret".toByteArray())
        assertArrayEquals("secret".toByteArray(), cipher.decrypt(sealed))
        sealed[sealed.size - 1] = (sealed.last().toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt(sealed) }
    }

    @Test
    fun fileChannelKeyStore_withCipher_roundTripsAndDoesNotWritePlaintextKeys() = runBlocking {
        val key = ChannelKey(1, ByteArray(32) { 0x42 })
        val store = FileChannelKeyStore(folder.root, cipher)
        store.saveKey("app/secret", key)
        store.saveMember("app/secret", "cid", ByteArray(32) { 7 })

        assertEquals(listOf(key), FileChannelKeyStore(folder.root, cipher).loadKeys("app/secret"))
        val onDisk: String = String(File(folder.root, "channel-keys.json").readBytes(), Charsets.ISO_8859_1)
        assertFalse(onDisk.contains(Base64Url.encode(key.key)))
        assertFalse(onDisk.contains("app/secret"))
    }

    @Test
    fun fileChannelKeyStore_withWrongKey_readsAsEmpty() = runBlocking {
        FileChannelKeyStore(folder.root, cipher).saveKey("app/secret", ChannelKey(1, ByteArray(32)))
        val other: FileCipher = AesGcmFileCipher(SecretKeySpec(ByteArray(32) { 9 }, "AES"))
        assertEquals(emptyList<ChannelKey>(), FileChannelKeyStore(folder.root, other).loadKeys("app/secret"))
    }
}
