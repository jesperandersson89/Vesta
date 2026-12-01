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
)
