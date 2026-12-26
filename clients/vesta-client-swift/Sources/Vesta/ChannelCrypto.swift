import Crypto
import Foundation

/// Decryption failed: wrong key, wrong recipient, tampered data or malformed input.
public struct ChannelCryptoError: Error, Equatable, LocalizedError {
    public var message: String

    public var errorDescription: String? { message }
}

/// A channel's symmetric key for one epoch.
public struct ChannelKey: Sendable, Equatable {
    public let epoch: Int
    /// 32 bytes.
    public let key: Data

    public init(epoch: Int, key: Data) throws {
        guard epoch >= 0, key.count == 32 else { throw ChannelCryptoError(message: "A channel key is 32 bytes with an epoch of 0 or more.") }
        self.epoch = epoch
        self.key = key
    }

    static func generate(epoch: Int) throws -> ChannelKey { try ChannelKey(epoch: epoch, key: randomBytes(32)) }
}

extension ChannelKey: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    // The defaults would print the key.
    public var description: String { "ChannelKey(epoch: \(epoch))" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["epoch": epoch]) }
}

/// A channel key sealed to one recipient. All text is base64url.
struct SealedChannelKey: Sendable, Equatable {
    var epoch: Int
    var box: SealedBox
}

/// An X25519 key pair for receiving sealed keys and boxes.
public struct ChannelKeyPair: Sendable {
    private let privateKey: Curve25519.KeyAgreement.PrivateKey

    /// The 32-byte X25519 public key.
    public var publicKey: Data { privateKey.publicKey.rawRepresentation }

    init() { privateKey = Curve25519.KeyAgreement.PrivateKey() }

    init(rawPrivateKey: Data) throws { privateKey = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: rawPrivateKey) }

    /// The pair every Vesta SDK derives from this identity.
    public init(identity: VestaIdentity) throws {
        try self.init(rawPrivateKey: hkdf(identity.privateKey, salt: Data(), info: "vesta-x25519-v1").withUnsafeBytes { Data($0) })
    }

    func agree(with peerPublicKey: Data) throws -> Data {
        guard peerPublicKey.count == 32, let peer = try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: peerPublicKey),
            let secret = try? privateKey.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes({ Data($0) }),
            // A low-order public key gives everyone the same secret.
            secret.contains(where: { $0 != 0 })
        else { throw ChannelCryptoError(message: "X25519 key agreement failed.") }
        return secret
    }
}

/// Bytes sealed to one recipient. All text is base64url.
public struct SealedBox: Sendable, Equatable {
    /// The ephemeral public key.
    public var epk: String
    /// The nonce.
    public var n: String
    /// Ciphertext and tag.
    public var ct: String

    public init(epk: String, n: String, ct: String) {
        self.epk = epk
        self.n = n
        self.ct = ct
    }

    public var json: JSONValue { ["epk": .string(epk), "n": .string(n), "ct": .string(ct)] }

    public init?(json: JSONValue) {
        guard let epk = json["epk"]?.stringValue, let n = json["n"]?.stringValue, let ct = json["ct"]?.stringValue else { return nil }
        self.init(epk: epk, n: n, ct: ct)
    }
}

/// Encrypts bytes to one recipient's X25519 public key, compatibly with the other SDKs.
///
/// The authenticated data is not carried in the box: put the context (ids, purpose, recipient) in it, and give the same when
/// opening.
public enum Sealing {
    static let boxInfo = "vesta-seal-v1"

    public static func seal(_ plaintext: Data, to recipientPublicKey: Data, authenticating aad: Data) throws -> SealedBox {
        try seal(plaintext, to: recipientPublicKey, authenticating: aad, info: boxInfo)
    }

    public static func open(_ box: SealedBox, with recipient: ChannelKeyPair, authenticating aad: Data) throws -> Data {
        try open(box, with: recipient, authenticating: aad, info: boxInfo)
    }

    static func seal(
        _ plaintext: Data, to recipientPublicKey: Data, authenticating aad: Data, info: String, ephemeral: ChannelKeyPair = ChannelKeyPair(),
        nonce: Data = randomBytes(12)
    ) throws -> SealedBox {
        let epk: Data = ephemeral.publicKey
        let key: SymmetricKey = hkdf(try ephemeral.agree(with: recipientPublicKey), salt: epk + recipientPublicKey, info: info)
        let ct: Data = try AESGCM.seal(plaintext, key: key, nonce: nonce, aad: aad)
        return SealedBox(epk: Base64Url.encode(epk), n: Base64Url.encode(nonce), ct: Base64Url.encode(ct))
    }

    static func open(_ box: SealedBox, with recipient: ChannelKeyPair, authenticating aad: Data, info: String) throws -> Data {
        guard let epk = Base64Url.decode(box.epk), let nonce = Base64Url.decode(box.n), let ct = Base64Url.decode(box.ct) else {
            throw ChannelCryptoError(message: "Malformed sealed box.")
        }
        let key: SymmetricKey = hkdf(try recipient.agree(with: epk), salt: epk + recipient.publicKey, info: info)
        return try AESGCM.open(ct, key: key, nonce: nonce, aad: aad)
    }
}

/// The primitives of encrypted channels, byte-compatible with the other SDKs.
enum ChannelCrypto {
    private static let sealInfo = "vesta-channel-key-seal-v1"

    /// The epoch an encrypted payload names, or nil when the payload is not an encrypted envelope. The same shape check as
    /// the relay's.
    static func epoch(of payload: JSONValue) -> Int? {
        guard let envelope = payload.objectValue, Set(envelope.keys) == ["enc", "kid", "n", "ct"], envelope["enc"]?.intValue == 1,
            let epoch = envelope["kid"]?.intValue, epoch >= 0, envelope.string("n").flatMap(Base64Url.decode)?.count == 12,
            envelope.string("ct").flatMap(Base64Url.decode)?.isEmpty == false
        else { return nil }
        return epoch
    }

    static func encrypt(
        _ payload: JSONValue, key: ChannelKey, channelId: String, eventId: String, eventType: String, nonce: Data = randomBytes(12)
    ) throws -> JSONValue {
        let plaintext = Data(try JCS.canonicalize(payload).utf8)
        let ct: Data = try AESGCM.seal(
            plaintext, key: SymmetricKey(data: key.key), nonce: nonce, aad: payloadAAD(channelId, eventId, eventType))
        return ["enc": 1, "kid": .int(key.epoch), "n": .string(Base64Url.encode(nonce)), "ct": .string(Base64Url.encode(ct))]
    }

    static func decrypt(_ envelope: JSONValue, key: ChannelKey, channelId: String, eventId: String, eventType: String) throws -> JSONValue {
        guard epoch(of: envelope) == key.epoch, let nonce = envelope["n"]?.stringValue.flatMap(Base64Url.decode),
            let ct = envelope["ct"]?.stringValue.flatMap(Base64Url.decode)
        else { throw ChannelCryptoError(message: "The payload is not encrypted with this key.") }
        let plaintext: Data = try AESGCM.open(
            ct, key: SymmetricKey(data: key.key), nonce: nonce, aad: payloadAAD(channelId, eventId, eventType))
        return try JSONValue.parse(plaintext)
    }

    static func seal(
        _ key: ChannelKey, channelId: String, recipientClientId: String, recipientPublicKey: Data,
        ephemeral: ChannelKeyPair = ChannelKeyPair(), nonce: Data = randomBytes(12)
    ) throws -> SealedChannelKey {
        let box: SealedBox = try Sealing.seal(
            key.key, to: recipientPublicKey, authenticating: sealAAD(channelId, key.epoch, recipientClientId), info: sealInfo,
            ephemeral: ephemeral, nonce: nonce)
        return SealedChannelKey(epoch: key.epoch, box: box)
    }

    static func open(_ sealed: SealedChannelKey, channelId: String, recipientClientId: String, recipient: ChannelKeyPair) throws -> ChannelKey {
        let key: Data = try Sealing.open(
            sealed.box, with: recipient, authenticating: sealAAD(channelId, sealed.epoch, recipientClientId), info: sealInfo)
        return try ChannelKey(epoch: sealed.epoch, key: key)
    }

    private static func payloadAAD(_ channelId: String, _ eventId: String, _ eventType: String) -> Data {
        Data("vesta-enc-v1\n\(channelId)\n\(eventId.lowercased())\n\(eventType)".utf8)
    }

    private static func sealAAD(_ channelId: String, _ epoch: Int, _ recipientClientId: String) -> Data {
        Data("vesta-channel-key-v1\n\(channelId)\n\(epoch)\n\(recipientClientId)".utf8)
    }
}

/// AES-256-GCM with the tag at the end of the ciphertext, as the other SDKs store it.
enum AESGCM {
    private static let tagLength = 16

    static func seal(_ plaintext: Data, key: SymmetricKey, nonce: Data, aad: Data = Data()) throws -> Data {
        let box: AES.GCM.SealedBox = try AES.GCM.seal(plaintext, using: key, nonce: AES.GCM.Nonce(data: nonce), authenticating: aad)
        return box.ciphertext + box.tag
    }

    static func open(_ data: Data, key: SymmetricKey, nonce: Data, aad: Data = Data()) throws -> Data {
        guard nonce.count == 12, data.count >= tagLength,
            let box = try? AES.GCM.SealedBox(
                nonce: AES.GCM.Nonce(data: nonce), ciphertext: data.dropLast(tagLength), tag: data.suffix(tagLength)),
            let plaintext = try? AES.GCM.open(box, using: key, authenticating: aad)
        else { throw ChannelCryptoError(message: "Decryption failed: wrong key or altered data.") }
        return plaintext
    }
}

func hkdf(_ secret: Data, salt: Data, info: String) -> SymmetricKey {
    HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: secret), salt: salt, info: Data(info.utf8), outputByteCount: 32)
}

func randomBytes(_ count: Int) -> Data {
    var random = SystemRandomNumberGenerator()
    return Data((0..<count).map { _ in UInt8.random(in: .min ... .max, using: &random) })
}
