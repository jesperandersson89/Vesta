package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ChannelKeyEventsTests {
    private val sealedKey: SealedChannelKey = SealedChannelKey(
        1,
        Base64Url.encode(ByteArray(32)),
        Base64Url.encode(ByteArray(12)),
        Base64Url.encode(ByteArray(48)),
    )

    @Test
    fun tryParseKeyRequest_BuiltRequest_RoundTripsAndIsSelfAuthenticating() {
        val member: VestaIdentity = VestaIdentity.generate()
        val pair: ChannelKeyPair = ChannelKeyPair.fromIdentity(member)

        val event: VestaEvent = ChannelKeyEvents.buildKeyRequest(member, CHANNEL, pair)
        val request: ChannelKeyRequest? = ChannelKeyEvents.tryParseKeyRequest(event)

        assertEquals(ChannelKeyEvents.KEY_REQUEST_EVENT_TYPE, event.eventType)
        assertEquals("vesta.channel-key-request", event.eventType)
        assertNotNull(request)
        assertEquals(member.clientId, request!!.clientId)
        assertArrayEquals(member.publicKey, request.publicKey)
        assertArrayEquals(pair.publicKey, request.x25519PublicKey)
    }

    @Test
    fun tryParseKeyRequest_ForgedAuthorTamperedKeyOrWrongType_ReturnsNull() {
        val member: VestaIdentity = VestaIdentity.generate()
        val other: VestaIdentity = VestaIdentity.generate()
        val event: VestaEvent = ChannelKeyEvents.buildKeyRequest(member, CHANNEL, ChannelKeyPair.fromIdentity(member))

        assertNull(ChannelKeyEvents.tryParseKeyRequest(event.copy(clientId = other.clientId)))
        assertNull(ChannelKeyEvents.tryParseKeyRequest(event.copy(signature = null)))
        assertNull(ChannelKeyEvents.tryParseKeyRequest(event.copy(eventType = "app.note")))
        val swapped: JsonObject = JsonObject(
            mapOf(
                "publicKey" to JsonPrimitive(member.publicKeyB64),
                "x25519PublicKey" to JsonPrimitive(Base64Url.encode(ByteArray(32))),
            ),
        )
        assertNull(ChannelKeyEvents.tryParseKeyRequest(event.copy(payload = swapped)))
        assertNull(ChannelKeyEvents.tryParseKeyRequest(event.copy(payload = JsonNull)))
    }

    @Test
    fun tryParseKeyGrant_BuiltGrant_RoundTripsOnlyFromTrustedAdmins() {
        val admin: VestaIdentity = VestaIdentity.generate()
        val impostor: VestaIdentity = VestaIdentity.generate()

        val event: VestaEvent = ChannelKeyEvents.buildKeyGrant(admin, CHANNEL, "rcpt", listOf(sealedKey))
        val grant: ChannelKeyGrant? = ChannelKeyEvents.tryParseKeyGrant(event, listOf(admin.publicKey))

        assertEquals("vesta.channel-key", event.eventType)
        assertEquals(ChannelKeyGrant(admin.clientId, "rcpt", listOf(sealedKey)), grant)
        assertNull(ChannelKeyEvents.tryParseKeyGrant(event, listOf(impostor.publicKey)))
        assertNull(ChannelKeyEvents.tryParseKeyGrant(event, emptyList()))
        val forged: VestaEvent = ChannelKeyEvents.buildKeyGrant(impostor, CHANNEL, "rcpt", listOf(sealedKey))
        assertNull(ChannelKeyEvents.tryParseKeyGrant(forged, listOf(admin.publicKey)))
        assertNull(ChannelKeyEvents.tryParseKeyGrant(event.copy(signature = null), listOf(admin.publicKey)))
    }

    @Test
    fun tryParseKeyGrant_MalformedPayload_ReturnsNull() {
        val admin: VestaIdentity = VestaIdentity.generate()
        val badKey: JsonObject = JsonObject(mapOf("epoch" to JsonPrimitive("1"), "epk" to JsonPrimitive("a")))
        val payloads: List<JsonObject> = listOf(
            JsonObject(mapOf("recipient" to JsonPrimitive("rcpt"), "keys" to JsonArray(emptyList()))),
            JsonObject(mapOf("recipient" to JsonPrimitive("rcpt"), "keys" to JsonArray(listOf(badKey)))),
            JsonObject(mapOf("keys" to JsonArray(emptyList()))),
        )
        for (payload: JsonObject in payloads) {
            val event: VestaEvent = createEvent(CHANNEL, admin, ChannelKeyEvents.KEY_GRANT_EVENT_TYPE, payload)
            assertNull(ChannelKeyEvents.tryParseKeyGrant(event, listOf(admin.publicKey)))
        }
    }

    @Test
    fun buildKeyGrant_NoKeys_Throws() {
        val admin: VestaIdentity = VestaIdentity.generate()
        assertThrows(IllegalArgumentException::class.java) {
            ChannelKeyEvents.buildKeyGrant(admin, CHANNEL, "rcpt", emptyList())
        }
    }

    private companion object {
        const val CHANNEL: String = "notes/secret"
    }
}
