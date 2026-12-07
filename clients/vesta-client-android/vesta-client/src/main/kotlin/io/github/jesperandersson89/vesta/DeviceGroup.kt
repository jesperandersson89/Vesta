package io.github.jesperandersson89.vesta

/**
 * The materialized membership of a device group: trusted client id to base64url public key (empty for the
 * founder until someone links it).
 */
public data class DeviceGroup(
    val groupId: String,
    val members: Map<String, String>,
) {
    public val count: Int get() = members.size

    /** True if [clientId] is currently a trusted member. */
    public fun isMember(clientId: String): Boolean = members.containsKey(clientId)
}
