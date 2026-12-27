import CoreLocation
import Foundation
import Observation
import Vesta

/// Connects the caches to a relay. Everything works offline: what the user does is saved on the phone first and sent when
/// there is a connection.
@MainActor
@Observable
final class GeocacheModel {
    enum Problem: LocalizedError {
        case notACode
        case wrongCode

        var errorDescription: String? {
            switch self {
            case .notACode: "A code has 12 letters and digits."
            case .wrongCode: "That is not this cache's code."
            }
        }
    }

    private static let channel = "geocache/world"
    private static let keychain = Keychain(service: Bundle.main.bundleIdentifier ?? "geocache")

    private(set) var book = CacheBook.State()
    private(set) var connectionState = ConnectionState.disconnected
    /// What the relay last refused, for the user to see.
    private(set) var notice: String?
    let identity: VestaIdentity

    var nickname: String {
        didSet { UserDefaults.standard.set(nickname, forKey: "nickname") }
    }

    private var reducer = CacheBook()
    private let store: SQLiteClientEventStore
    private let connection: VestaConnection
    private var following: Task<Void, Never>?
    private var hasConnected = false

    init(relay: String = GeocacheModel.relay) throws {
        let support: URL = .applicationSupportDirectory.appending(path: "vesta")
        // A new identity is another person to everyone else, so it lives in the Keychain and not in a file.
        identity = try Self.keychain.identity()
        // A file per identity: a relay refuses events from another one, so what waits to be sent has to wait for its own.
        store = try SQLiteClientEventStore(url: support.appending(path: "\(identity.clientId).db"))
        nickname = UserDefaults.standard.string(forKey: "nickname") ?? ""
        connection = try VestaConnection(
            VestaConnectionOptions(channels: [Self.channel], identity: identity, relays: [relay], localStore: store))
    }

    /// The relay is the developer's choice and set at build time, see the README.
    nonisolated static var relay: String {
        Bundle.main.object(forInfoDictionaryKey: "VestaRelayURL") as? String ?? "ws://localhost:5150/ws"
    }

    /// Makes this phone act as the person with these recovery words from the next model on. The identity it had is gone unless
    /// its words were written down.
    static func restoreIdentity(recoveryPhrase: String) throws {
        try keychain.save(VestaIdentity(recoveryPhrase: recoveryPhrase))
    }

    var caches: [Geocache] { book.caches.values.sorted { ($0.name, $0.id) < ($1.name, $1.id) } }

    func finds(of cache: Geocache) -> [Find] { book.finds[cache.id] ?? [] }

    func isMine(_ cache: Geocache) -> Bool { cache.ownerId == identity.clientId }

    func hasFound(_ cache: Geocache) -> Bool { finds(of: cache).contains { $0.finderId == identity.clientId } }

    /// Shows what the phone already knows, then connects and follows the channel until ``stop()``. The model does this itself and
    /// not a view, because iOS can close any window while the app goes on.
    func start() {
        if following == nil { following = Task { await follow() } }
    }

    func stop() async {
        await connection.close()
        await following?.value
    }

    private func follow() async {
        // Streams only deliver what happens after they were made, so make them before connecting.
        let (events, batches, states, limits) = (connection.events, connection.eventBatches, connection.states, connection.limits)
        await loadStored()
        await connection.connect()
        hasConnected = true
        await withTaskGroup(of: Void.self) { group in
            group.addTask { for await message in events { await self.apply { $0.apply(message) } } }
            group.addTask { for await batch in batches { await self.apply { $0.apply(batch.events) } } }
            group.addTask { for await state in states { await self.setConnectionState(state) } }
            group.addTask { for await limit in limits { await self.setNotice(limit.message) } }
        }
    }

    /// iOS cuts the connection of an app in the background, and waiting for the next automatic try would feel broken.
    func resume() async {
        if hasConnected && connection.state == .disconnected { await connection.reconnect() }
    }

    func hide(name: String, hint: String, at place: CLLocationCoordinate2D) async throws -> FindCode {
        let code = FindCode.random()
        let salt: Data = FindCode.newSalt()
        let cache = Geocache(
            id: "", ownerId: identity.clientId, name: name, hint: hint, latitude: place.latitude, longitude: place.longitude,
            salt: salt, findKey: try code.publicKey(salt: salt))
        try await publish(EventType.hide, cache.payload)
        return code
    }

    func logFind(of cache: Geocache, typedCode: String, note: String) async throws {
        guard let code = FindCode(typedCode) else { throw Problem.notACode }
        guard try code.publicKey(salt: cache.salt) == cache.findKey else { throw Problem.wrongCode }
        let proof: Data = try code.proof(for: cache, finderId: identity.clientId)
        try await publish(
            EventType.find,
            [
                "cacheId": .string(cache.id), "finder": .string(nickname), "note": .string(note), "proof": .string(Base64Url.encode(proof)),
            ])
    }

    func archive(_ cache: Geocache) async throws { try await publish(EventType.archive, ["cacheId": .string(cache.id)]) }

    private func publish(_ type: String, _ payload: JSONValue) async throws {
        let event: VestaEvent = try await connection.publish(type, payload, to: Self.channel)
        apply { $0.applyLocal(event) }
    }

    private func loadStored() async {
        do {
            var next: Int64 = 0
            while case let page = try await store.events(in: Self.channel, from: next, limit: 500), let last = page.last {
                apply { $0.apply(page) }
                next = last.sequence + 1
            }
            for entry in try await store.pendingOutbox() { apply { $0.applyLocal(entry.event) } }
            await connection.updateSequences(try await store.channelPositions())
        } catch {
            notice = error.localizedDescription
        }
    }

    private func apply(_ change: @Sendable (inout CacheBook) -> Void) {
        change(&reducer)
        book = reducer.state
    }

    private func setConnectionState(_ state: ConnectionState) { connectionState = state }

    private func setNotice(_ text: String) { notice = text }
}
