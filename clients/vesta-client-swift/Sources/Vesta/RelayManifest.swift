import Foundation

/// The reserved event type of relay manifests.
public let relayManifestEventType: String = "vesta.relay-manifest"

/// The channel an app's relay manifest is published to.
public func manifestChannel(for appId: String) -> String { "\(appId)/vesta/relays" }

public struct RelayEndpoint: Sendable, Equatable {
    public var url: String
    /// Lower numbers are preferred.
    public var priority: Int
    public var label: String?

    public init(url: String, priority: Int, label: String? = nil) {
        self.url = url
        self.priority = priority
        self.label = label
    }
}

public struct EscapeFallback: Sendable, Equatable {
    public var url: String
    /// ISO 8601 instant from which clients may use this fallback.
    public var validFrom: String

    public init(url: String, validFrom: String) {
        self.url = url
        self.validFrom = validFrom
    }
}

/// An owner-signed statement of where an app's relays are. The newest valid version wins.
public struct RelayManifest: Sendable, Equatable {
    public var appId: String
    /// Lower or equal versions than the current one are rejected.
    public var version: Int
    public var issuedAt: String
    public var relays: [RelayEndpoint]
    public var escapeFallbacks: [EscapeFallback]
    public var ownerPublicKey: String
    public var signature: String?

    public init(
        appId: String, version: Int, issuedAt: String, relays: [RelayEndpoint], escapeFallbacks: [EscapeFallback] = [],
        ownerPublicKey: String = "", signature: String? = nil
    ) {
        self.appId = appId
        self.version = version
        self.issuedAt = issuedAt
        self.relays = relays
        self.escapeFallbacks = escapeFallbacks
        self.ownerPublicKey = ownerPublicKey
        self.signature = signature
    }

    public var json: JSONValue {
        var fields: [String: JSONValue] = fields(timestamp: { $0 })
        if let signature { fields["signature"] = .string(signature) }
        return .object(fields)
    }

    /// Parses an untrusted manifest. Nil when it is not shaped like one.
    public init?(json: JSONValue) {
        guard let root = json.objectValue, let appId = root.string("appId"), let version = root["version"]?.intValue,
            let issuedAt = root.string("issuedAt"), let relayItems = root["relays"]?.arrayValue
        else { return nil }

        let relays: [RelayEndpoint] = relayItems.compactMap { item in
            guard let url = item["url"]?.stringValue, let priority = item["priority"]?.intValue else { return nil }
            return RelayEndpoint(url: url, priority: priority, label: item["label"]?.stringValue)
        }
        let fallbackField: JSONValue = root["escapeFallbacks"] ?? .null
        guard let fallbackItems = fallbackField == .null ? [] : fallbackField.arrayValue else { return nil }
        let fallbacks: [EscapeFallback] = fallbackItems.compactMap { item in
            guard let url = item["url"]?.stringValue, let validFrom = item["validFrom"]?.stringValue else { return nil }
            return EscapeFallback(url: url, validFrom: validFrom)
        }
        guard relays.count == relayItems.count, fallbacks.count == fallbackItems.count else { return nil }

        self.init(
            appId: appId, version: version, issuedAt: issuedAt, relays: relays, escapeFallbacks: fallbacks,
            ownerPublicKey: root.string("ownerPublicKey") ?? "", signature: root.string("signature"))
    }

    /// Returns a copy that names `owner` and carries its signature.
    public func signed(by owner: VestaIdentity) throws -> RelayManifest {
        guard ownerPublicKey.isEmpty || ownerPublicKey == owner.publicKeyB64 else {
            throw VestaError.invalidArgument("The manifest names a different owner than the signing identity.")
        }
        var manifest: RelayManifest = self
        manifest.ownerPublicKey = owner.publicKeyB64
        manifest.signature = Base64Url.encode(try Signing.sign(manifest.signingInput(), seed: owner.privateKey))
        return manifest
    }

    /// True only when the manifest names the app's compiled-in owner key and is signed by it.
    public func isValid(ownerPublicKey expected: String) -> Bool {
        guard ownerPublicKey == expected, let key = Base64Url.decode(expected),
            let signature = signature.flatMap(Base64Url.decode), let input = try? signingInput()
        else { return false }
        return Signing.verify(signature: signature, message: input, publicKey: key)
    }

    func signingInput() throws -> Data {
        let fields: [String: JSONValue] = try fields(timestamp: Signing.normalizeTimestampForSigning)
        return Data(try JCS.canonicalize(.object(fields)).utf8)
    }

    private func fields(timestamp: (String) throws -> String) rethrows -> [String: JSONValue] {
        [
            "appId": .string(appId),
            "version": .int(version),
            "issuedAt": .string(try timestamp(issuedAt)),
            "relays": .array(
                relays.map { ["url": .string($0.url), "priority": .int($0.priority), "label": $0.label.map(JSONValue.string) ?? .null] }),
            "escapeFallbacks": .array(
                try escapeFallbacks.map { ["url": .string($0.url), "validFrom": .string(try timestamp($0.validFrom))] }),
            "ownerPublicKey": .string(ownerPublicKey),
        ]
    }
}
