package io.github.jesperandersson89.vesta

import java.security.MessageDigest
import java.security.SecureRandom
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RecoveryPhraseTests {
    private fun repeat(word: String, count: Int): String = List(count) { word }.joinToString(" ")

    @Test
    fun wordList_embedded_matchesTheBip39Digest() {
        val digest: String = MessageDigest.getInstance("SHA-256")
            .digest((BIP39_ENGLISH.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        assertEquals(2048, BIP39_ENGLISH.size)
        assertEquals("2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda", digest)
    }

    @Test
    fun fromSeed_allZeroSeed_matchesTheBip39Vector() {
        assertEquals(repeat("abandon", 23) + " art", RecoveryPhrase.fromSeed(ByteArray(32)))
    }

    @Test
    fun fromSeed_allOnesSeed_matchesTheBip39Vector() {
        assertEquals(repeat("zoo", 23) + " vote", RecoveryPhrase.fromSeed(ByteArray(32) { 0xff.toByte() }))
    }

    @Test
    fun toSeed_roundTripsRandomSeeds() {
        val random = SecureRandom()
        repeat(20) {
            val seed: ByteArray = ByteArray(32).also { random.nextBytes(it) }

            assertArrayEquals(seed, RecoveryPhrase.toSeed(RecoveryPhrase.fromSeed(seed)))
        }
    }

    @Test
    fun toSeed_ignoresCaseAndExtraWhitespace() {
        val phrase: String = "  " + (repeat("abandon", 23) + " art").uppercase().replace(" ", "\n  ") + "\t"

        assertArrayEquals(ByteArray(32), RecoveryPhrase.toSeed(phrase))
    }

    @Test
    fun toSeed_wrongWordCount_throws() {
        assertThrows(RecoveryPhraseException::class.java) { RecoveryPhrase.toSeed(repeat("abandon", 12)) }
    }

    @Test
    fun toSeed_unknownWord_throws() {
        assertThrows(RecoveryPhraseException::class.java) { RecoveryPhrase.toSeed(repeat("abandon", 23) + " notaword") }
    }

    @Test
    fun toSeed_badChecksum_throws() {
        assertThrows(RecoveryPhraseException::class.java) { RecoveryPhrase.toSeed(repeat("abandon", 24)) }
    }

    @Test
    fun fromSeed_wrongLength_throws() {
        assertThrows(IllegalArgumentException::class.java) { RecoveryPhrase.fromSeed(ByteArray(31)) }
    }

    @Test
    fun identity_roundTripsThroughItsRecoveryPhrase() {
        val identity: VestaIdentity = VestaIdentity.generate()
        val phrase: String = identity.toRecoveryPhrase()

        assertEquals(24, phrase.split(" ").size)
        assertEquals(identity.clientId, VestaIdentity.fromRecoveryPhrase(phrase).clientId)
        assertArrayEquals(
            identity.privateKey,
            RecoveryPhrase.toSeed("  " + phrase.uppercase().replace(" ", "\n ")),
        )
    }
}
