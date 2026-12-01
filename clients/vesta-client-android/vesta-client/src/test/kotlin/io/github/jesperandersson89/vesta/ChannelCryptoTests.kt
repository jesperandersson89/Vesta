package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shared #33 phase-B vectors; identical to ChannelCryptoTests.cs, channel-crypto.test.mjs and test_channel_crypto.py. */
class ChannelCryptoTests {
    private val seedA: ByteArray = ByteArray(32) { it.toByte() }
    private val seedB: ByteArray = ByteArray(32) { (32 + it).toByte() }
    private val key: ChannelKey = ChannelKey(1, ByteArray(32) { 0x42 })
    private val nonce: ByteArray = ByteArray(12) { it.toByte() }
    private val ephemeral: ChannelKeyPair = ChannelKeyPair.fromPrivateKey(ByteArray(32) { 0x07 })
    private val sealNonce: ByteArray = ByteArray(12) { (16 + it).toByte() }
    private val payload: JsonObject = JsonObject(mapOf("text" to JsonPrimitive("hello"), "n" to JsonPrimitive(1)))
    private val sealedVector: SealedChannelKey = SealedChannelKey(1, EPH_PUB, "EBESExQVFhcYGRob", SEALED_CT)

    private fun envelope(): JsonObject = ChannelCrypto.encryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, payload, nonce)

    @Test
    fun fromSeed_SharedSeeds_MatchX25519Vectors() {
        val a: ChannelKeyPair = ChannelKeyPair.fromSeed(seedA)
        val b: ChannelKeyPair = ChannelKeyPair.fromSeed(seedB)
        assertEquals(X25519_PRIV_A, Base64Url.encode(a.exportPrivateKey()))
        assertEquals(X25519_PUB_A, Base64Url.encode(a.publicKey))
        assertEquals(X25519_PRIV_B, Base64Url.encode(b.exportPrivateKey()))
        assertEquals(X25519_PUB_B, Base64Url.encode(b.publicKey))
    }

    @Test
    fun fromIdentity_SeedB_MatchesFromSeedAndClientIdVector() {
        val identity: VestaIdentity = VestaIdentity.fromPrivateKey(seedB)
        assertEquals(CLIENT_ID_B, identity.clientId)
        assertEquals(X25519_PUB_B, Base64Url.encode(ChannelKeyPair.fromIdentity(identity).publicKey))
    }

    @Test
    fun fromSeed_WrongLength_Throws() {
        assertThrows(IllegalArgumentException::class.java) { ChannelKeyPair.fromSeed(ByteArray(31)) }
    }

    @Test
    fun encryptPayload_FixedNonce_MatchesVectorAndCanonicalisesJson() {
        val envelope: JsonObject = envelope()
        assertTrue(ChannelCrypto.isEnvelope(envelope))
        val expected: JsonObject = JsonObject(
            mapOf(
                "enc" to JsonPrimitive(1),
                "kid" to JsonPrimitive(1),
                "n" to JsonPrimitive("AAECAwQFBgcICQoL"),
                "ct" to JsonPrimitive(EXPECTED_CT),
            ),
        )
        assertEquals(expected, envelope)
    }

    @Test
    fun decryptPayload_Envelope_RoundTrips() {
        val expected: JsonObject = JsonObject(mapOf("n" to JsonPrimitive(1), "text" to JsonPrimitive("hello")))
        assertEquals(expected, ChannelCrypto.decryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, envelope()))
    }

    @Test
    fun decryptPayload_AnyAadChange_Fails() {
        val envelope: JsonObject = envelope()
        val cases: List<() -> Unit> = listOf(
            { ChannelCrypto.decryptPayload(key, "notes/other", EVENT_ID, EVENT_TYPE, envelope) },
            { ChannelCrypto.decryptPayload(key, CHANNEL_ID, "0190f7e2-0000-7000-8000-000000000002", EVENT_TYPE, envelope) },
            { ChannelCrypto.decryptPayload(key, CHANNEL_ID, EVENT_ID, "app.other", envelope) },
        )
        for (case: () -> Unit in cases) assertThrows(ChannelCryptoException::class.java) { case() }
    }

    @Test
    fun decryptPayload_WrongKeyOrEpoch_Fails() {
        val envelope: JsonObject = envelope()
        assertThrows(ChannelCryptoException::class.java) {
            ChannelCrypto.decryptPayload(ChannelKey(1, ByteArray(32)), CHANNEL_ID, EVENT_ID, EVENT_TYPE, envelope)
        }
        assertThrows(ChannelCryptoException::class.java) {
            ChannelCrypto.decryptPayload(ChannelKey(2, key.key), CHANNEL_ID, EVENT_ID, EVENT_TYPE, envelope)
        }
    }

    @Test
    fun decryptPayload_TamperedCiphertext_Fails() {
        val ct: ByteArray = Base64Url.decode(EXPECTED_CT)
        ct[0] = (ct[0].toInt() xor 1).toByte()
        val tampered: JsonObject = JsonObject(envelope() + ("ct" to JsonPrimitive(Base64Url.encode(ct))))
        assertThrows(ChannelCryptoException::class.java) {
            ChannelCrypto.decryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, tampered)
        }
    }

    @Test
    fun decryptPayload_CiphertextShorterThanTag_Fails() {
        val short: JsonObject = JsonObject(envelope() + ("ct" to JsonPrimitive(Base64Url.encode(ByteArray(8)))))
        assertThrows(ChannelCryptoException::class.java) {
            ChannelCrypto.decryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, short)
        }
    }

    @Test
    fun encryptPayload_UpperCaseEventId_NormalisedInAad() {
        val upper: JsonObject = ChannelCrypto.encryptPayload(key, CHANNEL_ID, EVENT_ID.uppercase(), EVENT_TYPE, payload, nonce)
        assertEquals(envelope(), upper)
        assertEquals(
            JsonObject(mapOf("a" to JsonPrimitive(1))),
            ChannelCrypto.decryptPayload(
                key,
                CHANNEL_ID,
                EVENT_ID,
                EVENT_TYPE,
                ChannelCrypto.encryptPayload(key, CHANNEL_ID, EVENT_ID.uppercase(), EVENT_TYPE, JsonObject(mapOf("a" to JsonPrimitive(1)))),
            ),
        )
    }

    @Test
    fun encryptPayload_RandomNonce_EnvelopesDifferAndBothDecrypt() {
        val body: JsonObject = JsonObject(mapOf("x" to JsonPrimitive(true)))
        val first: JsonObject = ChannelCrypto.encryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, body)
        val second: JsonObject = ChannelCrypto.encryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, body)
        assertNotEquals(first["n"], second["n"])
        assertEquals(body, ChannelCrypto.decryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, first))
        assertEquals(body, ChannelCrypto.decryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, second))
    }

    @Test
    fun encryptPayload_ScalarAndArrayPayloads_RoundTrip() {
        val payloads: List<JsonElement> = listOf(
            JsonPrimitive(1),
            JsonPrimitive("text"),
            JsonPrimitive(true),
            JsonNull,
            JsonArray(listOf(JsonPrimitive(3), JsonPrimitive(1), JsonPrimitive(2))),
        )
        for (body: JsonElement in payloads) {
            val envelope: JsonObject = ChannelCrypto.encryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, body)
            assertEquals(body, ChannelCrypto.decryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, envelope))
        }
    }

    @Test
    fun encryptPayload_BadNonceLength_Throws() {
        assertThrows(IllegalArgumentException::class.java) {
            ChannelCrypto.encryptPayload(key, CHANNEL_ID, EVENT_ID, EVENT_TYPE, payload, ByteArray(11))
        }
    }

    @Test
    fun readEpoch_Envelope_ReturnsKid() {
        val envelope: JsonObject = ChannelCrypto.encryptPayload(ChannelKey(7, key.key), CHANNEL_ID, EVENT_ID, EVENT_TYPE, payload)
        assertEquals(7, ChannelCrypto.readEpoch(envelope))
    }

    @Test
    fun readEpoch_NotAnEnvelope_Throws() {
        assertThrows(ChannelCryptoException::class.java) {
            ChannelCrypto.readEpoch(JsonObject(mapOf("text" to JsonPrimitive("hi"))))
        }
    }

    @Test
    fun isEnvelope_MalformedShapes_AreRejected() {
        val valid: JsonObject = envelope()
        assertTrue(ChannelCrypto.isEnvelope(valid))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(mapOf("text" to JsonPrimitive("hi")))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("extra" to JsonPrimitive(1)))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("enc" to JsonPrimitive("1")))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("enc" to JsonPrimitive(2)))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("kid" to JsonPrimitive(true)))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("kid" to JsonPrimitive("1")))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("kid" to JsonPrimitive(-1)))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("kid" to JsonPrimitive(1.5)))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("kid" to JsonNull))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("n" to JsonPrimitive(Base64Url.encode(ByteArray(11)))))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("n" to JsonPrimitive(12)))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("ct" to JsonPrimitive("")))))
        assertFalse(ChannelCrypto.isEnvelope(JsonObject(valid + ("ct" to JsonPrimitive("!!!!")))))
        assertFalse(ChannelCrypto.isEnvelope(JsonArray(listOf(valid))))
        assertFalse(ChannelCrypto.isEnvelope(JsonNull))
    }

    @Test
    fun sealKey_FixedEphemeralAndNonce_MatchesVector() {
        val sealed: SealedChannelKey =
            ChannelCrypto.sealKey(key, CHANNEL_ID, CLIENT_ID_B, Base64Url.decode(X25519_PUB_B), ephemeral, sealNonce)
        assertEquals(sealedVector, sealed)
    }

    @Test
    fun openKey_VectorForRecipientB_RecoversKey() {
        val opened: ChannelKey = ChannelCrypto.openKey(sealedVector, CHANNEL_ID, CLIENT_ID_B, ChannelKeyPair.fromSeed(seedB))
        assertEquals(1, opened.epoch)
        assertArrayEquals(key.key, opened.key)
    }

    @Test
    fun openKey_WrongRecipientOrContext_Fails() {
        val b: ChannelKeyPair = ChannelKeyPair.fromSeed(seedB)
        val cases: List<() -> Unit> = listOf(
            { ChannelCrypto.openKey(sealedVector, CHANNEL_ID, CLIENT_ID_B, ChannelKeyPair.fromSeed(seedA)) },
            { ChannelCrypto.openKey(sealedVector, "notes/other", CLIENT_ID_B, b) },
            { ChannelCrypto.openKey(sealedVector, CHANNEL_ID, "someone-else", b) },
            { ChannelCrypto.openKey(sealedVector.copy(epoch = 2), CHANNEL_ID, CLIENT_ID_B, b) },
        )
        for (case: () -> Unit in cases) assertThrows(ChannelCryptoException::class.java) { case() }
    }

    @Test
    fun openKey_MalformedSealedKey_Fails() {
        val b: ChannelKeyPair = ChannelKeyPair.fromSeed(seedB)
        assertThrows(ChannelCryptoException::class.java) {
            ChannelCrypto.openKey(sealedVector.copy(epk = "!!"), CHANNEL_ID, CLIENT_ID_B, b)
        }
        assertThrows(ChannelCryptoException::class.java) {
            ChannelCrypto.openKey(sealedVector.copy(ct = Base64Url.encode(ByteArray(47))), CHANNEL_ID, CLIENT_ID_B, b)
        }
        assertThrows(ChannelCryptoException::class.java) {
            ChannelCrypto.openKey(sealedVector.copy(epk = Base64Url.encode(ByteArray(32))), CHANNEL_ID, CLIENT_ID_B, b)
        }
    }

    @Test
    fun sealKey_RandomEphemeral_RoundTripsThroughJson() {
        val recipient: ChannelKeyPair = ChannelKeyPair.generate()
        val generated: ChannelKey = ChannelCrypto.generateChannelKey(3)
        val sealed: SealedChannelKey = ChannelCrypto.sealKey(generated, CHANNEL_ID, "rcpt", recipient.publicKey)
        val json: JsonObject = Json.parseToJsonElement(
            JsonObject(
                mapOf(
                    "epoch" to JsonPrimitive(sealed.epoch),
                    "epk" to JsonPrimitive(sealed.epk),
                    "n" to JsonPrimitive(sealed.n),
                    "ct" to JsonPrimitive(sealed.ct),
                ),
            ).toString(),
        ) as JsonObject
        val reparsed: SealedChannelKey = SealedChannelKey(
            (json["epoch"] as JsonPrimitive).content.toInt(),
            (json["epk"] as JsonPrimitive).content,
            (json["n"] as JsonPrimitive).content,
            (json["ct"] as JsonPrimitive).content,
        )
        val opened: ChannelKey = ChannelCrypto.openKey(reparsed, CHANNEL_ID, "rcpt", recipient)
        assertEquals(generated, opened)
    }

    @Test
    fun generateChannelKey_NegativeEpoch_Throws() {
        assertThrows(IllegalArgumentException::class.java) { ChannelCrypto.generateChannelKey(-1) }
    }

    private companion object {
        const val X25519_PRIV_A: String = "bWmf93nEz6Ln3iFyUFjrQzEo5HTi4hcLCL4rNXcQgSY"
        const val X25519_PUB_A: String = "FOghQ_QoWARIegjdmUQMvxDlo52xNSuxywtywgqy-BU"
        const val X25519_PRIV_B: String = "0lw_0gknxoNrVg9GMMaRk4nNGGtsc0at7L-sn1cUXI4"
        const val X25519_PUB_B: String = "N1z9KAjpCNOuEulV1jAnYyChQxyuXMaA5ILsIluV7ms"
        const val CLIENT_ID_B: String = "JPbtasv-EAnAMNfKVnwzyk"
        const val CHANNEL_ID: String = "notes/secret"
        const val EVENT_ID: String = "0190f7e2-0000-7000-8000-000000000001"
        const val EVENT_TYPE: String = "app.note"
        const val EXPECTED_CT: String = "fvz__4sd3inpYzxn8-d5U1fxogWCNBPNbm8s9i1AGezwveYgVlM"
        const val EPH_PUB: String = "E75P6uryBMf9M1j8nAByGIHRdCeBKCJ-xnTzf3_pe20"
        const val SEALED_CT: String = "9unGHrePRVJRMfa0kInth8NBHJHdikR2Bs9so3BpuVmbUrQja7pEObBBpmmLyB96"
    }
}
