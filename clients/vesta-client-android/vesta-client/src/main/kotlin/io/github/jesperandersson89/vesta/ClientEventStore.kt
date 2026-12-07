package io.github.jesperandersson89.vesta

public enum class OutboxStatus { PENDING, SENT, CONFIRMED, REJECTED }

/** An event created while disconnected (or awaiting its ACK), kept until the relay confirms or rejects it. */
public data class OutboxEntry(
    val event: VestaEvent,
    /** ISO-8601 instant the entry was enqueued. */
    val createdAt: String,
    val status: OutboxStatus,
    /** The relay error code when [status] is [OutboxStatus.REJECTED]. */
    val rejectionCode: String? = null,
)

/**
 * Client-side local storage: a cache of sequenced events received from the relay and an outbox for events
 * published while offline. Implementations must be safe to call from any coroutine.
 */
public interface ClientEventStore {
    /** Stores a received event; duplicate (channelId, sequence) pairs are ignored. */
    public suspend fun storeEvent(sequenced: SequencedEvent)

    public suspend fun storeEvents(events: List<SequencedEvent>)

    /** Cached events of [channelId] from [fromSequence] (inclusive), ascending, at most [limit]. */
    public suspend fun getEvents(channelId: String, fromSequence: Long, limit: Int = 100): List<SequencedEvent>

    /** Latest cached sequence of [channelId], or 0 when nothing is cached. */
    public suspend fun getLatestSequence(channelId: String): Long

    /** channelId to latest cached sequence, for reconnect catch-up. */
    public suspend fun getChannelPositions(): Map<String, Long>

    /** Appends an event to the outbox; an id that is already queued is ignored. */
    public suspend fun enqueueOutbox(event: VestaEvent)

    /**
     * Unconfirmed, non-rejected entries in enqueue order: both never-sent and sent-without-ACK ones. Relay
     * appends are idempotent on event id, so re-sending a sent entry after a reconnect is safe.
     */
    public suspend fun getPendingOutbox(): List<OutboxEntry>

    public suspend fun markOutboxSent(eventId: String)

    /** The relay ACKed the event: removes it from the outbox. */
    public suspend fun markOutboxConfirmed(eventId: String)

    /**
     * The relay permanently refused the event (a retry cannot help). It is kept for inspection but never
     * returned by [getPendingOutbox] again.
     */
    public suspend fun markOutboxRejected(eventId: String, code: String)
}

/** Non-persistent [ClientEventStore]: for tests and short-lived sessions. */
public class InMemoryClientEventStore : ClientEventStore {
    private val lock = Any()
    private val events = HashMap<String, java.util.TreeMap<Long, SequencedEvent>>()
    private val outbox = LinkedHashMap<String, OutboxEntry>()

    override suspend fun storeEvent(sequenced: SequencedEvent) {
        synchronized(lock) {
            events.getOrPut(sequenced.event.channelId) { java.util.TreeMap() }.putIfAbsent(sequenced.sequence, sequenced)
        }
    }

    override suspend fun storeEvents(events: List<SequencedEvent>) {
        for (event: SequencedEvent in events) storeEvent(event)
    }

    override suspend fun getEvents(channelId: String, fromSequence: Long, limit: Int): List<SequencedEvent> = synchronized(lock) {
        events[channelId]?.tailMap(fromSequence, true)?.values?.take(limit) ?: emptyList()
    }

    override suspend fun getLatestSequence(channelId: String): Long = synchronized(lock) {
        events[channelId]?.lastKey() ?: 0L
    }

    override suspend fun getChannelPositions(): Map<String, Long> = synchronized(lock) {
        events.filterValues { it.isNotEmpty() }.mapValues { it.value.lastKey() }
    }

    override suspend fun enqueueOutbox(event: VestaEvent) {
        synchronized(lock) {
            outbox.putIfAbsent(event.id, OutboxEntry(event, nowTimestamp(), OutboxStatus.PENDING))
        }
    }

    override suspend fun getPendingOutbox(): List<OutboxEntry> = synchronized(lock) {
        outbox.values.filter { it.status == OutboxStatus.PENDING || it.status == OutboxStatus.SENT }
    }

    override suspend fun markOutboxSent(eventId: String) {
        synchronized(lock) {
            outbox[eventId]?.takeIf { it.status == OutboxStatus.PENDING }?.let { outbox[eventId] = it.copy(status = OutboxStatus.SENT) }
        }
    }

    override suspend fun markOutboxConfirmed(eventId: String) {
        synchronized(lock) { outbox.remove(eventId) }
    }

    override suspend fun markOutboxRejected(eventId: String, code: String) {
        synchronized(lock) {
            outbox[eventId]?.let { outbox[eventId] = it.copy(status = OutboxStatus.REJECTED, rejectionCode = code) }
        }
    }
}
