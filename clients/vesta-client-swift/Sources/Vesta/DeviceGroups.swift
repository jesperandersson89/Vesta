import Foundation

/// What one device shows another, for example as a QR code, to start linking them. It holds nothing secret.
public struct PairingPayload: Sendable, Equatable {
    public var groupId: String
    /// The inviting device's base64url Ed25519 public key.
    public var publicKey: String
    public var serverUrl: String?

    public init(groupId: String, publicKey: String, serverUrl: String? = nil) {
        self.groupId = groupId
        self.publicKey = publicKey
        self.serverUrl = serverUrl
    }

    public func encoded() throws -> String {
        var fields: [String: JSONValue] = ["groupId": .string(groupId), "publicKey": .string(publicKey)]
        if let serverUrl { fields["serverUrl"] = .string(serverUrl) }
        // Canonical JSON happens to have the field order the other SDKs write.
        return Base64Url.encode(Data(try JCS.canonicalize(.object(fields)).utf8))
    }

    public init?(encoded: String) {
        guard let json = Base64Url.decode(encoded).flatMap({ try? JSONValue.parse($0) }), let groupId = json["groupId"]?.stringValue,
            let publicKey = json["publicKey"]?.stringValue
        else { return nil }
        self.init(groupId: groupId, publicKey: publicKey, serverUrl: json["serverUrl"]?.stringValue)
    }
}

/// The devices of one user.
public struct DeviceGroup: Sendable, Equatable {
    public var groupId: String
    /// Client id to base64url public key. The founder's is empty until another device links it.
    public var members: [String: String]

    public func isMember(_ clientId: String) -> Bool { members[clientId] != nil }
}

enum DeviceGroupEvents {
    static let announceType = "vesta.identity.announce"
    static let linkType = "vesta.identity.link"
    static let unlinkType = "vesta.identity.unlink"

    static func channel(for groupId: String) -> String { "vesta/identity/\(groupId)" }

    static func newGroupId() -> String { hex(randomBytes(16)) }

    static func announce(by identity: VestaIdentity, groupId: String, deviceName: String?) throws -> VestaEvent {
        var payload: [String: JSONValue] = ["groupId": .string(groupId)]
        if let deviceName { payload["deviceName"] = .string(deviceName) }
        return try event(announceType, by: identity, groupId: groupId, payload: payload)
    }

    static func change(
        _ eventType: String, by signer: VestaIdentity, groupId: String, target: Data, reason: String?
    ) throws -> VestaEvent {
        guard target.count == 32 else { throw VestaError.invalidArgument("The device's public key must be 32 bytes.") }
        var payload: [String: JSONValue] = [
            "groupId": .string(groupId), "targetPublicKey": .string(Base64Url.encode(target)),
            "targetClientId": .string(Signing.deriveClientId(publicKey: target)),
        ]
        if let reason { payload["reason"] = .string(reason) }
        return try event(eventType, by: signer, groupId: groupId, payload: payload)
    }

    private static func event(
        _ eventType: String, by identity: VestaIdentity, groupId: String, payload: [String: JSONValue]
    ) throws -> VestaEvent {
        guard !groupId.isEmpty, groupId.utf8.allSatisfy({ (97...122).contains($0) || (48...57).contains($0) || $0 == 45 }) else {
            throw VestaError.invalidArgument("A group id may only contain a-z, 0-9 and hyphens.")
        }
        return try createEvent(channelId: channel(for: groupId), identity: identity, eventType: eventType, payload: .object(payload))
    }
}

/// Works out who is in a device group from its events. The first device to announce itself founded the group; after that, only
/// a member can add or remove devices.
///
/// It does not check signatures. Relays do, when they require signed events.
public struct DeviceGroupProjection: EventReducer {
    public private(set) var state: DeviceGroup
    public var lastSequence: Int64 = 0

    public init(groupId: String) { state = DeviceGroup(groupId: groupId, members: [:]) }

    public mutating func reduce(_ event: VestaEvent) {
        guard event.payload["groupId"]?.stringValue == state.groupId else { return }
        if event.eventType == DeviceGroupEvents.announceType {
            if state.members.isEmpty { state.members[event.clientId] = "" }
            return
        }
        guard state.isMember(event.clientId), let target = event.payload["targetClientId"]?.stringValue else { return }
        switch event.eventType {
        case DeviceGroupEvents.linkType:
            guard let text = event.payload["targetPublicKey"]?.stringValue, let key = Base64Url.decode(text), key.count == 32,
                Signing.deriveClientId(publicKey: key) == target
            else { return }
            state.members[target] = text
        case DeviceGroupEvents.unlinkType: state.members[target] = nil
        default: break
        }
    }

    public func encodeState() throws -> JSONValue { .object(state.members.mapValues(JSONValue.string)) }

    public mutating func decodeState(_ json: JSONValue) throws {
        guard let members = json.objectValue else { throw SnapshotError.malformed }
        state.members = members.compactMapValues(\.stringValue)
    }
}

extension VestaConnection {
    /// Starts a device group with this identity as its first member. Returns the group id.
    public func createDeviceGroup(deviceName: String? = nil) async throws -> String {
        let groupId: String = DeviceGroupEvents.newGroupId()
        try await joinDeviceGroup(groupId, deviceName: deviceName)
        return groupId
    }

    /// Announces this device in a group. It becomes a member when a member links it.
    public func joinDeviceGroup(_ groupId: String, deviceName: String? = nil) async throws {
        try await publish(DeviceGroupEvents.announce(by: identity, groupId: groupId, deviceName: deviceName))
    }

    /// Adds another device to the group. This device must be a member.
    public func linkDevice(_ publicKey: Data, to groupId: String, reason: String? = nil) async throws {
        try await publish(
            DeviceGroupEvents.change(DeviceGroupEvents.linkType, by: identity, groupId: groupId, target: publicKey, reason: reason))
    }

    public func unlinkDevice(_ publicKey: Data, from groupId: String, reason: String? = nil) async throws {
        try await publish(
            DeviceGroupEvents.change(DeviceGroupEvents.unlinkType, by: identity, groupId: groupId, target: publicKey, reason: reason))
    }

    /// Reads the group's current members from the relay.
    public func deviceGroupMembers(_ groupId: String) async throws -> DeviceGroup {
        var projection = DeviceGroupProjection(groupId: groupId)
        projection.apply(try await fetchAll(DeviceGroupEvents.channel(for: groupId)))
        return projection.state
    }
}
