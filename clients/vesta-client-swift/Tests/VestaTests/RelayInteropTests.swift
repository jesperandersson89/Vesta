import Foundation
import Testing

@testable import Vesta

private let relayURL: String? = ProcessInfo.processInfo.environment["VESTA_RELAY_URL"]

/// Talks to a real relay, over the real transport. Skipped unless `VESTA_RELAY_URL` names one, started with
/// `UseInMemoryStore=true`, `Protocol__RequireSignedEvents=true` and `Protocol__RequireHelloProof=true`.
@Suite(.enabled(if: relayURL != nil))
struct RelayInteropTests {
    private let alice = VestaIdentity.generate()
    private let bob = VestaIdentity.generate()
    private let channel = "interop-swift/room-\(UUID().uuidString.lowercased())"

    private func connect(_ identity: VestaIdentity, _ channels: [String], store: (any ClientEventStore)? = nil) async throws -> VestaConnection {
        let connection = try VestaConnection(
            VestaConnectionOptions(channels: channels, identity: identity, relays: [#require(relayURL)], localStore: store))
        try await connection.connect(timeout: .seconds(15))
        return connection
    }

    @Test func publish_acrossTwoClients_isConfirmedDeliveredAndFetchable() async throws {
        let aliceConnection = try await connect(alice, [channel])
        let bobConnection = try await connect(bob, [channel])
        let received = Collected(bobConnection.events)
        let acks = Collected(aliceConnection.acks)

        let event = try await aliceConnection.publish("interop.message", ["text": "hej från Swift \u{2603}", "n": 1.5, "big": 1e21], to: channel)
        try await eventually("delivery") { received.all.count == 1 && acks.all.count == 1 }
        #expect(acks.all[0].eventId == event.id)
        #expect(received.all[0].event.payload == event.payload)
        #expect(Signing.verifyEvent(received.all[0].event, publicKey: alice.publicKey))
        #expect(try await bobConnection.fetchAll(channel).map(\.event.id) == [event.id])
        await aliceConnection.close()
        await bobConnection.close()
    }

    @Test func publish_deepestAllowedPayload_isDeliveredAndFetchable() async throws {
        let connection = try await connect(alice, [channel])
        let acks = Collected(connection.acks)
        let event = try await connection.publish("interop.message", nested(60), to: channel)
        try await eventually("ack") { acks.all.count == 1 }
        #expect(try await connection.fetchAll(channel).map(\.event.payload) == [event.payload])
        await connection.close()
    }

    @Test func offlineOutbox_isDeliveredAfterReconnecting() async throws {
        let store = try SQLiteClientEventStore(path: ":memory:")
        let connection = try await connect(alice, [channel], store: store)
        await connection.disconnect()
        let event = try await connection.publish("interop.message", "offline", to: channel)
        try await connection.connect(timeout: .seconds(15))
        try await eventually("empty outbox") { try await store.pendingOutbox().isEmpty }
        #expect(try await connection.fetchAll(channel).map(\.event.id) == [event.id])
        await connection.close()
    }

    @Test func encryptedChannel_memberReadsWhatTheRelayCannot() async throws {
        let aliceConnection = try await connect(alice, [])
        let bobConnection = try await connect(bob, [])
        let aliceChannel = try await aliceConnection.createEncryptedChannel(
            channel, options: EncryptedChannelOptions(members: [bob.clientId]))
        let bobChannel = try await bobConnection.openEncryptedChannel(
            channel, options: EncryptedChannelOptions(adminPublicKeys: [alice.publicKey]))
        let received = Collected(bobChannel.events)
        try await bobChannel.waitForKey(timeout: .seconds(15))
        try await aliceChannel.publish("interop.secret", "for members only")
        try await eventually("decrypted event") { received.all.map(\.event.event.payload) == ["for members only"] }
        let stored = try await bobConnection.fetchAll(channel)
        #expect(stored.filter { !$0.event.isProtocolEvent }.allSatisfy { ChannelCrypto.epoch(of: $0.event.payload) == 1 })
        await aliceConnection.close()
        await bobConnection.close()
    }

    @Test func pings_areAnsweredAndKeepTheConnection() async throws {
        let connection = try VestaConnection(
            VestaConnectionOptions(
                channels: [channel], identity: alice, relays: [#require(relayURL)],
                socketFactory: URLSessionSocketFactory(pingInterval: .milliseconds(250)), autoReconnect: false))
        let drops = Collected(connection.disconnected)
        try await connection.connect(timeout: .seconds(15))
        try await Task.sleep(for: .seconds(2))
        #expect(connection.isConnected && drops.all.isEmpty)
        await connection.close()
    }

    @Test func unreachableRelay_failsWithAReason() async throws {
        let connection = try VestaConnection(
            VestaConnectionOptions(channels: [], identity: alice, relays: ["ws://127.0.0.1:9/ws"], autoReconnect: false))
        let failures = Collected(connection.relayAttemptFailed)
        await connection.connect()
        try await eventually("failure") { failures.all.count == 1 }
        #expect(connection.state == .disconnected)
        await connection.close()
    }
}
