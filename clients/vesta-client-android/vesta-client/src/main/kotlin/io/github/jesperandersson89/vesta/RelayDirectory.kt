package io.github.jesperandersson89.vesta

import java.io.File
import java.time.OffsetDateTime

/**
 * Merges override + manifest relays + defaults into one ordered, de-duplicated candidate list.
 * Precedence: user override, then manifest relays, then app defaults.
 */
public fun resolveRelayCandidates(
    defaults: List<String>,
    userOverride: String? = null,
    manifestRelays: List<String>? = null,
): List<String> {
    val ordered: LinkedHashSet<String> = LinkedHashSet()
    userOverride?.takeIf { it.isNotEmpty() }?.let { ordered.add(it) }
    manifestRelays?.filter { it.isNotEmpty() }?.let { ordered.addAll(it) }
    ordered.addAll(defaults.filter { it.isNotEmpty() })
    check(ordered.isNotEmpty()) { "No relay candidates could be resolved: defaults were empty." }
    return ordered.toList()
}

/**
 * Turns an app config, the user override and the latest owner-signed manifest into an ordered relay
 * candidate list, and decides whether to trust an incoming manifest. [now] (epoch millis) decides when
 * a manifest's escape fallbacks become usable.
 */
public class RelayDirectory(
    public val config: VestaAppConfig,
    private val overrideStore: RelayOverrideStore? = null,
    private val manifestStore: ManifestStore? = null,
    public val peerCache: PeerCacheStore? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock: Any = Any()
    private var current: RelayManifest? = null
    private var pendingOverride: RelayOverride? = null

    init {
        val cached: RelayManifest? = manifestStore?.getCached()
        if (cached != null && cached.appId == config.appId && verifyManifest(cached, config.ownerPublicKey)) {
            current = cached
        }
    }

    /** The override in effect: a pending (on-probation) one wins over the persisted one. */
    public val activeOverride: RelayOverride?
        get() = synchronized(lock) { pendingOverride ?: overrideStore?.getOverride() }

    public val hasPendingOverride: Boolean
        get() = synchronized(lock) { pendingOverride != null }

    public val manifestChannel: String
        get() = manifestChannelFor(config.appId)

    public val currentManifest: RelayManifest?
        get() = synchronized(lock) { current }

    public fun resolveCandidates(): List<String> = synchronized(lock) {
        resolveRelayCandidates(
            config.defaultRelays,
            (pendingOverride ?: overrideStore?.getOverride())?.relay,
            current?.let { extractManifestRelays(it) },
        )
    }

    /** True if [manifest] is for this app, verifies against the owner key and is newer than the current one. */
    public fun tryApplyManifest(manifest: RelayManifest): Boolean = synchronized(lock) {
        if (manifest.appId != config.appId) return false
        if (!verifyManifest(manifest, config.ownerPublicKey)) return false
        val existing: RelayManifest? = current
        if (existing != null && manifest.version <= existing.version) return false
        current = manifest
        manifestStore?.save(manifest)
        true
    }

    /**
     * Sets the user's override. With [persist] false it is only held pending (probation) until
     * [commitPendingOverride]; [discardPendingOverride] restores the previous state.
     */
    public fun setUserOverride(override: RelayOverride, persist: Boolean = true) {
        synchronized(lock) {
            if (persist) {
                val store: RelayOverrideStore = overrideStore ?: throw IllegalStateException("No relay override store was configured.")
                pendingOverride = null
                store.setOverride(override)
            } else {
                pendingOverride = override
            }
        }
    }

    /** Persists the pending override. Without a store the choice stays held in memory for this session. */
    public fun commitPendingOverride() {
        synchronized(lock) {
            val pending: RelayOverride = pendingOverride ?: return
            val store: RelayOverrideStore = overrideStore ?: return
            store.setOverride(pending)
            pendingOverride = null
        }
    }

    public fun discardPendingOverride() {
        synchronized(lock) { pendingOverride = null }
    }

    /** Clears both the pending and the persisted override. */
    public fun clearUserOverride() {
        synchronized(lock) {
            pendingOverride = null
            overrideStore?.clearOverride()
        }
    }

    private fun extractManifestRelays(manifest: RelayManifest): List<String> {
        val urls: MutableList<String> = manifest.relays.sortedBy { it.priority }.mapTo(ArrayList()) { it.url }
        val nowMillis: Long = now()
        for (fallback: EscapeFallback in manifest.escapeFallbacks) {
            val validFrom: Long = try {
                OffsetDateTime.parse(fallback.validFrom).toInstant().toEpochMilli()
            } catch (_: RuntimeException) {
                continue
            }
            if (validFrom <= nowMillis) urls.add(fallback.url)
        }
        return urls
    }

    public companion object {
        /**
         * A directory with the platform's default persistence: JSON files under [directory] (named
         * `{appId}.override.json`, `.manifest.json`, `.peers.json`), or memory-only when it is null.
         */
        public fun createDefault(config: VestaAppConfig, directory: File? = null): RelayDirectory =
            if (directory == null) {
                RelayDirectory(config, InMemoryRelayOverrideStore(), InMemoryManifestStore(), InMemoryPeerCacheStore())
            } else {
                RelayDirectory(
                    config,
                    FileRelayOverrideStore(directory, config.appId),
                    FileManifestStore(directory, config.appId),
                    FilePeerCacheStore(directory, config.appId),
                )
            }
    }
}
