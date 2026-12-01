package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTests {
    @Test
    fun encode_hello_usesTypeDiscriminatorAndOmitsProofFlagWhenFalse() {
        val hello = HelloMessage("cid", listOf("a/b"), mapOf("a/b" to 3L), publicKey = "pk")
        val json: JsonObject = Protocol.encode(hello).let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject }
        assertEquals("HELLO", json.getValue("type").jsonPrimitive.content)
        assertEquals("3", json.getValue("lastSequences").jsonObject.getValue("a/b").jsonPrimitive.content)
        assertFalse(json.containsKey("proofSupported"))
        assertTrue(Protocol.encode(hello.copy(proofSupported = true)).contains("\"proofSupported\":true"))
    }

    @Test
    fun encode_createChannel_omitsEncryptedUnlessSet() {
        assertFalse(Protocol.encode(CreateChannelMessage("a/b")).contains("encrypted"))
        assertTrue(Protocol.encode(CreateChannelMessage("a/b", encrypted = true)).contains("\"encrypted\":true"))
    }

    @Test
    fun decode_welcome_withAndWithoutFeatures() {
        val old: WelcomeMessage = Protocol.decode("""{"type":"WELCOME","serverId":"s","channels":["a/b"]}""") as WelcomeMessage
        assertTrue(old.features.isEmpty())
        val current: WelcomeMessage =
            Protocol.decode("""{"type":"WELCOME","serverId":"s","channels":[],"features":["encrypted-channels"]}""") as WelcomeMessage
        assertEquals(listOf(RelayFeatures.ENCRYPTED_CHANNELS), current.features)
    }

    @Test
    fun decode_eventBatch_readsSequencedEvents() {
        val event = VestaEvent("id1", "a/b", "2026-01-02T03:04:05Z", "cid", "t", JsonPrimitive("p"), replace = true)
        val batch = JsonObject(
            mapOf(
                "type" to JsonPrimitive("EVENTS_BATCH"),
                "channelId" to JsonPrimitive("a/b"),
                "events" to kotlinx.serialization.json.JsonArray(listOf(Protocol.sequencedToJson(SequencedEvent(event, 7, "2026-01-02T03:04:06Z")))),
            ),
        ).toString()
        val decoded: EventsBatchMessage = Protocol.decode(batch) as EventsBatchMessage
        assertEquals(listOf(SequencedEvent(event, 7, "2026-01-02T03:04:06Z")), decoded.events)
    }

    @Test
    fun decode_errorAndControlAck() {
        val error: ErrorMessage = Protocol.decode("""{"type":"ERROR","code":"RATE_LIMITED","message":"slow","eventId":"e","channelId":"c"}""") as ErrorMessage
        assertEquals("e", error.eventId)
        val ack: AckMessage = Protocol.decode("""{"type":"ACK","channelId":"c","eventId":"00000000-0000-0000-0000-000000000000","sequence":0}""") as AckMessage
        assertTrue(ack.isControl)
    }

    @Test
    fun decode_unknownTypeOrGarbage_returnsNull() {
        assertNull(Protocol.decode("""{"type":"FUTURE_THING"}"""))
        assertNull(Protocol.decode("not json"))
        assertNull(Protocol.decode("""{"type":"EVENT"}"""))
    }

    @Test
    fun classifyErrorCode_mirrorsOtherSdks() {
        assertEquals(ErrorClassification(true, true, false), classifyErrorCode("RATE_LIMITED"))
        assertEquals(ErrorClassification(true, false, true), classifyErrorCode("QUOTA_EXCEEDED"))
        assertEquals(ErrorClassification(false, false, true), classifyErrorCode("ENCRYPTION_REQUIRED"))
        assertEquals(ErrorClassification(false, true, false), classifyErrorCode("SOMETHING_NEW"))
    }
}
