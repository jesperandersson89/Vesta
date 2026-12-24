package io.github.jesperandersson89.vesta

private val appIdPattern: Regex = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$")
private const val APP_ID_MAX_LENGTH: Int = 64
// Channels under vesta/ belong to the protocol.
private const val RESERVED_APP_ID: String = "vesta"

/** Mirrors C# `AppId.IsValid`: lowercase letters, digits and inner hyphens, at most 64 characters, and not `vesta`. */
public fun isValidAppId(appId: String?): Boolean =
    !appId.isNullOrEmpty() && appId != RESERVED_APP_ID && appId.length <= APP_ID_MAX_LENGTH && appIdPattern.matches(appId)

/** Rewrites the first path segment of a channel id from [from] to [to] (`vesta/` protocol channels are left alone). */
public fun remapChannel(channelId: String, from: String?, to: String?): String {
    if (from.isNullOrEmpty() || to.isNullOrEmpty() || from == to) return channelId
    return when {
        channelId.startsWith("vesta/") -> channelId
        channelId == from -> to
        channelId.startsWith("$from/") -> to + channelId.substring(from.length)
        else -> channelId
    }
}
