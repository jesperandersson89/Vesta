package io.github.jesperandersson89.vesta

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EncryptedChannelTests {
    private val relay = FakeRelay()
    private val connections: MutableList<VestaConnection> = ArrayList()
    private val channels: MutableList<EncryptedChannel> = ArrayList()

    @After
    fun tearDown() {
        channels.forEach { it.close() }
        connections.forEach { it.dispose() }
        relay.shutdown()
    }

    private suspend fun connect(identity: VestaIdentity): VestaConnection {
        val connection = VestaConnection(
            VestaConnectionOptions(
                channels = emptyList(),
                serverUrl = "ws://fake",
                identity = identity,
                socketFactory = relay,
                autoReconnect = false,
                coroutineContext = Dispatchers.Default,
            ),
        )
        connections += connection
        connection.connect()
        withTimeout(5_000) { connection.state.first { it == ConnectionState.CONNECTED } }
        return connection
    }

    private suspend fun until(what: String = "condition", timeoutMs: Long = 5_000, condition: () -> Boolean) {
        try {
            withTimeout(timeoutMs) { while (!condition()) delay(5) }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("Timed out waiting for $what")
        }
    }

    private fun EncryptedChannel.record(): List<DecryptedEvent> {
        val seen: MutableList<DecryptedEvent> = CopyOnWriteArrayList()
        onEvent { seen += it }
        return seen
    }

    private fun text(value: String): JsonObject = JsonObject(mapOf("text" to JsonPrimitive(value)))

    private fun number(value: Int): JsonObject = JsonObject(mapOf("n" to JsonPrimitive(value)))

    private fun DecryptedEvent.text(): String? = event.event.payload.jsonObject["text"]?.jsonPrimitive?.content

    private fun DecryptedEvent.number(): Int? = event.event.payload.jsonObject["n"]?.jsonPrimitive?.content?.toInt()

    private fun grantsOf(channelId: String, author: String? = null): List<SequencedEvent> =
        relay.storedEvents(channelId).filter {
            it.event.eventType == ChannelKeyEvents.KEY_GRANT_EVENT_TYPE && (author == null || it.event.clientId == author)
        }

    private fun requestsOf(channelId: String): List<SequencedEvent> =
        relay.storedEvents(channelId).filter { it.event.eventType == ChannelKeyEvents.KEY_REQUEST_EVENT_TYPE }

    @Test
    fun createAndOpen_AdminAndMember_BothReadPlaintextAndRelayStoresOnlyEnvelopes() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val memberId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val member: VestaConnection = connect(memberId)
        val channelId = "notes/room"

        val adminChannel: EncryptedChannel = admin.createEncryptedChannel(channelId, EncryptedChannelOptions(members = listOf(memberId.clientId)))
        channels += adminChannel
        assertTrue(adminChannel.isAdmin)
        assertEquals(1, adminChannel.currentEpoch)

        val adminSeen: List<DecryptedEvent> = adminChannel.record()
        adminChannel.publish("app.note", text("first"))
        assertTrue(ChannelCrypto.isEnvelope(relay.storedEvents(channelId)[0].event.payload))

        val memberChannel: EncryptedChannel =
            member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = listOf(adminId.publicKey)))
        channels += memberChannel
        val memberSeen: List<DecryptedEvent> = memberChannel.record()
        memberChannel.waitForKey()
        assertEquals(1, memberChannel.currentEpoch)

        until("member to read history") { memberSeen.isNotEmpty() }
        assertEquals("first", memberSeen[0].text())
        assertTrue(ChannelCrypto.isEnvelope(memberSeen[0].sealed.event.payload))

        memberChannel.publish("app.note", text("from member"))
        until("admin to read the member's event") { adminSeen.any { it.text() == "from member" } }

        val grants: List<SequencedEvent> = grantsOf(channelId)
        assertEquals(1, grants.size)
        assertEquals(memberId.clientId, ChannelKeyEvents.tryParseKeyGrant(grants[0].event, listOf(adminId.publicKey))?.recipientClientId)
    }

    @Test
    fun removeMember_RevokesAndRotates_MemberCannotReadNewEventsOrPublish() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val memberId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val member: VestaConnection = connect(memberId)
        val channelId = "notes/removal"

        val adminChannel: EncryptedChannel = admin.createEncryptedChannel(channelId, EncryptedChannelOptions(members = listOf(memberId.clientId)))
        channels += adminChannel
        val memberChannel: EncryptedChannel =
            member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = listOf(adminId.publicKey)))
        channels += memberChannel
        val memberSeen: List<DecryptedEvent> = memberChannel.record()
        memberChannel.waitForKey()
        val errors: MutableList<ErrorMessage> = CopyOnWriteArrayList()
        member.onError { errors += it }

        adminChannel.removeMember(memberId.clientId)
        assertEquals(2, adminChannel.currentEpoch)
        adminChannel.publish("app.note", text("after rotation"))
        delay(150)
        assertFalse(memberSeen.any { it.text() == "after rotation" })
        assertEquals(1, memberChannel.currentEpoch)
        assertEquals(1, grantsOf(channelId).size)

        memberChannel.publish("app.note", text("still here?"))
        until("ACCESS_DENIED") { errors.any { it.code == "ACCESS_DENIED" } }
    }

    @Test
    fun openEncryptedChannel_LateJoinerAfterRotation_ReadsBothEpochsInSequenceOrder() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val memberId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val channelId = "notes/late"

        val adminChannel: EncryptedChannel = admin.createEncryptedChannel(channelId)
        channels += adminChannel
        adminChannel.publish("app.note", number(1))
        adminChannel.publish("app.note", number(2))
        adminChannel.rotateKey()
        adminChannel.publish("app.note", number(3))
        adminChannel.publish("app.note", number(4))
        admin.grantAccess(channelId, memberId.clientId)

        val member: VestaConnection = connect(memberId)
        val memberChannel: EncryptedChannel =
            member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = listOf(adminId.publicKey)))
        channels += memberChannel
        val seen: List<DecryptedEvent> = memberChannel.record()
        memberChannel.waitForKey()
        until("four events") { seen.size == 4 }
        assertEquals(listOf(1, 2, 3, 4), seen.map { it.number() })
        assertEquals(2, memberChannel.currentEpoch)

        // The grant sealed every epoch the admin holds, in one event.
        val grant: ChannelKeyGrant = ChannelKeyEvents.tryParseKeyGrant(grantsOf(channelId).single().event, listOf(adminId.publicKey))!!
        assertEquals(listOf(1, 2), grant.keys.map { it.epoch })
    }

    @Test
    fun rotateKey_ExistingMember_ReceivesOnlyTheNewEpoch() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val memberId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val member: VestaConnection = connect(memberId)
        val channelId = "notes/rotate"

        val adminChannel: EncryptedChannel = admin.createEncryptedChannel(channelId, EncryptedChannelOptions(members = listOf(memberId.clientId)))
        channels += adminChannel
        val memberChannel: EncryptedChannel =
            member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = listOf(adminId.publicKey)))
        channels += memberChannel
        val seen: List<DecryptedEvent> = memberChannel.record()
        memberChannel.waitForKey()

        adminChannel.rotateKey()
        until("epoch 2 at the member") { memberChannel.currentEpoch == 2 }
        adminChannel.publish("app.note", text("epoch two"))
        until("member to read the new epoch") { seen.any { it.text() == "epoch two" } }

        val grants: List<ChannelKeyGrant> = grantsOf(channelId).map { ChannelKeyEvents.tryParseKeyGrant(it.event, listOf(adminId.publicKey))!! }
        assertEquals(listOf(listOf(1), listOf(2)), grants.map { grant -> grant.keys.map { it.epoch } })
    }

    @Test
    fun openEncryptedChannel_GrantFromUntrustedSigner_IsIgnored() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val impostorId: VestaIdentity = VestaIdentity.generate()
        val memberId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val member: VestaConnection = connect(memberId)
        val channelId = "notes/trust"

        val adminChannel: EncryptedChannel =
            admin.createEncryptedChannel(channelId, EncryptedChannelOptions(members = listOf(memberId.clientId, impostorId.clientId)))
        channels += adminChannel
        val memberChannel: EncryptedChannel =
            member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = listOf(adminId.publicKey)))
        channels += memberChannel
        memberChannel.waitForKey()

        // An impostor member that claims to be an admin answers the member's request with a key of its own.
        val impostor: VestaConnection = connect(impostorId)
        val impostorChannel = EncryptedChannel(impostor, impostorId, channelId, EncryptedChannelOptions(isAdmin = true))
        channels += impostorChannel
        impostorChannel.createInitialKey()
        impostorChannel.initialize()
        until("the impostor's grant") { grantsOf(channelId, impostorId.clientId).isNotEmpty() }
        delay(100)
        assertEquals(1, memberChannel.currentEpoch)
        assertEquals(1, adminChannel.currentEpoch)

        val seen: List<DecryptedEvent> = memberChannel.record()
        adminChannel.publish("app.note", text("still the real key"))
        until("member to read with the real key") { seen.any { it.text() == "still the real key" } }
    }

    @Test
    fun openEncryptedChannel_AdminReopensWithSameStore_DoesNotAnswerOldRequestsAgain() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val memberId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val member: VestaConnection = connect(memberId)
        val channelId = "notes/reopen"
        val store = InMemoryChannelKeyStore()

        val adminChannel: EncryptedChannel =
            admin.createEncryptedChannel(channelId, EncryptedChannelOptions(members = listOf(memberId.clientId), keyStore = store))
        val memberChannel: EncryptedChannel =
            member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = listOf(adminId.publicKey)))
        channels += memberChannel
        memberChannel.waitForKey()

        adminChannel.close()
        val reopened: EncryptedChannel = admin.openEncryptedChannel(channelId, EncryptedChannelOptions(isAdmin = true, keyStore = store))
        channels += reopened
        delay(150)
        assertEquals(1, grantsOf(channelId, adminId.clientId).size)
        assertEquals(1, reopened.currentEpoch)
        assertNotNull(ChannelKeyEvents.tryParseKeyRequest(requestsOf(channelId).single().event))
    }

    @Test
    fun createEncryptedChannel_DuplicateChannel_SurfacesChannelExists() = runBlocking {
        val admin: VestaConnection = connect(VestaIdentity.generate())
        channels += admin.createEncryptedChannel("notes/dup")
        try {
            admin.createEncryptedChannel("notes/dup")
            fail("expected the relay's refusal")
        } catch (error: VestaRelayException) {
            assertEquals("CHANNEL_EXISTS", error.error.code)
        }
    }

    @Test
    fun publish_AdminEvent_SignatureCoversCiphertextAndRelayNeverSeesPlaintext() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val channelId = "notes/signed"
        val adminChannel: EncryptedChannel = admin.createEncryptedChannel(channelId)
        channels += adminChannel

        val published: VestaEvent = adminChannel.publish("app.note", text("top secret"))
        val storedEvent: VestaEvent = relay.storedEvents(channelId).single().event

        assertEquals(published, storedEvent)
        assertFalse(storedEvent.payload.toString().contains("top secret"))
        assertTrue(Signing.verifyEvent(storedEvent, adminId.publicKey))
        val tampered: JsonObject = JsonObject(storedEvent.payload.jsonObject + ("kid" to JsonPrimitive(7)))
        assertFalse(Signing.verifyEvent(storedEvent.copy(payload = tampered), adminId.publicKey))
    }

    @Test
    fun publish_ReservedPrefixNoKeyOrNonAdminRemoval_Throws() = runBlocking<Unit> {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val memberId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val member: VestaConnection = connect(memberId)
        val channelId = "notes/guards"
        val adminChannel: EncryptedChannel = admin.createEncryptedChannel(channelId, EncryptedChannelOptions(members = listOf(memberId.clientId)))
        channels += adminChannel
        val memberChannel: EncryptedChannel =
            member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = listOf(adminId.publicKey)))
        channels += memberChannel

        assertThrows(IllegalArgumentException::class.java) { runBlocking { adminChannel.publish("vesta.sneaky", text("x")) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { memberChannel.removeMember(adminId.clientId) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { memberChannel.rotateKey() } }
    }

    @Test
    fun publish_BeforeAnyKeyArrives_Throws() = runBlocking<Unit> {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val member: VestaConnection = connect(VestaIdentity.generate())
        val memberChannel: EncryptedChannel =
            member.openEncryptedChannel("notes/nokey", EncryptedChannelOptions(adminPublicKeys = listOf(adminId.publicKey)))
        channels += memberChannel

        assertFalse(memberChannel.hasKeys)
        assertNull(memberChannel.currentEpoch)
        assertThrows(IllegalStateException::class.java) { runBlocking { memberChannel.publish("app.note", text("x")) } }
        assertThrows(VestaException::class.java) { runBlocking { memberChannel.waitForKey(100) } }
    }

    @Test
    fun openEncryptedChannel_MemberWithoutAdminKeys_Throws() = runBlocking<Unit> {
        val member: VestaConnection = connect(VestaIdentity.generate())
        assertThrows(IllegalArgumentException::class.java) { runBlocking { member.openEncryptedChannel("notes/none", EncryptedChannelOptions()) } }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                VestaConnection(VestaConnectionOptions(channels = emptyList(), serverUrl = "ws://fake", clientId = "anon", socketFactory = relay))
                    .also { connections += it }
                    .createEncryptedChannel("notes/anon")
            }
        }
    }

    @Test
    fun approveKeyRequest_Declined_PublishesNoGrantAndSkipsMember() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val memberId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val member: VestaConnection = connect(memberId)
        val channelId = "notes/approve"
        val asked: MutableList<ChannelKeyRequest> = CopyOnWriteArrayList()

        val adminChannel: EncryptedChannel = admin.createEncryptedChannel(
            channelId,
            EncryptedChannelOptions(
                members = listOf(memberId.clientId),
                approveKeyRequest = { request: ChannelKeyRequest ->
                    asked += request
                    false
                },
            ),
        )
        channels += adminChannel
        val memberChannel: EncryptedChannel =
            member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = listOf(adminId.publicKey)))
        channels += memberChannel

        until("the request to reach the admin") { asked.isNotEmpty() }
        delay(100)
        assertEquals(memberId.clientId, asked[0].clientId)
        assertTrue(grantsOf(channelId).isEmpty())
        assertFalse(memberChannel.hasKeys)
    }

    @Test
    fun openEncryptedChannel_MemberReopensWithStoredKey_DoesNotRequestAgain() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val memberId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val member: VestaConnection = connect(memberId)
        val channelId = "notes/rejoin"
        val memberStore = InMemoryChannelKeyStore()
        val trusted: List<ByteArray> = listOf(adminId.publicKey)

        channels += admin.createEncryptedChannel(channelId, EncryptedChannelOptions(members = listOf(memberId.clientId)))
        val first: EncryptedChannel = member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = trusted, keyStore = memberStore))
        first.waitForKey()
        first.close()
        assertEquals(1, requestsOf(channelId).size)

        val second: EncryptedChannel = member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = trusted, keyStore = memberStore))
        channels += second
        assertTrue(second.hasKeys)
        delay(100)
        assertEquals(1, requestsOf(channelId).size)
        assertEquals(1, grantsOf(channelId).size)

        val third: EncryptedChannel =
            member.openEncryptedChannel(channelId, EncryptedChannelOptions(adminPublicKeys = trusted, keyStore = memberStore, alwaysRequestKeys = true))
        channels += third
        until("the forced request") { requestsOf(channelId).size == 2 }
    }

    @Test
    fun decryptFailures_ForgedEnvelope_AreReportedAndDoNotStopLaterEvents() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val channelId = "notes/forged"
        val store = InMemoryChannelKeyStore()
        val adminChannel: EncryptedChannel = admin.createEncryptedChannel(channelId, EncryptedChannelOptions(keyStore = store))
        channels += adminChannel
        val seen: List<DecryptedEvent> = adminChannel.record()
        val failures: MutableList<DecryptFailure> = CopyOnWriteArrayList()
        adminChannel.onDecryptFailed { failures += it }

        val forged: JsonObject = ChannelCrypto.encryptPayload(
            store.loadKeys(channelId).single(), channelId, "00000000-0000-7000-8000-000000000001", "app.note", text("x"),
        )
        // A well-formed envelope that was encrypted for a different event id fails authentication.
        admin.publish(createEvent(channelId, adminId, "app.note", forged))
        adminChannel.publish("app.note", text("after the forgery"))

        until("the failure and the next event") { failures.size == 1 && seen.size == 1 }
        assertEquals("after the forgery", seen[0].text())
        assertTrue(failures[0].error is ChannelCryptoException)
    }

    @Test
    fun events_TwoCollectors_EachGetsEveryEventAfterItStartsCollecting() = runBlocking {
        val adminId: VestaIdentity = VestaIdentity.generate()
        val admin: VestaConnection = connect(adminId)
        val adminChannel: EncryptedChannel = admin.createEncryptedChannel("notes/flows")
        channels += adminChannel

        val early: MutableList<Int> = CopyOnWriteArrayList()
        val late: MutableList<Int> = CopyOnWriteArrayList()
        val earlyJob = launch(Dispatchers.Default) { adminChannel.events.take(30).collect { early += it.number()!! } }
        delay(200)
        for (n: Int in 1..10) adminChannel.publish("app.note", number(n))
        until("ten events at the first collector") { early.size == 10 }
        val lateJob = launch(Dispatchers.Default) { adminChannel.events.take(20).collect { late += it.number()!! } }
        delay(200)
        for (n: Int in 11..30) adminChannel.publish("app.note", number(n))
        withTimeout(10_000) {
            earlyJob.join()
            lateJob.join()
        }
        assertEquals((1..30).toList(), early)
        assertEquals((11..30).toList(), late)
    }
}
