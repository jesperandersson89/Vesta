import Foundation

/// An immutable, client-authored event. Create one with ``createEvent(channelId:identity:eventType:payload:replace:parentId:metadata:volatile:)``.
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
    public var volatile: Bool?
    public var replace: Bool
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
