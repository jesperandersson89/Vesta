package io.github.jesperandersson89.vesta

import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Everything a [VestaConnection] needs. At least one relay source is required: [appConfig] (the normal
 * case: relays come from its defaults, owner-signed manifests and the user's override), [relayDirectory],
 * [relays] or [serverUrl]. The client id comes from [clientId] or [identity].
 */
public data class VestaConnectionOptions(
    /** Channels to subscribe to on connect. */
    val channels: List<String>,
    /** The app's relay-independence config; builds a default [RelayDirectory] when none is given. */
    val appConfig: VestaAppConfig? = null,
    /** A single relay WebSocket URL, e.g. `wss://relay.example.com/ws`. */
    val serverUrl: String? = null,
    /** Ordered candidate relay URLs; supersedes [serverUrl]. */
    val relays: List<String>? = null,
    val clientId: String? = null,
    /** Enables signing, the HELLO key proof and device-group helpers; its public key is announced in HELLO. */
    val identity: VestaIdentity? = null,
    /** Explicit base64url public key to announce when there is no [identity]. */
    val publicKey: String? = null,
    val relayDirectory: RelayDirectory? = null,
    /**
     * Where the default [RelayDirectory] keeps the user's relay override, the latest manifest and the
     * federation peer cache. On Android pass a folder inside `context.filesDir`; null keeps them in memory.
     */
    val relayStateDirectory: File? = null,
    /**
     * Cache received events and queue events published while offline (flushed on the next WELCOME).
     * On Android use [SqliteClientEventStore].
     */
    val localStore: ClientEventStore? = null,
    val socketFactory: VestaSocketFactory = OkHttpSocketFactory(),
    val autoReconnect: Boolean = true,
    /** Full failed passes over the relay list that count as "exhausted" (see [VestaConnection.relaysExhausted]). */
    val relayExhaustionPasses: Int = 3,
    val initialReconnectDelayMs: Long = 1_000,
    val maxReconnectDelayMs: Long = 30_000,
    /** Known last sequence per channel, for catch-up on connect; unlisted channels start at 0. */
    val lastSequences: Map<String, Long> = emptyMap(),
    /** Context the connection's background work runs in (a dispatcher; its own job is added). */
    val coroutineContext: CoroutineContext = Dispatchers.Default,
)
