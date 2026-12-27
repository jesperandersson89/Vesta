import Foundation

/// The user's own relay choice, plus what the app runs with there.
public struct RelayOverride: Sendable, Equatable {
    public var relay: String
    /// The app namespace to use on that relay; nil keeps the app's own. Channels are renamed on the wire.
    public var appId: String?
    /// Register the namespace on connect.
    public var registerApp: Bool

    public init(relay: String, appId: String? = nil, registerApp: Bool = false) {
        self.relay = relay
        self.appId = appId
        self.registerApp = registerApp
    }

    var json: JSONValue {
        ["relay": .string(relay), "appId": appId.map(JSONValue.string) ?? .null, "registerApp": .bool(registerApp)]
    }

    init?(json: JSONValue) {
        guard let relay = json["relay"]?.stringValue, !relay.isEmpty else { return nil }
        let appId: String? = json["appId"]?.stringValue
        self.init(relay: relay, appId: appId?.isEmpty == true ? nil : appId, registerApp: json["registerApp"]?.boolValue ?? false)
    }
}

/// A relay found through federation. Its descriptor is verified, but it is never adopted without the user's say.
public struct DiscoveredRelay: Sendable, Equatable {
    public var relayPublicKey: String
    public var urls: [String]
    /// True when this relay verifiably hosts the app that was asked about.
    public var hostsRequestedApp: Bool
    public var issuedAt: String
    /// Whether the relay says it is open; nil when it didn't say.
    public var acceptsUnregisteredApps: Bool?

    var json: JSONValue {
        [
            "relayPublicKey": .string(relayPublicKey), "urls": .strings(urls), "hostsRequestedApp": .bool(hostsRequestedApp),
            "issuedAt": .string(issuedAt), "acceptsUnregisteredApps": acceptsUnregisteredApps.map(JSONValue.bool) ?? .null,
        ]
    }

    init?(json: JSONValue) {
        guard let relayPublicKey = json["relayPublicKey"]?.stringValue, let urls = json["urls"]?.stringArray,
            let issuedAt = json["issuedAt"]?.stringValue
        else { return nil }
        self.init(
            relayPublicKey: relayPublicKey, urls: urls, hostsRequestedApp: json["hostsRequestedApp"]?.boolValue ?? false,
            issuedAt: issuedAt, acceptsUnregisteredApps: json["acceptsUnregisteredApps"]?.boolValue)
    }

    init(relayPublicKey: String, urls: [String], hostsRequestedApp: Bool, issuedAt: String, acceptsUnregisteredApps: Bool?) {
        self.relayPublicKey = relayPublicKey
        self.urls = urls
        self.hostsRequestedApp = hostsRequestedApp
        self.issuedAt = issuedAt
        self.acceptsUnregisteredApps = acceptsUnregisteredApps
    }
}

/// What a ``RelayDirectory`` remembers between launches: the user's relay choice, the newest manifest, and other relays
/// worth asking when every known one is gone.
public protocol RelayStateStore: Sendable {
    func loadOverride() -> RelayOverride?
    /// Nil clears it.
    func saveOverride(_ relayOverride: RelayOverride?) throws
    func loadManifest() -> RelayManifest?
    func saveManifest(_ manifest: RelayManifest) throws
    func loadPeers() -> [DiscoveredRelay]
    func savePeers(_ peers: [DiscoveredRelay]) throws
}

public final class InMemoryRelayStateStore: RelayStateStore {
    private struct State {
        var relayOverride: RelayOverride?
        var manifest: RelayManifest?
        var peers: [DiscoveredRelay] = []
    }

    private let state = Locked(State())

    public init() {}

    public func loadOverride() -> RelayOverride? { state.withLock { $0.relayOverride } }
    public func saveOverride(_ relayOverride: RelayOverride?) { state.withLock { $0.relayOverride = relayOverride } }
    public func loadManifest() -> RelayManifest? { state.withLock { $0.manifest } }
    public func saveManifest(_ manifest: RelayManifest) { state.withLock { $0.manifest = manifest } }
    public func loadPeers() -> [DiscoveredRelay] { state.withLock { $0.peers } }
    public func savePeers(_ peers: [DiscoveredRelay]) { state.withLock { $0.peers = peers } }
}

/// Keeps relay state as JSON files, `{appId}.override.json`, `.manifest.json` and `.peers.json`. A missing or corrupt file
/// reads as nothing saved.
public struct FileRelayStateStore: RelayStateStore {
    private static let maxPeers = 64

    private let directory: URL
    private let appId: String

    public init(directory: URL, appId: String) {
        self.directory = directory
        self.appId = appId
    }

    public func loadOverride() -> RelayOverride? { read("override").flatMap(RelayOverride.init(json:)) }

    public func saveOverride(_ relayOverride: RelayOverride?) throws {
        if let relayOverride {
            try write("override", relayOverride.json)
        } else if FileManager.default.fileExists(atPath: file("override").path) {
            try FileManager.default.removeItem(at: file("override"))
        }
    }

    public func loadManifest() -> RelayManifest? { read("manifest").flatMap(RelayManifest.init(json:)) }

    public func saveManifest(_ manifest: RelayManifest) throws { try write("manifest", manifest.json) }

    public func loadPeers() -> [DiscoveredRelay] { (read("peers")?.arrayValue ?? []).compactMap(DiscoveredRelay.init(json:)) }

    public func savePeers(_ peers: [DiscoveredRelay]) throws { try write("peers", .array(peers.prefix(Self.maxPeers).map(\.json))) }

    private func file(_ kind: String) -> URL { directory.appendingPathComponent("\(appId).\(kind).json") }

    private func read(_ kind: String) -> JSONValue? {
        (try? Data(contentsOf: file(kind))).flatMap { try? JSONValue.parse($0) }
    }

    private func write(_ kind: String, _ json: JSONValue) throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data(try JCS.canonicalize(json).utf8).write(to: file(kind), options: .atomic)
    }
}
