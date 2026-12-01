package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Append-only ordered list. Every event for which [project] returns non-null is appended, deduplicated by
 * `event.id` so an event seen through [applyLocal] and later through [apply] appears once.
 *
 * Snapshots need a [codec]; without one [snapshot] throws [SnapshotNotSupportedException].
 */
public class AppendOnlyLog<T : Any>(
    private val codec: SnapshotCodec<T>? = null,
    private val project: (VestaEvent) -> T?,
) : EventReducer<List<T>>() {
    private val items: MutableList<T> = ArrayList()
    private val seenIds: MutableSet<String> = LinkedHashSet()

    override val state: List<T> get() = synchronized(lock) { ArrayList(items) }

    public val count: Int get() = synchronized(lock) { items.size }

    override fun reduce(event: VestaEvent) {
        if (event.id in seenIds) return
        val projected: T = project(event) ?: return
        seenIds.add(event.id)
        items.add(projected)
    }

    override fun snapshot(): ProjectionCheckpoint {
        val c: SnapshotCodec<T> = codec ?: throw SnapshotNotSupportedException("AppendOnlyLog")
        synchronized(lock) {
            val payload = JsonObject(
                mapOf(
                    "items" to JsonArray(items.map { c.encode(it) }),
                    "seenIds" to JsonArray(seenIds.map { JsonPrimitive(it) }),
                ),
            )
            return ProjectionCheckpoint(lastSequence, payload.toString())
        }
    }

    override fun restoreState(stateJson: String) {
        val c: SnapshotCodec<T> = codec ?: throw SnapshotNotSupportedException("AppendOnlyLog")
        val payload: JsonObject = parseState(stateJson).jsonObject
        val restoredItems: List<T> = payload.getValue("items").jsonArray.map { e: JsonElement -> c.decode(e) }
        val restoredIds: List<String> = payload.getValue("seenIds").jsonArray.map { it.jsonPrimitive.content }
        items.clear()
        items.addAll(restoredItems)
        seenIds.clear()
        seenIds.addAll(restoredIds)
    }
}
