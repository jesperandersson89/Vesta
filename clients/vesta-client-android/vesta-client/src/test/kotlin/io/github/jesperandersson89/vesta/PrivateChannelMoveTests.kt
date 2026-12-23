package io.github.jesperandersson89.vesta

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

private const val ONE: String = "wss://one/ws"
private const val TWO: String = "wss://two/ws"
private const val HELD: String = VestaErrorCodes.CHANNEL_NOT_PRIVATE

/**
 * A private channel does not exist on the next relay, where the first publish would create it as public.
 * Mirrors `PrivateChannelMoveTests.cs`.
 */
class PrivateChannelMoveTests {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val one = NumberingRelay("e1", executor).apply { private = true }
    private val two = NumberingRelay("e2", executor)
    private val store = InMemoryClientEventStore()
    private val connections: MutableList<VestaConnection> = ArrayList()
    private val errors: MutableList<String> = CopyOnWriteArrayList()

    @After
    fun tearDown() {
        connections.forEach { it.dispose() }
        scope.cancel()
        executor.shutdownNow()
    }

    private suspend fun connect(first: String, localStore: ClientEventStore?): VestaConnection {
        val connection = VestaConnection(
            VestaConnectionOptions(
                channels = listOf(CHANNEL),
                relays = listOf(first) + listOf(ONE, TWO).filter { it != first },
                clientId = "app",
                autoReconnect = false,
                localStore = localStore,
                socketFactory = object : VestaSocketFactory {
                    override fun create(url: String, listener: VestaSocketListener): VestaSocket = (if (url == ONE) one else two).open(listener)
                },
            ),
        )
        connections += connection
        scope.launch { connection.errors.collect { errors += it.code } }
        delay(50)
        connection.connect()
        delay(150)
        return connection
    }

    private suspend fun moved(localStore: ClientEventStore?): VestaConnection = connect(ONE, localStore).also {
        it.switchRelay(TWO)
        delay(150)
    }

    @Test
    fun publish_afterAMove_isHeldUntilTheChannelIsPrivateThere() = runBlocking {
        val connection: VestaConnection = moved(store)
        connection.publish(event("held1"))
        connection.publish(event("held2"))
        waitUntil(what = "refusals") { errors.size == 2 }
        assertEquals(emptyList<String>(), two.ids)

        connection.createChannel(CHANNEL)
        waitUntil(what = "held events") { two.ids.size == 2 }
        delay(50)
        assertEquals(listOf("held1", "held2"), two.ids)
        assertEquals(emptyList<OutboxEntry>(), store.getPendingOutbox())
    }

    @Test
    fun publish_offlineBeforeAMoveAndRestart_staysInTheOutboxWithOneNotice() = runBlocking {
        val before: VestaConnection = connect(ONE, store)
        before.disconnect()
        before.publish(event("offline1"))
        before.publish(event("offline2"))
        before.dispose()

        connect(TWO, store)
        assertEquals(emptyList<String>(), two.ids)
        assertEquals(listOf(HELD), errors)
        assertEquals(2, store.getPendingOutbox().size)
    }

    @Test
    fun publish_toARelayThatCannotCheck_isHeldLocally() = runBlocking {
        two.features = emptyList()
        val connection: VestaConnection = moved(store)
        connection.publish(event("confidential"))
        connection.publish(event("typing").copy(volatile = true))
        delay(50)
        assertEquals(emptyList<String>(), two.ids)
        assertEquals(listOf(HELD, HELD), errors)
        assertEquals(listOf("confidential"), store.getPendingOutbox().map { it.event.id })

        val storeless: VestaConnection = moved(null)
        assertThrows(VestaException::class.java) { runBlocking { storeless.publish(event("confidential")) } }
        Unit
    }

    @Test
    fun allowPublicChannel_sendsWhatWasHeldAndStopsHolding() = runBlocking {
        val connection: VestaConnection = moved(store)
        connection.publish(event("held"))
        waitUntil(what = "refusal") { errors.size == 1 }
        connection.allowPublicChannel(CHANNEL)
        connection.publish(event("open"))
        waitUntil(what = "both events") { two.ids.size == 2 }
        assertEquals(listOf("held", "open"), two.ids)
    }
}
