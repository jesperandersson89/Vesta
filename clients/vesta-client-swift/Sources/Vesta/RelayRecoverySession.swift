import Foundation

public enum RelayRecoveryPhase: Sendable {
    case healthy
    /// Disconnected, but not for long enough to bother the user.
    case degraded
    /// Every relay is failing: ask the user what to do.
    case exhausted
    case discovering
    case choices
    case nothingFound
    case adopting
    case failed
}

/// A relay the user can move to. Whether it holds the app's data is unknown.
public struct RelayChoice: Sendable, Equatable, Identifiable {
    public var url: String
    public var relayPublicKey: String?
    /// True if the relay verifiably advertised this app under its real owner.
    public var hostsRequestedApp: Bool
    /// True if the relay is only remembered, and did not turn up in this search.
    public var fromCache: Bool
    /// Whether the relay says it accepts apps it does not know; nil when it didn't say.
    public var acceptsUnregisteredApps: Bool?

    public var id: String { url }
}

/// What the user can set when moving to a relay.
public struct RelayAdoptOptions: Sendable, Equatable {
    /// The app namespace to use there. Nil keeps the app's own.
    public var appId: String?
    /// Register the namespace after connecting.
    public var registerApp: Bool

    public init(appId: String? = nil, registerApp: Bool = false) {
        self.appId = appId
        self.registerApp = registerApp
    }
}

/// Everything a view needs to draw the recovery prompt.
public struct RelayRecoverySnapshot: Sendable, Equatable {
    public var phase: RelayRecoveryPhase
    public var triedRelays: [RelayAttempt] = []
    public var choices: [RelayChoice] = []
    public var activeOverride: RelayOverride?
    /// Reconnecting continues while the prompt is shown.
    public var backgroundRetrying: Bool = false
    public var failedPasses: Int = 0
    public var adopting: String?
    public var failureReason: String?
    /// The relay of the last failed move, so a view can offer it again with the same input.
    public var failedRelay: String?
    public var failedOptions: RelayAdoptOptions?
}

enum RelayRecoveryEvent: Sendable {
    case connected
    case disconnected(String)
    case exhausted(RelaysExhaustedInfo)
}

/// The part of a connection that a ``RelayRecoverySession`` drives.
protocol RelayRecoveryHost: Sendable {
    var relayDirectory: RelayDirectory? { get }
    var autoReconnect: Bool { get }
    var recoveryHub: Hub<RelayRecoveryEvent> { get }
    var relays: [String] { get async }
    func reconnect() async -> Bool
    func adoptRelay(_ choice: RelayOverride) async throws -> RelayAdoptResult
    func clearRelayOverride() async throws -> Bool
}

extension VestaConnection: RelayRecoveryHost {}

/// Relay recovery without a user interface. A view draws ``snapshots`` and calls the methods.
///
/// A relay is never adopted without a call to ``adopt(_:options:)`` or ``useManual(_:options:)``.
public final class RelayRecoverySession: Sendable {
    private static let maxFederationBases = 16

    private let host: any RelayRecoveryHost
    private let directory: RelayDirectory
    private let federation: FederationClient
    private let hub: Hub<RelayRecoverySnapshot>
    private let current: Locked<RelayRecoverySnapshot>
    private let removeListener: Locked<(@Sendable () -> Void)?> = Locked(nil)

    /// The connection must have been made with an `appConfig`.
    public convenience init(connection: VestaConnection) throws { try self.init(host: connection) }

    init(host: any RelayRecoveryHost, federation: FederationClient? = nil) throws {
        guard let directory = host.relayDirectory else {
            throw VestaError.invalidArgument("RelayRecoverySession needs a connection with an appConfig.")
        }
        self.host = host
        self.directory = directory
        self.federation = federation ?? FederationClient(config: directory.config)
        let initial = RelayRecoverySnapshot(phase: .healthy, activeOverride: directory.activeOverride)
        current = Locked(initial)
        hub = Hub(initial: initial)
        let remove = host.recoveryHub.add { [weak self] event in self?.handle(event) }
        removeListener.withLock { $0 = remove }
    }

    deinit {
        removeListener.withLock { $0 }?()
        hub.finish()
    }

    public var snapshot: RelayRecoverySnapshot { current.withLock { $0 } }

    /// The current snapshot, then every change.
    public var snapshots: AsyncStream<RelayRecoverySnapshot> { hub.stream() }

    private func handle(_ event: RelayRecoveryEvent) {
        switch event {
        case .connected: reset()
        case .disconnected: update { if $0.phase == .healthy { $0.phase = .degraded } }
        case .exhausted(let info): reportExhausted(info)
        }
    }

    /// Opens the prompt for an outage that began before this session existed.
    public func reportExhausted(_ info: RelaysExhaustedInfo) {
        update {
            $0.phase = .exhausted
            $0.triedRelays = info.attempts
            $0.failedPasses = info.passes
            $0.choices = []
            $0.clearFailure()
        }
    }

    /// Tries the current relays again right now.
    public func retry() async {
        if await host.reconnect() { reset() }
    }

    /// Asks every relay that may still answer which others exist.
    public func discover() async {
        update {
            $0.phase = .discovering
            $0.choices = []
            $0.failureReason = nil
        }
        let found: [RelayChoice] = await findChoices()
        update {
            // The connection may have healed meanwhile.
            guard $0.phase == .discovering else { return }
            $0.phase = found.isEmpty ? .nothingFound : .choices
            $0.choices = found
        }
    }

    public func adopt(_ choice: RelayChoice, options: RelayAdoptOptions = RelayAdoptOptions()) async {
        await move(to: choice.url, options)
    }

    /// Moves to an address the user typed or scanned. http and https count as ws and wss.
    public func useManual(_ url: String, options: RelayAdoptOptions = RelayAdoptOptions()) async {
        guard let relay = ParsedRelayURL(url)?.webSocketURL else {
            update {
                $0.phase = .failed
                $0.failureReason = "Not a valid relay URL (expected ws://, wss://, http:// or https://)."
            }
            return
        }
        await move(to: relay, options)
    }

    /// Drops the user's choice and goes back to the app's own relays.
    public func clearOverride() async {
        if (try? await host.clearRelayOverride()) == true {
            reset()
        } else {
            update {
                $0.activeOverride = self.directory.activeOverride
                $0.failedRelay = nil
                $0.failedOptions = nil
            }
        }
    }

    /// Hides the prompt until the next outage. Reconnecting continues.
    public func dismiss() {
        update {
            $0.phase = .degraded
            $0.choices = []
            $0.clearFailure()
        }
    }

    private func move(to relay: String, _ options: RelayAdoptOptions) async {
        var options: RelayAdoptOptions = options
        let requested: String = (options.appId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        options.appId = requested.isEmpty || requested == directory.config.appId ? nil : requested
        if let appId = options.appId, !isValidAppId(appId) {
            fail(relay, options, "Invalid app namespace: use lowercase letters, digits and single hyphens (max 64 characters).")
            return
        }
        update {
            $0.phase = .adopting
            $0.adopting = relay
            $0.clearFailure()
        }
        do {
            let result: RelayAdoptResult = try await host.adoptRelay(
                RelayOverride(relay: relay, appId: options.appId, registerApp: options.registerApp))
            if result.connected { reset() } else { fail(relay, options, result.failureReason ?? "Could not connect to \(relay).") }
        } catch {
            fail(relay, options, describe(error))
        }
    }

    private func fail(_ relay: String, _ options: RelayAdoptOptions, _ reason: String) {
        update {
            $0.phase = .failed
            $0.adopting = nil
            $0.activeOverride = self.directory.activeOverride
            $0.failureReason = reason
            $0.failedRelay = relay
            $0.failedOptions = options
        }
    }

    private func findChoices() async -> [RelayChoice] {
        let cached: [DiscoveredRelay] = directory.loadPeers()
        let sources: [String] = cached.flatMap(\.urls) + directory.config.discoverySeeds + (await host.relays) + directory.config.defaultRelays
        var seen: Set<String> = []
        let bases: [String] = sources.compactMap { ParsedRelayURL($0)?.federationBaseURL }.filter { seen.insert($0).inserted }

        let live: [DiscoveredRelay] = await withTaskGroup(of: [DiscoveredRelay].self) { group in
            for base in bases.prefix(Self.maxFederationBases) {
                group.addTask { [federation] in
                    await federation.relaysHostingApp(from: base) + federation.allRelays(from: base)
                }
            }
            return await group.reduce(into: []) { $0 += $1 }
        }

        var choices: [String: RelayChoice] = [:]
        for relay in cached {
            for url in relay.urls { choices[url] = RelayChoice(relay, url: url, hosts: relay.hostsRequestedApp, fromCache: true) }
        }
        for relay in live {
            for url in relay.urls {
                let knownHost: Bool = choices[url].map { !$0.fromCache && $0.hostsRequestedApp } ?? false
                choices[url] = RelayChoice(relay, url: url, hosts: relay.hostsRequestedApp || knownHost, fromCache: false)
            }
        }

        // Relays that just failed are not useful choices.
        let failed: Set<String> = Set(snapshot.triedRelays.map(\.relay))
        func rank(_ choice: RelayChoice) -> (Int, Int, String) { (choice.hostsRequestedApp ? 0 : 1, choice.fromCache ? 1 : 0, choice.url) }
        return choices.values.filter { !failed.contains($0.url) }.sorted { rank($0) < rank($1) }
    }

    private func reset() { set { _ in RelayRecoverySnapshot(phase: .healthy, activeOverride: self.directory.activeOverride) } }

    private func update(_ change: (inout RelayRecoverySnapshot) -> Void) {
        set { snapshot in
            var snapshot = snapshot
            change(&snapshot)
            return snapshot
        }
    }

    private func set(_ next: (RelayRecoverySnapshot) -> RelayRecoverySnapshot) {
        current.withLock { snapshot in
            snapshot = next(snapshot)
            snapshot.backgroundRetrying = snapshot.phase != .healthy && snapshot.phase != .adopting && host.autoReconnect
            // Inside the lock, so a view never ends up with an older snapshot.
            hub.emit(snapshot)
        }
    }
}

extension RelayRecoverySnapshot {
    fileprivate mutating func clearFailure() {
        failureReason = nil
        failedRelay = nil
        failedOptions = nil
    }
}

extension RelayChoice {
    fileprivate init(_ relay: DiscoveredRelay, url: String, hosts: Bool, fromCache: Bool) {
        self.init(
            url: url, relayPublicKey: relay.relayPublicKey, hostsRequestedApp: hosts, fromCache: fromCache,
            acceptsUnregisteredApps: relay.acceptsUnregisteredApps)
    }
}
