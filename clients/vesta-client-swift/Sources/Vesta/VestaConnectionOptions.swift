import Foundation

/// Everything a ``VestaConnection`` needs. Give it relays through `appConfig` (the normal case) or `relays`.
public struct VestaConnectionOptions: Sendable {
    /// Channels to subscribe to on connect.
    public var channels: [String]
    /// Signs events, proves who is connecting and gives the client id.
    public var identity: VestaIdentity
    /// Relays then come from its defaults, owner-signed manifests and the user's own choice.
    public var appConfig: VestaAppConfig?
    /// Relay WebSocket URLs to try in order, instead of those from `appConfig`.
    public var relays: [String]
    /// Where the user's relay choice and the newest manifest are kept. In memory when nil.
    public var relayStateDirectory: URL?
    /// Caches received events and queues what is published offline.
    public var localStore: (any ClientEventStore)?
    public var socketFactory: any VestaSocketFactory
    public var autoReconnect: Bool
    /// How long a relay may take to accept a connection before it counts as failed and the next one is tried.
    public var handshakeTimeout: Duration
    /// Full failed passes over the relay list before ``VestaConnection/relaysExhausted`` reports an outage.
    public var relayExhaustionPasses: Int
    public var initialReconnectDelay: Duration
    public var maxReconnectDelay: Duration
    /// The last sequence the app has seen per channel; the relay sends what came after. Channels without one start from the
    /// beginning. An app that reads its history from `localStore` passes ``ClientEventStore/channelPositions()``.
    public var lastSequences: [String: Int64]

    public init(
        channels: [String],
        identity: VestaIdentity,
        appConfig: VestaAppConfig? = nil,
        relays: [String] = [],
        relayStateDirectory: URL? = nil,
        localStore: (any ClientEventStore)? = nil,
        socketFactory: any VestaSocketFactory = URLSessionSocketFactory(),
        autoReconnect: Bool = true,
        handshakeTimeout: Duration = .seconds(15),
        relayExhaustionPasses: Int = 3,
        initialReconnectDelay: Duration = .seconds(1),
        maxReconnectDelay: Duration = .seconds(30),
        lastSequences: [String: Int64] = [:]
    ) {
        self.channels = channels
        self.identity = identity
        self.appConfig = appConfig
        self.relays = relays
        self.relayStateDirectory = relayStateDirectory
        self.localStore = localStore
        self.socketFactory = socketFactory
        self.autoReconnect = autoReconnect
        self.handshakeTimeout = handshakeTimeout
        self.relayExhaustionPasses = relayExhaustionPasses
        self.initialReconnectDelay = initialReconnectDelay
        self.maxReconnectDelay = maxReconnectDelay
        self.lastSequences = lastSequences
    }
}

public enum ConnectionState: Sendable {
    case disconnected
    case connecting
    case connected
}

/// A failed attempt to connect to one relay.
public struct RelayAttempt: Sendable, Equatable {
    public var relay: String
    public var reason: String
}

/// Every relay has failed `passes` full passes, which the client cannot heal on its own.
public struct RelaysExhaustedInfo: Sendable, Equatable {
    public var attempts: [RelayAttempt]
    public var passes: Int
}

/// The outcome of moving to a relay the user picked.
public struct RelayAdoptResult: Sendable, Equatable {
    public var connected: Bool
    public var failureReason: String?
}
