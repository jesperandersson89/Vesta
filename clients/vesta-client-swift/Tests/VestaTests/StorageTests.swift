import Crypto
import Foundation
import Testing

@testable import Vesta

private func item(_ id: String, _ sequence: Int64, channel: String = "a/b", replace: Bool = false, ttl: Bool = false) -> SequencedEvent {
    SequencedEvent(
        event: VestaEvent(
            id: id, channelId: channel, timestamp: "2026-01-01T00:00:00Z", clientId: "me", eventType: "status",
            payload: ["text": "h\u{e9}llo \u{2603}", "n": 1.5], replace: replace, metadata: ttl ? ["ttlSeconds": 5] : nil),
        sequence: sequence, receivedAt: "2026-01-01T00:00:01Z")
}

struct ClientEventStoreTests {
    enum Kind: CaseIterable { case memory, sqlite }

    private func make(_ kind: Kind) throws -> any ClientEventStore {
        switch kind {
        case .memory: InMemoryClientEventStore()
        case .sqlite: try SQLiteClientEventStore(path: ":memory:")
        }
    }

    @Test(arguments: Kind.allCases)
    func events_areStoredOnceAndReadInOrder(kind: Kind) async throws {
        let store = try make(kind)
        try await store.storeEvents([item("2", 2), item("1", 1), item("3", 3), item("x", 1, channel: "c/d")])
        try await store.storeEvents([item("1", 9), item("other", 2)])
        #expect(try await store.events(in: "a/b", from: 2, limit: 10) == [item("2", 2), item("3", 3)])
        #expect(try await store.events(in: "a/b", from: 0, limit: 1) == [item("1", 1)])
        // A duplicate still counts as received, or the relay would send it again every time.
        #expect(try await store.channelPositions() == ["a/b": 9, "c/d": 1])
    }

    @Test(arguments: Kind.allCases)
    func ownEvents_leaveOutReplacedAndExpiring(kind: Kind) async throws {
        let store = try make(kind)
        try await store.storeOwnEvent(item("old", 1))
        try await store.storeOwnEvent(item("new", 2, replace: true))
        try await store.storeOwnEvent(item("brief", 3, ttl: true))
        try await store.storeEvents([item("theirs", 4)])
        #expect(try await store.ownEvents(in: "a/b", after: 0, through: 10, limit: 10).map(\.event.id) == ["new"])
        #expect(try await store.ownEvents(in: "a/b", after: 2, through: 10, limit: 10).isEmpty)
    }

    @Test(arguments: Kind.allCases)
    func outbox_keepsOrderAndStatus(kind: Kind) async throws {
        let store = try make(kind)
        for id in ["a", "b", "c", "a"] { try await store.enqueue(item(id, 0).event) }
        try await store.markSent("a")
        try await store.markConfirmed("b")
        try await store.markRejected("c", code: "QUOTA_EXCEEDED")
        #expect(try await store.pendingOutbox().map { [$0.event.id, $0.status.rawValue] } == [["a", "sent"]])
        #expect(try await store.rejectedOutbox().map(\.rejectionCode) == ["QUOTA_EXCEEDED"])
    }

    @Test func outbox_unreadableEvent_doesNotHideTheOthers() async throws {
        let store = try SQLiteClientEventStore(path: ":memory:")
        let deep = VestaEvent(
            id: "deep", channelId: "a/b", timestamp: "2026-01-01T00:00:00Z", clientId: "me", eventType: "t", payload: nested(200))
        try await store.enqueue(deep)
        try await store.enqueue(item("fine", 0).event)
        #expect(try await store.pendingOutbox().map(\.event.id) == ["fine"])
    }

    @Test(arguments: Kind.allCases)
    func timelines_roundTrip(kind: Kind) async throws {
        let store = try make(kind)
        let segments = [
            TimelineSegment(epoch: "e1", relayStart: 0, localStart: 0, isPrivate: true),
            TimelineSegment(epoch: "e2", relayStart: 3, localStart: 10, copiedThrough: 7),
        ]
        try await store.saveTimeline([], for: "a/b")
        try await store.saveTimeline(segments, for: "a/b")
        #expect(try await store.timelines() == ["a/b": segments])
    }

    @Test func sqlite_reopened_keepsEverything() async throws {
        let directory = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let file = directory.appendingPathComponent("nested/vesta.db")
        do {
            let store = try SQLiteClientEventStore(url: file)
            try await store.storeEvents([item("1", 1)])
            try await store.enqueue(item("2", 0).event)
        }
        let reopened = try SQLiteClientEventStore(url: file)
        #expect(try await reopened.events(in: "a/b", from: 0, limit: 10) == [item("1", 1)])
        #expect(try await reopened.pendingOutbox().map(\.event) == [item("2", 0).event])
    }
}

struct FileStoreTests {
    @Test func channelKeys_areEncryptedOnDiskAndUnreadableWithAnotherKey() async throws {
        let directory = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let encryptionKey = SymmetricKey(size: .bits256)
        let store = FileChannelKeyStore(directory: directory, encryptionKey: encryptionKey)
        let keys = try [ChannelKey.generate(epoch: 1), ChannelKey.generate(epoch: 2)]
        for key in keys { try await store.save(key, for: "a/b") }
        try await store.saveMember("bob", x25519PublicKey: Data(repeating: 1, count: 32), of: "a/b")
        try await store.saveMember("eve", x25519PublicKey: Data(repeating: 2, count: 32), of: "a/b")
        try await store.removeMember("eve", of: "a/b")

        let reopened = FileChannelKeyStore(directory: directory, encryptionKey: encryptionKey)
        #expect(try await reopened.keys(for: "a/b").sorted { $0.epoch < $1.epoch } == keys)
        #expect(try await reopened.members(of: "a/b") == ["bob": Data(repeating: 1, count: 32)])

        let file = directory.appendingPathComponent("channel-keys.json")
        let before = try Data(contentsOf: file)
        let wrong = FileChannelKeyStore(directory: directory, encryptionKey: SymmetricKey(size: .bits256))
        await #expect(throws: ChannelCryptoError.self) { try await wrong.save(keys[0], for: "a/b") }
        #expect(try Data(contentsOf: file) == before)
    }

    @Test func channelKeys_savedFromTwoStoresAtOnce_areAllKept() async throws {
        let directory = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let encryptionKey = SymmetricKey(size: .bits256)
        try await withThrowingTaskGroup(of: Void.self) { group in
            for name in ["a/b", "c/d"] {
                group.addTask {
                    let store = FileChannelKeyStore(directory: directory, encryptionKey: encryptionKey)
                    for epoch in 0..<50 { try await store.save(.generate(epoch: epoch), for: name) }
                }
            }
            try await group.waitForAll()
        }
        let store = FileChannelKeyStore(directory: directory, encryptionKey: encryptionKey)
        #expect(try await store.keys(for: "a/b").count == 50)
        #expect(try await store.keys(for: "c/d").count == 50)
    }

    @Test func relayState_survivesRestartAndIgnoresCorruptFiles() throws {
        let directory = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = FileRelayStateStore(directory: directory, appId: "app")
        let choice = RelayOverride(relay: "wss://mine/ws", appId: "other", registerApp: true)
        try store.saveOverride(choice)
        #expect(FileRelayStateStore(directory: directory, appId: "app").loadOverride() == choice)
        try store.saveOverride(nil)
        #expect(store.loadOverride() == nil)
        try Data("{".utf8).write(to: directory.appendingPathComponent("app.manifest.json"))
        #expect(store.loadManifest() == nil)
    }
}

struct ProjectionTests {
    private func event(_ id: String, at second: Int, _ payload: JSONValue) -> SequencedEvent {
        SequencedEvent(
            event: VestaEvent(
                id: id, channelId: "a/b", timestamp: "2026-01-01T00:00:0\(second)Z", clientId: "me", eventType: "t", payload: payload),
            sequence: Int64(second), receivedAt: "")
    }

    private func map() -> LWWMap<String, Int> {
        LWWMap { event in
            guard let key = event.payload["key"]?.stringValue else { return nil }
            return event.payload["value"]?.intValue.map { .set(key, $0) } ?? .remove(key)
        }
    }

    @Test func log_localThenConfirmed_appearsOnce() {
        var log = AppendOnlyLog { $0.payload.stringValue }
        log.applyLocal(event("1", at: 1, "a").event)
        log.apply([event("1", at: 1, "a"), event("2", at: 2, "b")])
        #expect(log.state == ["a", "b"] && log.lastSequence == 2)
    }

    @Test func register_keepsTheNewestAndTheFirstOfATie() {
        var register = LWWRegister { $0.payload.stringValue }
        register.apply([event("2", at: 2, "new"), event("1", at: 1, "old"), event("3", at: 2, "tie")])
        #expect(register.state == "new")
    }

    @Test func map_lateSetAfterRemove_staysRemovedAlsoThroughASnapshot() async throws {
        var projection = map()
        projection.apply([event("1", at: 1, ["key": "x", "value": 1]), event("3", at: 3, ["key": "x"]), event("4", at: 4, ["key": "y", "value": 2])])
        let directory = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = FileProjectionStore(directory: directory)
        try await store.save(projection.snapshot(), channelId: "a/b", projectionId: "map")

        var restored = map()
        try restored.restore(#require(try await store.load(channelId: "a/b", projectionId: "map")))
        restored.apply(event("2", at: 2, ["key": "x", "value": 9]))
        #expect(restored.state == ["y": 2] && restored.lastSequence == 4)
    }

    @Test func deviceGroup_onlyMembersCanChangeIt() throws {
        let (founder, phone, stranger) = (VestaIdentity.generate(), VestaIdentity.generate(), VestaIdentity.generate())
        var group = DeviceGroupProjection(groupId: "g1")
        func link(_ target: VestaIdentity, by signer: VestaIdentity, _ type: String = DeviceGroupEvents.linkType) throws -> VestaEvent {
            try DeviceGroupEvents.change(type, by: signer, groupId: "g1", target: target.publicKey, reason: nil)
        }
        group.applyLocal(try DeviceGroupEvents.announce(by: founder, groupId: "g1", deviceName: "laptop"))
        group.applyLocal(try DeviceGroupEvents.announce(by: stranger, groupId: "g1", deviceName: nil))
        group.applyLocal(try link(stranger, by: stranger))
        #expect(group.state.members == [founder.clientId: ""])
        group.applyLocal(try link(phone, by: founder))
        #expect(group.state.isMember(phone.clientId))
        group.applyLocal(try link(founder, by: phone, DeviceGroupEvents.unlinkType))
        #expect(group.state.members == [phone.clientId: phone.publicKeyB64])
    }
}

struct RelayDirectoryTests {
    private let owner = VestaIdentity.generate()

    private func manifest(_ version: Int, _ relays: [String], fallback: EscapeFallback? = nil) throws -> RelayManifest {
        try RelayManifest(
            appId: "app", version: version, issuedAt: "2026-01-01T00:00:00Z",
            relays: relays.enumerated().map { RelayEndpoint(url: $0.element, priority: $0.offset) }, escapeFallbacks: fallback.map { [$0] } ?? []
        ).signed(by: owner)
    }

    @Test func signingInput_matchesTheOtherSDKs() throws {
        let manifest = RelayManifest(
            appId: "chess", version: 2, issuedAt: "2026-01-01T02:00:00.123+02:00", relays: [RelayEndpoint(url: "wss://a/ws", priority: 0)])
        #expect(
            String(decoding: try manifest.signingInput(), as: UTF8.self)
                == #"{"appId":"chess","escapeFallbacks":[],"issuedAt":"2026-01-01T00:00:00Z","ownerPublicKey":"","relays":[{"label":null,"priority":0,"url":"wss://a/ws"}],"version":2}"#)
    }

    @Test func candidates_followChoiceThenManifestThenDefaults() throws {
        let config = try VestaAppConfig(appId: "app", ownerPublicKey: owner.publicKeyB64, defaultRelays: ["wss://d/ws", "wss://m/ws"])
        let now = Locked(Date(timeIntervalSince1970: 1_767_225_600))
        let store = InMemoryRelayStateStore()
        let directory = RelayDirectory(config: config, store: store, now: { now.withLock { $0 } })
        let escape = EscapeFallback(url: "wss://e/ws", validFrom: "2026-06-01T00:00:00Z")
        #expect(directory.apply(try manifest(2, ["wss://m/ws"], fallback: escape)))
        #expect(!directory.apply(try manifest(2, ["wss://replay/ws"])))
        var tampered = try manifest(3, ["wss://x/ws"])
        tampered.relays[0].url = "wss://evil/ws"
        #expect(!directory.apply(tampered))
        try directory.setOverride(RelayOverride(relay: "wss://u/ws"))
        #expect(directory.resolveCandidates() == ["wss://u/ws", "wss://m/ws", "wss://d/ws"])
        now.withLock { $0 = Date(timeIntervalSince1970: 1_790_000_000) }
        #expect(directory.resolveCandidates() == ["wss://u/ws", "wss://m/ws", "wss://e/ws", "wss://d/ws"])
        #expect(RelayDirectory(config: config, store: store).currentManifest?.version == 2)
    }

    @Test func federation_dropsForgedAndExpiredAndSpotsFalseOwners() async throws {
        let config = try VestaAppConfig(appId: "app", ownerPublicKey: owner.publicKeyB64, defaultRelays: ["wss://d/ws"])
        func descriptor(_ url: String, owner clientId: String, ttl: Int64 = 3600, forged: Bool = false) throws -> JSONValue {
            let relay = VestaIdentity.generate()
            let descriptor = ServerDescriptor(
                relayPublicKey: relay.publicKeyB64, urls: [url], apps: [DiscoverableApp(appId: "app", ownerClientId: clientId)],
                issuedAt: Timestamps.now(), ttlSeconds: ttl)
            let signature = Base64Url.encode(try Signing.sign(descriptor.signingInput(), seed: (forged ? .generate() : relay).privateKey))
            return [
                "relayPublicKey": .string(relay.publicKeyB64), "urls": .strings([url]), "ttlSeconds": .int(ttl),
                "apps": [["appId": "app", "ownerClientId": .string(clientId)]], "issuedAt": .string(descriptor.issuedAt),
                "signature": .string(signature),
            ]
        }
        let body: JSONValue = .array([
            try descriptor("wss://good/ws", owner: owner.clientId), try descriptor("wss://thief/ws", owner: "someone"),
            try descriptor("wss://forged/ws", owner: owner.clientId, forged: true), try descriptor("wss://old/ws", owner: owner.clientId, ttl: -10),
        ])
        let client = FederationClient(config: config, fetch: { _ in Data(try JCS.canonicalize(body).utf8) })
        #expect(await client.relaysHostingApp(from: "https://d/").flatMap(\.urls) == ["wss://good/ws"])
        #expect(Set(await client.allRelays(from: "https://d/").flatMap(\.urls)) == ["wss://good/ws", "wss://thief/ws"])
    }
}
