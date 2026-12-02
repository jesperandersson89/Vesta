package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Shared #35 sealed-box vectors; identical to SealingTests.cs, sealing.test.mjs and test_sealing.py. */
class SealingTests {
    private val seedB: ByteArray = ByteArray(32) { (32 + it).toByte() }
    private val ephemeral: ChannelKeyPair = ChannelKeyPair.fromPrivateKey(ByteArray(32) { 0x07 })
    private val nonce: ByteArray = ByteArray(12) { (16 + it).toByte() }
    private val plaintext: ByteArray = "hello sealed box".toByteArray(Charsets.UTF_8)
    private val aad: ByteArray = "vesta-test-aad".toByteArray(Charsets.UTF_8)
    private val vector: SealedBox = SealedBox(EPH_PUB, "EBESExQVFhcYGRob", EXPECTED_CT)

    @Test
    fun seal_FixedEphemeralAndNonce_MatchesVector() {
        val box: SealedBox = Sealing.seal(plaintext, Base64Url.decode(X25519_PUB_B), aad, ephemeral, nonce)
        assertEquals(vector, box)
        assertArrayEquals(plaintext, Sealing.open(box, ChannelKeyPair.fromSeed(seedB), aad))
    }

    @Test
    fun seal_RandomEphemeral_RoundTripsThroughJson() {
        val recipient: ChannelKeyPair = ChannelKeyPair.generate()
        val json: String = Sealing.seal(ByteArray(0), recipient.publicKey, ByteArray(0)).toJson().toString()
        val box: SealedBox = SealedBox.fromJson(Json.parseToJsonElement(json))
        assertArrayEquals(ByteArray(0), Sealing.open(box, recipient, ByteArray(0)))
    }

    @Test
    fun open_WrongRecipientAadOrTampering_Throws() {
        val recipient: ChannelKeyPair = ChannelKeyPair.fromSeed(seedB)
        val flipped: ByteArray = Base64Url.decode(EXPECTED_CT).also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThrows(ChannelCryptoException::class.java) { Sealing.open(vector, ChannelKeyPair.generate(), aad) }
        assertThrows(ChannelCryptoException::class.java) { Sealing.open(vector, recipient, "other-aad".toByteArray()) }
        assertThrows(ChannelCryptoException::class.java) { Sealing.open(vector.copy(ct = Base64Url.encode(flipped)), recipient, aad) }
        assertThrows(ChannelCryptoException::class.java) { Sealing.open(vector.copy(n = "AAAA"), recipient, aad) }
        assertThrows(ChannelCryptoException::class.java) { SealedBox.fromJson(JsonObject(mapOf("epk" to JsonPrimitive(EPH_PUB)))) }
    }

    private companion object {
        const val X25519_PUB_B: String = "N1z9KAjpCNOuEulV1jAnYyChQxyuXMaA5ILsIluV7ms"
        const val EPH_PUB: String = "E75P6uryBMf9M1j8nAByGIHRdCeBKCJ-xnTzf3_pe20"
        const val EXPECTED_CT: String = "13B0KwaQSZ5UepiXNTWyWQkBk2llnhNFcvfmehOtOcQ"
    }
}
