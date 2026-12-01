package io.github.jesperandersson89.vesta

import java.time.OffsetDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** An app a relay advertises as discoverable. */
public data class DiscoverableApp(
    val appId: String,
    /** The client id recorded as the app's owner on that relay (hash of the owner's Ed25519 public key). */
    val ownerClientId: String,
)

/** A relay's self-asserted, signed advertisement of itself (and the discoverable apps it hosts). */
public data class ServerDescriptor(
    /** base64url Ed25519 public key that identifies this relay and signs the descriptor. */
    val relayPublicKey: String,
    /** The relay's publicly reachable WebSocket URLs, in preference order. */
    val urls: List<String>,
    val apps: List<DiscoverableApp>,
    /** When the descriptor was issued (ISO 8601). */
    val issuedAt: String,
    /** How long (seconds) the descriptor stays valid. */
    val ttlSeconds: Long,
    /** True if the relay runs in open mode; null on older relays that don't say. */
    val acceptsUnregisteredApps: Boolean? = null,
    /** base64url Ed25519 signature over the canonical descriptor. */
    val signature: String? = null,
) {
    public fun toJson(): JsonObject {
        val fields: MutableMap<String, JsonElement> = linkedMapOf(
            "relayPublicKey" to JsonPrimitive(relayPublicKey),
            "urls" to JsonArray(urls.map { JsonPrimitive(it) }),
            "apps" to JsonArray(
                apps.map { a: DiscoverableApp ->
                    JsonObject(mapOf("appId" to JsonPrimitive(a.appId), "ownerClientId" to JsonPrimitive(a.ownerClientId)))
                },
            ),
            "issuedAt" to JsonPrimitive(issuedAt),
            "ttlSeconds" to JsonPrimitive(ttlSeconds),
        )
        if (acceptsUnregisteredApps != null) fields["acceptsUnregisteredApps"] = JsonPrimitive(acceptsUnregisteredApps)
        if (signature != null) fields["signature"] = JsonPrimitive(signature)
        return JsonObject(fields)
    }

    public companion object {
        /** Parses an untrusted descriptor from a relay's federation response; null when malformed. */
        public fun fromJson(json: JsonElement?): ServerDescriptor? {
            val obj: JsonObject = json as? JsonObject ?: return null
            val urls: List<String> = (obj["urls"] as? JsonArray)?.map { element: JsonElement ->
                element.stringOrNull() ?: return null
            } ?: return null
            val apps: List<DiscoverableApp> = (obj["apps"] as? JsonArray)?.map { element: JsonElement ->
                val app: JsonObject = element as? JsonObject ?: return null
                DiscoverableApp(
                    appId = app["appId"].stringOrNull() ?: return null,
                    ownerClientId = app["ownerClientId"].stringOrNull() ?: return null,
                )
            } ?: return null
            val ttl: Long = (obj["ttlSeconds"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
            return ServerDescriptor(
                relayPublicKey = obj["relayPublicKey"].stringOrNull() ?: return null,
                urls = urls,
                apps = apps,
                issuedAt = obj["issuedAt"].stringOrNull() ?: return null,
                ttlSeconds = ttl,
                acceptsUnregisteredApps = (obj["acceptsUnregisteredApps"] as? JsonPrimitive)
                    ?.takeIf { !it.isString }
                    ?.content
                    ?.toBooleanStrictOrNull(),
                signature = obj["signature"].stringOrNull(),
            )
        }

        private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

/** Canonical (RFC 8785) signing-input bytes for a descriptor; matches C# `DescriptorSigner.BuildSigningInput`. */
public fun buildDescriptorSigningInput(descriptor: ServerDescriptor): ByteArray {
    val fields: MutableMap<String, JsonElement> = linkedMapOf(
        "apps" to JsonArray(
            descriptor.apps.map { a: DiscoverableApp ->
                JsonObject(mapOf("appId" to JsonPrimitive(a.appId), "ownerClientId" to JsonPrimitive(a.ownerClientId)))
            },
        ),
        "issuedAt" to JsonPrimitive(Signing.normalizeTimestampForSigning(descriptor.issuedAt)),
        "relayPublicKey" to JsonPrimitive(descriptor.relayPublicKey),
        "ttlSeconds" to JsonPrimitive(descriptor.ttlSeconds),
        "urls" to JsonArray(descriptor.urls.map { JsonPrimitive(it) }),
    )
    if (descriptor.acceptsUnregisteredApps != null) {
        fields["acceptsUnregisteredApps"] = JsonPrimitive(descriptor.acceptsUnregisteredApps)
    }
    return Jcs.canonicalize(JsonObject(fields)).toByteArray(Charsets.UTF_8)
}

/**
 * Signs [descriptor] with the relay [identity] (what a relay does for itself; clients only verify).
 * Throws [IllegalArgumentException] if the descriptor already names a different relay key.
 */
public fun signDescriptor(descriptor: ServerDescriptor, identity: VestaIdentity): ServerDescriptor {
    val relayPublicKey: String = identity.publicKeyB64
    require(descriptor.relayPublicKey.isEmpty() || descriptor.relayPublicKey == relayPublicKey) {
        "Descriptor relayPublicKey '${descriptor.relayPublicKey}' does not match signing identity '$relayPublicKey'."
    }
    val withKey: ServerDescriptor = descriptor.copy(relayPublicKey = relayPublicKey, signature = null)
    val signature: ByteArray = Signing.sign(buildDescriptorSigningInput(withKey), identity.privateKey)
    return withKey.copy(signature = Base64Url.encode(signature))
}

/** True once `issuedAt + ttlSeconds` has passed relative to [nowMillis]; an unparseable `issuedAt` counts as expired. */
public fun isDescriptorExpired(descriptor: ServerDescriptor, nowMillis: Long = System.currentTimeMillis()): Boolean = try {
    val issuedAt: Long = OffsetDateTime.parse(descriptor.issuedAt).toInstant().toEpochMilli()
    nowMillis > issuedAt + descriptor.ttlSeconds * 1000
} catch (_: RuntimeException) {
    true
}

/** Verifies a descriptor's self-signature. Proves authorship, not trustworthiness of its claims. */
public fun verifyDescriptor(descriptor: ServerDescriptor): Boolean {
    val signature: String = descriptor.signature?.takeIf { it.isNotEmpty() } ?: return false
    if (descriptor.relayPublicKey.isEmpty()) return false
    return try {
        Signing.verify(
            Base64Url.decode(signature),
            buildDescriptorSigningInput(descriptor),
            Base64Url.decode(descriptor.relayPublicKey),
        )
    } catch (_: RuntimeException) {
        false
    }
}
