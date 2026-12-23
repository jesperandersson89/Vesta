package io.github.jesperandersson89.vesta

/**
 * The wire protocol version. A relay serves every client that is not newer than itself; it is raised only for
 * changes an older relay cannot ignore.
 */
public object ProtocolVersion {
    public const val CURRENT: Int = 1

    public const val MISMATCH_CODE: String = "PROTOCOL_VERSION_MISMATCH"

    /** Explains why a client cannot use an older relay. Version 0 means none was sent. */
    internal fun describeMismatch(relay: Int, client: Int): String =
        "The relay speaks protocol version $relay, but the client needs $client. Upgrade the relay."
}
