package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonObject

/**
 * Materializes the membership of a device group by replaying its `vesta/identity/{groupId}` channel.
 *
 * Trust rules:
 * - the author of the first `announce` is the self-trusted founder;
 * - a `link` is honoured only if its signer is already trusted, and adds the target;
 * - an `unlink` is honoured only if its signer is already trusted, and removes the target;
 * - verifying event signatures is the caller's responsibility.
 *
 * Does not support snapshots.
 */
public class DeviceGroupProjection(public val groupId: String) : EventReducer<DeviceGroup>() {
    private val members: MutableMap<String, String> = LinkedHashMap()

    init {
        require(groupId.isNotEmpty()) { "Group ID must not be empty." }
    }

    override val state: DeviceGroup get() = synchronized(lock) { DeviceGroup(groupId, LinkedHashMap(members)) }

    /** True if [clientId] is currently a trusted member. */
    public fun isMember(clientId: String): Boolean = synchronized(lock) { members.containsKey(clientId) }

    override fun reduce(event: VestaEvent) {
        when (event.eventType) {
            DeviceGroups.ANNOUNCE_EVENT_TYPE -> reduceAnnounce(event)
            DeviceGroups.LINK_EVENT_TYPE -> reduceLink(event)
            DeviceGroups.UNLINK_EVENT_TYPE -> reduceUnlink(event)
        }
    }

    // Non-founder announces are ignored until linked.
    private fun reduceAnnounce(event: VestaEvent) {
        val payload: JsonObject = groupPayload(event) ?: return
        if (payload.jsonStringFieldOrNull("groupId") == groupId && members.isEmpty()) members[event.clientId] = ""
    }

    private fun reduceLink(event: VestaEvent) {
        if (!members.containsKey(event.clientId)) return
        val payload: JsonObject = groupPayload(event) ?: return
        if (payload.jsonStringFieldOrNull("groupId") != groupId) return
        val targetPublicKey: String = payload.jsonStringFieldOrNull("targetPublicKey") ?: return
        val targetClientId: String = payload.jsonStringFieldOrNull("targetClientId") ?: return

        val keyBytes: ByteArray = try {
            Base64Url.decode(targetPublicKey)
        } catch (_: IllegalArgumentException) {
            return
        }
        if (keyBytes.size != 32 || Signing.deriveClientId(keyBytes) != targetClientId) return
        members[targetClientId] = targetPublicKey
    }

    private fun reduceUnlink(event: VestaEvent) {
        if (!members.containsKey(event.clientId)) return
        val payload: JsonObject = groupPayload(event) ?: return
        if (payload.jsonStringFieldOrNull("groupId") != groupId) return
        val targetClientId: String = payload.jsonStringFieldOrNull("targetClientId") ?: return
        members.remove(targetClientId)
    }

    private fun groupPayload(event: VestaEvent): JsonObject? = event.payload as? JsonObject
}
