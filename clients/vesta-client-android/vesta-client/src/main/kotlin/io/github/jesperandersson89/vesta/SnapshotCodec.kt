package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Converts a projected value to and from JSON so a reducer can snapshot it (no reflection involved). */
public class SnapshotCodec<T>(
    public val encode: (T) -> JsonElement,
    public val decode: (JsonElement) -> T,
) {
    public companion object {
        /** For projections whose values already are [JsonElement]s. */
        public val json: SnapshotCodec<JsonElement> = SnapshotCodec({ it }, { it })

        public val string: SnapshotCodec<String> = SnapshotCodec(
            { JsonPrimitive(it) },
            { (it as? JsonPrimitive)?.takeIf { p: JsonPrimitive -> p.isString }?.content ?: throw IllegalArgumentException("Expected a JSON string") },
        )
    }
}
