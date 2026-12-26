import Crypto
import Foundation

/// A self-sovereign Ed25519 identity. Whoever holds `privateKey` is this user, and losing it loses the account.
public struct VestaIdentity: Sendable, Hashable {
    public enum IdentityError: Error, Equatable {
        case invalidPrivateKey
        case invalidJSON
    }

    public let clientId: String
    public let publicKey: Data
    /// The 32-byte Ed25519 seed.
    public let privateKey: Data

    /// Restores an identity from its 32-byte Ed25519 seed.
    public init(privateKey seed: Data) throws {
        guard seed.count == 32, let key = try? Curve25519.Signing.PrivateKey(rawRepresentation: seed) else {
            throw IdentityError.invalidPrivateKey
        }
        publicKey = key.publicKey.rawRepresentation
        privateKey = Data(seed)
        clientId = Signing.deriveClientId(publicKey: publicKey)
    }

    private init(_ key: Curve25519.Signing.PrivateKey) {
        publicKey = key.publicKey.rawRepresentation
        privateKey = key.rawRepresentation
        clientId = Signing.deriveClientId(publicKey: publicKey)
    }

    public static func generate() -> VestaIdentity {
        VestaIdentity(Curve25519.Signing.PrivateKey())
    }

    public var publicKeyB64: String { Base64Url.encode(publicKey) }
    public var privateKeyB64: String { Base64Url.encode(privateKey) }

    /// The identity file format shared by all Vesta SDKs. Contains the private key.
    public func toJSON() -> String {
        #"{"clientId":"\#(clientId)","publicKey":"\#(publicKeyB64)","privateKey":"\#(privateKeyB64)"}"#
    }

    /// Parses ``toJSON()`` output. Only `privateKey` is read; the rest is derived again.
    public init(json: String) throws {
        guard let value = try? JSONValue.parse(json),
            let seed = value["privateKey"]?.stringValue.flatMap(Base64Url.decode)
        else { throw IdentityError.invalidJSON }
        try self.init(privateKey: seed)
    }
}

extension VestaIdentity: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    // The defaults would print the private key.
    public var description: String { "VestaIdentity(clientId: \(clientId))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["clientId": clientId]) }
}
