import Foundation
import Testing

@testable import Vesta

private let one = "wss://one/ws"
private let two = "wss://two/ws"
private let channel = "move/log"

/// Clients moving between relays that each number their channels from 1.
struct RelayMoveTests {
    private let relayOne = FakeRelay("e1")
    private let relayTwo = FakeRelay("e2")
    private let identity = VestaIdentity.generate()
    private let store = InMemoryClientEventStore()

    private func event(_ id: String, type: String = "test.evt", by clientId: String? = nil) -> VestaEvent {
        VestaEvent(
            id: id, channelId: channel, timestamp: "2026-01-01T00:00:00Z", clientId: clientId ?? identity.clientId, eventType: type,
            payload: .string(id))
    }

    private func connect(
        first: String = one, historyCopy: HistoryCopy = .off, filter: (@Sendable (VestaEvent) -> Bool)? = nil,
        lastSequences: [String: Int64] = [:]
    ) async throws -> VestaConnection {
        let config = try VestaAppConfig(
            appId: "move", ownerPublicKey: identity.publicKeyB64, defaultRelays: [one, two], historyCopy: historyCopy,
            historyCopyFilter: filter)
        let connection = try VestaConnection(
            VestaConnectionOptions(
                channels: [channel], identity: identity, appConfig: config, relays: first == one ? [one, two] : [two, one],
                localStore: store, socketFactory: FakeRelays(relays: [one: relayOne, two: relayTwo]), autoReconnect: false,
                lastSequences: lastSequences))
        await connection.setPacing(HistoryCopyPacing(interval: .zero, firstRetry: .milliseconds(1)))
        try await connection.connect(timeout: .seconds(60))
        return connection
    }

    private func publish(_ connection: VestaConnection, _ events: VestaEvent...) async throws {
        let acks = Collected(connection.acks)
        for event in events { try await connection.publish(event) }
        try await eventually("ACKs") { acks.all.count == events.count }
    }

    private func move(_ connection: VestaConnection, to relay: String) async throws {
        try await connection.switchRelay(to: relay)
        try await eventually("move") { connection.isConnected }
    }

    private func stored() async -> [String] { await store.events(in: channel, from: 0, limit: 1000).map(\.event.id) }

    @Test func switchRelay_toAnotherAndBack_storesEveryEventOnceInOrder() async throws {
        for index in 1...100 { relayOne.append(event("old\(index)")) }
        let connection = try await connect()
        try await eventually("history") { await stored().count == 100 }

        for index in 1...5 { relayTwo.append(event("new\(index)")) }
        try await move(connection, to: two)
        try await publish(connection, event("mine"))
        for index in 1...2 { relayOne.append(event("missed\(index)")) }
        try await move(connection, to: one)
        try await eventually("missed events") { await stored().count == 108 }

        #expect(await stored().suffix(4) == ["new5", "mine", "missed1", "missed2"])
        #expect(await store.events(in: channel, from: 0, limit: 1000).map(\.sequence) == Array(1...108))
        await connection.close()
    }

    @Test func connect_afterRestart_asksEachRelayOnlyForWhatWasMissedThere() async throws {
        for index in 1...10 { relayOne.append(event("old\(index)")) }
        for index in 1...5 { relayTwo.append(event("new\(index)")) }
        let before = try await connect(first: two)
        try await move(before, to: one)
        try await eventually("both histories") { await stored().count == 15 }
        await before.close()

        for index in 1...8 { relayTwo.append(event("missed\(index)")) }
        let after = try await connect(first: two, lastSequences: await store.channelPositions())
        let batches = Collected(after.eventBatches)
        try await eventually("missed events") { await stored().count == 23 }
        #expect(await stored().suffix(8) == (1...8).map { "missed\($0)" })
        #expect(batches.all.allSatisfy { $0.events.count == 8 })
        await after.close()
    }

    @Test func historyCopy_ownEvents_areCopiedOnceAndSilently() async throws {
        relayOne.append(event("theirs", by: "someone-else"))
        let connection = try await connect(historyCopy: .ownEvents)
        try await publish(connection, event("mine1"), event("mine2"))
        let acks = Collected(connection.acks)

        try await move(connection, to: two)
        try await eventually("copies") { relayTwo.ids() == ["mine1", "mine2"] }
        try await move(connection, to: one)
        try await settle()
        try await move(connection, to: two)
        try await settle()
        #expect(relayTwo.ids() == ["mine1", "mine2"])
        #expect(relayOne.ids() == ["theirs", "mine1", "mine2"])
        #expect(await stored() == ["theirs", "mine1", "mine2"])
        #expect(acks.all.isEmpty)
        await connection.close()
    }

    @Test func historyCopy_whenAppOrRelayDeclines_copiesNothing() async throws {
        let byApp = try await connect()
        try await publish(byApp, event("a"))
        try await move(byApp, to: two)
        try await settle()
        await byApp.close()
        relayTwo.state.withLock { $0.features = [] }
        let byRelay = try await connect(historyCopy: .ownEvents)
        try await move(byRelay, to: two)
        try await settle()
        #expect(relayTwo.ids().isEmpty)
        await byRelay.close()
    }

    @Test func historyCopy_expiringReplacedAndFiltered_stayBehind() async throws {
        let connection = try await connect(historyCopy: .ownEvents, filter: { $0.id != "secret" })
        var (status1, status2, typing) = (event("status1", type: "status"), event("status2", type: "status"), event("typing"))
        status1.replace = true
        status2.replace = true
        typing.metadata = ["ttlSeconds": 60]
        try await publish(connection, status1, event("secret"), status2, typing, event("kept"))
        try await move(connection, to: two)
        try await eventually("copies") { relayTwo.ids() == ["status2", "kept"] }
        #expect(relayTwo.state.withLock { $0.logs[channel]?.first?.event.replace } == false)
        await connection.close()
    }

    @Test func historyCopy_privateHistory_waitsUntilTheChannelIsPrivateThere() async throws {
        relayOne.state.withLock { $0.privateChannels = [channel] }
        let connection = try await connect(historyCopy: .ownEvents)
        try await publish(connection, event("confidential"))
        try await move(connection, to: two)
        try await settle()
        #expect(relayTwo.ids().isEmpty)

        relayTwo.state.withLock { $0.privateChannels = [channel] }
        try await move(connection, to: one)
        try await move(connection, to: two)
        try await eventually("copy") { relayTwo.ids() == ["confidential"] }
        await connection.close()
    }

    @Test func historyCopy_refusals_retryRateLimitsAndSkipOversizedEvents() async throws {
        let limited = Locked(2)
        relayTwo.state.withLock {
            $0.refuse = { event in
                if event.id == "big" { return VestaErrorCode.quotaExceeded }
                let isLimited: Bool = event.id == "b" && limited.withLock { left in
                    left -= 1
                    return left >= 0
                }
                return isLimited ? VestaErrorCode.rateLimited : nil
            }
        }
        let connection = try await connect(historyCopy: .ownEvents)
        try await publish(connection, event("a"), event("big"), event("b"), event("c"))
        try await move(connection, to: two)
        try await eventually("copies") { relayTwo.ids() == ["a", "b", "c"] }
        await connection.close()
    }

    @Test func publish_privateChannelAfterMove_isHeldUntilItIsPrivateThere() async throws {
        relayOne.state.withLock { $0.privateChannels = [channel] }
        let connection = try await connect()
        try await move(connection, to: two)
        let errors = Collected(connection.errors)
        try await connection.publish(event("held1"))
        try await connection.publish(event("held2"))
        try await eventually("refusals") { errors.all.count == 2 }
        #expect(relayTwo.ids().isEmpty)

        try await connection.createChannel(channel)
        try await eventually("held events") { relayTwo.ids() == ["held1", "held2"] }
        try await eventually("empty outbox") { await store.pendingOutbox().isEmpty }
        await connection.close()
    }

    @Test func publish_offlineToPrivateChannel_staysInOutboxWithOneNotice() async throws {
        relayOne.state.withLock { $0.privateChannels = [channel] }
        let before = try await connect()
        await before.disconnect()
        try await before.publish(event("offline1"))
        try await before.publish(event("offline2"))
        let errors = Collected(before.errors)
        try await before.switchRelay(to: two)
        try await eventually("notice") { !errors.all.isEmpty }
        try await settle()
        #expect(relayTwo.ids().isEmpty)
        #expect(errors.all.map(\.code) == [VestaErrorCode.channelNotPrivate])
        #expect(await store.pendingOutbox().count == 2)

        try await before.allowPublicChannel(channel)
        try await eventually("both events") { relayTwo.ids() == ["offline1", "offline2"] }
        await before.close()
    }
}

struct SequenceTranslatorTests {
    private func seen(_ epoch: String, _ sequence: Int64) -> SequenceTranslator {
        var translator = SequenceTranslator()
        translator.enter(epoch, channelIds: [channel], latestSequences: [:], privateChannels: [])
        _ = translator.toLocal(channel, sequence)
        return translator
    }

    @Test func enter_rolledBackRelayWithSameEpoch_numbersItsEventsAfterTheOldOnes() {
        var translator = seen("e1", 100)
        translator.enter("e1", channelIds: [channel], latestSequences: [channel: 80], privateChannels: [])
        #expect(translator.toLocal(channel, 1) == 101)
        #expect(translator.toLocal(channel, 81) == 181)
        #expect(translator.forHello([channel: 181]).positions == ["e1": [channel: 81]])
    }

    @Test func forHello_position_isOfferedToEveryRelayOnlyWithoutKnownEpoch() {
        var unknown = SequenceTranslator()
        #expect(unknown.forHello([channel: 100]) == .init(lastSequences: [channel: 100], positions: [:]))
        var known = seen("e1", 100)
        #expect(known.forHello([channel: 100]) == .init(lastSequences: [channel: 0], positions: ["e1": [channel: 100]]))
    }

    @Test func enter_flappingWithoutNewEvents_doesNotGrowTheTimeline() {
        var translator = seen("e1", 100)
        for _ in 0..<5 {
            translator.enter("e2", channelIds: [channel], latestSequences: [channel: 0], privateChannels: [])
            translator.enter("e1", channelIds: [channel], latestSequences: [channel: 100], privateChannels: [])
        }
        #expect(translator.takeChanges() == [channel: [TimelineSegment(epoch: "e1", relayStart: 0, localStart: 0, isPrivate: false)]])
    }

    @Test func toRelay_rangeSpanningSeveralVisits_coversEveryVisit() {
        var translator = seen("e1", 10)
        translator.enter("e2", channelIds: [channel], latestSequences: [channel: 0], privateChannels: [])
        _ = translator.toLocal(channel, 5)
        translator.enter("e1", channelIds: [channel], latestSequences: [channel: 12], privateChannels: [])
        #expect(translator.toLocal(channel, 11) == 16)
        #expect(translator.toLocal(channel, 4) == 4)
        #expect(translator.toRelayFrom(channel, 4) == 4)
        #expect(translator.toRelayFrom(channel, 12) == 11)
        #expect(translator.toRelayFrom(channel, 17) == 12)
        #expect(translator.toRelayThrough(channel, 13) == 10)
    }
}

extension VestaConnection {
    func setPacing(_ pacing: HistoryCopyPacing) { historyCopyPacing = pacing }
}
