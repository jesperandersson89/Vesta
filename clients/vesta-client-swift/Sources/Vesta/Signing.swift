import Crypto
import Foundation

/// Ed25519 and event-signing primitives, byte-compatible with the other Vesta SDKs.
public enum Signing {
    public enum SigningError: Error, Equatable {
        case invalidTimestamp(String)
    }

    /// `clientId = base64url(sha256(publicKey))[:22]`.
    public static func deriveClientId(publicKey: Data) -> String {
        String(Base64Url.encode(Data(SHA256.hash(data: publicKey))).prefix(22))
    }

    /// - Parameter seed: the 32-byte Ed25519 private key.
    public static func sign(_ message: Data, seed: Data) throws -> Data {
        try Curve25519.Signing.PrivateKey(rawRepresentation: seed).signature(for: message)
    }

    public static func verify(signature: Data, message: Data, publicKey: Data) -> Bool {
        guard let key = try? Curve25519.Signing.PublicKey(rawRepresentation: publicKey) else { return false }
        return key.isValidSignature(signature, for: message)
    }

    /// Normalizes an ISO 8601 timestamp to `yyyy-MM-ddTHH:mm:ssZ`, the form that is signed.
    public static func normalizeTimestampForSigning(_ timestamp: String) throws -> String {
        guard let seconds = Timestamps.parseSeconds(timestamp) else { throw SigningError.invalidTimestamp(timestamp) }
        return Timestamps.format(seconds: seconds)
    }

    /// The canonical bytes an event signature covers.
    public static func buildSigningInput(_ event: VestaEvent) throws -> Data {
        let fields: JSONValue = .object([
            "channelId": .string(event.channelId),
            "clientId": .string(event.clientId),
            "id": .string(event.id),
            "parentId": event.parentId.map(JSONValue.string) ?? .null,
            "payload": event.payload,
            "timestamp": .string(try normalizeTimestampForSigning(event.timestamp)),
            "type": .string(event.eventType),
        ])
        return Data(try JCS.canonicalize(fields).utf8)
    }

    public static func signEvent(_ event: VestaEvent, seed: Data) throws -> VestaEvent {
        var signed: VestaEvent = event
        signed.signature = Base64Url.encode(try sign(buildSigningInput(event), seed: seed))
        return signed
    }

    /// True when the event carries a valid signature by `publicKey`. It does not check that `clientId` belongs to
    /// the key: compare it with ``deriveClientId(publicKey:)`` yourself.
    public static func verifyEvent(_ event: VestaEvent, publicKey: Data) -> Bool {
        guard let signature = event.signature.flatMap(Base64Url.decode),
            let message = try? buildSigningInput(event)
        else { return false }
        return verify(signature: signature, message: message, publicKey: publicKey)
    }

    /// The bytes signed to answer a relay `CHALLENGE`.
    public static func buildHelloProofInput(nonce: String, clientId: String) -> Data {
        Data("vesta-hello-v1\n\(nonce)\n\(clientId)".utf8)
    }

    /// Signs a relay `CHALLENGE` nonce for a `PROVE` message.
    public static func signHelloProof(nonce: String, clientId: String, seed: Data) throws -> String {
        Base64Url.encode(try sign(buildHelloProofInput(nonce: nonce, clientId: clientId), seed: seed))
    }
}
