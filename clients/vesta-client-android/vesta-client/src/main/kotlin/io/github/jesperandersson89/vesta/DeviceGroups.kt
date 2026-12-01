package io.github.jesperandersson89.vesta

import java.security.SecureRandom
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Cross-device identity: reserved channel/event names and builders for the signed group events. */
public object DeviceGroups {
    /** Channel-id prefix reserved for protocol-level channels. */
    public const val PROTOCOL_CHANNEL_PREFIX: String = "vesta/"

    /** Event type for a device announcing itself in a group. */
    public const val ANNOUNCE_EVENT_TYPE: String = "vesta.identity.announce"

    /** Event type for a device vouching for another public key as a group member. */
    public const val LINK_EVENT_TYPE: String = "vesta.identity.link"

    /** Event type for a device removing another public key from a group. */
    public const val UNLINK_EVENT_TYPE: String = "vesta.identity.unlink"

    private val random: SecureRandom = SecureRandom()

    /** Canonical channel id of a device group: `vesta/identity/{groupId}`. */
    public fun deviceGroupChannel(groupId: String): String {
        require(groupId.isNotEmpty()) { "Group ID must not be empty." }
        return "vesta/identity/$groupId"
    }

    /** True if [channelId] is in the reserved `vesta/` namespace. */
    public fun isProtocolChannel(channelId: String): Boolean = channelId.startsWith(PROTOCOL_CHANNEL_PREFIX)

    /** A new random group id: 32 lower-case hex chars (128 bits), valid inside a channel id. */
    public fun generateGroupId(): String {
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** Builds and signs an announce event from [identity] into the channel of [groupId]. */
    public fun buildAnnounce(identity: VestaIdentity, groupId: String, deviceName: String? = null): VestaEvent {
        validateGroupId(groupId)
        val payload = LinkedHashMap<String, JsonElement>()
        payload["groupId"] = JsonPrimitive(groupId)
        if (deviceName != null) payload["deviceName"] = JsonPrimitive(deviceName)
        return createEvent(deviceGroupChannel(groupId), identity, ANNOUNCE_EVENT_TYPE, JsonObject(payload))
    }

    /**
     * Builds and signs a link event vouching for [targetPublicKey] as a member of [groupId]. [signer] must
     * already be trusted for the link to be honoured.
     */
    public fun buildLink(signer: VestaIdentity, groupId: String, targetPublicKey: ByteArray, reason: String? = null): VestaEvent =
        buildTargetEvent(signer, groupId, targetPublicKey, reason, LINK_EVENT_TYPE)

    /** Builds and signs an unlink event removing [targetPublicKey] from [groupId]. */
    public fun buildUnlink(signer: VestaIdentity, groupId: String, targetPublicKey: ByteArray, reason: String? = null): VestaEvent =
        buildTargetEvent(signer, groupId, targetPublicKey, reason, UNLINK_EVENT_TYPE)

    private fun buildTargetEvent(signer: VestaIdentity, groupId: String, targetPublicKey: ByteArray, reason: String?, eventType: String): VestaEvent {
        validateGroupId(groupId)
        require(targetPublicKey.size == 32) { "Target public key must be 32 bytes (Ed25519)." }
        val payload = LinkedHashMap<String, JsonElement>()
        payload["targetPublicKey"] = JsonPrimitive(Base64Url.encode(targetPublicKey))
        payload["targetClientId"] = JsonPrimitive(Signing.deriveClientId(targetPublicKey))
        payload["groupId"] = JsonPrimitive(groupId)
        if (reason != null) payload["reason"] = JsonPrimitive(reason)
        return createEvent(deviceGroupChannel(groupId), signer, eventType, JsonObject(payload))
    }

    private fun validateGroupId(groupId: String) {
        require(groupId.isNotEmpty()) { "Group ID must not be empty." }
        for (c: Char in groupId) {
            require(c in 'a'..'z' || c in '0'..'9' || c == '-') {
                "Group ID '$groupId' contains invalid character '$c'. Only [a-z0-9-] are allowed."
            }
        }
    }
}
