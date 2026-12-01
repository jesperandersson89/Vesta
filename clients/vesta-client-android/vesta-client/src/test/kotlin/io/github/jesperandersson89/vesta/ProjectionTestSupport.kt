package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val DEFAULT_TEST_TIMESTAMP: String = "2026-01-01T00:00:00.000Z"

internal fun testEvent(
    eventType: String,
    payload: JsonElement = JsonNull,
    timestamp: String = DEFAULT_TEST_TIMESTAMP,
    id: String = "id-$eventType-$timestamp-$payload",
    channelId: String = "test",
): VestaEvent = VestaEvent(
    id = id,
    channelId = channelId,
    timestamp = timestamp,
    clientId = "test-client-id-12345",
    eventType = eventType,
    payload = payload,
)

internal fun testSequenced(event: VestaEvent, sequence: Long): SequencedEvent =
    SequencedEvent(event, sequence, "2026-01-01T00:00:00.000Z")

internal fun jsonObjectOf(vararg fields: Pair<String, JsonElement>): JsonObject = JsonObject(mapOf(*fields))

internal fun textPayload(text: String): JsonObject = jsonObjectOf("text" to JsonPrimitive(text))
