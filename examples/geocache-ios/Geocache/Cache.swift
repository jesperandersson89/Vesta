import Crypto
import Foundation
import Vesta

/// The app's events. Any program that knows these can take part, on any platform.
enum EventType {
    static let hide = "geocache.hide"
    static let find = "geocache.find"
    static let archive = "geocache.archive"
}

struct Geocache: Identifiable, Equatable, Sendable {
    /// The id of the event that hid it.
    let id: String
    let ownerId: String
    let name: String
    let hint: String
    let latitude: Double
    let longitude: Double
    /// Random and public. It makes the same code give another key for another cache.
    let salt: Data
    /// Finds are signed with the key from the code in the container; this is its public half.
    let findKey: Data

    var payload: JSONValue {
        [
            "name": .string(name), "hint": .string(hint), "lat": .number(latitude), "lon": .number(longitude),
            "salt": .string(Base64Url.encode(salt)), "findKey": .string(Base64Url.encode(findKey)),
        ]
    }

    init(id: String, ownerId: String, name: String, hint: String, latitude: Double, longitude: Double, salt: Data, findKey: Data) {
        self.id = id
        self.ownerId = ownerId
        self.name = name
        self.hint = hint
        self.latitude = latitude
        self.longitude = longitude
        self.salt = salt
        self.findKey = findKey
    }

    init?(_ event: VestaEvent) {
        guard event.eventType == EventType.hide, let name = event.payload["name"]?.stringValue,
            let latitude = event.payload["lat"]?.doubleValue, let longitude = event.payload["lon"]?.doubleValue,
            (-90...90).contains(latitude), (-180...180).contains(longitude),
            let salt = event.payload["salt"]?.stringValue.flatMap(Base64Url.decode), salt.count == 16,
            let findKey = event.payload["findKey"]?.stringValue.flatMap(Base64Url.decode), findKey.count == 32
        else { return nil }
        self.init(
            id: event.id, ownerId: event.clientId, name: name, hint: event.payload["hint"]?.stringValue ?? "", latitude: latitude,
            longitude: longitude, salt: salt, findKey: findKey)
    }
}

struct Find: Identifiable, Equatable, Sendable {
    let id: String
    let cacheId: String
    let finderId: String
    let finderName: String
    let note: String
    let foundAt: String
    let proof: Data

    init?(_ event: VestaEvent) {
        guard event.eventType == EventType.find, let cacheId = event.payload["cacheId"]?.stringValue,
            let proof = event.payload["proof"]?.stringValue.flatMap(Base64Url.decode)
        else { return nil }
        id = event.id
        self.cacheId = cacheId
        finderId = event.clientId
        finderName = event.payload["finder"]?.stringValue ?? ""
        note = event.payload["note"]?.stringValue ?? ""
        foundAt = event.timestamp
        self.proof = proof
    }
}

/// The code that lies in the container.
///
/// The code becomes a signing key, and the cache publishes only the public half. A find carries a signature by that key over
/// the finder's id. Everyone can check that the finder held the container, the code never leaves the phone, and nobody can
/// reuse another person's proof.
struct FindCode: Equatable, Sendable {
    // Without letters and digits that look alike on a wet piece of paper.
    private static let alphabet = Array("23456789ABCDEFGHJKMNPQRSTVWXYZ")
    // 12 characters is about 59 bits: too many to guess from the public key. The salt makes every cache a guess of its own.
    private static let length = 12

    /// In groups of four, for writing down.
    let text: String

    static func random() -> FindCode {
        var random = SystemRandomNumberGenerator()
        return FindCode(String((0..<length).map { _ in alphabet[Int.random(in: alphabet.indices, using: &random)] }))!
    }

    /// Nil when `typed` cannot be a code. Case, spaces and dashes do not matter.
    init?(_ typed: String) {
        let characters: [Character] = typed.uppercased().filter { !$0.isWhitespace && $0 != "-" }
        guard characters.count == Self.length, characters.allSatisfy(Self.alphabet.contains) else { return nil }
        text = stride(from: 0, to: Self.length, by: 4).map { String(characters[$0..<$0 + 4]) }.joined(separator: "-")
    }

    static func newSalt() -> Data { SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) } }

    func publicKey(salt: Data) throws -> Data { try key(salt).publicKey.rawRepresentation }

    func proof(for cache: Geocache, finderId: String) throws -> Data {
        try key(cache.salt).signature(for: Self.statement(cache.id, finderId))
    }

    private func key(_ salt: Data) throws -> Curve25519.Signing.PrivateKey {
        let seed = SHA256.hash(data: Data("vesta-geocache-v1\n".utf8) + salt + Data(text.utf8))
        return try Curve25519.Signing.PrivateKey(rawRepresentation: Data(seed))
    }

    static func isValid(_ find: Find, for cache: Geocache) -> Bool {
        Signing.verify(signature: find.proof, message: statement(cache.id, find.finderId), publicKey: cache.findKey)
    }

    private static func statement(_ cacheId: String, _ finderId: String) -> Data {
        Data("vesta-geocache-find-v1\n\(cacheId)\n\(finderId)".utf8)
    }
}
