import Foundation

#if canImport(FoundationNetworking)
    import FoundationNetworking
#endif

struct DiscoverableApp: Sendable, Equatable {
    var appId: String
    var ownerClientId: String
}

/// A relay's signed advertisement of itself and the apps it lists.
struct ServerDescriptor: Sendable, Equatable {
    var relayPublicKey: String
    var urls: [String]
    var apps: [DiscoverableApp]
    var issuedAt: String
    var ttlSeconds: Int64
    var acceptsUnregisteredApps: Bool?
    var signature: String?

    init(
        relayPublicKey: String, urls: [String], apps: [DiscoverableApp], issuedAt: String, ttlSeconds: Int64,
        acceptsUnregisteredApps: Bool? = nil, signature: String? = nil
    ) {
        self.relayPublicKey = relayPublicKey
        self.urls = urls
        self.apps = apps
        self.issuedAt = issuedAt
        self.ttlSeconds = ttlSeconds
        self.acceptsUnregisteredApps = acceptsUnregisteredApps
        self.signature = signature
    }

    init?(json: JSONValue) {
        guard let relayPublicKey = json["relayPublicKey"]?.stringValue, let urls = json["urls"]?.stringArray,
            let appItems = json["apps"]?.arrayValue, let issuedAt = json["issuedAt"]?.stringValue,
            let ttlSeconds = json["ttlSeconds"]?.int64Value
        else { return nil }
        let apps: [DiscoverableApp] = appItems.compactMap { item in
            guard let appId = item["appId"]?.stringValue, let owner = item["ownerClientId"]?.stringValue else { return nil }
            return DiscoverableApp(appId: appId, ownerClientId: owner)
        }
        guard apps.count == appItems.count else { return nil }
        self.init(
            relayPublicKey: relayPublicKey, urls: urls, apps: apps, issuedAt: issuedAt, ttlSeconds: ttlSeconds,
            acceptsUnregisteredApps: json["acceptsUnregisteredApps"]?.boolValue, signature: json["signature"]?.stringValue)
    }

    func signingInput() throws -> Data {
        var fields: [String: JSONValue] = [
            "apps": .array(apps.map { ["appId": .string($0.appId), "ownerClientId": .string($0.ownerClientId)] }),
            "issuedAt": .string(try Signing.normalizeTimestampForSigning(issuedAt)),
            "relayPublicKey": .string(relayPublicKey),
            "ttlSeconds": .int(ttlSeconds),
            "urls": .strings(urls),
        ]
        if let acceptsUnregisteredApps { fields["acceptsUnregisteredApps"] = .bool(acceptsUnregisteredApps) }
        return Data(try JCS.canonicalize(.object(fields)).utf8)
    }

    /// Proves which relay wrote the descriptor, not that its claims are true.
    var isAuthentic: Bool {
        guard let key = Base64Url.decode(relayPublicKey), let signature = signature.flatMap(Base64Url.decode),
            let input = try? signingInput()
        else { return false }
        return Signing.verify(signature: signature, message: input, publicKey: key)
    }

    func isExpired(at now: Date) -> Bool {
        guard let issued = Timestamps.parseSeconds(issuedAt) else { return true }
        return now.timeIntervalSince1970 > Double(issued) + Double(ttlSeconds)
    }
}

/// Asks a relay's public federation endpoints which other relays exist.
///
/// A descriptor is only used when the relay key signed it. A relay counts as hosting the app only when it names the app's
/// compiled-in owner, so a relay claiming the app under another owner is not offered as its home. Results are for showing to
/// the user, never adopted automatically. Failures give an empty list.
struct FederationClient: Sendable {
    typealias Fetch = @Sendable (URL) async throws -> Data

    private let appId: String
    private let ownerClientId: String
    private let fetch: Fetch
    private let now: @Sendable () -> Date

    init(config: VestaAppConfig, now: @escaping @Sendable () -> Date = { Date() }, fetch: @escaping Fetch = FederationClient.download) {
        appId = config.appId
        ownerClientId = Base64Url.decode(config.ownerPublicKey).map(Signing.deriveClientId(publicKey:)) ?? ""
        self.fetch = fetch
        self.now = now
    }

    /// The relays a relay knows to host this app, itself included.
    func relaysHostingApp(from baseURL: String) async -> [DiscoveredRelay] {
        // App ids are plain slugs, so they need no escaping.
        await descriptors(at: "\(baseURL)federation/apps/\(appId)").filter(\.hostsRequestedApp)
    }

    /// Every relay a relay knows about.
    func allRelays(from baseURL: String) async -> [DiscoveredRelay] {
        await descriptors(at: "\(baseURL)federation/peers")
    }

    private func descriptors(at address: String) async -> [DiscoveredRelay] {
        guard let url = URL(string: address), let data = try? await fetch(url),
            let items = (try? JSONValue.parse(data))?.arrayValue
        else { return [] }
        let today: Date = now()
        return items.compactMap(ServerDescriptor.init(json:))
            .filter { !$0.isExpired(at: today) && $0.isAuthentic }
            .sorted { (Timestamps.parseSeconds($0.issuedAt) ?? .min) > (Timestamps.parseSeconds($1.issuedAt) ?? .min) }
            .map { descriptor in
                DiscoveredRelay(
                    relayPublicKey: descriptor.relayPublicKey, urls: descriptor.urls,
                    hostsRequestedApp: descriptor.apps.contains { $0.appId == appId && $0.ownerClientId == ownerClientId },
                    issuedAt: descriptor.issuedAt, acceptsUnregisteredApps: descriptor.acceptsUnregisteredApps)
            }
    }

    private static func download(_ url: URL) async throws -> Data {
        let (data, response) = try await URLSession.shared.data(for: URLRequest(url: url, timeoutInterval: 10))
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
        return data
    }
}
