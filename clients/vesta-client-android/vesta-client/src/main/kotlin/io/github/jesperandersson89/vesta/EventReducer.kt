package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Base class for projections that fold a channel's event stream into typed state.
 *
 * Applying a [SequencedEvent] advances [lastSequence]; applying a bare [VestaEvent] through [applyLocal]
 * does not (optimistic local updates before the relay has assigned a sequence). Mutating members share
 * [lock], so a reducer can be fed from one coroutine and read from another.
 */
public abstract class EventReducer<T> {
    /** Guards all reducer state; subclasses take it around every access to their own fields. */
    protected val lock: Any = Any()

    private var sequence: Long = 0L

    /** Highest relay-assigned sequence this reducer has observed. */
    public val lastSequence: Long get() = synchronized(lock) { sequence }

    /** A copy of the current projected state. */
    public abstract val state: T

    /** Applies a relay-confirmed event and advances [lastSequence] (never backwards). */
    public fun apply(sequenced: SequencedEvent) {
        synchronized(lock) {
            reduce(sequenced.event)
            if (sequenced.sequence > sequence) sequence = sequenced.sequence
        }
    }

    public fun applyBatch(events: Iterable<SequencedEvent>) {
        synchronized(lock) {
            for (sequenced: SequencedEvent in events) apply(sequenced)
        }
    }

    /** Applies a locally authored event that has no sequence yet. Does not advance [lastSequence]. */
    public fun applyLocal(event: VestaEvent) {
        synchronized(lock) { reduce(event) }
    }

    /** Mutates the internal state in response to [event]; called with [lock] held. */
    protected abstract fun reduce(event: VestaEvent)

    /** Captures the current state. The default throws [SnapshotNotSupportedException]. */
    public open fun snapshot(): ProjectionCheckpoint = throw SnapshotNotSupportedException(this::class.java.simpleName)

    /** Replaces all internal state from [snapshot] and sets [lastSequence] to `snapshot.lastSequence`. */
    public fun restore(snapshot: ProjectionCheckpoint) {
        synchronized(lock) {
            restoreState(snapshot.stateJson)
            sequence = snapshot.lastSequence
        }
    }

    /** Hook for [restore]: replace the internal state from the JSON this reducer's [snapshot] produced. */
    protected open fun restoreState(stateJson: String) {
        throw SnapshotNotSupportedException(this::class.java.simpleName)
    }

    protected fun parseState(stateJson: String): JsonElement = Json.parseToJsonElement(stateJson)
}
