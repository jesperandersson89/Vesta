package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SigningTests {
    private val identity: VestaIdentity = VestaIdentity.fromPrivateKey(ByteArray(32))

    @Test
    fun identity_zeroSeed_matchesCrossLanguageClientId() {
        assertEquals("E545QOZLVJFyIIjZoNdBYo", identity.clientId)
    }

    @Test
    fun signHelloProof_zeroSeed_matchesCrossLanguageVector() {
        assertEquals(
            "9hGCvE4icwU-17knAeGGHxw0xvyqpm38vbgrC0z8ZREQWCtRk9UoPGNP_o0bp0-ABGhIXJAY5rrDsblaYih_DQ",
            Signing.signHelloProof("bm9uY2Utdm9uY2Utdm9uY2U", identity.clientId, identity.privateKey),
        )
    }

    private fun vectorEvent(): VestaEvent = VestaEvent(
        id = "0190e8f0-0000-7000-8000-000000000001",
        channelId = "demo/chat",
        timestamp = "2026-01-02T03:04:05.678Z",
        clientId = identity.clientId,
        eventType = "chat.message",
        payload = Json.parseToJsonElement(
            """{"text":"héllo ☃ \n","n":1.5,"big":1e21,"small":1e-7,"i":42,"arr":[true,null,"x"],"b":{"z":1,"a":2}}""",
        ),
    )

    @Test
    fun buildSigningInput_vectorEvent_matchesTypeScriptCanonicalBytes() {
        val expected = """{"channelId":"demo/chat","clientId":"E545QOZLVJFyIIjZoNdBYo","id":"0190e8f0-0000-7000-8000-000000000001","parentId":null,"payload":{"arr":[true,null,"x"],"b":{"a":2,"z":1},"big":1e+21,"i":42,"n":1.5,"small":1e-7,"text":"héllo ☃ \n"},"timestamp":"2026-01-02T03:04:05Z","type":"chat.message"}"""
        assertEquals(expected, String(Signing.buildSigningInput(vectorEvent()), Charsets.UTF_8))
    }

    @Test
    fun signEvent_vectorEvent_matchesTypeScriptSignature() {
        val signed: VestaEvent = Signing.signEvent(vectorEvent(), identity.privateKey)
        assertEquals(
            "gZAVio_b2P24t5HxZ1TgpuUHdNVLIbk60hCdUdmq4SSO4OQ1BV23hkj9WUzasXpwNVjNaN2grWwXmW3gRo3VCA",
            signed.signature,
        )
        assertTrue(Signing.verifyEvent(signed, identity.publicKey))
    }

    @Test
    fun verifyEvent_tamperedPayload_returnsFalse() {
        val signed: VestaEvent = Signing.signEvent(vectorEvent(), identity.privateKey)
        assertFalse(Signing.verifyEvent(signed.copy(payload = JsonPrimitive("changed")), identity.publicKey))
    }

    @Test
    fun verifyEvent_unsignedOrGarbageSignature_returnsFalse() {
        assertFalse(Signing.verifyEvent(vectorEvent(), identity.publicKey))
        assertFalse(Signing.verifyEvent(vectorEvent().copy(signature = "not*base64"), identity.publicKey))
    }

    @Test
    fun normalizeTimestampForSigning_offsetAndFraction_isUtcSeconds() {
        assertEquals("2026-01-02T03:04:05Z", Signing.normalizeTimestampForSigning("2026-01-02T05:04:05.9999999+02:00"))
    }

    @Test
    fun createEvent_withIdentity_isSignedAndVerifiable() {
        val event: VestaEvent = createEvent("demo/chat", identity, "chat.message", JsonObject(mapOf("a" to JsonNull)))
        assertEquals(identity.clientId, event.clientId)
        assertEquals(7, event.id[14].digitToInt())
        assertTrue(Signing.verifyEvent(event, identity.publicKey))
    }

    @Test
    fun identity_jsonRoundTrip_keepsKey() {
        val generated: VestaIdentity = VestaIdentity.generate()
        assertEquals(generated, VestaIdentity.fromJson(generated.toJson()))
    }
}
