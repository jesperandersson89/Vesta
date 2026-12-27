/// One stretch of a channel's local history that was read from a single relay numbering: relay sequence `relayStart + n` is
/// local sequence `localStart + n` (n >= 1), up to where the next segment begins.
public struct TimelineSegment: Sendable, Hashable {
    /// The relay epoch, or empty for a numbering that is gone.
    public var epoch: String
    public var relayStart: Int64
    public var localStart: Int64
    /// Whether the channel was private on that relay; nil when it did not say. Once true it stays true.
    public var isPrivate: Bool?
    /// Older history up to this local sequence has been copied to this relay.
    public var copiedThrough: Int64

    public init(epoch: String, relayStart: Int64, localStart: Int64, isPrivate: Bool? = nil, copiedThrough: Int64 = 0) {
        self.epoch = epoch
        self.relayStart = relayStart
        self.localStart = localStart
        self.isPrivate = isPrivate
        self.copiedThrough = copiedThrough
    }
}

/// Gives every channel one continuous local numbering, whichever relays its events came from.
///
/// A relay's sequence only means something on that relay. Everything above the wire uses local sequences; this type converts
/// at the wire and remembers which local range belongs to which relay epoch.
struct SequenceTranslator {
    private struct Channel {
        var segments: [TimelineSegment] = []
        var high: Int64 = 0
        var entered: String?
        /// What the connected relay says now; nil when it has not said.
        var privateHere: Bool?
    }

    struct Seen: Equatable {
        var lastSequences: [String: Int64] = [:]
        var positions: [String: [String: Int64]] = [:]
    }

    /// The local sequences above `after`, up to and including `through`.
    struct Range: Equatable {
        var after: Int64
        var through: Int64
    }

    private static let retired = ""

    private var channels: [String: Channel] = [:]
    private var changed: Set<String> = []

    /// The numbering of the connected relay. Empty between dialling and `WELCOME`: sequences then pass through as they are.
    private(set) var epoch: String = retired

    mutating func load(_ timelines: [String: [TimelineSegment]]) {
        for (channelId, segments) in timelines { channels[channelId, default: Channel()].segments = segments }
    }

    /// Segments changed since the last call, to be persisted before any event is stored.
    mutating func takeChanges() -> [String: [TimelineSegment]] {
        defer { changed = [] }
        return Dictionary(uniqueKeysWithValues: changed.map { ($0, segments($0)) })
    }

    /// Gives back what ``takeChanges()`` returned, because it could not be saved.
    mutating func restoreChanges(_ channelIds: some Sequence<String>) { changed.formUnion(channelIds) }

    /// Records local positions known from elsewhere (event store, app).
    mutating func observe(_ localPositions: [String: Int64]) {
        for (channelId, local) in localPositions {
            channels[channelId, default: Channel()].high = max(channels[channelId]?.high ?? 0, local)
        }
    }

    /// Translates local positions for a `HELLO` to a relay whose epoch is not known yet: the position per known epoch, plus
    /// the plain sequence for channels with no known epoch.
    mutating func forHello(_ localPositions: [String: Int64]) -> Seen {
        epoch = Self.retired
        for channelId in channels.keys { channels[channelId]?.privateHere = nil }
        var seen = Seen()
        for (channelId, local) in localPositions {
            let segments: [TimelineSegment] = segments(channelId)
            seen.lastSequences[channelId] = segments.isEmpty ? local : 0
            for known in Set(segments.map(\.epoch)) where known != Self.retired {
                let position: Int64 = Self.position(in: segments, epoch: known, local: local)
                if position > 0 { seen.positions[known, default: [:]][channelId] = position }
            }
        }
        return seen
    }

    /// The relay said `WELCOME`: from here on, wire sequences are in its numbering.
    mutating func enter(_ relayEpoch: String, channelIds: [String], latestSequences: [String: Int64], privateChannels: [String]) {
        epoch = relayEpoch
        for channelId in channelIds {
            let latest: Int64? = latestSequences[channelId]
            enterChannel(channelId, latest: latest)
            if latest != nil { noteVisibility(channelId, isPrivate: privateChannels.contains(channelId)) }
        }
    }

    mutating func noteVisibility(_ channelId: String, isPrivate: Bool) {
        enterIfNeeded(channelId)
        channels[channelId, default: Channel()].privateHere = isPrivate
        update(channelId, epoch: epoch) { $0.isPrivate = $0.isPrivate == true || isPrivate }
    }

    /// True when any relay has ever reported the channel as private.
    func isPrivate(_ channelId: String) -> Bool { segments(channelId).contains { $0.isPrivate == true } }

    /// False only when the connected relay said the channel is not private there.
    func mayBePrivateHere(_ channelId: String) -> Bool { channels[channelId]?.privateHere != false }

    mutating func forgetPrivate(_ channelId: String) {
        channels[channelId, default: Channel()].segments = segments(channelId).map { segment in
            var segment = segment
            segment.isPrivate = false
            return segment
        }
        changed.insert(channelId)
    }

    /// The local ranges that came from other relays and have not been copied to this one. Stops at history that may be
    /// private when this relay's channel is not: a channel nobody created explicitly is public, so copying there would publish
    /// it to everyone.
    func copyRanges(_ channelId: String, target: String) -> [Range] {
        let segments: [TimelineSegment] = segments(channelId)
        guard target != Self.retired, let current = segments.last, current.epoch == target else { return [] }

        let copied: Int64 = segments.filter { $0.epoch == target }.map(\.copiedThrough).max() ?? 0
        var ranges: [Range] = []
        for (index, segment) in segments.dropLast().enumerated() where segment.epoch != target {
            let range = Range(after: max(copied, segment.localStart), through: Self.localEnd(segments, index))
            if range.through <= range.after { continue }
            if channels[channelId]?.privateHere != true && segment.isPrivate != false { break }
            ranges.append(range)
        }
        return ranges
    }

    mutating func markCopied(_ channelId: String, target: String, through local: Int64) {
        update(channelId, epoch: target) { $0.copiedThrough = max($0.copiedThrough, local) }
    }

    mutating func toLocal(_ channelId: String, _ relaySequence: Int64) -> Int64 {
        // 0 is a volatile event or a control ACK, which have no position.
        if relaySequence <= 0 { return relaySequence }
        enterIfNeeded(channelId)
        let segment: TimelineSegment? = segments(channelId).last { $0.epoch == epoch && relaySequence > $0.relayStart }
        let local: Int64 = segment.map { relaySequence - $0.relayStart + $0.localStart } ?? relaySequence
        observe([channelId: local])
        return local
    }

    /// The first sequence on the current relay that maps to `local` or later.
    mutating func toRelayFrom(_ channelId: String, _ local: Int64) -> Int64 {
        if local <= 0 { return local }
        enterIfNeeded(channelId)
        let segments: [TimelineSegment] = segments(channelId)
        guard let index = segments.indices.first(where: { segments[$0].epoch == epoch && local <= Self.localEnd(segments, $0) })
        else { return local }
        return segments[index].relayStart + max(1, local - segments[index].localStart)
    }

    /// The last sequence on the current relay that maps to `local` or earlier.
    mutating func toRelayThrough(_ channelId: String, _ local: Int64) -> Int64 {
        enterIfNeeded(channelId)
        return epoch == Self.retired ? local : Self.position(in: segments(channelId), epoch: epoch, local: local)
    }

    private func segments(_ channelId: String) -> [TimelineSegment] { channels[channelId]?.segments ?? [] }

    private mutating func update(_ channelId: String, epoch: String, _ change: (inout TimelineSegment) -> Void) {
        let before: [TimelineSegment] = segments(channelId)
        var after: [TimelineSegment] = before
        for index in after.indices where after[index].epoch == epoch { change(&after[index]) }
        guard after != before else { return }
        channels[channelId, default: Channel()].segments = after
        changed.insert(channelId)
    }

    private mutating func enterIfNeeded(_ channelId: String) {
        if epoch != Self.retired && channels[channelId]?.entered != epoch { enterChannel(channelId, latest: nil) }
    }

    private mutating func enterChannel(_ channelId: String, latest: Int64?) {
        var channel: Channel = channels[channelId] ?? Channel()
        let before: [TimelineSegment] = channel.segments
        channel.entered = epoch
        let wasPrivate: Bool = before.contains { $0.isPrivate == true }

        // A visit that brought nothing leaves no trace, so flapping between relays does not grow the list.
        while let last = channel.segments.last, last.epoch != epoch, last.localStart >= channel.high { channel.segments.removeLast() }

        // Except that the channel is private, which a zero-length segment keeps.
        if wasPrivate && !channel.segments.contains(where: { $0.isPrivate == true }) {
            channel.segments.insert(TimelineSegment(epoch: Self.retired, relayStart: 0, localStart: 0, isPrivate: true), at: 0)
        }

        // A position without a known origin comes from an app that keeps its own. It is taken to be this relay's, unless the
        // check below proves otherwise.
        if channel.segments.isEmpty { channel.segments = [TimelineSegment(epoch: epoch, relayStart: 0, localStart: 0)] }

        var position: Int64 = Self.position(in: channel.segments, epoch: epoch, local: channel.high)
        if let latest, position > latest {
            // Same name, but the relay has never numbered this far: its database was wiped or rolled back.
            for index in channel.segments.indices where channel.segments[index].epoch == epoch {
                channel.segments[index].epoch = Self.retired
            }
            position = 0
        }

        if channel.segments.last?.epoch != epoch {
            channel.segments.append(TimelineSegment(epoch: epoch, relayStart: position, localStart: channel.high))
        }
        if channel.segments != before { changed.insert(channelId) }
        channels[channelId] = channel
    }

    private static func localEnd(_ segments: [TimelineSegment], _ index: Int) -> Int64 {
        index + 1 < segments.count ? segments[index + 1].localStart : .max
    }

    private static func position(in segments: [TimelineSegment], epoch: String, local: Int64) -> Int64 {
        var position: Int64 = 0
        for (index, segment) in segments.enumerated() where segment.epoch == epoch && segment.localStart <= local {
            position = segment.relayStart + min(local, localEnd(segments, index)) - segment.localStart
        }
        return position
    }
}
