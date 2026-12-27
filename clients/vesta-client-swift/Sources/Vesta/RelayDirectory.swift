import Foundation

/// Turns the app config, the user's own choice and the newest owner-signed manifest into an ordered list of relays to try,
/// and decides whether to trust an incoming manifest.
public final class RelayDirectory: Sendable {
    private struct State {
        var manifest: RelayManifest?
        /// A choice on probation: used, but not saved yet.
        var pending: RelayOverride?
    }

    public let config: VestaAppConfig
    private let store: any RelayStateStore
    private let now: @Sendable () -> Date
    private let state: Locked<State>

    public convenience init(config: VestaAppConfig, store: any RelayStateStore = InMemoryRelayStateStore()) {
        self.init(config: config, store: store, now: { Date() })
    }

    init(config: VestaAppConfig, store: any RelayStateStore, now: @escaping @Sendable () -> Date) {
        self.config = config
        self.store = store
        self.now = now
        let cached: RelayManifest? = store.loadManifest()
        let trusted: Bool = cached.map { $0.appId == config.appId && $0.isValid(ownerPublicKey: config.ownerPublicKey) } ?? false
        state = Locked(State(manifest: trusted ? cached : nil))
    }

    public var manifestChannel: String { Vesta.manifestChannel(for: config.appId) }

    public var currentManifest: RelayManifest? { state.withLock { $0.manifest } }

    /// The user's choice in effect. One on probation wins over the saved one.
    public var activeOverride: RelayOverride? { state.withLock { $0.pending } ?? store.loadOverride() }

    /// The user's choice first, then manifest relays, then the app's defaults, without duplicates.
    public func resolveCandidates() -> [String] {
        let manifestRelays: [String] = currentManifest.map(relays(of:)) ?? []
        var seen: Set<String> = []
        return ([activeOverride?.relay].compactMap { $0 } + manifestRelays + config.defaultRelays)
            .filter { !$0.isEmpty && seen.insert($0).inserted }
    }

    /// True if the manifest is for this app, signed by its owner and newer than the current one.
    public func apply(_ manifest: RelayManifest) -> Bool {
        guard manifest.appId == config.appId, manifest.isValid(ownerPublicKey: config.ownerPublicKey) else { return false }
        let isNewer: Bool = state.withLock { state in
            if let current = state.manifest, manifest.version <= current.version { return false }
            state.manifest = manifest
            return true
        }
        // Failing to save only means the manifest is fetched again after a restart.
        if isNewer { try? store.saveManifest(manifest) }
        return isNewer
    }

    public func setOverride(_ relayOverride: RelayOverride) throws {
        try store.saveOverride(relayOverride)
        discardPendingOverride()
    }

    public func clearOverride() throws {
        discardPendingOverride()
        try store.saveOverride(nil)
    }

    func setPendingOverride(_ relayOverride: RelayOverride) { state.withLock { $0.pending = relayOverride } }

    func discardPendingOverride() { state.withLock { $0.pending = nil } }

    /// If saving fails, the choice stays in effect until the app is closed.
    func commitPendingOverride() {
        guard let pending = state.withLock({ $0.pending }), (try? store.saveOverride(pending)) != nil else { return }
        discardPendingOverride()
    }

    func loadPeers() -> [DiscoveredRelay] { store.loadPeers() }

    func savePeers(_ peers: [DiscoveredRelay]) { try? store.savePeers(peers) }

    private func relays(of manifest: RelayManifest) -> [String] {
        // sorted(by:) is not guaranteed to be stable, so equal priorities keep their order through the index.
        let ordered: [String] = manifest.relays.enumerated()
            .sorted { ($0.element.priority, $0.offset) < ($1.element.priority, $1.offset) }
            .map(\.element.url)
        let nowSeconds = Int64(now().timeIntervalSince1970)
        let fallbacks: [String] = manifest.escapeFallbacks
            .filter { Timestamps.parseSeconds($0.validFrom).map { $0 <= nowSeconds } ?? false }
            .map(\.url)
        return ordered + fallbacks
    }
}
