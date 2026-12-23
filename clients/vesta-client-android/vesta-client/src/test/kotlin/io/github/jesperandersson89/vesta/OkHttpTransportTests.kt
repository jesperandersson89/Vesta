package io.github.jesperandersson89.vesta

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Drives the real OkHttp transport against a scripted WebSocket relay. */
class OkHttpTransportTests {
    private val server = MockWebServer()
    private val identity: VestaIdentity = VestaIdentity.generate()
    private val received: java.util.concurrent.LinkedBlockingQueue<String> = java.util.concurrent.LinkedBlockingQueue()

    @Before
    fun setUp() {
        server.enqueue(
            MockResponse.Builder().webSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        received.add(text)
                        when (Json.parseToJsonElement(text).jsonObject.getValue("type").jsonPrimitive.content) {
                            "HELLO" -> webSocket.send("""{"type":"CHALLENGE","nonce":"n0nce"}""")
                            "PROVE" -> webSocket.send("""{"type":"WELCOME","protocolVersion":1,"epoch":"scripted","latestSequences":{},"privateChannels":[],"serverId":"mock","channels":["app/chat"],"features":["encrypted-channels"]}""")
                            "PUBLISH" -> {
                                val event: JsonPrimitive = Json.parseToJsonElement(text).jsonObject.getValue("event").jsonObject.getValue("id").jsonPrimitive
                                webSocket.send("""{"type":"ACK","channelId":"app/chat","eventId":"${event.content}","sequence":1}""")
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {}
                },
            ).build(),
        )
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun connect_overRealWebSocket_provesKeyThenPublishesAndGetsAck() = runBlocking {
        val connection = VestaConnection(
            VestaConnectionOptions(channels = listOf("app/chat"), serverUrl = server.url("/ws").toString(), identity = identity, autoReconnect = false),
        )
        try {
            val welcome = async(start = CoroutineStart.UNDISPATCHED) { connection.connected.first() }
            yield() // The flow registers its listener in a coroutine of its own.
            connection.connect()
            assertEquals("mock", withTimeout(10_000) { welcome.await() }.serverId)
            assertTrue(connection.supportsFeature(RelayFeatures.ENCRYPTED_CHANNELS))

            val ack = async(start = CoroutineStart.UNDISPATCHED) { connection.acks.first() }
            yield() // The flow registers its listener in a coroutine of its own.
            kotlinx.coroutines.delay(100) // let the flow register its listener before the ACK can race it
            val event: VestaEvent = createEvent("app/chat", identity, "t", JsonPrimitive("over the wire"))
            connection.publish(event)
            assertEquals(event.id, withTimeout(10_000) { ack.await() }.eventId)

            val frames: List<String> = generateSequence { received.poll(1, java.util.concurrent.TimeUnit.SECONDS) }.toList()
            val prove: String = frames.first { it.contains("\"PROVE\"") }
            val signature: ByteArray = Base64Url.decode(Json.parseToJsonElement(prove).jsonObject.getValue("signature").jsonPrimitive.content)
            assertTrue(Signing.verify(signature, Signing.buildHelloProofInput("n0nce", identity.clientId), identity.publicKey))
        } finally {
            connection.dispose()
        }
    }

    @Test
    fun connect_toClosedPort_reportsAttemptFailure() = runBlocking {
        val url = "ws://127.0.0.1:1/ws"
        val connection = VestaConnection(
            VestaConnectionOptions(channels = emptyList(), serverUrl = url, clientId = "c", autoReconnect = false),
        )
        try {
            val failed = async(start = CoroutineStart.UNDISPATCHED) { connection.relayAttemptFailed.first() }
            yield() // The flow registers its listener in a coroutine of its own.
            connection.connect()
            assertTrue(withTimeout(10_000) { failed.await() }.reason.isNotEmpty())
        } finally {
            connection.dispose()
        }
    }
}
