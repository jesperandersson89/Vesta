import Crypto
import Foundation

/// What a client re-publishes on a relay that does not have it yet.
public enum HistoryCopy: Sendable {
    /// Nothing. Every device keeps its own local history.
    case off
    /// The events this device published itself, except expiring ones, those since replaced, and private history whose
    /// channel is not private on the new relay.
    case ownEvents
}

/// App-level config compiled into the app, so it can move between relays.
public struct VestaAppConfig: Sendable {
    public var appId: String
    /// The owner's base64url Ed25519 public key. Relay manifests must be signed by it.
    public var ownerPublicKey: String
    /// In preference order.
    public var defaultRelays: [String]
    /// Extra relays to ask about others when every known relay is lost.
    public var discoverySeeds: [String]
    /// Whether clients bring their history along to another relay. Turn it on only if the app's data may outlive the relay it
    /// was published on, and if its projections tolerate old events arriving late and more than once.
    public var historyCopy: HistoryCopy
    /// Narrows `historyCopy`: return false for an event that must stay behind.
    public var historyCopyFilter: (@Sendable (VestaEvent) -> Bool)?
    /// Tells relays which app this is. Set it only after the owner key was replaced, to the fingerprint from the original key.
    public var fingerprint: String

    public init(
        appId: String,
        ownerPublicKey: String,
        defaultRelays: [String],
        discoverySeeds: [String] = [],
        historyCopy: HistoryCopy = .off,
        historyCopyFilter: (@Sendable (VestaEvent) -> Bool)? = nil,
        fingerprint: String? = nil
    ) throws {
        guard let ownerKey = Base64Url.decode(ownerPublicKey), ownerKey.count == 32 else {
            throw VestaError.invalidArgument("ownerPublicKey must be a base64url Ed25519 public key.")
        }
        self.appId = appId
        self.ownerPublicKey = ownerPublicKey
        self.defaultRelays = defaultRelays
        self.discoverySeeds = discoverySeeds
        self.historyCopy = historyCopy
        self.historyCopyFilter = historyCopyFilter
        self.fingerprint = fingerprint
            ?? computeAppFingerprint(appId: appId, ownerClientId: Signing.deriveClientId(publicKey: ownerKey))
    }
}

/// Names an app independently of where it is hosted. It is public and proves nothing; it keeps clients off a relay that
/// hosts a different app under the same name.
public func computeAppFingerprint(appId: String, ownerClientId: String) -> String {
    let digest = SHA256.hash(data: Data("vesta-app-v1\n\(appId)\n\(ownerClientId)".utf8))
    return String(Base64Url.encode(Data(digest)).prefix(22))
}

/// Lowercase letters, digits and inner hyphens, at most 64 characters, and not the reserved `vesta`.
public func isValidAppId(_ appId: String) -> Bool {
    guard appId != "vesta", (1...64).contains(appId.utf8.count), !appId.hasPrefix("-"), !appId.hasSuffix("-") else { return false }
    return appId.utf8.allSatisfy { (97...122).contains($0) || (48...57).contains($0) || $0 == 45 }
}

/// Rewrites the first path segment of a channel id. Protocol channels under `vesta/` are left alone.
func remapChannel(_ channelId: String, from: String, to: String) -> String {
    if from.isEmpty || to.isEmpty || from == to || channelId.hasPrefix("vesta/") { return channelId }
    if channelId == from { return to }
    return channelId.hasPrefix(from + "/") ? to + channelId.dropFirst(from.count) : channelId
}
