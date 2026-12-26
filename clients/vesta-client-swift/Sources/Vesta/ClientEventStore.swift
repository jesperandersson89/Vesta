public enum OutboxStatus: String, Sendable {
    case pending
    case sent
    case rejected
}

/// An event waiting for the relay to confirm it.
public struct OutboxEntry: Sendable, Equatable {
    public var event: VestaEvent
    public var createdAt: String
    public var status: OutboxStatus
    /// The relay error code when the event was rejected.
    public var rejectionCode: String?

    public init(event: VestaEvent, createdAt: String, status: OutboxStatus, rejectionCode: String? = nil) {
        self.event = event
        self.createdAt = createdAt
        self.status = status
        self.rejectionCode = rejectionCode
    }
}

/// Local storage: a cache of received events, and an outbox for events published while offline.
///
/// Sequences in the store are local: one continuous numbering per channel that ``VestaConnection`` keeps across relays. They
/// equal the relay's own as long as the channel has lived on a single relay.
public protocol ClientEventStore: Sendable {
    /// Stores received events. An event id or a (channel, sequence) pair that is already stored is ignored.
    func storeEvents(_ events: [SequencedEvent]) async throws

    /// Cached events from `fromSequence` (inclusive), ascending.
    func events(in channelId: String, from fromSequence: Int64, limit: Int) async throws -> [SequencedEvent]

    /// Stores an event this device published, once the relay confirmed it. Only the publisher still sees the transport hints,
    /// so this is where the store learns what ``ownEvents(in:after:through:limit:)`` may return: `replace` withdraws the
    /// client's older events of that type, and an event with a TTL never qualifies.
    func storeOwnEvent(_ event: SequencedEvent) async throws

    /// Events stored with ``storeOwnEvent(_:)`` that a relay would still hold, above `after` up to `through`, ascending.
    func ownEvents(in channelId: String, after: Int64, through: Int64, limit: Int) async throws -> [SequencedEvent]

    /// The latest sequence received per channel. It counts events that were already stored under an earlier sequence;
    /// otherwise a relay would deliver those again on every connect.
    func channelPositions() async throws -> [String: Int64]

    func timelines() async throws -> [String: [TimelineSegment]]

    /// Replaces the saved timeline of a channel. Always called before events from a new relay are stored.
    func saveTimeline(_ segments: [TimelineSegment], for channelId: String) async throws

    /// Appends an event to the outbox. An id that is already queued is ignored.
    func enqueue(_ event: VestaEvent) async throws

    /// Unconfirmed entries that were not rejected, in the order they were queued. Relays append idempotently on event id, so
    /// sending a sent entry again is safe.
    func pendingOutbox() async throws -> [OutboxEntry]

    func markSent(_ eventId: String) async throws

    /// The relay has the event: removes it from the outbox.
    func markConfirmed(_ eventId: String) async throws

    /// The relay permanently refused the event. It is kept for inspection but never sent again.
    func markRejected(_ eventId: String, code: String) async throws

    func rejectedOutbox() async throws -> [OutboxEntry]
}

/// A ``ClientEventStore`` for tests and short-lived sessions.
public actor InMemoryClientEventStore: ClientEventStore {
    private var stored: [String: [Int64: SequencedEvent]] = [:]
    private var eventIds: Set<String> = []
    private var ownIds: Set<String> = []
    private var positions: [String: Int64] = [:]
    private var savedTimelines: [String: [TimelineSegment]] = [:]
    private var outbox: [OutboxEntry] = []

    public init() {}

    public func storeEvents(_ events: [SequencedEvent]) {
        for item in events {
            let channelId: String = item.event.channelId
            positions[channelId] = max(positions[channelId] ?? 0, item.sequence)
            if stored[channelId]?[item.sequence] == nil && eventIds.insert(item.event.id).inserted {
                stored[channelId, default: [:]][item.sequence] = item
            }
        }
    }

    public func events(in channelId: String, from fromSequence: Int64, limit: Int) -> [SequencedEvent] {
        sorted(channelId, limit: limit) { $0.sequence >= fromSequence }
    }

    public func storeOwnEvent(_ item: SequencedEvent) {
        storeEvents([item])
        let event: VestaEvent = item.event
        if event.replace {
            for older in (stored[event.channelId] ?? [:]).values
            where older.event.clientId == event.clientId && older.event.eventType == event.eventType {
                ownIds.remove(older.event.id)
            }
        }
        if !event.expires { ownIds.insert(event.id) }
    }

    public func ownEvents(in channelId: String, after: Int64, through: Int64, limit: Int) -> [SequencedEvent] {
        sorted(channelId, limit: limit) { $0.sequence > after && $0.sequence <= through && ownIds.contains($0.event.id) }
    }

    public func channelPositions() -> [String: Int64] { positions }

    public func timelines() -> [String: [TimelineSegment]] { savedTimelines }

    public func saveTimeline(_ segments: [TimelineSegment], for channelId: String) { savedTimelines[channelId] = segments }

    public func enqueue(_ event: VestaEvent) {
        if outbox.contains(where: { $0.event.id == event.id }) { return }
        outbox.append(OutboxEntry(event: event, createdAt: Timestamps.now(), status: .pending))
    }

    public func pendingOutbox() -> [OutboxEntry] { outbox.filter { $0.status != .rejected } }

    public func rejectedOutbox() -> [OutboxEntry] { outbox.filter { $0.status == .rejected } }

    public func markSent(_ eventId: String) {
        if let index = outbox.firstIndex(where: { $0.event.id == eventId && $0.status == .pending }) { outbox[index].status = .sent }
    }

    public func markConfirmed(_ eventId: String) { outbox.removeAll { $0.event.id == eventId } }

    public func markRejected(_ eventId: String, code: String) {
        guard let index = outbox.firstIndex(where: { $0.event.id == eventId }) else { return }
        outbox[index].status = .rejected
        outbox[index].rejectionCode = code
    }

    private func sorted(_ channelId: String, limit: Int, where matches: (SequencedEvent) -> Bool) -> [SequencedEvent] {
        Array((stored[channelId] ?? [:]).values.filter(matches).sorted { $0.sequence < $1.sequence }.prefix(limit))
    }
}
