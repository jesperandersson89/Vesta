import CArgon2
import Crypto
import Foundation

public enum IdentityBackupError: Error, Equatable {
    /// The password is wrong or the backup was altered.
    case wrongPassword
    case malformed(String)
    case invalidPhrase(String)
}

extension IdentityBackupError: LocalizedError {
    public var errorDescription: String? {
        switch self {
        case .wrongPassword: "Wrong password, or the backup is damaged."
        case .malformed(let text), .invalidPhrase(let text): text
        }
    }
}

/// How much work guessing a password takes. The defaults use 64 MiB and about a second.
public struct IdentityBackupOptions: Sendable, Equatable {
    public var memoryKiB: Int
    public var iterations: Int

    public init(memoryKiB: Int = 65536, iterations: Int = 3) {
        self.memoryKiB = memoryKiB
        self.iterations = iterations
    }

    // Backups are untrusted input: opening one must not be able to exhaust the device.
    func validated() throws -> IdentityBackupOptions {
        guard (8...524_288).contains(memoryKiB), (1...10).contains(iterations) else {
            throw IdentityBackupError.malformed("Unsupported Argon2id cost (memory \(memoryKiB) KiB, \(iterations) passes).")
        }
        return self
    }
}

extension VestaIdentity {
    /// Encrypts this identity with a password. Any Vesta SDK can open the result.
    public func exportEncrypted(password: String, options: IdentityBackupOptions = IdentityBackupOptions()) async throws -> String {
        let salt: Data = randomBytes(BackupBlob.saltLength)
        let material: Data = try await BackupBlob.deriveMaterial(password: password, salt: salt, cost: options)
        return try JCS.canonicalize(BackupBlob.seal(self, material: material, salt: salt, cost: options).json)
    }

    /// Opens a backup made by ``exportEncrypted(password:options:)``.
    public static func importEncrypted(_ backup: String, password: String) async throws -> VestaIdentity {
        guard let json = try? JSONValue.parse(backup) else { throw IdentityBackupError.malformed("The backup is not valid JSON.") }
        let blob: BackupBlob = try BackupBlob(json: json)
        return try blob.open(material: await BackupBlob.deriveMaterial(password: password, salt: blob.salt, cost: blob.cost))
    }

    /// 24 words that restore this identity. Whoever reads them owns it.
    public var recoveryPhrase: String {
        // 256 bits of seed and 8 bits of checksum make 24 groups of 11.
        let data = [UInt8](privateKey) + [RecoveryPhrase.checksum(privateKey)]
        return (0..<RecoveryPhrase.wordCount).map { word in
            let index: Int = (0..<11).reduce(0) { value, offset in
                let bit: Int = word * 11 + offset
                return value << 1 | Int(data[bit / 8] >> UInt8(7 - bit % 8) & 1)
            }
            return String(bip39English[index])
        }.joined(separator: " ")
    }

    /// Restores an identity from its ``recoveryPhrase``. Case and extra spaces do not matter.
    public init(recoveryPhrase: String) throws {
        let words: [Substring] = recoveryPhrase.split(whereSeparator: \.isWhitespace)
        guard words.count == RecoveryPhrase.wordCount else {
            throw IdentityBackupError.invalidPhrase("A recovery phrase has \(RecoveryPhrase.wordCount) words, not \(words.count).")
        }
        var data = [UInt8](repeating: 0, count: 33)
        for (position, word) in words.enumerated() {
            guard let index = RecoveryPhrase.indexes[Substring(word.lowercased())] else {
                throw IdentityBackupError.invalidPhrase("'\(word)' is not a recovery phrase word.")
            }
            for offset in 0..<11 where index >> (10 - offset) & 1 == 1 {
                let bit: Int = position * 11 + offset
                data[bit / 8] |= 1 << UInt8(7 - bit % 8)
            }
        }
        let seed = Data(data.prefix(32))
        guard RecoveryPhrase.checksum(seed) == data[32] else {
            throw IdentityBackupError.invalidPhrase("The words do not fit together. Check for a mistyped or misplaced word.")
        }
        try self.init(privateKey: seed)
    }
}

private enum RecoveryPhrase {
    static let wordCount = 24
    static let indexes: [Substring: Int] = Dictionary(uniqueKeysWithValues: bip39English.enumerated().map { ($0.element, $0.offset) })

    static func checksum(_ seed: Data) -> UInt8 { Data(SHA256.hash(data: seed))[0] }
}

/// The backup format shared by all SDKs: Argon2id, then AES-256-GCM.
struct BackupBlob: Sendable {
    static let saltLength = 16
    private static let format = "vesta-identity-backup"
    private static let materialLength = 64

    let clientId: String
    let cost: IdentityBackupOptions
    let salt: Data
    private let nonce: Data
    private let ciphertext: Data

    /// 64 bytes, of which the first 32 are the AES key and ``RelayBackup`` uses more.
    static func deriveMaterial(password: String, salt: Data, cost: IdentityBackupOptions) async throws -> Data {
        let cost: IdentityBackupOptions = try cost.validated()
        // Detached: about a second of work must not block the caller's actor.
        return try await Task.detached(priority: .userInitiated) {
            // NFKC, so a password typed on another keyboard gives the same bytes.
            let password = Array(password.precomposedStringWithCompatibilityMapping.utf8)
            let salt = [UInt8](salt)
            var material = [UInt8](repeating: 0, count: materialLength)
            let result: Int32 = argon2id_hash_raw(
                UInt32(cost.iterations), UInt32(cost.memoryKiB), 1, password, password.count, salt, salt.count, &material, materialLength)
            guard result == ARGON2_OK.rawValue else {
                throw IdentityBackupError.malformed("Argon2id failed: \(String(cString: argon2_error_message(result)))")
            }
            return Data(material)
        }.value
    }

    static func seal(_ identity: VestaIdentity, material: Data, salt: Data, cost: IdentityBackupOptions) throws -> BackupBlob {
        let nonce: Data = randomBytes(12)
        let ciphertext: Data = try AESGCM.seal(
            identity.privateKey, key: SymmetricKey(data: material.prefix(32)), nonce: nonce, aad: aad(identity.clientId))
        return BackupBlob(clientId: identity.clientId, cost: cost, salt: salt, nonce: nonce, ciphertext: ciphertext)
    }

    private init(clientId: String, cost: IdentityBackupOptions, salt: Data, nonce: Data, ciphertext: Data) {
        self.clientId = clientId
        self.cost = cost
        self.salt = salt
        self.nonce = nonce
        self.ciphertext = ciphertext
    }

    init(json: JSONValue) throws {
        guard json["format"]?.stringValue == Self.format else { throw IdentityBackupError.malformed("Not a Vesta identity backup.") }
        guard json["version"]?.intValue == 1, let kdf = json["kdf"], let cipher = json["cipher"], kdf["name"]?.stringValue == "argon2id",
            kdf["parallelism"]?.intValue == 1, cipher["name"]?.stringValue == "aes-256-gcm"
        else { throw IdentityBackupError.malformed("Unsupported backup version or algorithm.") }
        guard let clientId = json["clientId"]?.stringValue, let memoryKiB = kdf["memoryKiB"]?.intValue,
            let iterations = kdf["iterations"]?.intValue, let salt = kdf["salt"]?.stringValue.flatMap(Base64Url.decode),
            let nonce = cipher["nonce"]?.stringValue.flatMap(Base64Url.decode),
            let ciphertext = json["ciphertext"]?.stringValue.flatMap(Base64Url.decode), salt.count == Self.saltLength, nonce.count == 12,
            ciphertext.count == 48
        else { throw IdentityBackupError.malformed("The backup is malformed.") }
        let cost = try IdentityBackupOptions(memoryKiB: memoryKiB, iterations: iterations).validated()
        self.init(clientId: clientId, cost: cost, salt: salt, nonce: nonce, ciphertext: ciphertext)
    }

    var json: JSONValue {
        [
            "format": .string(Self.format), "version": 1, "clientId": .string(clientId),
            "kdf": [
                "name": "argon2id", "memoryKiB": .int(cost.memoryKiB), "iterations": .int(cost.iterations), "parallelism": 1,
                "salt": .string(Base64Url.encode(salt)),
            ],
            "cipher": ["name": "aes-256-gcm", "nonce": .string(Base64Url.encode(nonce))],
            "ciphertext": .string(Base64Url.encode(ciphertext)),
        ]
    }

    func open(material: Data) throws -> VestaIdentity {
        guard
            let seed = try? AESGCM.open(
                ciphertext, key: SymmetricKey(data: material.prefix(32)), nonce: nonce, aad: Self.aad(clientId))
        else { throw IdentityBackupError.wrongPassword }
        let identity = try VestaIdentity(privateKey: seed)
        guard identity.clientId == clientId else { throw IdentityBackupError.malformed("The backup does not match its client id.") }
        return identity
    }

    private static func aad(_ clientId: String) -> Data { Data("vesta-identity-backup-v1\n\(clientId)".utf8) }
}

/// A backup kept on a relay, so a user who lost every device gets the account back with a username and password.
///
/// Both the encryption key and the channel are derived from them, so nobody else can find or read it.
public struct RelayBackup: Sendable {
    static let eventType = "vesta.identity-backup"

    public let channelId: String
    /// What an account server can check instead of the password. It reveals neither the password nor the key.
    public let authSecret: String

    private let material: Data
    private let salt: Data
    private let cost: IdentityBackupOptions

    /// Takes about a second.
    public init(appId: String, username: String, password: String, options: IdentityBackupOptions = IdentityBackupOptions()) async throws {
        let name: String = username.trimmingCharacters(in: .whitespacesAndNewlines).precomposedStringWithCompatibilityMapping.lowercased()
        guard !appId.isEmpty, !name.isEmpty else { throw VestaError.invalidArgument("A relay backup needs an app id and a username.") }
        cost = options
        salt = Data(SHA256.hash(data: Data("vesta-backup-v1\n\(appId)\n\(name)".utf8))).prefix(BackupBlob.saltLength)
        material = try await BackupBlob.deriveMaterial(password: password, salt: salt, cost: options)
        channelId = "vesta/identity-backup/" + hex(material[32..<48])
        let code = HMAC<SHA256>.authenticationCode(for: Data("vesta-account-auth-v1".utf8), using: SymmetricKey(data: material))
        authSecret = Base64Url.encode(Data(code))
    }

    /// The event to publish to store the backup. It replaces an earlier one.
    public func event(for identity: VestaIdentity) throws -> VestaEvent {
        try createEvent(
            channelId: channelId, identity: identity, eventType: Self.eventType,
            payload: BackupBlob.seal(identity, material: material, salt: salt, cost: cost).json, replace: true)
    }

    /// The identity from the first event that opens. Anyone can publish junk to the channel, so the others are skipped.
    public func identity(from events: [VestaEvent]) -> VestaIdentity? {
        for event in events where event.eventType == Self.eventType && event.channelId == channelId {
            guard let blob = try? BackupBlob(json: event.payload), blob.salt == salt, blob.cost == cost else { continue }
            if let identity = try? blob.open(material: material) { return identity }
        }
        return nil
    }
}

/// Gets an identity back from its relay backup after every device was lost.
///
/// Nil means there is no backup for that username and password; a wrong password looks the same as an unknown username.
/// `connection` supplies the relays; its identity and channels are not used.
public func recoverIdentity(
    username: String, password: String, connection options: VestaConnectionOptions, appId: String? = nil,
    backupOptions: IdentityBackupOptions = IdentityBackupOptions(), connectTimeout: Duration = .seconds(15)
) async throws -> VestaIdentity? {
    guard let appId = appId ?? options.appConfig?.appId else {
        throw VestaError.invalidArgument("recoverIdentity needs an appId or connection options with an appConfig.")
    }
    let backup = try await RelayBackup(appId: appId, username: username, password: password, options: backupOptions)
    var options: VestaConnectionOptions = options
    options.identity = .generate()
    options.channels = []
    options.lastSequences = [:]
    options.localStore = nil
    let connection = try VestaConnection(options)
    do {
        try await connection.connect(timeout: connectTimeout)
        let events: [SequencedEvent] = try await connection.fetchAll(backup.channelId)
        await connection.close()
        return backup.identity(from: events.map(\.event))
    } catch {
        await connection.close()
        throw error
    }
}

extension VestaConnection {
    /// Connects and waits until a relay has accepted, trying each one if need be.
    public func connect(timeout: Duration) async throws {
        if isConnected { return }
        let ready = Deferred<Void>()
        let reason = Locked("no answer")
        let removeState = onConnected { ready.complete(()) }
        let removeFailed = onAttemptFailed { failure in reason.withLock { $0 = failure.reason } }
        defer {
            removeState()
            removeFailed()
        }
        connect()
        guard try await ready.value(within: timeout) != nil else {
            throw VestaError.timeout("Could not connect to a relay: \(reason.withLock { $0 })")
        }
    }
}
