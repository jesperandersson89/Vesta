package io.github.jesperandersson89.vesta

/**
 * The wire protocol version. A relay and a client only talk to each other when it is equal; it is raised only
 * for changes the other side cannot ignore.
 */
public object ProtocolVersion {
    public const val CURRENT: Int = 1

    public const val MISMATCH_CODE: String = "PROTOCOL_VERSION_MISMATCH"

    /** Explains a mismatch and says which side has to be upgraded. Version 0 means none was sent. */
    internal fun describeMismatch(relay: Int, client: Int): String =
        "The relay speaks protocol version $relay and the client version $client. " +
            "Upgrade the ${if (relay < client) "relay" else "client"}."
}
