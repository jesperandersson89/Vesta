package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * A client-authored, immutable event. [signature], [volatile], [replace] and [metadata] are transport
 * fields: only [id], [channelId], [timestamp], [clientId], [eventType], [payload] and [parentId] are signed.
 */
public data class VestaEvent(
    val id: String,
    val channelId: String,
    /** ISO-8601 instant, e.g. `2026-01-02T03:04:05.678Z`. */
    val timestamp: String,
    val clientId: String,
    val eventType: String,
    val payload: JsonElement = JsonNull,
    val parentId: String? = null,
    val signature: String? = null,
    /** Transport hint: relay to current subscribers only, never store. */
    val volatile: Boolean? = null,
    /** Transport hint: replace the previous event of the same (channel, client, type). */
    val replace: Boolean = false,
    /** Unsigned hints for the relay, e.g. `{"ttlSeconds": 30}`. */
    val metadata: JsonObject? = null,
)

/** A [VestaEvent] with the relay-assigned per-channel [sequence] and arrival time. */
public data class SequencedEvent(
    val event: VestaEvent,
    val sequence: Long,
    val receivedAt: String,
)
