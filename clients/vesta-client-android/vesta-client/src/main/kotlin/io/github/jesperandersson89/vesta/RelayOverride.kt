package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The user's local relay choice: the relay, plus the per-relay inputs the app runs with there.
 * [appId] is the app namespace to use on that relay (channels are remapped transparently);
 * [registerApp] asks for the namespace to be registered on connect.
 */
public data class RelayOverride(
    val relay: String,
    val appId: String? = null,
    val registerApp: Boolean = false,
) {
    public fun toJson(): JsonObject = JsonObject(
        mapOf(
            "relay" to JsonPrimitive(relay),
            "appId" to JsonPrimitive(appId),
            "registerApp" to JsonPrimitive(registerApp),
        ),
    )

    public companion object {
        /** Parses a persisted override: the JSON object form, or the legacy plain-URL / `{url}` forms. */
        public fun parse(raw: String?): RelayOverride? {
            val text: String = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            if (!text.startsWith("{")) return RelayOverride(text)
            val element: JsonElement = try {
                Json.parseToJsonElement(text)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return fromJson(element)
        }

        public fun fromJson(json: JsonElement?): RelayOverride? {
            val obj: JsonObject = json as? JsonObject ?: return null
            val relay: String = obj.stringOrNull("relay") ?: obj.stringOrNull("url") ?: return null
            if (relay.isEmpty()) return null
            val appId: String? = obj.stringOrNull("appId")?.takeIf { it.isNotEmpty() }
            val registerApp: Boolean = (obj["registerApp"] as? JsonPrimitive)?.let { !it.isString && it.content == "true" } == true
            return RelayOverride(relay, appId, registerApp)
        }

        private fun JsonObject.stringOrNull(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

/** Parses a persisted override; see [RelayOverride.parse]. */
public fun parseRelayOverride(raw: String?): RelayOverride? = RelayOverride.parse(raw)
