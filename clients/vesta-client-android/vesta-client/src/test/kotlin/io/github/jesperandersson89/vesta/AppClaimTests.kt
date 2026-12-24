package io.github.jesperandersson89.vesta

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A client only joins relays that host its app, and nothing written meanwhile is lost. Mirrors `AppClaimMoveTests.cs`. */
class AppClaimTests {
    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val owner: VestaIdentity = VestaIdentity.fromPrivateKey(ByteArray(32))
    private val config = VestaAppConfig("todo", owner.publicKeyB64, listOf("wss://one/ws", "wss://two/ws"))
    private val sockets = FakeSocketFactory()
    private val store = InMemoryClientEventStore()
    private val connections: MutableList<VestaConnection> = ArrayList()

    @After
    fun tearDown() = connections.forEach { it.dispose() }

    private fun connect(appConfig: VestaAppConfig = config): VestaConnection = VestaConnection(
        VestaConnectionOptions(
            channels = listOf(CHANNEL),
            appConfig = appConfig,
            clientId = "app",
            relayStateDirectory = File(folder.root, "relays"),
            localStore = store,
            socketFactory = sockets,
            initialReconnectDelayMs = 1,
        ),
    ).also {
        connections += it
        it.connect()
    }

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content

    @Test
    fun helloAndRegisterApp_nameTheAppByItsFingerprint() = runBlocking {
        val shared = "ocY-ai3Vs0FkgrL_yxRv8q" // the vector every SDK checks
        for ((index: Int, case: Pair<VestaAppConfig, String>) in listOf(config to shared, config.copy(fingerprint = "of-the-old-key") to "of-the-old-key").withIndex()) {
            val connection: VestaConnection = connect(case.first)
            val socket: FakeSocket = sockets.socket(index)
            socket.open()
            waitUntil(what = "HELLO") { socket.sentOfType("HELLO").size == 1 }
            val app: JsonObject = socket.sentOfType("HELLO").single().getValue("app").jsonObject
            assertEquals("todo" to case.second, app.text("id") to app.text("fingerprint"))

            connection.registerApp("todo")
            connection.registerApp("another-app")
            waitUntil(what = "registrations") { socket.sentOfType("REGISTER_APP").size == 2 }
            assertEquals(
                listOf("todo" to case.second, "another-app" to null),
                socket.sentOfType("REGISTER_APP").map { it.text("appId") to it.text("fingerprint") },
            )
        }
    }

    @Test
    fun connect_skipsARelayWithANamesake_andSendsOfflineEventsToTheRightOne() = runBlocking {
        store.enqueueOutbox(event("offline"))
        connect()
        val namesake: FakeSocket = sockets.socket(0)
        namesake.open()
        waitUntil(what = "HELLO") { namesake.sentOfType("HELLO").size == 1 }
        namesake.receive("""{"type":"ERROR","code":"APP_MISMATCH","message":"not here"}""")
        namesake.fail("App not accepted")

        val right: FakeSocket = sockets.socket(1)
        right.open()
        waitUntil(what = "HELLO") { right.sentOfType("HELLO").size == 1 }
        right.receive(welcome(CHANNEL))
        waitUntil(what = "the offline event") { right.sentOfType("PUBLISH").size == 1 }

        assertEquals("wss://two/ws", right.url)
        assertEquals(emptyList<JsonObject>(), namesake.sentOfType("PUBLISH"))
    }

    @Test
    fun refusalThatNamesOnlyTheChannel_putsItsUnconfirmedEventsBack() = runBlocking {
        val connection: VestaConnection = connect()
        val socket: FakeSocket = sockets.socket(0)
        socket.open()
        waitUntil(what = "HELLO") { socket.sentOfType("HELLO").size == 1 }
        socket.receive(welcome(CHANNEL))
        waitUntil(what = "connection") { connection.isConnected }
        connection.publish(event("refused"))
        connection.publish(event("elsewhere").copy(channelId = "todo/other"))
        waitUntil(what = "publishes") { socket.sentOfType("PUBLISH").size == 2 }

        socket.receive("""{"type":"ERROR","code":"UNKNOWN_APP","message":"gone","channelId":"$CHANNEL"}""")

        waitUntil(what = "the held event") { runBlocking { store.getPendingOutbox() }.isNotEmpty() }
        assertEquals(listOf("refused"), store.getPendingOutbox().map { it.event.id })
    }
}
