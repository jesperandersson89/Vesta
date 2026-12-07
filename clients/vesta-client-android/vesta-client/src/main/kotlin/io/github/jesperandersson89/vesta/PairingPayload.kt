package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What one device hands another out-of-band (QR code, deep link, paste) to bootstrap a device-group link.
 * Not secret: it holds only public information. The encoding is compact JSON
 * `{"groupId":...,"publicKey":...,"serverUrl":...}` (`serverUrl` omitted when null) in unpadded base64url, byte
 * compatible with the other SDKs.
 */
public data class PairingPayload(
    val groupId: String,
    /** base64url 32-byte Ed25519 public key of the inviting device. */
    val publicKey: String,
    /** Optional relay URL the new device should connect to. */
    val serverUrl: String? = null,
) {
    public fun toBase64(): String {
        val fields = LinkedHashMap<String, JsonElement>()
        fields["groupId"] = JsonPrimitive(groupId)
        fields["publicKey"] = JsonPrimitive(publicKey)
        if (serverUrl != null) fields["serverUrl"] = JsonPrimitive(serverUrl)
        return Base64Url.encode(JsonObject(fields).toString().toByteArray(Charsets.UTF_8))
    }

    public companion object {
        /** Decodes [encoded] as produced by [toBase64]; throws [IllegalArgumentException] if it is malformed. */
        public fun fromBase64(encoded: String): PairingPayload {
            require(encoded.isNotEmpty()) { "Encoded pairing payload must not be empty." }
            val root: JsonElement = try {
                Json.parseToJsonElement(String(Base64Url.decode(encoded), Charsets.UTF_8))
            } catch (e: kotlinx.serialization.SerializationException) {
                throw IllegalArgumentException("Pairing payload is not valid JSON.", e)
            }
            val obj: JsonObject = root as? JsonObject ?: throw IllegalArgumentException("Pairing payload must be a JSON object.")
            return PairingPayload(
                groupId = obj.jsonStringFieldOrNull("groupId") ?: throw IllegalArgumentException("Pairing payload has no groupId."),
                publicKey = obj.jsonStringFieldOrNull("publicKey") ?: throw IllegalArgumentException("Pairing payload has no publicKey."),
                serverUrl = obj.jsonStringFieldOrNull("serverUrl"),
            )
        }
    }
}

internal fun JsonObject.jsonStringFieldOrNull(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
