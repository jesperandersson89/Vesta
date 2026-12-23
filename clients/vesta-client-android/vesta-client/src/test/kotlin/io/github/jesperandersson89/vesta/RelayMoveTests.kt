package io.github.jesperandersson89.vesta

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

private const val CHANNEL: String = "move/log"

private fun event(name: String): VestaEvent = VestaEvent(name, CHANNEL, "2026-01-01T00:00:00Z", "app", "test.evt", JsonPrimitive(name))

/** Clients moving between relays that each number their channels from 1. Mirrors `RelayMoveTests.cs`. */
class RelayMoveTests {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val one = NumberingRelay("e1")
    private val two = NumberingRelay("e2")
    private val connections: MutableList<VestaConnection> = ArrayList()

    @After
    fun tearDown() {
        connections.forEach { it.dispose() }
        executor.shutdownNow()
    }

    /** Numbers and catches up like the real relay (`ProtocolHandler.CompleteHelloAsync`). */
    private inner class NumberingRelay(private val epoch: String) {
        private val log: MutableList<SequencedEvent> = CopyOnWriteArrayList()

        fun append(event: VestaEvent): Long {
            log += SequencedEvent(event, log.size + 1L, "2026-01-01T00:00:00Z")
            return log.size.toLong()
        }

        fun appendMany(prefix: String, count: Int) = (1..count).forEach { append(event("$prefix$it")) }

        fun open(listener: VestaSocketListener): VestaSocket {
            executor.execute {
                Thread.sleep(20)
                listener.onOpen()
            }
            return object : VestaSocket {
                override fun send(text: String): Boolean {
                    executor.execute { handle(Json.parseToJsonElement(text).jsonObject, listener) }
                    return true
                }

                override fun close(code: Int, reason: String) = Unit
            }
        }

        private fun handle(message: JsonObject, listener: VestaSocketListener) {
            fun reply(type: String, vararg fields: Pair<String, JsonElement>) =
                listener.onMessage(JsonObject(mapOf("type" to JsonPrimitive(type)) + fields).toString())

            when (message.getValue("type").jsonPrimitive.content) {
                "HELLO" -> {
                    reply(
                        "WELCOME",
                        "serverId" to JsonPrimitive("fake"),
                        "channels" to message.getValue("channels"),
                        "epoch" to JsonPrimitive(epoch),
                        "latestSequences" to JsonObject(mapOf(CHANNEL to JsonPrimitive(log.size))),
                    )
                    val known: JsonObject? = message["positions"]?.jsonObject?.get(epoch)?.jsonObject
                    val seen: Long = (known ?: message.getValue("lastSequences").jsonObject).getValue(CHANNEL).jsonPrimitive.long
                    val missed: List<SequencedEvent> = log.drop(if (seen > log.size) 0 else seen.toInt())
                    if (missed.isNotEmpty()) {
                        reply("EVENTS_BATCH", "channelId" to JsonPrimitive(CHANNEL), "events" to JsonArray(missed.map { Protocol.sequencedToJson(it) }))
                    }
                }
                "PUBLISH" -> {
                    val published: VestaEvent = Protocol.eventFromJson(message.getValue("event").jsonObject)
                    reply("ACK", "channelId" to JsonPrimitive(CHANNEL), "eventId" to JsonPrimitive(published.id), "sequence" to JsonPrimitive(append(published)))
                }
            }
        }
    }

    private fun connect(first: String, second: String, store: ClientEventStore, lastSequence: Long = 0): VestaConnection {
        val relays: Map<String, NumberingRelay> = mapOf("wss://one/ws" to one, "wss://two/ws" to two)
        return VestaConnection(
            VestaConnectionOptions(
                channels = listOf(CHANNEL),
                relays = listOf(first, second),
                clientId = "app",
                autoReconnect = false,
                localStore = store,
                lastSequences = mapOf(CHANNEL to lastSequence),
                socketFactory = object : VestaSocketFactory {
                    override fun create(url: String, listener: VestaSocketListener): VestaSocket = relays.getValue(url).open(listener)
                },
            ),
        ).also {
            connections += it
            it.connect()
        }
    }

    private suspend fun stored(store: ClientEventStore, count: Int): List<String> {
        repeat(500) {
            if (store.getEvents(CHANNEL, 0, 1000).size >= count) return@repeat
            delay(10)
        }
        return store.getEvents(CHANNEL, 0, 1000).map { it.event.id }.also { assertEquals(count, it.size) }
    }

    @Test
    fun switchRelay_toAnEmptyRelayAndBack_storesEveryEventOnceInArrivalOrder() = runBlocking {
        one.appendMany("old", 100)
        val store = InMemoryClientEventStore()
        val connection: VestaConnection = connect("wss://one/ws", "wss://two/ws", store)
        stored(store, 100)

        two.appendMany("new", 5)
        connection.switchRelay("wss://two/ws")
        stored(store, 105)
        connection.publish(event("mine"))
        stored(store, 106)

        one.appendMany("missed", 2)
        connection.switchRelay("wss://one/ws")
        val ids: List<String> = stored(store, 108)

        assertEquals(listOf("new5", "mine", "missed1", "missed2"), ids.takeLast(4))
        assertEquals((1L..108L).toList(), store.getEvents(CHANNEL, 0, 1000).map { it.sequence })
    }

    @Test
    fun connect_afterAnAppRestart_asksEachRelayOnlyForWhatItMissedThere() = runBlocking {
        one.appendMany("old", 10)
        two.appendMany("new", 5)
        val store = InMemoryClientEventStore()
        val before: VestaConnection = connect("wss://two/ws", "wss://one/ws", store)
        stored(store, 5)
        before.switchRelay("wss://one/ws")
        stored(store, 15)
        before.dispose()

        two.appendMany("missed", 8)
        connect("wss://two/ws", "wss://one/ws", store, lastSequence = store.getLatestSequence(CHANNEL))

        assertEquals((1..8).map { "missed$it" }, stored(store, 23).takeLast(8))
        assertEquals(23L, store.getLatestSequence(CHANNEL))
    }
}

/** Mirrors `SequenceTranslatorTests.cs`. */
class SequenceTranslatorTests {
    private val home: String = "wss://home.example/ws"
    private val away: String = "wss://away.example/ws"

    private fun seen(epoch: String?, sequence: Long): SequenceTranslator = SequenceTranslator().apply {
        enter(home, epoch, listOf(CHANNEL), emptyMap())
        toLocal(CHANNEL, sequence)
    }

    private fun SequenceTranslator.hello(relay: String, local: Long): SequenceTranslator.Seen = forHello(relay, mapOf(CHANNEL to local))

    @Test
    fun enter_rolledBackRelayWithTheSameEpoch_numbersItsEventsAfterTheOldOnes() {
        val translator: SequenceTranslator = seen("e1", 100)
        translator.enter(home, "e1", listOf(CHANNEL), mapOf(CHANNEL to 80L))

        assertEquals(101L, translator.toLocal(CHANNEL, 1))
        assertEquals(181L, translator.toLocal(CHANNEL, 81))
        assertEquals(mapOf("e1" to mapOf(CHANNEL to 81L)), translator.hello(home, 181).positions)
    }

    @Test
    fun forHello_relaysWithoutAnEpoch_areToldApartByUrlAndKeepThePositionOnceUpgraded() {
        val translator: SequenceTranslator = seen(null, 100)
        translator.enter(away, null, listOf(CHANNEL), emptyMap())
        assertEquals(101L, translator.toLocal(CHANNEL, 1))
        assertEquals(mapOf(CHANNEL to 1L), translator.hello(away, 101).lastSequences)
        assertEquals(mapOf(CHANNEL to 100L), translator.hello(home, 101).lastSequences)

        translator.enter(home, "e1", listOf(CHANNEL), mapOf(CHANNEL to 103L))
        assertEquals(101L, translator.toRelayFrom(CHANNEL, 102))
        assertEquals(mapOf("e1" to mapOf(CHANNEL to 100L)), translator.hello(away, 101).positions)
    }

    @Test
    fun enter_flappingBetweenRelaysWithoutNewEvents_doesNotGrowTheTimeline() {
        val translator: SequenceTranslator = seen("e1", 100)
        repeat(5) {
            translator.enter(away, "e2", listOf(CHANNEL), mapOf(CHANNEL to 0L))
            translator.enter(home, "e1", listOf(CHANNEL), mapOf(CHANNEL to 100L))
        }
        assertEquals(mapOf(CHANNEL to listOf(TimelineSegment("e1", 0, 0))), translator.takeChanges())
    }

    @Test
    fun toRelay_rangeSpanningSeveralVisits_coversEveryVisitToTheCurrentRelay() {
        val translator: SequenceTranslator = seen("e1", 10)
        translator.enter(away, "e2", listOf(CHANNEL), mapOf(CHANNEL to 0L))
        translator.toLocal(CHANNEL, 5)
        translator.enter(home, "e1", listOf(CHANNEL), mapOf(CHANNEL to 12L))

        assertEquals(16L, translator.toLocal(CHANNEL, 11))
        assertEquals(4L, translator.toLocal(CHANNEL, 4))
        assertEquals(4L, translator.toRelayFrom(CHANNEL, 4))
        assertEquals(11L, translator.toRelayFrom(CHANNEL, 12))
        assertEquals(12L, translator.toRelayFrom(CHANNEL, 17))
        assertEquals(10L, translator.toRelayThrough(CHANNEL, 13))
    }
}
