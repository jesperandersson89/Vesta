import Foundation
import Testing

@testable import Vesta

/// An in-process relay that numbers, stores, catches up and broadcasts like the real one.
final class FakeRelay: Sendable {
    struct State {
        var epoch: String
        var logs: [String: [SequencedEvent]] = [:]
        var privateChannels: Set<String> = []
        var features: [String] = [RelayFeatures.historyCopy, RelayFeatures.encryptedChannels]
        /// Nil accepts every app, as an open relay does.
        var hostedApps: Set<String>?
        var isDown = false
        /// Accepts connections but never says a word, like a server that is not a relay.
        var isSilent = false
        /// Takes events without storing or confirming them, like a connection that is dying.
        var losesEvents = false
        var protocolVersion = 1
        var refuse: @Sendable (VestaEvent) -> String? = { _ in nil }
        var received: [JSONValue] = []
        var sockets: [Int: Client] = [:]
        var nextId = 0
    }

    struct Client {
        var channels: Set<String> = []
        let onEvent: @Sendable (VestaSocketEvent) -> Void
    }

    private struct Socket: VestaSocket {
        let relay: FakeRelay
        let id: Int

        func send(_ text: String) -> Bool {
            guard relay.state.withLock({ $0.sockets[id] != nil }) else { return false }
            relay.queue.async { relay.handle(text, from: id) }
            return true
        }
        func close(reason: String) { relay.state.withLock { _ = $0.sockets.removeValue(forKey: id) } }
    }

    let state: Locked<State>
    private let queue = DispatchQueue(label: "fake-relay")

    init(_ epoch: String) { state = Locked(State(epoch: epoch)) }

    func ids(_ channel: String = "move/log") -> [String] { state.withLock { ($0.logs[channel] ?? []).map(\.event.id) } }

    func received(_ type: String) -> [JSONValue] { state.withLock { $0.received.filter { $0["type"]?.stringValue == type } } }

    @discardableResult
    func append(_ event: VestaEvent) -> Int64 {
        state.withLock { state in
            let sequence = Int64((state.logs[event.channelId] ?? []).count + 1)
            state.logs[event.channelId, default: []].append(
                SequencedEvent(event: event, sequence: sequence, receivedAt: "2026-01-01T00:00:00Z"))
            return sequence
        }
    }

    /// Sends a raw frame to everyone.
    func broadcast(_ text: String) {
        for client in state.withLock({ Array($0.sockets.values) }) { queue.async { client.onEvent(.message(text)) } }
    }

    func dropConnections() {
        let clients: [Client] = state.withLock { state in
            defer { state.sockets = [:] }
            return Array(state.sockets.values)
        }
        for client in clients { queue.async { client.onEvent(.closed(reason: "dropped")) } }
    }

    func open(_ onEvent: @escaping @Sendable (VestaSocketEvent) -> Void) -> any VestaSocket {
        let (id, isDown): (Int, Bool) = state.withLock { state in
            state.nextId += 1
            state.sockets[state.nextId] = Client(onEvent: onEvent)
            return (state.nextId, state.isDown)
        }
        queue.async { onEvent(isDown ? .closed(reason: "refused") : .opened) }
        return Socket(relay: self, id: id)
    }

    private func reply(_ id: Int, _ json: JSONValue) {
        guard let client = state.withLock({ $0.sockets[id] }), let text = try? JCS.canonicalize(json) else { return }
        client.onEvent(.message(text))
    }

    private func error(_ id: Int, _ code: String, channel: String?, event: String? = nil) {
        reply(
            id,
            [
                "type": "ERROR", "code": .string(code), "message": .string(code), "channelId": channel.map(JSONValue.string) ?? .null,
                "eventId": event.map(JSONValue.string) ?? .null,
            ])
    }

    private func isHosted(_ channel: String) -> Bool {
        state.withLock { state in state.hostedApps?.contains(String(channel.split(separator: "/")[0])) ?? true }
    }

    private func sendLog(_ id: Int, _ channel: String, after sequence: Int64) {
        let missed: [SequencedEvent] = state.withLock { ($0.logs[channel] ?? []).filter { $0.sequence > sequence } }
        if !missed.isEmpty { reply(id, ["type": "EVENTS_BATCH", "channelId": .string(channel), "events": .array(missed.map(\.json))]) }
    }

    private func handle(_ text: String, from id: Int) {
        // The real relay refuses a frame that does not start with its type.
        guard text.hasPrefix(#"{"type":"#), let message = try? JSONValue.parse(text), let type = message["type"]?.stringValue else { return }
        let isIgnored: Bool = state.withLock { state in
            state.received.append(message)
            return state.isSilent || (state.losesEvents && type == "PUBLISH")
        }
        if isIgnored { return }
        let channel: String = message["channelId"]?.stringValue ?? ""
        func controlAck(isPrivate: Bool? = nil) {
            reply(
                id,
                [
                    "type": "ACK", "channelId": .string(channel), "eventId": .string(AckMessage.nilEventId), "sequence": 0,
                    "private": isPrivate.map(JSONValue.bool) ?? .null,
                ])
        }

        switch type {
        case "HELLO":
            let channels: [String] = message["channels"]?.stringArray ?? []
            if let refused = channels.first(where: { !isHosted($0) }) {
                error(id, "UNKNOWN_APP", channel: refused)
                state.withLock { $0.sockets.removeValue(forKey: id) }?.onEvent(.closed(reason: "UNKNOWN_APP"))
                return
            }
            let snapshot: State = state.withLock { state in
                state.sockets[id]?.channels = Set(channels)
                return state
            }
            reply(
                id,
                [
                    "type": "WELCOME", "protocolVersion": .int(snapshot.protocolVersion), "serverId": .string(snapshot.epoch),
                    "channels": .strings(channels), "epoch": .string(snapshot.epoch), "features": .strings(snapshot.features),
                    "privateChannels": .strings(channels.filter(snapshot.privateChannels.contains)),
                    "latestSequences": .object(
                        Dictionary(uniqueKeysWithValues: channels.map { ($0, .int((snapshot.logs[$0] ?? []).count)) })),
                ])
            for channel in channels {
                let position: Int64? = message["positions"]?[snapshot.epoch]?[channel]?.int64Value
                // Like the real relay: no position, no catch-up.
                guard let seen: Int64 = position ?? message["lastSequences"]?[channel]?.int64Value else { continue }
                sendLog(id, channel, after: seen > Int64((snapshot.logs[channel] ?? []).count) ? 0 : seen)
            }
        case "SUBSCRIBE":
            if !isHosted(channel) { return error(id, "UNKNOWN_APP", channel: channel) }
            state.withLock { _ = $0.sockets[id]?.channels.insert(channel) }
            if let from = message["fromSequence"]?.int64Value { sendLog(id, channel, after: from - 1) }
        case "FETCH":
            let from: Int64 = message["fromSequence"]?.int64Value ?? 0
            // Smaller than the client asks for, as a relay's own limit can be.
            let page: [SequencedEvent] = state.withLock { Array(($0.logs[channel] ?? []).filter { $0.sequence >= from }.prefix(3)) }
            reply(id, ["type": "EVENTS_BATCH", "channelId": .string(channel), "events": .array(page.map(\.json))])
        case "REGISTER_APP":
            state.withLock { state in
                if let appId = message["appId"]?.stringValue { state.hostedApps?.insert(appId) }
            }
            controlAck()
        case "CREATE_CHANNEL":
            state.withLock { state in
                state.privateChannels.insert(channel)
                state.sockets[id]?.channels.insert(channel)
            }
            controlAck(isPrivate: true)
        case "GRANT_ACCESS", "REVOKE_ACCESS":
            controlAck()
        case "PUBLISH":
            guard let event = message["event"].flatMap(VestaEvent.init(json:)) else { return }
            let isPrivate: Bool = state.withLock { $0.privateChannels.contains(channel) }
            let refusal: String? =
                message["private"] != nil && !isPrivate ? VestaErrorCode.channelNotPrivate : state.withLock { $0.refuse }(event)
            if let refusal { return error(id, refusal, channel: channel, event: event.id) }
            let known: Int64? = state.withLock { $0.logs[channel]?.first { $0.event.id == event.id }?.sequence }
            let sequence: Int64 = known ?? append(event)
            reply(
                id,
                [
                    "type": "ACK", "channelId": .string(channel), "eventId": .string(event.id), "sequence": .int(sequence),
                    "private": .bool(isPrivate),
                ])
            let others: [Int] = state.withLock { state in state.sockets.filter { $0.key != id && $0.value.channels.contains(channel) }.map(\.key) }
            if known != nil { return }
            for other in others {
                reply(
                    other,
                    [
                        "type": "EVENT", "channelId": .string(channel), "event": event.json, "sequence": .int(sequence),
                        "receivedAt": "2026-01-01T00:00:00Z",
                    ])
            }
        default: break
        }
    }
}

struct FakeRelays: VestaSocketFactory {
    let relays: [String: FakeRelay]

    func open(url: String, onEvent: @escaping @Sendable (VestaSocketEvent) -> Void) throws -> any VestaSocket {
        guard let relay = relays[url] else { throw VestaError.invalidArgument("No such relay") }
        return relay.open(onEvent)
    }
}

/// Collects what a stream delivers, so a test can look at it at any time.
final class Collected<Value: Sendable>: Sendable {
    private let items = Locked<[Value]>([])

    init(_ stream: AsyncStream<Value>) {
        Task { [items] in
            for await value in stream { items.withLock { $0.append(value) } }
        }
    }

    var all: [Value] { items.withLock { $0 } }
}

func eventually(
    _ what: Comment, timeout: Duration = .seconds(60), sourceLocation: SourceLocation = #_sourceLocation, _ condition: () async throws -> Bool
) async throws {
    let deadline = ContinuousClock.now + timeout
    while try await !condition() {
        if ContinuousClock.now > deadline {
            Issue.record("Timed out waiting for: \(what)", sourceLocation: sourceLocation)
            throw CancellationError()
        }
        try await Task.sleep(for: .milliseconds(5))
    }
}

/// Gives something that must not happen the time to happen. On a slow machine it proves less, but it never fails wrongly. Use
/// ``eventually(_:timeout:sourceLocation:_:)`` for everything that should happen.
func settle() async throws { try await Task.sleep(for: .milliseconds(150)) }

func temporaryDirectory() -> URL {
    FileManager.default.temporaryDirectory.appendingPathComponent("vesta-tests-\(UUID().uuidString)")
}

/// Arrays inside each other, `levels` deep.
func nested(_ levels: Int) -> JSONValue {
    (0..<levels).reduce(JSONValue.null) { value, _ in .array([value]) }
}
