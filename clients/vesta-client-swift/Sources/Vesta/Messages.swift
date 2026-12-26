import Foundation

public enum ChannelVisibility: String, Sendable {
    case `public`
    /// Only members read and publish.
    case `private`
    /// Anyone reads, only members publish.
    case broadcast
}

public enum ChannelRole: String, Sendable {
    case member
    case admin
    case reader
}

/// Which app a client says it is: the namespace it uses on this relay, and its ``computeAppFingerprint(appId:ownerClientId:)``.
struct AppClaim: Sendable, Equatable {
    var id: String
    var fingerprint: String
}

struct HelloMessage: Sendable, Equatable {
    var clientId: String
    var channels: [String]
    var lastSequences: [String: Int64]
    var publicKey: String?
    var proofSupported: Bool
    /// Last-seen sequence per channel, per relay epoch. The client does not know which numbering it will meet before
    /// `WELCOME`, so it offers what it has.
    var positions: [String: [String: Int64]]
    var client: String?
    var app: AppClaim?
}

/// Client to relay messages.
enum ClientMessage: Sendable, Equatable {
    case hello(HelloMessage)
    case prove(signature: String)
    /// With `isPrivate`, the relay must refuse the event unless the channel is private there, instead of creating it as public.
    case publish(channelId: String, event: VestaEvent, isPrivate: Bool)
    case subscribe(channelId: String, fromSequence: Int64?)
    case unsubscribe(channelId: String)
    case fetch(channelId: String, fromSequence: Int64, toSequence: Int64?, limit: Int?)
    case createChannel(channelId: String, visibility: ChannelVisibility, members: [String], encrypted: Bool)
    case grantAccess(channelId: String, clientId: String, role: ChannelRole)
    case revokeAccess(channelId: String, clientId: String)
    case registerApp(appId: String, fingerprint: String?)
    case deleteChannel(channelId: String)

    var json: JSONValue {
        switch self {
        case .hello(let hello):
            var fields: [String: JSONValue] = [
                "type": "HELLO",
                "protocolVersion": .int(ProtocolVersion.current),
                "clientId": .string(hello.clientId),
                "channels": .strings(hello.channels),
                "lastSequences": .object(hello.lastSequences.mapValues { .int($0) }),
                "publicKey": hello.publicKey.map(JSONValue.string) ?? .null,
            ]
            if let client = hello.client { fields["client"] = .string(client) }
            if !hello.positions.isEmpty {
                fields["positions"] = .object(hello.positions.mapValues { .object($0.mapValues { .int($0) }) })
            }
            if hello.proofSupported { fields["proofSupported"] = true }
            if let app = hello.app { fields["app"] = ["id": .string(app.id), "fingerprint": .string(app.fingerprint)] }
            return .object(fields)
        case .prove(let signature):
            return ["type": "PROVE", "signature": .string(signature)]
        case .publish(let channelId, let event, let isPrivate):
            var fields: [String: JSONValue] = ["type": "PUBLISH", "channelId": .string(channelId), "event": event.json]
            if isPrivate { fields["private"] = true }
            return .object(fields)
        case .subscribe(let channelId, let from):
            return ["type": "SUBSCRIBE", "channelId": .string(channelId), "fromSequence": from.map { .int($0) } ?? .null]
        case .unsubscribe(let channelId):
            return ["type": "UNSUBSCRIBE", "channelId": .string(channelId)]
        case .fetch(let channelId, let from, let to, let limit):
            return [
                "type": "FETCH", "channelId": .string(channelId), "fromSequence": .int(from),
                "toSequence": to.map { .int($0) } ?? .null, "limit": limit.map { .int($0) } ?? .null,
            ]
        case .createChannel(let channelId, let visibility, let members, let encrypted):
            var fields: [String: JSONValue] = [
                "type": "CREATE_CHANNEL", "channelId": .string(channelId), "visibility": .string(visibility.rawValue),
                "initialMembers": .strings(members),
            ]
            if encrypted { fields["encrypted"] = true }
            return .object(fields)
        case .grantAccess(let channelId, let clientId, let role):
            return [
                "type": "GRANT_ACCESS", "channelId": .string(channelId), "clientId": .string(clientId),
                "role": .string(role.rawValue),
            ]
        case .revokeAccess(let channelId, let clientId):
            return ["type": "REVOKE_ACCESS", "channelId": .string(channelId), "clientId": .string(clientId)]
        case .registerApp(let appId, let fingerprint):
            var fields: [String: JSONValue] = ["type": "REGISTER_APP", "appId": .string(appId)]
            if let fingerprint { fields["fingerprint"] = .string(fingerprint) }
            return .object(fields)
        case .deleteChannel(let channelId):
            return ["type": "DELETE_CHANNEL", "channelId": .string(channelId)]
        }
    }

    /// The frame to send. Throws when a payload holds a number JSON cannot express.
    func encoded() throws -> String {
        // The relay reads `type` to know what the rest is, so it has to come first.
        var fields: [String: JSONValue] = json.objectValue ?? [:]
        let type: String = try JCS.canonicalize(fields.removeValue(forKey: "type") ?? .null)
        let rest: Substring = try JCS.canonicalize(.object(fields)).dropFirst()
        return "{\"type\":\(type)" + (rest == "}" ? "" : ",") + rest
    }
}

public struct WelcomeMessage: Sendable, Equatable {
    public var serverId: String
    public var channels: [String]
    /// 0 when the relay sent none.
    public var protocolVersion: Int
    /// Optional relay capabilities, see ``RelayFeatures``.
    public var features: [String]
    /// Identifies the sequence numbering of this relay's database.
    public var epoch: String
    public var latestSequences: [String: Int64]
    public var privateChannels: [String]
}

public struct EventMessage: Sendable, Equatable {
    public var channelId: String
    public var event: VestaEvent
    public var sequence: Int64
    public var receivedAt: String
}

public struct EventsBatchMessage: Sendable, Equatable {
    public var channelId: String
    public var events: [SequencedEvent]
    /// Where the page ends. It can be past the last of `events`, because unreadable ones are left out. Nil for an empty page.
    public var lastSequence: Int64?
}

/// A publish was stored, or a control request succeeded.
public struct AckMessage: Sendable, Equatable {
    static let nilEventId: String = "00000000-0000-0000-0000-000000000000"

    public var channelId: String
    public var eventId: String
    public var sequence: Int64
    /// Whether the channel is private here; only sent when the relay had not said so before.
    public var isPrivate: Bool?

    /// True for the reply to a register, create, grant, revoke or delete request, which carries no event.
    public var isControl: Bool { eventId == Self.nilEventId }
}

public struct ErrorMessage: Sendable, Equatable {
    public var code: String
    public var message: String
    public var eventId: String?
    public var channelId: String?

    public init(code: String, message: String, eventId: String? = nil, channelId: String? = nil) {
        self.code = code
        self.message = message
        self.eventId = eventId
        self.channelId = channelId
    }
}

/// Relay to client messages.
enum ServerMessage: Sendable, Equatable {
    case challenge(nonce: String)
    case welcome(WelcomeMessage)
    case event(EventMessage)
    case eventsBatch(EventsBatchMessage, unreadable: Int)
    /// An event with a payload this client cannot represent.
    case unreadableEvent(channelId: String)
    case ack(AckMessage)
    case error(ErrorMessage)

    /// Nil for malformed JSON and for message types this SDK does not know.
    init?(frame: String) {
        guard let root = (try? JSONValue.parse(frame))?.objectValue, let type = root.string("type") else { return nil }
        switch type {
        case "CHALLENGE":
            guard let nonce = root.string("nonce") else { return nil }
            self = .challenge(nonce: nonce)
        case "WELCOME":
            guard let serverId = root.string("serverId") else { return nil }
            self = .welcome(
                WelcomeMessage(
                    serverId: serverId,
                    channels: root["channels"]?.stringArray ?? [],
                    protocolVersion: root["protocolVersion"]?.intValue ?? 0,
                    features: root["features"]?.stringArray ?? [],
                    epoch: root.string("epoch") ?? "",
                    latestSequences: root["latestSequences"]?.objectValue?.compactMapValues(\.sequenceValue) ?? [:],
                    privateChannels: root["privateChannels"]?.stringArray ?? []))
        case "EVENT":
            guard let channelId = root.string("channelId"), let sequence = root["sequence"]?.sequenceValue else { return nil }
            guard let event = root["event"].flatMap(VestaEvent.init(json:)) else {
                self = .unreadableEvent(channelId: channelId)
                return
            }
            self = .event(
                EventMessage(channelId: channelId, event: event, sequence: sequence, receivedAt: root.string("receivedAt") ?? ""))
        case "EVENTS_BATCH":
            guard let channelId = root.string("channelId"), let items = root["events"]?.arrayValue else { return nil }
            let events: [SequencedEvent] = items.compactMap(SequencedEvent.init(json:))
            let lastSequence: Int64? = items.compactMap { $0["sequence"]?.sequenceValue }.max()
            self = .eventsBatch(
                EventsBatchMessage(channelId: channelId, events: events, lastSequence: lastSequence), unreadable: items.count - events.count)
        case "ACK":
            guard let eventId = root.string("eventId") else { return nil }
            self = .ack(
                AckMessage(
                    channelId: root.string("channelId") ?? "", eventId: eventId, sequence: root["sequence"]?.sequenceValue ?? 0,
                    isPrivate: root["private"]?.boolValue))
        case "ERROR":
            guard let code = root.string("code") else { return nil }
            self = .error(
                ErrorMessage(
                    code: code, message: root.string("message") ?? "", eventId: root.string("eventId"),
                    channelId: root.string("channelId")))
        default:
            return nil
        }
    }
}

extension VestaEvent {
    /// The wire form, also used by the local stores.
    public var json: JSONValue {
        var fields: [String: JSONValue] = [
            "id": .string(id), "channelId": .string(channelId), "timestamp": .string(timestamp),
            "clientId": .string(clientId), "eventType": .string(eventType), "payload": payload,
        ]
        if let parentId { fields["parentId"] = .string(parentId) }
        if let signature { fields["signature"] = .string(signature) }
        if let volatile { fields["volatile"] = .bool(volatile) }
        if replace { fields["replace"] = true }
        if let metadata { fields["metadata"] = .object(metadata) }
        return .object(fields)
    }

    public init?(json: JSONValue) {
        guard let root = json.objectValue, let id = root.string("id"), let channelId = root.string("channelId"),
            let timestamp = root.string("timestamp"), let clientId = root.string("clientId"),
            let eventType = root.string("eventType"), json.isRepresentable
        else { return nil }
        self.init(
            id: id, channelId: channelId, timestamp: timestamp, clientId: clientId, eventType: eventType,
            payload: root["payload"] ?? .null, parentId: root.string("parentId"), signature: root.string("signature"),
            volatile: root["volatile"]?.boolValue, replace: root["replace"]?.boolValue ?? false,
            metadata: root["metadata"]?.objectValue)
    }
}

extension SequencedEvent {
    public var json: JSONValue { ["event": event.json, "sequence": .int(sequence), "receivedAt": .string(receivedAt)] }

    public init?(json: JSONValue) {
        guard let event = json["event"].flatMap(VestaEvent.init(json:)), let sequence = json["sequence"]?.sequenceValue else { return nil }
        self.init(event: event, sequence: sequence, receivedAt: json["receivedAt"]?.stringValue ?? "")
    }
}
