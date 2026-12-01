package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Single-value last-writer-wins register. An event whose [project] result is non-null replaces the value
 * only if its timestamp is strictly newer than the stored one; ties keep the existing value. Timestamps are
 * compared as ISO-8601 strings, which is correct because Vesta timestamps are UTC.
 *
 * Snapshots need a [codec]; without one [snapshot] throws [SnapshotNotSupportedException].
 */
public class LwwRegister<T : Any>(
    private val codec: SnapshotCodec<T>? = null,
    private val project: (VestaEvent) -> T?,
) : EventReducer<T?>() {
    private var value: T? = null
    private var valueTimestamp: String = ""

    override val state: T? get() = synchronized(lock) { value }

    /** Timestamp of the event that produced the current value, or `""` while empty. */
    public val lastModified: String get() = synchronized(lock) { valueTimestamp }

    override fun reduce(event: VestaEvent) {
        val projected: T = project(event) ?: return
        if (event.timestamp > valueTimestamp) {
            value = projected
            valueTimestamp = event.timestamp
        }
    }

    override fun snapshot(): ProjectionCheckpoint {
        val c: SnapshotCodec<T> = codec ?: throw SnapshotNotSupportedException("LwwRegister")
        synchronized(lock) {
            val current: T? = value
            val payload = JsonObject(
                mapOf(
                    "value" to (if (current == null) JsonNull else c.encode(current)),
                    "valueTimestamp" to JsonPrimitive(valueTimestamp),
                ),
            )
            return ProjectionCheckpoint(lastSequence, payload.toString())
        }
    }

    override fun restoreState(stateJson: String) {
        val c: SnapshotCodec<T> = codec ?: throw SnapshotNotSupportedException("LwwRegister")
        val payload: JsonObject = parseState(stateJson).jsonObject
        val encoded: JsonElement? = payload["value"]
        val restoredValue: T? = if (encoded == null || encoded is JsonNull) null else c.decode(encoded)
        value = restoredValue
        valueTimestamp = payload.getValue("valueTimestamp").jsonPrimitive.content
    }
}
