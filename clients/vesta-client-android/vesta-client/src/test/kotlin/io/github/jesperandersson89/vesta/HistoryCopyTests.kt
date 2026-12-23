package io.github.jesperandersson89.vesta

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

private const val ONE: String = "wss://one/ws"
private const val TWO: String = "wss://two/ws"

/** Clients bringing their own events along to another relay ([VestaAppConfig.historyCopy]). Mirrors `HistoryCopyTests.cs`. */
class HistoryCopyTests {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val relays: MutableMap<String, NumberingRelay> =
        mutableMapOf(ONE to NumberingRelay("e1", executor), TWO to NumberingRelay("e2", executor))
    private val one: NumberingRelay get() = relays.getValue(ONE)
    private val two: NumberingRelay get() = relays.getValue(TWO)
    private val connections: MutableList<VestaConnection> = ArrayList()
    private val replies: MutableList<String> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        historyCopyIntervalMs = 0
        historyCopyRetryMs = 1
    }

    @After
    fun tearDown() {
        connections.forEach { it.dispose() }
        scope.cancel()
        executor.shutdownNow()
        historyCopyIntervalMs = 200
        historyCopyRetryMs = 5_000
    }

    private suspend fun connect(
        store: ClientEventStore,
        mode: HistoryCopy = HistoryCopy.OWN_EVENTS,
        first: String = ONE,
        filter: ((VestaEvent) -> Boolean)? = null,
    ): VestaConnection {
        val config = VestaAppConfig("move", "unused", listOf(ONE, TWO), historyCopy = mode, historyCopyFilter = filter)
        val connection = VestaConnection(
            VestaConnectionOptions(
                channels = listOf(CHANNEL),
                relays = listOf(first) + listOf(ONE, TWO).filter { it != first },
                clientId = "app",
                autoReconnect = false,
                localStore = store,
                relayDirectory = RelayDirectory(config, InMemoryRelayOverrideStore()),
                socketFactory = object : VestaSocketFactory {
                    override fun create(url: String, listener: VestaSocketListener): VestaSocket = relays.getValue(url).open(listener)
                },
            ),
        )
        connections += connection
        scope.launch { connection.acks.collect { replies += it.eventId } }
        scope.launch { connection.errors.collect { replies += it.code } }
        delay(50)
        connection.connect()
        waitUntil(what = "connected") { connection.isConnected }
        return connection
    }

    private suspend fun publish(connection: VestaConnection, vararg events: VestaEvent) {
        for (event: VestaEvent in events) {
            connection.publish(event)
            waitUntil(what = "ACK for ${event.id}") { event.id in replies }
        }
        delay(50)
    }

    private suspend fun move(connection: VestaConnection, relay: String) {
        connection.switchRelay(relay)
        delay(250)
    }

    @Test
    fun ownEvents_movedToAnotherRelay_areCopiedOnceAndSilently() = runBlocking {
        one.append(event("theirs").copy(clientId = "someone-else"))
        val store = InMemoryClientEventStore()
        val connection: VestaConnection = connect(store)
        publish(connection, event("mine1"), event("mine2"))
        replies.clear()

        move(connection, TWO)
        assertEquals(listOf("mine1", "mine2"), two.ids)
        move(connection, ONE)
        move(connection, TWO)

        assertEquals(listOf("mine1", "mine2"), two.ids)
        assertEquals(listOf("theirs", "mine1", "mine2"), one.ids)
        assertEquals(emptyList<String>(), replies)
        assertEquals(listOf("theirs", "mine1", "mine2"), store.getEvents(CHANNEL, 0).map { it.event.id })
    }

    @Test
    fun historyCopy_whenTheAppOrTheRelayDeclines_copiesNothing() = runBlocking {
        val byApp: VestaConnection = connect(InMemoryClientEventStore(), HistoryCopy.OFF)
        publish(byApp, event("a"))
        move(byApp, TWO)
        two.features = emptyList()
        val byRelay: VestaConnection = connect(InMemoryClientEventStore())
        publish(byRelay, event("b"))
        move(byRelay, TWO)
        assertEquals(emptyList<String>(), two.ids)
    }

    @Test
    fun ownEvents_expiringReplacedAndFiltered_stayBehind() = runBlocking {
        val connection: VestaConnection = connect(InMemoryClientEventStore(), filter = { it.id != "secret" })
        publish(
            connection,
            event("status1").copy(eventType = "status", replace = true),
            event("secret"),
            event("status2").copy(eventType = "status", replace = true),
            event("typing").copy(metadata = JsonObject(mapOf("ttlSeconds" to JsonPrimitive(60)))),
            event("kept"),
        )
        move(connection, TWO)
        assertEquals(listOf("status2", "kept"), two.ids)
        assertFalse(two.log.first().event.replace)
    }

    @Test
    fun ownEvents_privateChannel_waitUntilItIsPrivateThereToo() = runBlocking {
        one.private = true
        val connection: VestaConnection = connect(InMemoryClientEventStore())
        publish(connection, event("confidential"))
        move(connection, TWO)
        assertEquals(emptyList<String>(), two.ids)

        two.private = true
        move(connection, TWO)
        assertEquals(listOf("confidential"), two.ids)
    }

    @Test
    fun ownEvents_refused_retryRateLimitsSkipOversizedOnesAndResumeAfterAFullStop() = runBlocking {
        val limited = AtomicInteger(2)
        two.refuse = {
            when {
                it.id == "big" -> "QUOTA_EXCEEDED"
                it.id == "b" && limited.getAndDecrement() > 0 -> "RATE_LIMITED"
                else -> null
            }
        }
        val store = InMemoryClientEventStore()
        val connection: VestaConnection = connect(store)
        publish(connection, event("a"), event("big"), event("b"), event("c"), event("d"))
        replies.clear()
        move(connection, TWO)
        assertEquals(listOf("a", "b", "c", "d"), two.ids)

        val full = NumberingRelay("e3", executor)
        relays[ONE] = full
        full.refuse = { if (it.id == "a") null else "QUOTA_EXCEEDED" }
        move(connection, ONE)
        assertEquals(listOf("a"), full.ids)
        assertEquals(emptyList<String>(), replies)
        connection.dispose()

        full.refuse = { null }
        connect(store)
        waitUntil(what = "resumed copy") { full.ids.size == 5 }
        assertEquals(listOf("a", "big", "b", "c", "d"), full.ids)
    }
}
