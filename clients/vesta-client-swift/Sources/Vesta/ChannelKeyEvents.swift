import Foundation

/// A member asking for the channel keys.
public struct ChannelKeyRequest: Sendable, Equatable {
    public let clientId: String
    /// The member's Ed25519 public key.
    public let publicKey: Data
    /// What channel keys are sealed to.
    public let x25519PublicKey: Data
}

struct ChannelKeyGrant: Sendable, Equatable {
    let recipientClientId: String
    let keys: [SealedChannelKey]
}

/// The two signed events that hand out channel keys. Their types start with `vesta.`, so the relay lets them through
/// unencrypted.
enum ChannelKeyEvents {
    static let requestType = "vesta.channel-key-request"
    static let grantType = "vesta.channel-key"

    static func request(from identity: VestaIdentity, channelId: String, keyPair: ChannelKeyPair) throws -> VestaEvent {
        try createEvent(
            channelId: channelId, identity: identity, eventType: requestType,
            payload: ["publicKey": .string(identity.publicKeyB64), "x25519PublicKey": .string(Base64Url.encode(keyPair.publicKey))])
    }

    static func grant(
        from admin: VestaIdentity, channelId: String, recipientClientId: String, keys: [SealedChannelKey]
    ) throws -> VestaEvent {
        let sealed: [JSONValue] = keys.map { key in
            var fields: [String: JSONValue] = key.box.json.objectValue ?? [:]
            fields["epoch"] = .int(key.epoch)
            return .object(fields)
        }
        return try createEvent(
            channelId: channelId, identity: admin, eventType: grantType,
            payload: ["recipient": .string(recipientClientId), "keys": .array(sealed)])
    }

    /// Nil unless the event is signed by the key it announces, and that key belongs to the author.
    static func parseRequest(_ event: VestaEvent) -> ChannelKeyRequest? {
        guard event.eventType == requestType, let publicKey = event.payload["publicKey"]?.stringValue.flatMap(Base64Url.decode),
            let x25519 = event.payload["x25519PublicKey"]?.stringValue.flatMap(Base64Url.decode), publicKey.count == 32,
            x25519.count == 32, Signing.deriveClientId(publicKey: publicKey) == event.clientId,
            Signing.verifyEvent(event, publicKey: publicKey)
        else { return nil }
        return ChannelKeyRequest(clientId: event.clientId, publicKey: publicKey, x25519PublicKey: x25519)
    }

    /// Nil unless the event is signed by one of the trusted admins.
    static func parseGrant(_ event: VestaEvent, trusting adminPublicKeys: [Data]) -> ChannelKeyGrant? {
        guard event.eventType == grantType,
            let admin = adminPublicKeys.first(where: { Signing.deriveClientId(publicKey: $0) == event.clientId }),
            Signing.verifyEvent(event, publicKey: admin), let recipient = event.payload["recipient"]?.stringValue,
            let items = event.payload["keys"]?.arrayValue, !items.isEmpty
        else { return nil }
        let keys: [SealedChannelKey] = items.compactMap { item in
            guard let epoch = item["epoch"]?.intValue, let box = SealedBox(json: item) else { return nil }
            return SealedChannelKey(epoch: epoch, box: box)
        }
        return keys.count == items.count ? ChannelKeyGrant(recipientClientId: recipient, keys: keys) : nil
    }
}
