package io.github.jesperandersson89.vesta

/** App-level config compiled into the app for relay-independent coordination. */
public data class VestaAppConfig(
    val appId: String,
    /** The owner's Ed25519 public key (base64url): the manifest trust anchor. */
    val ownerPublicKey: String,
    /** Compiled-in default relays, in preference order. */
    val defaultRelays: List<String>,
    /** Extra relays to ask about federation peers when recovering from total relay loss. */
    val discoverySeeds: List<String> = emptyList(),
    /**
     * Whether clients bring their history along when they move to another relay. Turn it on only if the app's
     * data may outlive the relay it was published on, and if its projections tolerate old events arriving late
     * and more than once.
     */
    val historyCopy: HistoryCopy = HistoryCopy.OFF,
    /** Narrows [historyCopy]: return false for an event that must stay behind. */
    val historyCopyFilter: ((VestaEvent) -> Boolean)? = null,
    /**
     * Tells relays which app this is. Derived from [appId] and [ownerPublicKey]; set it only after the owner key was
     * replaced, to the fingerprint from the original key, which is the one relays keep.
     */
    val fingerprint: String = computeAppFingerprint(appId, Signing.deriveClientId(Base64Url.decode(ownerPublicKey))),
)

/** What a client re-publishes on a relay that does not have it yet. */
public enum class HistoryCopy {
    /** Nothing. Every device keeps its own local history. */
    OFF,

    /**
     * The events this device published itself, except expiring ones, those since replaced, and private history
     * whose channel is not private on the new relay.
     */
    OWN_EVENTS,
}
