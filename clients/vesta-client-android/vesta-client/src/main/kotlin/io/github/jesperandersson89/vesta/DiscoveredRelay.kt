package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A relay discovered through federation: verified but never auto-adopted. */
public data class DiscoveredRelay(
    val relayPublicKey: String,
    val urls: List<String>,
    /** True when this relay verifiably hosts the specifically queried app. */
    val hostsRequestedApp: Boolean,
    val issuedAt: String,
    /** True if the relay's signed descriptor says it is open; null if it didn't say. */
    val acceptsUnregisteredApps: Boolean? = null,
) {
    public fun toJson(): JsonObject {
        val fields: MutableMap<String, JsonElement> = linkedMapOf(
            "relayPublicKey" to JsonPrimitive(relayPublicKey),
            "urls" to JsonArray(urls.map { JsonPrimitive(it) }),
            "hostsRequestedApp" to JsonPrimitive(hostsRequestedApp),
            "issuedAt" to JsonPrimitive(issuedAt),
        )
        if (acceptsUnregisteredApps != null) fields["acceptsUnregisteredApps"] = JsonPrimitive(acceptsUnregisteredApps)
        return JsonObject(fields)
    }

    public companion object {
        /** Parses a persisted peer; null when malformed. */
        public fun fromJson(json: JsonElement?): DiscoveredRelay? {
            val obj: JsonObject = json as? JsonObject ?: return null
            val urls: List<String> = (obj["urls"] as? JsonArray)?.map { element: JsonElement ->
                (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            } ?: return null
            return DiscoveredRelay(
                relayPublicKey = (obj["relayPublicKey"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null,
                urls = urls,
                hostsRequestedApp = (obj["hostsRequestedApp"] as? JsonPrimitive)?.content == "true",
                issuedAt = (obj["issuedAt"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null,
                acceptsUnregisteredApps = (obj["acceptsUnregisteredApps"] as? JsonPrimitive)
                    ?.takeIf { !it.isString }
                    ?.content
                    ?.toBooleanStrictOrNull(),
            )
        }
    }
}
