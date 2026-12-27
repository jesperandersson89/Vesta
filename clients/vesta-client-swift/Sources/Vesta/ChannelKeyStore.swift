import Crypto
import Foundation

/// Where a client keeps its channel keys and, for admins, the public keys of members, so a new key can be sealed to them.
public protocol ChannelKeyStore: Sendable {
    func keys(for channelId: String) async throws -> [ChannelKey]
    func save(_ key: ChannelKey, for channelId: String) async throws
    /// Client id to X25519 public key.
    func members(of channelId: String) async throws -> [String: Data]
    func saveMember(_ clientId: String, x25519PublicKey: Data, of channelId: String) async throws
    func removeMember(_ clientId: String, of channelId: String) async throws
}

/// For tests and short-lived sessions. The keys are gone when the app closes.
public actor InMemoryChannelKeyStore: ChannelKeyStore {
    private var keys: [String: [Int: ChannelKey]] = [:]
    private var members: [String: [String: Data]] = [:]

    public init() {}

    public func keys(for channelId: String) -> [ChannelKey] { Array((keys[channelId] ?? [:]).values) }
    public func save(_ key: ChannelKey, for channelId: String) { keys[channelId, default: [:]][key.epoch] = key }
    public func members(of channelId: String) -> [String: Data] { members[channelId] ?? [:] }
    public func saveMember(_ clientId: String, x25519PublicKey: Data, of channelId: String) {
        members[channelId, default: [:]][clientId] = x25519PublicKey
    }
    public func removeMember(_ clientId: String, of channelId: String) { members[channelId]?[clientId] = nil }
}

/// Keeps channel keys in `channel-keys.json`, encrypted with a key you supply. On Apple platforms, take that key from
/// ``Keychain/symmetricKey(named:)``.
///
/// The file is left out of device backups, because the Keychain key stays behind and nothing else opens it. On a new phone a
/// member gets its keys again from the channel, as long as it has the same identity. An admin's keys are only here.
public actor FileChannelKeyStore: ChannelKeyStore {
    // Two stores can be open on the same file, and saving a key rewrites all of it.
    private static let writeLock = NSLock()

    private let file: URL
    private let encryptionKey: SymmetricKey

    public init(directory: URL, encryptionKey: SymmetricKey) {
        file = directory.appendingPathComponent("channel-keys.json")
        self.encryptionKey = encryptionKey
    }

    public func keys(for channelId: String) throws -> [ChannelKey] {
        try entries("keys", of: channelId).compactMap { epoch, key in
            guard let epoch = Int(epoch), let key = Base64Url.decode(key) else { return nil }
            return try ChannelKey(epoch: epoch, key: key)
        }
    }

    public func save(_ key: ChannelKey, for channelId: String) throws {
        try set(Base64Url.encode(key.key), at: String(key.epoch), in: "keys", of: channelId)
    }

    public func members(of channelId: String) throws -> [String: Data] {
        try entries("members", of: channelId).compactMapValues(Base64Url.decode)
    }

    public func saveMember(_ clientId: String, x25519PublicKey: Data, of channelId: String) throws {
        try set(Base64Url.encode(x25519PublicKey), at: clientId, in: "members", of: channelId)
    }

    public func removeMember(_ clientId: String, of channelId: String) throws { try set(nil, at: clientId, in: "members", of: channelId) }

    private func entries(_ section: String, of channelId: String) throws -> [String: String] {
        (try read()[channelId]?[section]?.objectValue ?? [:]).compactMapValues(\.stringValue)
    }

    private func set(_ value: String?, at name: String, in section: String, of channelId: String) throws {
        Self.writeLock.lock()
        defer { Self.writeLock.unlock() }
        var root: [String: JSONValue] = try read()
        var channel: [String: JSONValue] = root[channelId]?.objectValue ?? [:]
        var values: [String: JSONValue] = channel[section]?.objectValue ?? [:]
        values[name] = value.map(JSONValue.string)
        channel[section] = .object(values)
        root[channelId] = .object(channel)

        let nonce: Data = randomBytes(12)
        let sealed: Data = try AESGCM.seal(Data(try JCS.canonicalize(.object(root)).utf8), key: encryptionKey, nonce: nonce)
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try (nonce + sealed).write(to: file, options: .atomic)
        #if canImport(Darwin)
            // Every write makes a new file, so this has to be set every time.
            var target: URL = file
            var attributes = URLResourceValues()
            attributes.isExcludedFromBackup = true
            try target.setResourceValues(attributes)
        #endif
    }

    // Throws on a file it cannot open: treating it as empty would overwrite keys that exist nowhere else.
    private func read() throws -> [String: JSONValue] {
        guard FileManager.default.fileExists(atPath: file.path) else { return [:] }
        let stored: Data = try Data(contentsOf: file)
        let plain: Data = try AESGCM.open(Data(stored.dropFirst(12)), key: encryptionKey, nonce: Data(stored.prefix(12)))
        return try JSONValue.parse(plain).objectValue ?? [:]
    }
}
