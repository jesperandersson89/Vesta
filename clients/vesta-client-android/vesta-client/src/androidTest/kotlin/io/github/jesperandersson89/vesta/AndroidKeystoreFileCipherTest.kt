package io.github.jesperandersson89.vesta

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.GeneralSecurityException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs on a device or emulator, because the Android Keystore does not exist on the JVM. This is the test that was
 * missing when the first cipher passed its own nonce and the Keystore refused it ("Caller-provided IV not permitted").
 */
@RunWith(AndroidJUnit4::class)
class AndroidKeystoreFileCipherTest {
    private fun cipher(): FileCipher = AndroidKeystoreFileCipher.create("vesta-test-${UUID.randomUUID()}")

    @Test
    fun encryptDecrypt_roundTrip_returnsThePlaintext() {
        val cipher: FileCipher = cipher()
        val plain: ByteArray = "the private key lives here".toByteArray()
        assertArrayEquals(plain, cipher.decrypt(cipher.encrypt(plain)))
    }

    @Test
    fun encrypt_samePlaintextTwice_usesAFreshNonceEachTime() {
        val cipher: FileCipher = cipher()
        val plain = ByteArray(64) { it.toByte() }
        val first: ByteArray = cipher.encrypt(plain)
        val second: ByteArray = cipher.encrypt(plain)
        assertFalse(first.contentEquals(second))
        assertEquals(12 + plain.size + 16, first.size)
    }

    @Test
    fun decrypt_tamperedOrTruncated_throwsASecurityException() {
        val cipher: FileCipher = cipher()
        val stored: ByteArray = cipher.encrypt("secret".toByteArray())
        stored[stored.size - 1] = (stored.last().toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt(stored) }
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt(ByteArray(5)) }
    }

    @Test
    fun decrypt_anotherAlias_cannotReadIt() {
        val stored: ByteArray = cipher().encrypt("secret".toByteArray())
        assertThrows(GeneralSecurityException::class.java) { cipher().decrypt(stored) }
    }

    @Test
    fun sameAlias_survivesANewInstance_likeAnAppRestart() {
        val alias = "vesta-test-${UUID.randomUUID()}"
        val stored: ByteArray = AndroidKeystoreFileCipher.create(alias).encrypt("secret".toByteArray())
        assertArrayEquals("secret".toByteArray(), AndroidKeystoreFileCipher.create(alias).decrypt(stored))
    }

    @Test
    fun fileChannelKeyStore_withKeystoreCipher_roundTripsAndKeepsKeysOutOfThePlaintext() = runBlocking<Unit> {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "keys-${UUID.randomUUID()}")
        val cipher: FileCipher = cipher()
        val key = ChannelKey(1, ByteArray(32) { 0x42 })
        FileChannelKeyStore(directory, cipher).saveKey("app/secret", key)

        assertEquals(listOf(key), FileChannelKeyStore(directory, cipher).loadKeys("app/secret"))
        val onDisk = String(File(directory, "channel-keys.json").readBytes(), Charsets.ISO_8859_1)
        assertFalse(onDisk.contains(Base64Url.encode(key.key)))
        directory.deleteRecursively()
    }
}
