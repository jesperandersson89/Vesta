package io.github.jesperandersson89.vesta

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Healthy, Degraded, Exhausted, Discovering, Choices or NothingFound, Adopting, then Healthy or Failed. */
public enum class RelayRecoveryPhase { HEALTHY, DEGRADED, EXHAUSTED, DISCOVERING, CHOICES, NOTHING_FOUND, ADOPTING, FAILED }

/** A relay the user can choose to move to. Always unverified as to whether it holds the app's data. */
public data class RelayChoice(
    val url: String,
    /** The relay's descriptor key, or null for a manually entered URL. */
    val relayPublicKey: String?,
    /** True if the relay verifiably advertised this app under the trusted owner. */
    val hostsRequestedApp: Boolean,
    /** True if only the persisted peer cache knows this relay (not confirmed live this session). */
    val fromCache: Boolean,
    /** True if the relay's signed descriptor says it runs in open mode; null if it didn't say. */
    val acceptsUnregisteredApps: Boolean? = null,
)

/** Everything a view needs to render the recovery prompt. Views hold no other state. */
public data class RelayRecoverySnapshot(
    val phase: RelayRecoveryPhase,
    val triedRelays: List<RelayAttempt> = emptyList(),
    val choices: List<RelayChoice> = emptyList(),
    val activeOverride: RelayOverride? = null,
    val backgroundRetrying: Boolean = false,
    val failedPasses: Int = 0,
    /** The relay being connected to in the [RelayRecoveryPhase.ADOPTING] phase. */
    val adopting: String? = null,
    val failureReason: String? = null,
    /** The relay of the last failed adoption, so a view can re-offer it with the inputs intact. */
    val failedRelay: String? = null,
    val failedOptions: RelayAdoptOptions? = null,
)

/**
 * Headless relay-recovery state machine. A view only renders [state] and calls the input methods
 * ([retry], [discover], [adopt], [useManual], [clearOverride], [dismiss]). A relay is never adopted
 * without an explicit [adopt] / [useManual] call, and background reconnect keeps running.
 */
public class RelayRecoverySession(
    private val host: RelayRecoveryHost,
    federation: FederationClient? = null,
) {
    private val directory: RelayDirectory =
        host.relayDirectory ?: throw IllegalArgumentException("RelayRecoverySession requires a connection with a relayDirectory attached.")
    private val federation: FederationClient = federation ?: FederationClient(directory.config)
    private val lock: Any = Any()
    private val mutableState: MutableStateFlow<RelayRecoverySnapshot> = MutableStateFlow(build(RelayRecoveryPhase.HEALTHY))

    private val listener: RelayRecoveryListener = object : RelayRecoveryListener {
        override fun onDisconnected(reason: String) {
            modify { if (it.phase == RelayRecoveryPhase.HEALTHY) it.copy(phase = RelayRecoveryPhase.DEGRADED) else it }
        }

        override fun onReconnected() {
            set(build(RelayRecoveryPhase.HEALTHY))
        }

        override fun onRelaysExhausted(info: RelaysExhaustedInfo) {
            reportExhausted(info)
        }
    }

    init {
        host.addRecoveryListener(listener)
    }

    /** The current snapshot; a view collects this. */
    public val state: StateFlow<RelayRecoverySnapshot> get() = mutableState

    public val snapshot: RelayRecoverySnapshot get() = mutableState.value

    /** The app's canonical namespace (from its config). */
    public val appId: String get() = directory.config.appId

    public fun dispose() {
        host.removeRecoveryListener(listener)
    }

    /** Opens the prompt for an outage the session didn't witness (e.g. a first connect that failed). */
    public fun reportExhausted(info: RelaysExhaustedInfo) {
        modify {
            it.copy(
                phase = RelayRecoveryPhase.EXHAUSTED,
                triedRelays = info.attempts.toList(),
                failedPasses = info.passes,
                choices = emptyList(),
                failureReason = null,
                failedRelay = null,
                failedOptions = null,
            )
        }
    }

    /** Tries the current candidates again right now. */
    public suspend fun retry() {
        if (host.reconnect()) set(build(RelayRecoveryPhase.HEALTHY))
    }

    /** Asks reachable relays (cache, seeds, known candidates) which relays host this app. */
    public suspend fun discover() {
        modify { it.copy(phase = RelayRecoveryPhase.DISCOVERING, choices = emptyList(), failureReason = null) }
        val choices: List<RelayChoice> = collectChoices()
        modify {
            it.copy(
                phase = if (choices.isNotEmpty()) RelayRecoveryPhase.CHOICES else RelayRecoveryPhase.NOTHING_FOUND,
                choices = choices,
            )
        }
    }

    /** Moves to a relay the user picked from [RelayRecoverySnapshot.choices]. */
    public suspend fun adopt(choice: RelayChoice, options: RelayAdoptOptions? = null) {
        adoptCore(choice.url, options)
    }

    /** Moves to a relay URL the user typed or scanned. Accepts ws/wss (http/https are mapped). */
    public suspend fun useManual(url: String, options: RelayAdoptOptions? = null) {
        val relay: String? = normalize(url)
        if (relay == null) {
            modify { it.copy(phase = RelayRecoveryPhase.FAILED, failureReason = INVALID_URL_MESSAGE) }
            return
        }
        adoptCore(relay, options)
    }

    /** Drops the user's override and goes back to manifest/default relays. */
    public suspend fun clearOverride() {
        val connected: Boolean = host.clearRelayOverride()
        if (connected) {
            set(build(RelayRecoveryPhase.HEALTHY))
        } else {
            modify { it.copy(activeOverride = null, failedRelay = null, failedOptions = null) }
        }
    }

    /** Hides the prompt. Background reconnect continues; the prompt returns on the next exhaustion. */
    public fun dismiss() {
        modify {
            it.copy(
                phase = RelayRecoveryPhase.DEGRADED,
                choices = emptyList(),
                failureReason = null,
                failedRelay = null,
                failedOptions = null,
            )
        }
    }

    private suspend fun adoptCore(relay: String, options: RelayAdoptOptions?) {
        val requested: String = options?.appId.orEmpty().trim()
        val registerApp: Boolean = options?.registerApp == true

        if (requested.isNotEmpty() && !isValidAppId(requested)) {
            modify {
                it.copy(
                    phase = RelayRecoveryPhase.FAILED,
                    adopting = null,
                    failureReason = INVALID_NAMESPACE_MESSAGE,
                    failedRelay = relay,
                    failedOptions = RelayAdoptOptions(requested, registerApp),
                )
            }
            return
        }
        val appId: String? = if (requested.isEmpty() || requested == directory.config.appId) null else requested

        modify {
            it.copy(
                phase = RelayRecoveryPhase.ADOPTING,
                adopting = relay,
                failureReason = null,
                failedRelay = null,
                failedOptions = null,
            )
        }

        val result: RelayAdoptResult = try {
            host.adoptRelay(RelayOverride(relay, appId, registerApp))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RelayAdoptResult(connected = false, failureReason = e.message ?: e.toString())
        }

        if (result.connected) {
            set(build(RelayRecoveryPhase.HEALTHY))
        } else {
            modify {
                it.copy(
                    phase = RelayRecoveryPhase.FAILED,
                    adopting = null,
                    activeOverride = directory.activeOverride,
                    failureReason = result.failureReason ?: "Could not connect to $relay.",
                    failedRelay = relay,
                    failedOptions = RelayAdoptOptions(appId, registerApp),
                )
            }
        }
    }

    private suspend fun collectChoices(): List<RelayChoice> {
        val config: VestaAppConfig = directory.config
        val cached: List<DiscoveredRelay> = directory.peerCache?.load().orEmpty()

        val seeds: List<String> = cached.flatMap { it.urls } + config.discoverySeeds + host.relays + config.defaultRelays
        val bases: List<String> = seeds.mapNotNull { FederationClient.toFederationBaseUrl(it) }.distinct()

        val live: List<List<DiscoveredRelay>> = coroutineScope {
            bases.take(MAX_FEDERATION_BASES).map { base: String -> async { query(base) } }.awaitAll()
        }

        val merged: LinkedHashMap<String, RelayChoice> = LinkedHashMap()
        for (peer: DiscoveredRelay in cached) {
            for (url: String in peer.urls) {
                merged[url] = RelayChoice(url, peer.relayPublicKey, peer.hostsRequestedApp, fromCache = true, peer.acceptsUnregisteredApps)
            }
        }
        for (relays: List<DiscoveredRelay> in live) {
            for (relay: DiscoveredRelay in relays) {
                for (url: String in relay.urls) {
                    val prior: RelayChoice? = merged[url]
                    val hosts: Boolean = relay.hostsRequestedApp || (prior != null && !prior.fromCache && prior.hostsRequestedApp)
                    merged[url] = RelayChoice(url, relay.relayPublicKey, hosts, fromCache = false, relay.acceptsUnregisteredApps)
                }
            }
        }

        // Relays that just failed us are not useful choices.
        val failed: Set<String> = snapshot.triedRelays.map { it.relay }.toSet()
        return merged.values
            .filter { it.url !in failed }
            .sortedWith(compareByDescending<RelayChoice> { it.hostsRequestedApp }.thenBy { it.fromCache })
    }

    private suspend fun query(base: String): List<DiscoveredRelay> =
        federation.discoverRelaysForApp(base) + federation.listAllRelays(base)

    private fun build(phase: RelayRecoveryPhase): RelayRecoverySnapshot =
        RelayRecoverySnapshot(phase = phase, activeOverride = directory.activeOverride)

    private fun modify(transform: (RelayRecoverySnapshot) -> RelayRecoverySnapshot) {
        synchronized(lock) { set(transform(mutableState.value)) }
    }

    private fun set(next: RelayRecoverySnapshot) {
        synchronized(lock) {
            val retrying: Boolean = next.phase != RelayRecoveryPhase.HEALTHY && next.phase != RelayRecoveryPhase.ADOPTING && host.autoReconnect
            mutableState.value = next.copy(backgroundRetrying = retrying)
        }
    }

    public companion object {
        private const val MAX_FEDERATION_BASES: Int = 16
        private const val INVALID_URL_MESSAGE: String = "Not a valid relay URL (expected ws://, wss://, http:// or https://)."
        private const val INVALID_NAMESPACE_MESSAGE: String =
            "Invalid app namespace: use lowercase letters, digits and single hyphens (max 64 characters)."

        /** Returns a normalized ws/wss URL, or null when [url] is not a usable relay address. */
        public fun normalize(url: String): String? {
            val parsed: ParsedRelayUrl = ParsedRelayUrl.parse(url) ?: return null
            val scheme: String = when (parsed.scheme) {
                "ws", "http" -> "ws"
                "wss", "https" -> "wss"
                else -> return null
            }
            return "$scheme://${parsed.hostAndPort}${parsed.path}${parsed.query}"
        }
    }
}
