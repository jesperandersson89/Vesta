import Foundation
import Testing

@testable import Vesta

private let main = "wss://main/ws"
private let backup = "wss://backup/ws"
private let chat = "app/chat"

struct ConnectionTests {
    private let relay = FakeRelay("main")
    private let second = FakeRelay("backup")
    private let identity = VestaIdentity.generate()

    private func connection(
        store: (any ClientEventStore)? = nil, identity: VestaIdentity? = nil, relays: [String] = [main, backup], channels: [String] = [chat],
        autoReconnect: Bool = true, handshakeTimeout: Duration = .seconds(60), reconnectDelay: Duration = .milliseconds(5)
    ) throws -> VestaConnection {
        try VestaConnection(
            VestaConnectionOptions(
                channels: channels, identity: identity ?? self.identity,
                appConfig: VestaAppConfig(appId: "app", ownerPublicKey: self.identity.publicKeyB64, defaultRelays: relays),
                localStore: store, socketFactory: FakeRelays(relays: [main: relay, backup: second]), autoReconnect: autoReconnect,
                handshakeTimeout: handshakeTimeout, initialReconnectDelay: reconnectDelay, maxReconnectDelay: max(reconnectDelay, .milliseconds(20))))
    }

    private func event(_ text: String) throws -> VestaEvent {
        try createEvent(channelId: chat, identity: identity, eventType: "app.message", payload: ["text": .string(text)])
    }

    @Test func connect_sendsHelloWithIdentityAndAppClaim() async throws {
        let connection = try connection()
        try await connection.connect(timeout: .seconds(60))
        let hello = try #require(relay.received("HELLO").first)
        #expect(hello["clientId"] == .string(identity.clientId))
        #expect(hello["publicKey"] == .string(identity.publicKeyB64))
        #expect(hello["proofSupported"] == true)
        #expect(hello["client"] == .string("vesta-swift/\(vestaSDKVersion)"))
        #expect(hello["app"]?["fingerprint"] == .string(computeAppFingerprint(appId: "app", ownerClientId: identity.clientId)))
        await connection.close()
    }

    @Test func publish_betweenTwoClients_isDeliveredWithoutLoss() async throws {
        let bob = try connection(identity: .generate())
        let received = Collected(bob.events)
        try await bob.connect(timeout: .seconds(60))
        let alice = try connection()
        try await alice.connect(timeout: .seconds(60))
        for index in 0..<200 { try await alice.publish("app.message", .int(index), to: chat) }
        try await eventually("all events") { received.all.count == 200 }
        #expect(received.all.map(\.event.payload) == (0..<200).map { .int($0) })
        #expect(received.all.allSatisfy { Signing.verifyEvent($0.event, publicKey: identity.publicKey) })
        await alice.close()
        await bob.close()
    }

    @Test func publish_offline_isQueuedAndSentOnConnect() async throws {
        let store = InMemoryClientEventStore()
        let connection = try connection(store: store)
        let queued = try event("offline")
        try await connection.publish(queued)
        #expect(await store.pendingOutbox().map(\.event) == [queued])
        try await connection.connect(timeout: .seconds(60))
        try await eventually("empty outbox") { await store.pendingOutbox().isEmpty }
        #expect(relay.ids(chat) == [queued.id])
        #expect(await store.events(in: chat, from: 0, limit: 10).map(\.event) == [queued])
        await connection.close()
    }

    @Test func publish_nestedDeeperThanRelaysRead_throwsAndIsNotQueued() async throws {
        let store = InMemoryClientEventStore()
        let connection = try connection(store: store)
        // The event itself is the first of the 61 levels.
        try await connection.publish("app.message", nested(60), to: chat)
        await #expect(throws: VestaError.self) { try await connection.publish("app.message", nested(61), to: chat) }
        #expect(await store.pendingOutbox().map(\.event.payload) == [nested(60)])
    }

    @Test func publish_offlineWithoutStore_throws() async throws {
        let connection = try connection()
        await #expect(throws: VestaError.notConnected) { try await connection.publish(event("lost")) }
    }

    @Test func publish_permanentlyRefused_isDeadLetteredAndReported() async throws {
        relay.state.withLock { $0.refuse = { _ in VestaErrorCode.quotaExceeded } }
        let store = InMemoryClientEventStore()
        let connection = try connection(store: store)
        try await connection.publish(event("too much"))
        let limits = Collected(connection.limits)
        try await connection.connect(timeout: .seconds(60))
        try await eventually("limit") { limits.all.count == 1 }
        #expect(limits.all[0].code == VestaErrorCode.quotaExceeded && !limits.all[0].isTransient)
        #expect(await store.pendingOutbox().isEmpty)
        #expect(await store.rejectedOutbox().map(\.rejectionCode) == [VestaErrorCode.quotaExceeded])
        await connection.close()
    }

    @Test func lostConnection_reconnectsAndCatchesUp() async throws {
        let connection = try connection()
        let batches = Collected(connection.eventBatches)
        let reconnected = Collected(connection.reconnected)
        try await connection.connect(timeout: .seconds(60))
        relay.append(try event("missed"))
        relay.dropConnections()
        try await eventually("reconnect") { reconnected.all.count == 1 }
        try await eventually("catch-up") { batches.all.flatMap(\.events).count == 1 }
        await connection.close()
    }

    @Test func unreachableRelay_failsOverToTheNext() async throws {
        relay.state.withLock { $0.isDown = true }
        let connection = try connection()
        try await connection.connect(timeout: .seconds(60))
        #expect(await connection.activeRelay == backup)
        await connection.close()
    }

    @Test func everyRelayDown_reportsOneOutageAndHealsByItself() async throws {
        for relay in [relay, second] { relay.state.withLock { $0.isDown = true } }
        let connection = try connection()
        let outages = Collected(connection.relaysExhausted)
        let session = try RelayRecoverySession(connection: connection)
        await connection.connect()
        try await eventually("outage") { session.snapshot.phase == .exhausted }
        #expect(session.snapshot.triedRelays.map(\.relay) == [main, backup])
        #expect(session.snapshot.backgroundRetrying)
        try await eventually("report") { !outages.all.isEmpty }
        try await settle()
        #expect(outages.all.count == 1)

        second.state.withLock { $0.isDown = false }
        try await eventually("healed") { session.snapshot.phase == .healthy }
        await connection.close()
    }

    @Test func olderRelay_isRefusedWithAReason() async throws {
        relay.state.withLock { $0.protocolVersion = 0 }
        let connection = try connection(relays: [main], autoReconnect: false)
        let failures = Collected(connection.relayAttemptFailed)
        await connection.connect()
        try await eventually("failure") { failures.all.count == 1 }
        #expect(failures.all[0].reason.hasPrefix(ProtocolVersion.mismatchCode))
        await connection.close()
    }

    @Test func fetchAll_relayWithSmallerPages_returnsEverything() async throws {
        for index in 0..<8 { relay.append(try event("\(index)")) }
        let connection = try connection(channels: [])
        try await connection.connect(timeout: .seconds(60))
        #expect(try await connection.fetchAll(chat).map(\.sequence) == Array(1...8))
        await connection.close()
    }

    @Test func manifest_fromOwner_movesEveryClientAndForgeriesAreIgnored() async throws {
        let forged = try RelayManifest(
            appId: "app", version: 9, issuedAt: "2026-01-01T00:00:00Z", relays: [RelayEndpoint(url: "wss://evil/ws", priority: 0)]
        ).signed(by: .generate())
        relay.append(
            try createEvent(channelId: "app/vesta/relays", identity: .generate(), eventType: relayManifestEventType, payload: forged.json))
        let member = try connection(identity: .generate())
        let applied = Collected(member.manifestApplied)
        try await member.connect(timeout: .seconds(60))
        let owner = try connection()
        try await owner.connect(timeout: .seconds(60))
        try await owner.publishRelayManifest(relays: [main])
        try await owner.publishRelayManifest(relays: [backup])
        try await eventually("manifests") { applied.all.map(\.version) == [1, 2] }
        #expect(await member.relays == [backup, main])
        #expect(await owner.relays == [backup, main])
        await owner.close()
        await member.close()
    }

    @Test func adoptRelay_underAnotherNamespace_registersAndRenamesChannels() async throws {
        second.state.withLock { $0.hostedApps = [] }
        let connection = try connection(relays: [main])
        try await connection.connect(timeout: .seconds(60))
        let session = try RelayRecoverySession(connection: connection)
        await session.useManual("https://backup/ws", options: RelayAdoptOptions(appId: "my-app", registerApp: true))
        #expect(session.snapshot.phase == .healthy)
        #expect(connection.relayDirectory?.activeOverride == RelayOverride(relay: backup, appId: "my-app", registerApp: true))

        let acks = Collected(connection.acks)
        let published = try event("hello")
        try await connection.publish(published)
        try await eventually("ACK") { acks.all.contains { $0.eventId == published.id && $0.channelId == chat } }
        let stored = try #require(second.state.withLock { $0.logs["my-app/chat"]?.first?.event })
        #expect(stored.channelId == "my-app/chat" && Signing.verifyEvent(stored, publicKey: identity.publicKey))
        await connection.close()
    }

    @Test func adoptRelay_thatRefusesTheApp_goesBackAndSavesNothing() async throws {
        second.state.withLock { $0.hostedApps = [] }
        let connection = try connection(relays: [main])
        try await connection.connect(timeout: .seconds(60))
        let result = try await connection.adoptRelay(RelayOverride(relay: backup, appId: "other"))
        #expect(!result.connected)
        try await eventually("return to the old relay") { connection.isConnected }
        #expect(await connection.activeRelay == main)
        #expect(connection.relayDirectory?.activeOverride == nil)
        await connection.close()
    }

    @Test func publish_justBeforeTheConnectionDies_isSentAgain() async throws {
        let store = InMemoryClientEventStore()
        let connection = try connection(store: store)
        try await connection.connect(timeout: .seconds(60))
        relay.state.withLock { $0.losesEvents = true }
        let published = try event("nearly lost")
        try await connection.publish(published)
        try await eventually("event taken") { !relay.received("PUBLISH").isEmpty }
        relay.state.withLock { $0.losesEvents = false }
        relay.dropConnections()
        try await eventually("event stored") { relay.ids(chat) == [published.id] }
        try await eventually("empty outbox") { await store.pendingOutbox().isEmpty }
        await connection.close()
    }

    @Test func publish_refusedWhileOnline_isDeadLettered() async throws {
        let store = InMemoryClientEventStore()
        let connection = try connection(store: store)
        try await connection.connect(timeout: .seconds(60))
        relay.state.withLock { $0.refuse = { _ in VestaErrorCode.quotaExceeded } }
        try await connection.publish(event("too much"))
        try await eventually("dead letter") { await store.rejectedOutbox().count == 1 }
        await connection.close()
    }

    @Test func volatileEvent_isDeliveredButNeverStored() async throws {
        let store = InMemoryClientEventStore()
        let connection = try connection(store: store)
        let received = Collected(connection.events)
        try await connection.connect(timeout: .seconds(60))
        try await connection.publish("app.typing", to: chat, volatile: true)
        #expect(await store.pendingOutbox().isEmpty)
        var theirs = try event("typing")
        theirs.volatile = true
        relay.broadcast(#"{"type":"EVENT","channelId":"app/chat","sequence":0,"event":"# + (try JCS.canonicalize(theirs.json)) + "}")
        try await eventually("delivery") { received.all.count == 1 }
        #expect(await store.events(in: chat, from: 0, limit: 10).isEmpty)
        await connection.close()
    }

    @Test func disconnect_whileWelcomeIsBeingSaved_staysDisconnected() async throws {
        let store = SlowStore()
        let connection = try connection(store: store)
        await connection.connect()
        try await eventually("save") { store.isSaving }
        await connection.disconnect()
        store.finish()
        try await settle()
        #expect(connection.state == .disconnected)
        await connection.close()
    }

    @Test func reconnect_closedWhileWaiting_returns() async throws {
        for relay in [relay, second] { relay.state.withLock { $0.isDown = true } }
        let connection = try connection(reconnectDelay: .seconds(600))
        let failures = Collected(connection.relayAttemptFailed)
        let waiting = Task { await connection.reconnect() }
        try await eventually("failure") { !failures.all.isEmpty }
        await connection.close()
        #expect(await waiting.value == false)
        #expect(await connection.reconnect() == false)
        await #expect(throws: VestaError.self) { try await connection.adoptRelay(RelayOverride(relay: backup)) }
    }

    @Test func silentServer_isGivenUpForTheNextRelay() async throws {
        relay.state.withLock { $0.isSilent = true }
        let connection = try connection(handshakeTimeout: .milliseconds(300))
        // The healthy relay has to answer within the short timeout as well, so allow a slow machine several rounds.
        await connection.connect()
        try await eventually("failover") { connection.isConnected }
        #expect(await connection.activeRelay == backup)
        await connection.close()
    }

    @Test func hostileSequence_isIgnoredInsteadOfCrashing() async throws {
        let connection = try connection()
        let received = Collected(connection.events)
        try await connection.connect(timeout: .seconds(60))
        let json: String = try JCS.canonicalize(event("hello").json)
        for sequence in ["9223372036854774784", "-5", "1e300"] {
            relay.broadcast(#"{"type":"EVENT","channelId":"app/chat","sequence":\#(sequence),"event":\#(json)}"#)
        }
        relay.broadcast(#"{"type":"EVENT","channelId":"app/chat","sequence":1,"event":\#(json)}"#)
        try await eventually("sane event") { received.all.count == 1 }
        #expect(received.all[0].sequence == 1)
        await connection.close()
    }

    @Test func unreadableEvent_leavesTheRestOfThePageIntact() async throws {
        let store = InMemoryClientEventStore()
        let connection = try connection(store: store)
        let (batches, errors) = (Collected(connection.eventBatches), Collected(connection.errors))
        try await connection.connect(timeout: .seconds(60))
        let good: String = try JCS.canonicalize(event("good").json)
        let bad: String = try JCS.canonicalize(event("bad").json).replacingOccurrences(of: #""bad""#, with: "1e999")
        relay.broadcast(
            #"{"type":"EVENTS_BATCH","channelId":"app/chat","events":[{"sequence":1,"event":\#(good)},{"sequence":2,"event":\#(bad)}]}"#)
        try await eventually("page") { batches.all.count == 1 }
        #expect(batches.all[0].events.map(\.sequence) == [1] && batches.all[0].lastSequence == 2)
        #expect(errors.all.map(\.code) == ["UNREADABLE_EVENT"])
        #expect(connection.isConnected)
        await connection.close()
    }

    @Test func channelAddedLater_isCaughtUpAfterAReconnect() async throws {
        let connection = try connection(channels: [])
        let (batches, reconnected) = (Collected(connection.eventBatches), Collected(connection.reconnected))
        try await connection.connect(timeout: .seconds(60))
        try await connection.createChannel("app/created")
        try await connection.subscribe(to: chat)
        for channel in [chat, "app/created"] {
            relay.append(try createEvent(channelId: channel, identity: identity, eventType: "app.message"))
        }
        relay.dropConnections()
        try await eventually("reconnect") { reconnected.all.count == 1 }
        try await eventually("both channels") { Set(batches.all.filter { !$0.events.isEmpty }.map(\.channelId)) == [chat, "app/created"] }
        await connection.close()
    }

    @Test func close_endsStreams() async throws {
        let connection = try connection()
        let ended = Task { for await _ in connection.events {} }
        try await connection.connect(timeout: .seconds(60))
        await connection.close()
        await ended.value
    }
}

struct EncryptedChannelTests {
    private let relay = FakeRelay("main")
    private let alice = VestaIdentity.generate()
    private let bob = VestaIdentity.generate()
    private let secret = "app/secret"

    private func connect(_ identity: VestaIdentity) async throws -> VestaConnection {
        let connection = try VestaConnection(
            VestaConnectionOptions(channels: [], identity: identity, relays: [main], socketFactory: FakeRelays(relays: [main: relay])))
        try await connection.connect(timeout: .seconds(60))
        return connection
    }

    private func texts(_ events: Collected<DecryptedEvent>) -> [JSONValue] { events.all.map(\.event.event.payload) }

    @Test func member_getsKeyAndReadsHistory_whileRelayHoldsCiphertext() async throws {
        let aliceConnection = try await connect(alice)
        let bobConnection = try await connect(bob)
        let aliceChannel = try await aliceConnection.createEncryptedChannel(secret)
        try await aliceChannel.publish("app.note", "before bob")

        let bobChannel = try await bobConnection.openEncryptedChannel(
            secret, options: EncryptedChannelOptions(adminPublicKeys: [alice.publicKey]))
        let received = Collected(bobChannel.events)
        try await bobChannel.waitForKey()
        try await aliceChannel.publish("app.note", "after bob")
        try await eventually("both notes") { texts(received) == ["before bob", "after bob"] }
        let stored: [SequencedEvent] = relay.state.withLock { $0.logs[secret] ?? [] }
        #expect(stored.filter { !$0.event.isProtocolEvent }.allSatisfy { ChannelCrypto.epoch(of: $0.event.payload) == 1 })
        await aliceConnection.close()
        await bobConnection.close()
    }

    @Test func removeMember_rotatesTheKeyAwayFromIt() async throws {
        let aliceConnection = try await connect(alice)
        let bobConnection = try await connect(bob)
        let aliceChannel = try await aliceConnection.createEncryptedChannel(secret)
        let bobChannel = try await bobConnection.openEncryptedChannel(
            secret, options: EncryptedChannelOptions(adminPublicKeys: [alice.publicKey]))
        let received = Collected(bobChannel.events)
        try await bobChannel.waitForKey()
        try await aliceChannel.removeMember(bob.clientId)
        #expect(await aliceChannel.currentEpoch == 2)
        try await aliceChannel.publish("app.note", "without bob")
        try await settle()
        #expect(received.all.isEmpty)
        #expect(await bobChannel.currentEpoch == 1)
        await aliceConnection.close()
        await bobConnection.close()
    }

    @Test func channelCreatedAgainOnAnotherRelay_keepsItsKeys() async throws {
        let keys = InMemoryChannelKeyStore()
        let first = try await connect(alice)
        let original = try await first.createEncryptedChannel(secret, options: EncryptedChannelOptions(keyStore: keys))
        try await original.rotateKey()
        let before: [ChannelKey] = await keys.keys(for: secret).sorted { $0.epoch < $1.epoch }
        await first.close()

        let second = try await connect(alice)
        let again = try await second.createEncryptedChannel(secret, options: EncryptedChannelOptions(keyStore: keys))
        #expect(await again.currentEpoch == 2)
        #expect(await keys.keys(for: secret).sorted { $0.epoch < $1.epoch } == before)
        await second.close()
    }

    @Test func events_askedForLate_startAtTheBeginning() async throws {
        let keys = InMemoryChannelKeyStore()
        let connection = try await connect(alice)
        let channel = try await connection.createEncryptedChannel(secret, options: EncryptedChannelOptions(keyStore: keys))
        try await channel.publish("app.note", "history")
        await connection.close()

        let later = try await connect(alice)
        let batches = Collected(later.eventBatches)
        let reopened = try await later.openEncryptedChannel(secret, options: EncryptedChannelOptions(keyStore: keys, isAdmin: true))
        try await eventually("history") { !batches.all.isEmpty }
        try await settle()
        let received = Collected(reopened.events)
        try await eventually("decrypted history") { texts(received) == ["history"] }
        await later.close()
    }

    @Test func keyFromUntrustedAdmin_isIgnored() async throws {
        let mallory = try await connect(alice)
        _ = try await mallory.createEncryptedChannel(secret)
        let bobConnection = try await connect(bob)
        let channel = try await bobConnection.openEncryptedChannel(
            secret, options: EncryptedChannelOptions(adminPublicKeys: [VestaIdentity.generate().publicKey]))
        await #expect(throws: VestaError.self) { try await channel.waitForKey(timeout: .milliseconds(200)) }
        await mallory.close()
        await bobConnection.close()
    }

    @Test func create_onRelayWithoutSupport_isRefusedLocally() async throws {
        relay.state.withLock { $0.features = [] }
        let connection = try await connect(alice)
        await #expect(throws: VestaError.self) { try await connection.createEncryptedChannel(secret) }
        #expect(relay.received("CREATE_CHANNEL").isEmpty)
        await connection.close()
    }
}

/// A store that holds the first timeline save until told to go on.
private final class SlowStore: ClientEventStore {
    private let inner = InMemoryClientEventStore()
    private let gate = Deferred<Void>()
    private let saving = Locked(false)

    var isSaving: Bool { saving.withLock { $0 } }

    func finish() { gate.complete(()) }

    func saveTimeline(_ segments: [TimelineSegment], for channelId: String) async throws {
        saving.withLock { $0 = true }
        try await gate.value()
        await inner.saveTimeline(segments, for: channelId)
    }

    func storeEvents(_ events: [SequencedEvent]) async { await inner.storeEvents(events) }
    func events(in channelId: String, from: Int64, limit: Int) async -> [SequencedEvent] { await inner.events(in: channelId, from: from, limit: limit) }
    func storeOwnEvent(_ event: SequencedEvent) async { await inner.storeOwnEvent(event) }
    func ownEvents(in channelId: String, after: Int64, through: Int64, limit: Int) async -> [SequencedEvent] {
        await inner.ownEvents(in: channelId, after: after, through: through, limit: limit)
    }
    func channelPositions() async -> [String: Int64] { await inner.channelPositions() }
    func timelines() async -> [String: [TimelineSegment]] { await inner.timelines() }
    func enqueue(_ event: VestaEvent) async { await inner.enqueue(event) }
    func pendingOutbox() async -> [OutboxEntry] { await inner.pendingOutbox() }
    func markSent(_ eventId: String) async { await inner.markSent(eventId) }
    func markConfirmed(_ eventId: String) async { await inner.markConfirmed(eventId) }
    func markRejected(_ eventId: String, code: String) async { await inner.markRejected(eventId, code: code) }
    func rejectedOutbox() async -> [OutboxEntry] { await inner.rejectedOutbox() }
}

struct JSONParserTests {
    @Test func text_withEscapesAndNumbers_isRead() throws {
        let parsed = try JSONValue.parse(#" {"a\u0301":"\ud83d\ude00\n\/\u0041","n":[-0,1.5e3,1E-2,0],"x":{},"y":[],"lone":"\ud800x"} "#)
        #expect(parsed == ["a\u{301}": "\u{1F600}\n/A", "n": [0, 1500, 0.01, 0], "x": [:], "y": [], "lone": "\u{FFFD}x"])
        #expect(try JSONValue.parse("1e999") == .number(.infinity))
        #expect(try JSONValue.parse(JCS.canonicalize("tab\t\u{1} \u{e9}\u{2603}")) == "tab\t\u{1} \u{e9}\u{2603}")
    }

    @Test(arguments: [
        "", "{", "[1,]", "{\"a\":1,}", "{a:1}", "01", "1.", ".5", "+1", "- 1", "1e", "nul", "NaN", "Infinity", "0x10", "\"\\x\"", "\"\\u12g4\"", "\"open",
        "\"new\nline\"", "1 2", "[1 2]", String(repeating: "[", count: 100_000),
    ])
    func malformed_isRefused(text: String) { #expect(throws: JSONParser.SyntaxError.self) { try JSONValue.parse(text) } }
}
