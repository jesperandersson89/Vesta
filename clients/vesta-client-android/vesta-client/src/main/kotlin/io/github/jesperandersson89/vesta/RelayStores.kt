package io.github.jesperandersson89.vesta

/** Persists the user's local relay override: the individual escape hatch. */
public interface RelayOverrideStore {
    public fun getOverride(): RelayOverride?

    public fun setOverride(override: RelayOverride)

    public fun clearOverride()
}

/** Caches the latest verified manifest so relay resolution and anti-rollback survive restarts. */
public interface ManifestStore {
    public fun getCached(): RelayManifest?

    public fun save(manifest: RelayManifest)
}

/** Remembers verified federation peers so recovery has hints if every known relay dies. */
public interface PeerCacheStore {
    public fun load(): List<DiscoveredRelay>

    public fun save(peers: List<DiscoveredRelay>)
}

public class InMemoryRelayOverrideStore : RelayOverrideStore {
    @Volatile
    private var override: RelayOverride? = null

    override fun getOverride(): RelayOverride? = override

    override fun setOverride(override: RelayOverride) {
        this.override = override
    }

    override fun clearOverride() {
        override = null
    }
}

public class InMemoryManifestStore : ManifestStore {
    @Volatile
    private var manifest: RelayManifest? = null

    override fun getCached(): RelayManifest? = manifest

    override fun save(manifest: RelayManifest) {
        this.manifest = manifest
    }
}

public class InMemoryPeerCacheStore : PeerCacheStore {
    @Volatile
    private var peers: List<DiscoveredRelay> = emptyList()

    override fun load(): List<DiscoveredRelay> = peers

    override fun save(peers: List<DiscoveredRelay>) {
        this.peers = peers.toList()
    }
}
