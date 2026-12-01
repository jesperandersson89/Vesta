package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** The reserved event type used for relay manifest events. */
public const val RELAY_MANIFEST_EVENT_TYPE: String = "vesta.relay-manifest"

/** The channel an app's relay manifest is published to: `{appId}/vesta/relays`. */
public fun manifestChannelFor(appId: String): String = "$appId/vesta/relays"

public data class RelayEndpoint(
    /** Relay WebSocket URL (e.g. `wss://relay.example/ws`). */
    val url: String,
    /** Lower numbers are preferred. */
    val priority: Int,
    val label: String? = null,
)

public data class EscapeFallback(
    val url: String,
    /** ISO 8601 instant from which clients may treat this fallback as usable. */
    val validFrom: String,
)

/** An owner-signed statement of where an app's relays live. Newest valid [version] wins. */
public data class RelayManifest(
    val appId: String,
    /** Monotonic version counter: lower or equal versions are rejected (anti-rollback). */
    val version: Int,
    /** Informational issue time (ISO 8601). */
    val issuedAt: String,
    val relays: List<RelayEndpoint>,
    val escapeFallbacks: List<EscapeFallback> = emptyList(),
    /** base64url Ed25519 public key of the owner, the trust anchor. */
    val ownerPublicKey: String = "",
    /** base64url Ed25519 signature; null until signed. */
    val signature: String? = null,
) {
    /** The wire/JSON form, as published in a `vesta.relay-manifest` event payload and cached on disk. */
    public fun toJson(): JsonObject {
        val fields: MutableMap<String, JsonElement> = linkedMapOf(
            "appId" to JsonPrimitive(appId),
            "version" to JsonPrimitive(version),
            "issuedAt" to JsonPrimitive(issuedAt),
            "relays" to JsonArray(
                relays.map { r: RelayEndpoint ->
                    JsonObject(
                        mapOf(
                            "url" to JsonPrimitive(r.url),
                            "priority" to JsonPrimitive(r.priority),
                            "label" to JsonPrimitive(r.label),
                        ),
                    )
                },
            ),
            "escapeFallbacks" to JsonArray(
                escapeFallbacks.map { f: EscapeFallback ->
                    JsonObject(mapOf("url" to JsonPrimitive(f.url), "validFrom" to JsonPrimitive(f.validFrom)))
                },
            ),
            "ownerPublicKey" to JsonPrimitive(ownerPublicKey),
        )
        if (signature != null) fields["signature"] = JsonPrimitive(signature)
        return JsonObject(fields)
    }

    public companion object {
        /** Parses an untrusted manifest payload; null when it is not shaped like a manifest. */
        public fun fromJson(json: JsonElement?): RelayManifest? {
            val obj: JsonObject = json as? JsonObject ?: return null
            val appId: String = obj.string("appId") ?: return null
            val version: Int = (obj["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.toInt() ?: return null
            val issuedAt: String = obj.string("issuedAt") ?: return null
            val relays: List<RelayEndpoint> = (obj["relays"] as? JsonArray)?.map { element: JsonElement ->
                val relay: JsonObject = element as? JsonObject ?: return null
                RelayEndpoint(
                    url = relay.string("url") ?: return null,
                    priority = (relay["priority"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null,
                    label = relay.string("label"),
                )
            } ?: return null
            val fallbacks: List<EscapeFallback> = when (val raw: JsonElement? = obj["escapeFallbacks"]) {
                null, is JsonNull -> emptyList()
                is JsonArray -> raw.map { element: JsonElement ->
                    val fallback: JsonObject = element as? JsonObject ?: return null
                    EscapeFallback(
                        url = fallback.string("url") ?: return null,
                        validFrom = fallback.string("validFrom") ?: return null,
                    )
                }
                else -> return null
            }
            return RelayManifest(
                appId = appId,
                version = version,
                issuedAt = issuedAt,
                relays = relays,
                escapeFallbacks = fallbacks,
                ownerPublicKey = obj.string("ownerPublicKey") ?: "",
                signature = obj.string("signature"),
            )
        }
    }
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** Canonical (RFC 8785) signing-input bytes for a manifest; identical across the C#, TS and Python SDKs. */
public fun buildManifestSigningInput(manifest: RelayManifest): ByteArray {
    val fields = JsonObject(
        mapOf(
            "appId" to JsonPrimitive(manifest.appId),
            "escapeFallbacks" to JsonArray(
                manifest.escapeFallbacks.map { f: EscapeFallback ->
                    JsonObject(
                        mapOf(
                            "url" to JsonPrimitive(f.url),
                            "validFrom" to JsonPrimitive(Signing.normalizeTimestampForSigning(f.validFrom)),
                        ),
                    )
                },
            ),
            "issuedAt" to JsonPrimitive(Signing.normalizeTimestampForSigning(manifest.issuedAt)),
            "ownerPublicKey" to JsonPrimitive(manifest.ownerPublicKey),
            "relays" to JsonArray(
                manifest.relays.map { r: RelayEndpoint ->
                    JsonObject(
                        mapOf(
                            "label" to JsonPrimitive(r.label),
                            "priority" to JsonPrimitive(r.priority),
                            "url" to JsonPrimitive(r.url),
                        ),
                    )
                },
            ),
            "version" to JsonPrimitive(manifest.version),
        ),
    )
    return Jcs.canonicalize(fields).toByteArray(Charsets.UTF_8)
}

/**
 * Signs [manifest] with the owner [identity]: returns a copy with `ownerPublicKey` set to the signer and
 * `signature` populated. Throws [IllegalArgumentException] if the manifest already names a different owner.
 */
public fun signManifest(manifest: RelayManifest, identity: VestaIdentity): RelayManifest {
    val ownerPublicKey: String = identity.publicKeyB64
    require(manifest.ownerPublicKey.isEmpty() || manifest.ownerPublicKey == ownerPublicKey) {
        "Manifest ownerPublicKey '${manifest.ownerPublicKey}' does not match signing identity '$ownerPublicKey'."
    }
    val withOwner: RelayManifest = manifest.copy(ownerPublicKey = ownerPublicKey, signature = null)
    val signature: ByteArray = Signing.sign(buildManifestSigningInput(withOwner), identity.privateKey)
    return withOwner.copy(signature = Base64Url.encode(signature))
}

/**
 * True only if the manifest declares [expectedOwnerPublicKeyB64] (the app's compiled-in trust anchor) as its
 * owner AND its signature verifies against that key.
 */
public fun verifyManifest(manifest: RelayManifest, expectedOwnerPublicKeyB64: String): Boolean {
    val signature: String = manifest.signature?.takeIf { it.isNotEmpty() } ?: return false
    if (manifest.ownerPublicKey != expectedOwnerPublicKeyB64) return false
    return try {
        Signing.verify(
            Base64Url.decode(signature),
            buildManifestSigningInput(manifest),
            Base64Url.decode(expectedOwnerPublicKeyB64),
        )
    } catch (_: RuntimeException) {
        false
    }
}
