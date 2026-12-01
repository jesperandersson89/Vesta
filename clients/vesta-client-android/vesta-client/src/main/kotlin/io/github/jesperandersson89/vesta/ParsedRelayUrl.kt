package io.github.jesperandersson89.vesta

/** A relay address broken into the parts the federation and recovery code needs (WHATWG-URL-like). */
internal class ParsedRelayUrl(
    val scheme: String,
    val host: String,
    /** Null when absent or the default for [scheme]. */
    val port: Int?,
    val path: String,
    val query: String,
) {
    val hostAndPort: String get() = if (port == null) host else "$host:$port"

    companion object {
        private val pattern: Regex = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#]*)([^?#]*)(\\?[^#]*)?(#.*)?$")

        fun parse(url: String): ParsedRelayUrl? {
            val match: MatchResult = pattern.matchEntire(url.trim()) ?: return null
            val scheme: String = match.groupValues[1].lowercase()
            val authority: String = match.groupValues[2].substringAfterLast('@')
            if (authority.isEmpty() || authority.any { it.isWhitespace() }) return null
            val portSeparator: Int = authority.lastIndexOf(':')
            val hasPort: Boolean = portSeparator >= 0 && !authority.endsWith("]")
            val host: String = (if (hasPort) authority.substring(0, portSeparator) else authority).lowercase()
            if (host.isEmpty()) return null
            val port: Int? = if (hasPort) {
                val digits: String = authority.substring(portSeparator + 1)
                if (digits.isEmpty()) null else (digits.toIntOrNull()?.takeIf { it in 0..65535 } ?: return null)
            } else {
                null
            }
            val path: String = match.groupValues[3].ifEmpty { "/" }
            return ParsedRelayUrl(scheme, host, port?.takeIf { it != defaultPort(scheme) }, path, match.groupValues[4])
        }

        fun defaultPort(scheme: String): Int? = when (scheme) {
            "ws", "http" -> 80
            "wss", "https" -> 443
            else -> null
        }
    }
}
