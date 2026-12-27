import Foundation

/// A client-authored event. `signature`, `volatile`, `replace` and `metadata` are transport fields and not signed.
/// Create one with ``createEvent(channelId:identity:eventType:payload:replace:parentId:metadata:volatile:)``.
public struct VestaEvent: Sendable, Hashable {
    public var id: String
    public var channelId: String
    /// ISO 8601. Only whole seconds are covered by the signature.
    public var timestamp: String
    public var clientId: String
    public var eventType: String
    public var payload: JSONValue
    public var parentId: String?
    public var signature: String?
    /// Relay to current subscribers only, never store.
    public var volatile: Bool?
    /// Replace the previous event of the same channel, client and type.
    public var replace: Bool
    /// Hints for the relay, e.g. `["ttlSeconds": 30]`.
    public var metadata: [String: JSONValue]?

    public init(
        id: String,
        channelId: String,
        timestamp: String,
        clientId: String,
        eventType: String,
        payload: JSONValue = .null,
        parentId: String? = nil,
        signature: String? = nil,
        volatile: Bool? = nil,
        replace: Bool = false,
        metadata: [String: JSONValue]? = nil
    ) {
        self.id = id
        self.channelId = channelId
        self.timestamp = timestamp
        self.clientId = clientId
        self.eventType = eventType
        self.payload = payload
        self.parentId = parentId
        self.signature = signature
        self.volatile = volatile
        self.replace = replace
        self.metadata = metadata
    }
}

extension VestaEvent {
    var expires: Bool {
        guard let ttl = metadata?["ttlSeconds"] else { return false }
        return ttl != .null
    }

    var isProtocolEvent: Bool { eventType.hasPrefix("vesta.") }
}

/// A ``VestaEvent`` with the position the relay gave it in its channel.
public struct SequencedEvent: Sendable, Hashable {
    public var event: VestaEvent
    public var sequence: Int64
    public var receivedAt: String

    public init(event: VestaEvent, sequence: Int64, receivedAt: String) {
        self.event = event
        self.sequence = sequence
        self.receivedAt = receivedAt
    }
}
