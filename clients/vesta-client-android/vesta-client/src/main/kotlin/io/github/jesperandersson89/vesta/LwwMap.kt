package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Key-value map where each key independently follows last-writer-wins by event timestamp. [project] returns
 * an [LwwMapUpdate] or null when the event does not affect the map. A set older than the current entry is
 * ignored, a remove tombstones the key, and a later-arriving set older than the tombstone is ignored too.
 *
 * Snapshots need both codecs; without them [snapshot] throws [SnapshotNotSupportedException].
 */
public class LwwMap<K : Any, V : Any>(
    private val keyCodec: SnapshotCodec<K>? = null,
    private val valueCodec: SnapshotCodec<V>? = null,
    private val project: (VestaEvent) -> LwwMapUpdate<K, V>?,
) : EventReducer<Map<K, V>>() {
    private class Entry<V>(val value: V?, val timestamp: String, val tombstoned: Boolean)

    private val entries: MutableMap<K, Entry<V>> = LinkedHashMap()

    override val state: Map<K, V>
        get() = synchronized(lock) {
            val live = LinkedHashMap<K, V>()
            for ((key: K, entry: Entry<V>) in entries) {
                val value: V? = entry.value
                if (!entry.tombstoned && value != null) live[key] = value
            }
            live
        }

    /** The live (non-tombstoned) value for [key], or null. */
    public fun tryGet(key: K): V? = synchronized(lock) {
        entries[key]?.takeIf { !it.tombstoned }?.value
    }

    override fun reduce(event: VestaEvent) {
        val update: LwwMapUpdate<K, V> = project(event) ?: return
        val existing: Entry<V>? = entries[update.key]
        if (existing != null && event.timestamp <= existing.timestamp) return

        entries[update.key] = when (update) {
            is LwwMapUpdate.Set -> Entry(update.value, event.timestamp, false)
            is LwwMapUpdate.Remove -> Entry(null, event.timestamp, true)
        }
    }

    override fun snapshot(): ProjectionCheckpoint {
        val kc: SnapshotCodec<K> = keyCodec ?: throw SnapshotNotSupportedException("LwwMap")
        val vc: SnapshotCodec<V> = valueCodec ?: throw SnapshotNotSupportedException("LwwMap")
        synchronized(lock) {
            val array = JsonArray(
                entries.map { (key: K, entry: Entry<V>) ->
                    val fields = LinkedHashMap<String, JsonElement>()
                    fields["key"] = kc.encode(key)
                    val value: V? = entry.value
                    if (value != null) fields["value"] = vc.encode(value)
                    fields["timestamp"] = JsonPrimitive(entry.timestamp)
                    fields["tombstoned"] = JsonPrimitive(entry.tombstoned)
                    JsonObject(fields)
                },
            )
            return ProjectionCheckpoint(lastSequence, array.toString())
        }
    }

    override fun restoreState(stateJson: String) {
        val kc: SnapshotCodec<K> = keyCodec ?: throw SnapshotNotSupportedException("LwwMap")
        val vc: SnapshotCodec<V> = valueCodec ?: throw SnapshotNotSupportedException("LwwMap")
        val restored = LinkedHashMap<K, Entry<V>>()
        for (element: JsonElement in parseState(stateJson).jsonArray) {
            val obj: JsonObject = element.jsonObject
            val tombstoned: Boolean = obj.getValue("tombstoned").jsonPrimitive.boolean
            val value: V? = if (tombstoned) null else vc.decode(obj.getValue("value"))
            restored[kc.decode(obj.getValue("key"))] = Entry(value, obj.getValue("timestamp").jsonPrimitive.content, tombstoned)
        }
        entries.clear()
        entries.putAll(restored)
    }
}
