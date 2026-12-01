package io.github.jesperandersson89.vesta

/** Outcome of moving to a relay the user picked. */
public data class RelayAdoptResult(
    /** True if the connection is up on the new relay and the relay accepted the app. */
    val connected: Boolean,
    /** Why it was not adopted (unreachable, namespace rejected, registration refused). */
    val failureReason: String? = null,
)

/** The per-relay inputs a user can set when moving to a relay. */
public data class RelayAdoptOptions(
    /** The app namespace to use on the new relay; null or empty keeps the app's own id. */
    val appId: String? = null,
    /** Register the namespace on the relay after connecting. */
    val registerApp: Boolean = false,
)

/** Connection events a [RelayRecoverySession] reacts to. Callbacks may arrive on any thread. */
public interface RelayRecoveryListener {
    public fun onDisconnected(reason: String) {}

    public fun onReconnected() {}

    public fun onRelaysExhausted(info: RelaysExhaustedInfo) {}
}

/** The slice of a connection that a [RelayRecoverySession] drives. */
public interface RelayRecoveryHost {
    public val relayDirectory: RelayDirectory?

    /** The connection's current ordered candidate list. */
    public val relays: List<String>

    public val activeRelay: String?

    /** Whether background reconnect keeps running underneath the recovery prompt. */
    public val autoReconnect: Boolean

    public fun addRecoveryListener(listener: RelayRecoveryListener)

    public fun removeRecoveryListener(listener: RelayRecoveryListener)

    /** Tries the current candidates again right now; true once connected. */
    public suspend fun reconnect(): Boolean

    /** Moves to the relay (and namespace) the user chose; see [RelayAdoptResult]. */
    public suspend fun adoptRelay(override: RelayOverride): RelayAdoptResult

    /** Clears the user's override and reconnects on the freshly resolved candidates; true once connected. */
    public suspend fun clearRelayOverride(): Boolean
}
