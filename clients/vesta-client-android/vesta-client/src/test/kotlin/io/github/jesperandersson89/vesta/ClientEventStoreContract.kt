package io.github.jesperandersson89.vesta

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** Behaviour every [ClientEventStore] must have; run against each implementation. */
abstract class ClientEventStoreContract {
    protected abstract fun createStore(): ClientEventStore

    private fun event(channel: String, id: String): VestaEvent =
        VestaEvent(id, channel, "2026-01-02T03:04:05Z", "client", "t", JsonPrimitive(id))

    private fun sequenced(channel: String, sequence: Long): SequencedEvent =
        SequencedEvent(event(channel, "e$sequence"), sequence, "2026-01-02T03:04:06Z")

    @Test
    fun storeEvents_duplicatesAndOutOfOrder_areIdempotentAndOrdered() = runBlocking {
        val store: ClientEventStore = createStore()
        store.storeEvents(listOf(sequenced("a/b", 3), sequenced("a/b", 1)))
        store.storeEvent(sequenced("a/b", 1))
        store.storeEvent(sequenced("a/b", 2))
        assertEquals(listOf(1L, 2L, 3L), store.getEvents("a/b", 0).map { it.sequence })
        assertEquals(listOf(2L, 3L), store.getEvents("a/b", 2).map { it.sequence })
        assertEquals(listOf(1L), store.getEvents("a/b", 0, limit = 1).map { it.sequence })
        assertEquals(sequenced("a/b", 2), store.getEvents("a/b", 2).first())
    }

    @Test
    fun positions_perChannel_reportLatestSequence() = runBlocking {
        val store: ClientEventStore = createStore()
        store.storeEvents(listOf(sequenced("a/b", 1), sequenced("a/b", 5), sequenced("c/d", 2)))
        assertEquals(5L, store.getLatestSequence("a/b"))
        assertEquals(0L, store.getLatestSequence("nothing/here"))
        assertEquals(mapOf("a/b" to 5L, "c/d" to 2L), store.getChannelPositions())
    }

    @Test
    fun storeEvent_sameIdUnderAnotherSequence_isIgnored() = runBlocking {
        val store: ClientEventStore = createStore()
        store.storeEvent(sequenced("a/b", 1))
        store.storeEvent(sequenced("a/b", 1).copy(sequence = 9))
        assertEquals(listOf(1L), store.getEvents("a/b", 0).map { it.sequence })
    }

    @Test
    fun storeEvent_alreadyStoredUnderAnEarlierSequence_stillMovesThePosition() = runBlocking {
        val store: ClientEventStore = createStore()
        store.storeEvent(sequenced("a/b", 1))
        store.storeEvents(listOf(sequenced("a/b", 1).copy(sequence = 7)))
        store.storeEvent(sequenced("a/b", 3))
        assertEquals(7L, store.getLatestSequence("a/b"))
        assertEquals(mapOf("a/b" to 7L), store.getChannelPositions())
    }

    @Test
    fun ownEvents_leaveOutReceivedReplacedAndExpiringOnes() = runBlocking {
        val store: ClientEventStore = createStore()
        val expiring = kotlinx.serialization.json.JsonObject(mapOf("ttlSeconds" to JsonPrimitive(60)))
        store.storeEvent(sequenced("a/b", 1))
        store.storeOwnEvent(sequenced("a/b", 2).let { it.copy(event = it.event.copy(replace = true)) })
        store.storeOwnEvent(sequenced("a/b", 3).let { it.copy(event = it.event.copy(replace = true)) })
        store.storeOwnEvent(sequenced("a/b", 4).let { it.copy(event = it.event.copy(metadata = expiring)) })
        store.storeOwnEvent(sequenced("a/b", 5))
        assertEquals(listOf(3L, 5L), store.getOwnEvents("a/b", 0, 100).map { it.sequence })
        assertEquals(listOf(5L), store.getOwnEvents("a/b", 3, 5).map { it.sequence })
        assertEquals(emptyList<SequencedEvent>(), store.getOwnEvents("a/b", 0, 2))
    }

    @Test
    fun timelines_savedTwice_returnTheLatestPerChannel() = runBlocking {
        val store: ClientEventStore = createStore()
        val moved: List<TimelineSegment> = listOf(TimelineSegment("e1", 0, 0, private = true, copiedThrough = 8), TimelineSegment("", 4, 10))
        store.saveTimeline("a/b", listOf(TimelineSegment("e1", 0, 0)))
        store.saveTimeline("a/b", moved)
        assertEquals(mapOf("a/b" to moved), store.getTimelines())
    }

    @Test
    fun outbox_lifecycle_pendingSentConfirmedAndRejected() = runBlocking {
        val store: ClientEventStore = createStore()
        store.enqueueOutbox(event("a/b", "1"))
        store.enqueueOutbox(event("a/b", "2"))
        store.enqueueOutbox(event("a/b", "3"))
        store.enqueueOutbox(event("a/b", "1"))
        assertEquals(listOf("1", "2", "3"), store.getPendingOutbox().map { it.event.id })

        store.markOutboxSent("1")
        assertEquals(OutboxStatus.SENT, store.getPendingOutbox().first().status)
        store.markOutboxConfirmed("1")
        store.markOutboxRejected("2", "QUOTA_EXCEEDED")
        store.markOutboxSent("2")
        assertEquals(listOf("3"), store.getPendingOutbox().map { it.event.id })
    }
}
