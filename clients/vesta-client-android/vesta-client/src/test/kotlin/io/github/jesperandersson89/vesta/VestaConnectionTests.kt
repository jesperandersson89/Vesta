package io.github.jesperandersson89.vesta

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VestaConnectionTests {
    private val factory = FakeSocketFactory()
    private val connections: MutableList<VestaConnection> = ArrayList()
    private val identity: VestaIdentity = VestaIdentity.fromPrivateKey(ByteArray(32))

    @After
    fun tearDown() {
        connections.forEach { it.dispose() }
    }

    private fun connection(
        identity: VestaIdentity? = null,
        channels: List<String> = listOf("app/chat"),
        relays: List<String> = listOf("wss://one.example/ws"),
        autoReconnect: Boolean = false,
        localStore: ClientEventStore? = null,
        lastSequences: Map<String, Long> = emptyMap(),
        relayExhaustionPasses: Int = 3,
    ): VestaConnection = VestaConnection(
        VestaConnectionOptions(
            channels = channels,
            relays = relays,
            clientId = if (identity == null) "anonymous-client" else null,
            identity = identity,
            socketFactory = factory,
            autoReconnect = autoReconnect,
            initialReconnectDelayMs = 10,
            maxReconnectDelayMs = 20,
            localStore = localStore,
            lastSequences = lastSequences,
            relayExhaustionPasses = relayExhaustionPasses,
        ),
    ).also { connections += it }

    private suspend fun welcomed(connection: VestaConnection, socketIndex: Int = 0, vararg channels: String): FakeSocket {
        connection.connect()
        val socket: FakeSocket = factory.socket(socketIndex)
        socket.open()
        waitUntil(what = "HELLO") { socket.sentOfType("HELLO").isNotEmpty() }
        socket.receive(welcome(*channels.ifEmpty { arrayOf("app/chat") }))
        waitUntil(what = "connected") { connection.isConnected }
        return socket
    }

    @Test
    fun constructor_withoutRelaySourceOrClientId_throws() {
        assertThrows(IllegalArgumentException::class.java) { VestaConnection(VestaConnectionOptions(channels = emptyList(), clientId = "c")) }
        assertThrows(IllegalArgumentException::class.java) {
            VestaConnection(VestaConnectionOptions(channels = emptyList(), serverUrl = "wss://x/ws"))
        }
    }

    @Test
    fun connect_withIdentity_sendsHelloAndAnswersChallengeWithValidProof() = runBlocking {
        val connection: VestaConnection = connection(identity)
        connection.connect()
        val socket: FakeSocket = factory.socket()
        socket.open()
        waitUntil { socket.sent.isNotEmpty() }
        val hello: JsonObject = socket.sent[0]
        assertEquals("HELLO", hello.getValue("type").jsonPrimitive.content)
        assertEquals(identity.clientId, hello.getValue("clientId").jsonPrimitive.content)
        assertEquals(identity.publicKeyB64, hello.getValue("publicKey").jsonPrimitive.content)
        assertEquals("true", hello.getValue("proofSupported").jsonPrimitive.content)

        socket.receive("""{"type":"CHALLENGE","nonce":"abc123"}""")
        waitUntil { socket.sentOfType("PROVE").isNotEmpty() }
        val signature: ByteArray = Base64Url.decode(socket.sentOfType("PROVE")[0].getValue("signature").jsonPrimitive.content)
        assertTrue(Signing.verify(signature, Signing.buildHelloProofInput("abc123", identity.clientId), identity.publicKey))
    }

    @Test
    fun connect_withoutIdentity_doesNotAdvertiseProof() = runBlocking {
        val connection: VestaConnection = connection()
        val socket: FakeSocket = welcomed(connection)
        assertFalse(socket.sent[0].containsKey("proofSupported"))
        socket.receive("""{"type":"CHALLENGE","nonce":"x"}""")
        kotlinx.coroutines.delay(50)
        assertEquals(1, socket.sent.size)
    }

    @Test
    fun welcome_setsStateServerIdAndFeatures() = runBlocking {
        val connection: VestaConnection = connection()
        connection.connect()
        val socket: FakeSocket = factory.socket()
        socket.open()
        waitUntil { socket.sent.isNotEmpty() }
        socket.receive(welcome("app/chat", features = listOf(RelayFeatures.ENCRYPTED_CHANNELS)))
        waitUntil { connection.isConnected }
        assertEquals("relay-1", connection.serverId)
        assertTrue(connection.supportsFeature(RelayFeatures.ENCRYPTED_CHANNELS))
        assertEquals(ConnectionState.CONNECTED, connection.state.value)
    }

    @Test
    fun reconnectHello_afterEvents_carriesLastSequencesForCatchUp() = runBlocking {
        val connection: VestaConnection = connection(autoReconnect = true, lastSequences = mapOf("app/chat" to 2L))
        val first: FakeSocket = welcomed(connection)
        assertEquals("2", first.sent[0].getValue("lastSequences").jsonObject.getValue("app/chat").jsonPrimitive.content)
        val event: VestaEvent = createEvent("app/chat", identity, "t", JsonPrimitive("x"))
        val message: String = """{"type":"EVENT","channelId":"app/chat","event":${Protocol.eventToJson(event)},"sequence":7,"receivedAt":"2026-01-01T00:00:00Z"}"""
        first.receive(message)
        kotlinx.coroutines.delay(50)
        first.fail("network dropped")
        val second: FakeSocket = factory.socket(1)
        second.open()
        waitUntil { second.sent.isNotEmpty() }
        val position: JsonObject = second.sent[0].getValue("positions").jsonObject.getValue("scripted").jsonObject
        assertEquals("7", position.getValue("app/chat").jsonPrimitive.content)
    }

    @Test
    fun hello_announcesTheProtocolVersionAndTheClientSoftware() = runBlocking {
        val hello: JsonObject = welcomed(connection()).sent[0]
        assertEquals("1", hello.getValue("protocolVersion").jsonPrimitive.content)
        assertTrue(hello.getValue("client").jsonPrimitive.content.matches(Regex("""vesta-android/\d+\.\d+\.\d+""")))
    }

    @Test
    fun welcome_fromAnOlderRelay_failsTheAttemptWithTheReason() = runBlocking {
        val connection: VestaConnection = connection()
        val failed = async { connection.relayAttemptFailed.first() }
        kotlinx.coroutines.delay(20)
        connection.connect()
        val socket: FakeSocket = factory.socket()
        socket.open()
        waitUntil { socket.sent.isNotEmpty() }
        socket.receive("""{"type":"WELCOME","serverId":"old","channels":[]}""")
        val reason: String = withTimeout(5_000) { failed.await() }.reason
        assertTrue(reason, reason.startsWith("PROTOCOL_VERSION_MISMATCH: ") && reason.endsWith("Upgrade the relay."))
        assertFalse(connection.isConnected)
        assertEquals(1000, socket.closedWith)
    }

    @Test
    fun welcome_fromANewerRelay_connects() = runBlocking {
        val connection: VestaConnection = connection()
        connection.connect()
        val socket: FakeSocket = factory.socket()
        socket.open()
        waitUntil { socket.sent.isNotEmpty() }
        socket.receive(welcome("app/chat").replace("\"protocolVersion\":1", "\"protocolVersion\":99"))
        waitUntil(what = "connected") { connection.isConnected }
    }

    @Test
    fun events_flow_deliversEventsAfterCollectionStarts() = runBlocking {
        val connection: VestaConnection = connection()
        val socket: FakeSocket = welcomed(connection)
        val received = async { connection.events.first() }
        kotlinx.coroutines.delay(50)
        val event: VestaEvent = createEvent("app/chat", identity, "t", JsonPrimitive("hello"))
        socket.receive("""{"type":"EVENT","channelId":"app/chat","event":${Protocol.eventToJson(event)},"sequence":1,"receivedAt":"2026-01-01T00:00:00Z"}""")
        val message: EventMessage = withTimeout(5_000) { received.await() }
        assertEquals(event, message.event)
        assertEquals(1L, message.sequence)
    }

    @Test
    fun publish_disconnectedWithoutStore_throwsNotConnected() = runBlocking<Unit> {
        val connection: VestaConnection = connection()
        val event: VestaEvent = createEvent("app/chat", identity, "t")
        try {
            connection.publish(event)
            throw AssertionError("expected VestaNotConnectedException")
        } catch (_: VestaNotConnectedException) {
        }
    }

    @Test
    fun publish_offlineWithStore_isFlushedOnWelcomeAndRemovedOnAck() = runBlocking {
        val store = InMemoryClientEventStore()
        val connection: VestaConnection = connection(localStore = store)
        val event: VestaEvent = createEvent("app/chat", identity, "t", JsonPrimitive("offline"))
        connection.publish(event)
        assertEquals(listOf(event.id), store.getPendingOutbox().map { it.event.id })

        val socket: FakeSocket = welcomed(connection)
        waitUntil(what = "PUBLISH") { socket.sentOfType("PUBLISH").isNotEmpty() }
        assertEquals(event.id, socket.sentOfType("PUBLISH")[0].getValue("event").jsonObject.getValue("id").jsonPrimitive.content)

        socket.receive("""{"type":"ACK","channelId":"app/chat","eventId":"${event.id}","sequence":9}""")
        waitUntil(what = "outbox drained") { runBlocking { store.getPendingOutbox().isEmpty() } }
        assertEquals(9L, store.getLatestSequence("app/chat"))
    }

    @Test
    fun error_eventFatal_deadLettersOutboxEntryAndRaisesLimit() = runBlocking {
        val store = InMemoryClientEventStore()
        val connection: VestaConnection = connection(localStore = store)
        val event: VestaEvent = createEvent("app/chat", identity, "t")
        store.enqueueOutbox(event)
        val socket: FakeSocket = welcomed(connection)
        waitUntil { socket.sentOfType("PUBLISH").isNotEmpty() }

        val limit = async { connection.limits.first() }
        kotlinx.coroutines.delay(50)
        socket.receive("""{"type":"ERROR","code":"QUOTA_EXCEEDED","message":"full","eventId":"${event.id}","channelId":"app/chat"}""")
        val notice: VestaLimitNotice = withTimeout(5_000) { limit.await() }
        assertEquals("QUOTA_EXCEEDED", notice.code)
        assertFalse(notice.isTransient)
        waitUntil(what = "dead letter") { runBlocking { store.getPendingOutbox().isEmpty() } }
    }

    @Test
    fun controlAck_isRaisedOnAcksFlow() = runBlocking {
        val connection: VestaConnection = connection()
        val socket: FakeSocket = welcomed(connection)
        val ack = async { connection.acks.first() }
        kotlinx.coroutines.delay(50)
        socket.receive("""{"type":"ACK","channelId":"app/chat","eventId":"00000000-0000-0000-0000-000000000000","sequence":0}""")
        assertTrue(withTimeout(5_000) { ack.await() }.isControl)
    }

    @Test
    fun fetchAll_pagesUntilAnEmptyPage() = runBlocking {
        val connection: VestaConnection = connection()
        val socket: FakeSocket = welcomed(connection)
        val events: List<VestaEvent> = (1..3).map { createEvent("app/chat", identity, "t", JsonPrimitive(it)) }
        fun batch(vararg items: Pair<VestaEvent, Long>): String =
            """{"type":"EVENTS_BATCH","channelId":"app/chat","events":[${items.joinToString(",") { Protocol.sequencedToJson(SequencedEvent(it.first, it.second, "2026-01-01T00:00:00Z")).toString() }}]}"""

        val all = async { connection.fetchAll("app/chat", pageSize = 2) }
        waitUntil { socket.sentOfType("FETCH").size == 1 }
        assertEquals("0", socket.sentOfType("FETCH")[0].getValue("fromSequence").jsonPrimitive.content)
        assertEquals("2", socket.sentOfType("FETCH")[0].getValue("limit").jsonPrimitive.content)
        socket.receive(batch(events[0] to 1L, events[1] to 2L))
        waitUntil { socket.sentOfType("FETCH").size == 2 }
        assertEquals("3", socket.sentOfType("FETCH")[1].getValue("fromSequence").jsonPrimitive.content)
        socket.receive(batch(events[2] to 3L))
        waitUntil { socket.sentOfType("FETCH").size == 3 }
        socket.receive(batch())
        assertEquals(listOf(1L, 2L, 3L), withTimeout(5_000) { all.await() }.map { it.sequence })
    }

    @Test
    fun fetchAll_relayErrorForChannel_throwsRelayException() = runBlocking<Unit> {
        val connection: VestaConnection = connection()
        val socket: FakeSocket = welcomed(connection)
        val all = async { runCatching { connection.fetchAll("app/chat") } }
        waitUntil { socket.sentOfType("FETCH").isNotEmpty() }
        socket.receive("""{"type":"ERROR","code":"ACCESS_DENIED","message":"no","channelId":"app/chat"}""")
        val error: Throwable? = withTimeout(5_000) { all.await() }.exceptionOrNull()
        assertTrue(error is VestaRelayException)
        assertEquals("ACCESS_DENIED", (error as VestaRelayException).error.code)
    }

    @Test
    fun createChannel_encryptedWithoutRelayFeature_throws() = runBlocking<Unit> {
        val connection: VestaConnection = connection()
        welcomed(connection)
        assertThrows(VestaException::class.java) { connection.createChannel("app/secret", encrypted = true) }
    }

    @Test
    fun failure_withTwoRelays_failsOverToTheNextCandidate() = runBlocking {
        val connection: VestaConnection = connection(relays = listOf("wss://one/ws", "wss://two/ws"), autoReconnect = true)
        val failed = async { connection.relayAttemptFailed.first() }
        kotlinx.coroutines.delay(20)
        connection.connect()
        val first: FakeSocket = factory.socket(0)
        assertEquals("wss://one/ws", first.url)
        first.fail("connection refused")
        assertEquals("connection refused", withTimeout(5_000) { failed.await() }.reason)
        assertEquals("wss://two/ws", factory.socket(1).url)
    }

    @Test
    fun failures_acrossAllPasses_raiseRelaysExhaustedOnce() = runBlocking {
        val connection: VestaConnection = connection(relays = listOf("wss://one/ws"), autoReconnect = true, relayExhaustionPasses = 2)
        val info = async { connection.relaysExhausted.first() }
        kotlinx.coroutines.delay(20)
        connection.connect()
        for (index: Int in 0..1) factory.socket(index).fail("down")
        val result: RelaysExhaustedInfo = withTimeout(5_000) { info.await() }
        assertEquals(2, result.passes)
        assertEquals("down", result.attempts.single().reason)
    }

    @Test
    fun disconnect_withAutoReconnect_doesNotReconnect() = runBlocking {
        val connection: VestaConnection = connection(autoReconnect = true)
        val socket: FakeSocket = welcomed(connection)
        connection.disconnect()
        assertEquals(1000, socket.closedWith)
        kotlinx.coroutines.delay(150)
        assertEquals(1, factory.sockets.size)
        assertFalse(connection.isConnected)
    }

    @Test
    fun adoptRelay_toRelayWithAppNamespace_remapsChannelsAndKeepsOverrideOnSuccess() = runBlocking {
        val config = VestaAppConfig("myapp", identity.publicKeyB64, listOf("wss://one/ws"))
        val directory: RelayDirectory = RelayDirectory.createDefault(config)
        val connection = VestaConnection(
            VestaConnectionOptions(
                channels = listOf("myapp/chat"),
                identity = identity,
                relayDirectory = directory,
                socketFactory = factory,
                autoReconnect = false,
            ),
        ).also { connections += it }
        welcomed(connection, 0, "myapp/chat")

        val adopted = async { connection.adoptRelay(RelayOverride("wss://two/ws", appId = "theirapp")) }
        val socket: FakeSocket = factory.socket(1)
        assertEquals("wss://two/ws", socket.url)
        socket.open()
        waitUntil { socket.sent.isNotEmpty() }
        assertEquals("theirapp/chat", socket.sent[0].getValue("channels").jsonArray[0].jsonPrimitive.content)
        socket.receive(welcome("theirapp/chat"))

        val result: RelayAdoptResult = withTimeout(10_000) { adopted.await() }
        assertTrue(result.failureReason, result.connected)
        assertEquals("wss://two/ws", directory.activeOverride?.relay)
        assertNull(result.failureReason)
    }

    @Test
    fun adoptRelay_unreachable_restoresPreviousOverrideState() = runBlocking {
        val config = VestaAppConfig("myapp", identity.publicKeyB64, listOf("wss://one/ws"))
        val directory: RelayDirectory = RelayDirectory.createDefault(config)
        val connection = VestaConnection(
            VestaConnectionOptions(channels = listOf("myapp/chat"), identity = identity, relayDirectory = directory, socketFactory = factory, autoReconnect = false),
        ).also { connections += it }
        welcomed(connection, 0, "myapp/chat")

        val adopted = async { connection.adoptRelay(RelayOverride("wss://two/ws")) }
        factory.socket(1).fail("refused")
        val result: RelayAdoptResult = withTimeout(10_000) { adopted.await() }
        assertFalse(result.connected)
        assertEquals("refused", result.failureReason)
        assertNull(directory.activeOverride)
    }

    @Test
    fun publishRelayManifest_twice_raisesTheVersionAndMovesThisClientToo() = runBlocking {
        val connection = VestaConnection(
            VestaConnectionOptions(
                channels = listOf("app/chat"),
                appConfig = VestaAppConfig("app", identity.publicKeyB64, listOf("wss://one.example/ws")),
                identity = identity,
                socketFactory = factory,
                localStore = InMemoryClientEventStore(),
            ),
        ).also { connections += it }

        connection.publishRelayManifest(listOf("wss://first.example/ws"))
        val second: RelayManifest = connection.publishRelayManifest(listOf("wss://second.example/ws"))

        assertEquals(2, second.version)
        assertEquals("wss://second.example/ws", connection.relays[0])
    }
}
