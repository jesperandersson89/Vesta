package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceGroupTests {
    // generateGroupId / channel helpers

    @Test
    fun generateGroupId_call_returns32LowercaseHexChars() {
        val gid: String = DeviceGroups.generateGroupId()
        assertEquals(32, gid.length)
        assertTrue(Regex("^[a-f0-9]{32}$").matches(gid))
    }

    @Test
    fun deviceGroupChannel_groupId_usesReservedPrefix() {
        val ch: String = DeviceGroups.deviceGroupChannel("abc123")
        assertEquals("vesta/identity/abc123", ch)
        assertTrue(DeviceGroups.isProtocolChannel(ch))
        assertFalse(DeviceGroups.isProtocolChannel("myapp/chat"))
    }

    @Test
    fun builders_invalidGroupIdOrKey_throw() {
        val id: VestaIdentity = VestaIdentity.generate()
        assertThrows(IllegalArgumentException::class.java) { DeviceGroups.deviceGroupChannel("") }
        assertThrows(IllegalArgumentException::class.java) { DeviceGroups.buildAnnounce(id, "Bad_Id") }
        assertThrows(IllegalArgumentException::class.java) { DeviceGroups.buildLink(id, "abc", ByteArray(31)) }
        assertThrows(IllegalArgumentException::class.java) { DeviceGroups.buildUnlink(id, "abc", ByteArray(33)) }
    }

    @Test
    fun buildAnnounce_event_isSignedAndCarriesPayload() {
        val id: VestaIdentity = VestaIdentity.generate()
        val event: VestaEvent = DeviceGroups.buildAnnounce(id, "abc", "phone")
        assertEquals("vesta/identity/abc", event.channelId)
        assertEquals(DeviceGroups.ANNOUNCE_EVENT_TYPE, event.eventType)
        assertEquals("""{"groupId":"abc","deviceName":"phone"}""", event.payload.toString())
        assertTrue(Signing.verifyEvent(event, id.publicKey))
    }

    // DeviceGroupProjection trust rules

    @Test
    fun announce_founder_becomesTrustedMember() {
        val founder: VestaIdentity = VestaIdentity.generate()
        val gid: String = DeviceGroups.generateGroupId()
        val projection = DeviceGroupProjection(gid)

        projection.applyLocal(DeviceGroups.buildAnnounce(founder, gid))

        assertEquals(1, projection.state.members.size)
        assertTrue(projection.isMember(founder.clientId))
    }

    @Test
    fun link_fromTrustedMember_addsTarget() {
        val founder: VestaIdentity = VestaIdentity.generate()
        val newDevice: VestaIdentity = VestaIdentity.generate()
        val gid: String = DeviceGroups.generateGroupId()
        val projection = DeviceGroupProjection(gid)

        projection.applyLocal(DeviceGroups.buildAnnounce(founder, gid))
        projection.applyLocal(DeviceGroups.buildLink(founder, gid, newDevice.publicKey))

        assertEquals(2, projection.state.members.size)
        assertTrue(projection.isMember(founder.clientId))
        assertTrue(projection.isMember(newDevice.clientId))
        assertEquals(newDevice.publicKeyB64, projection.state.members[newDevice.clientId])
    }

    @Test
    fun link_fromUntrustedDevice_isIgnored() {
        val founder: VestaIdentity = VestaIdentity.generate()
        val outsider: VestaIdentity = VestaIdentity.generate()
        val newDevice: VestaIdentity = VestaIdentity.generate()
        val gid: String = DeviceGroups.generateGroupId()
        val projection = DeviceGroupProjection(gid)

        projection.applyLocal(DeviceGroups.buildAnnounce(founder, gid))
        projection.applyLocal(DeviceGroups.buildLink(outsider, gid, newDevice.publicKey))

        assertEquals(1, projection.state.members.size)
        assertFalse(projection.isMember(newDevice.clientId))
        assertFalse(projection.isMember(outsider.clientId))
    }

    @Test
    fun link_transitive_propagatesTrust() {
        val founder: VestaIdentity = VestaIdentity.generate()
        val deviceB: VestaIdentity = VestaIdentity.generate()
        val deviceC: VestaIdentity = VestaIdentity.generate()
        val gid: String = DeviceGroups.generateGroupId()
        val projection = DeviceGroupProjection(gid)

        projection.applyLocal(DeviceGroups.buildAnnounce(founder, gid))
        projection.applyLocal(DeviceGroups.buildLink(founder, gid, deviceB.publicKey))
        projection.applyLocal(DeviceGroups.buildLink(deviceB, gid, deviceC.publicKey))

        assertEquals(3, projection.state.members.size)
        assertTrue(projection.isMember(deviceC.clientId))
    }

    @Test
    fun unlink_fromTrustedMember_removesTarget() {
        val founder: VestaIdentity = VestaIdentity.generate()
        val deviceB: VestaIdentity = VestaIdentity.generate()
        val gid: String = DeviceGroups.generateGroupId()
        val projection = DeviceGroupProjection(gid)

        projection.applyLocal(DeviceGroups.buildAnnounce(founder, gid))
        projection.applyLocal(DeviceGroups.buildLink(founder, gid, deviceB.publicKey))
        assertTrue(projection.isMember(deviceB.clientId))

        projection.applyLocal(DeviceGroups.buildUnlink(founder, gid, deviceB.publicKey))
        assertFalse(projection.isMember(deviceB.clientId))
    }

    @Test
    fun apply_sequencedEvents_advancesLastSequenceButLocalDoesNot() {
        val founder: VestaIdentity = VestaIdentity.generate()
        val gid: String = DeviceGroups.generateGroupId()
        val projection = DeviceGroupProjection(gid)

        projection.applyLocal(DeviceGroups.buildAnnounce(founder, gid))
        assertEquals(0L, projection.lastSequence)

        projection.apply(testSequenced(DeviceGroups.buildAnnounce(founder, gid), 4))
        assertEquals(4L, projection.lastSequence)
    }

    @Test
    fun announce_wrongGroupOrSecondAnnouncer_isIgnored() {
        val founder: VestaIdentity = VestaIdentity.generate()
        val other: VestaIdentity = VestaIdentity.generate()
        val gid: String = DeviceGroups.generateGroupId()
        val projection = DeviceGroupProjection(gid)

        projection.applyLocal(DeviceGroups.buildAnnounce(founder, DeviceGroups.generateGroupId()))
        assertEquals(0, projection.state.members.size)

        projection.applyLocal(DeviceGroups.buildAnnounce(founder, gid))
        projection.applyLocal(DeviceGroups.buildAnnounce(other, gid))
        assertEquals(setOf(founder.clientId), projection.state.members.keys)
    }

    @Test
    fun link_mismatchedClientIdOrMalformedKey_isIgnored() {
        val founder: VestaIdentity = VestaIdentity.generate()
        val device: VestaIdentity = VestaIdentity.generate()
        val impostor: VestaIdentity = VestaIdentity.generate()
        val gid: String = DeviceGroups.generateGroupId()
        val projection = DeviceGroupProjection(gid)
        projection.applyLocal(DeviceGroups.buildAnnounce(founder, gid))

        fun link(publicKey: String, clientId: String): VestaEvent = createEvent(
            DeviceGroups.deviceGroupChannel(gid),
            founder,
            DeviceGroups.LINK_EVENT_TYPE,
            jsonObjectOf(
                "targetPublicKey" to JsonPrimitive(publicKey),
                "targetClientId" to JsonPrimitive(clientId),
                "groupId" to JsonPrimitive(gid),
            ),
        )
        projection.applyLocal(link(device.publicKeyB64, impostor.clientId))
        projection.applyLocal(link("not base64url!", device.clientId))
        projection.applyLocal(link(Base64Url.encode(ByteArray(16)), device.clientId))

        assertEquals(1, projection.state.members.size)
    }

    // PairingPayload

    @Test
    fun pairingPayload_withServerUrl_roundTripsThroughBase64() {
        val identity: VestaIdentity = VestaIdentity.generate()
        val original = PairingPayload("abc123", identity.publicKeyB64, "wss://vesta.example/ws")

        val decoded: PairingPayload = PairingPayload.fromBase64(original.toBase64())

        assertEquals(original, decoded)
    }

    @Test
    fun pairingPayload_withoutServerUrl_roundTrips() {
        val decoded: PairingPayload = PairingPayload.fromBase64(PairingPayload("g", "pk").toBase64())
        assertEquals("g", decoded.groupId)
        assertEquals("pk", decoded.publicKey)
        assertNull(decoded.serverUrl)
    }

    @Test
    fun pairingPayload_encoding_isByteCompatibleWithOtherSdks() {
        val json = """{"groupId":"abc123","publicKey":"pk","serverUrl":"wss://vesta.example/ws"}"""
        assertEquals(Base64Url.encode(json.toByteArray(Charsets.UTF_8)), PairingPayload("abc123", "pk", "wss://vesta.example/ws").toBase64())
        assertEquals(
            Base64Url.encode("""{"groupId":"g","publicKey":"pk"}""".toByteArray(Charsets.UTF_8)),
            PairingPayload("g", "pk").toBase64(),
        )
    }

    @Test
    fun pairingPayload_decodeFromOtherSdkOutput_acceptsUnknownFieldsAndOrder() {
        val encoded: String = Base64Url.encode("""{"serverUrl":null,"publicKey":"pk","groupId":"g","extra":1}""".toByteArray(Charsets.UTF_8))
        assertEquals(PairingPayload("g", "pk"), PairingPayload.fromBase64(encoded))
    }

    @Test
    fun pairingPayload_invalidInput_throws() {
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.fromBase64("") }
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.fromBase64("!!!") }
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.fromBase64(Base64Url.encode("not json".toByteArray())) }
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.fromBase64(Base64Url.encode("""{"groupId":"g"}""".toByteArray())) }
    }
}
