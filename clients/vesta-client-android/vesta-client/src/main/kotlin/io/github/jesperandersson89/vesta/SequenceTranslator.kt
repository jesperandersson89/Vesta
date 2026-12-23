package io.github.jesperandersson89.vesta

/**
 * One stretch of a channel's local history that was read from a single relay numbering: relay sequence
 * `relayStart + n` is local sequence `localStart + n` (n >= 1), up to where the next segment begins. A channel
 * that has only ever lived on one relay has a single segment starting at 0/0, so both numbers are equal.
 */
public data class TimelineSegment(
    /** The relay epoch, `url:<relay>` for a relay that does not announce one, or empty for a numbering that is gone. */
    val epoch: String,
    val relayStart: Long,
    val localStart: Long,
    /** Whether the channel was private on that relay; `null` when it did not say. Once true it stays true. */
    val private: Boolean? = null,
    /** Older history up to this local sequence has been copied to this relay. */
    val copiedThrough: Long = 0,
)

/**
 * Gives every channel one continuous local numbering, whichever relays its events came from.
 *
 * A relay's sequence only means something on that relay. Everything above the wire (event store, projections,
 * snapshots, `fromSequence` arguments) uses local sequences; this class converts at the wire and remembers
 * which local range belongs to which relay epoch.
 */
internal class SequenceTranslator {
    private class Channel {
        var segments: List<TimelineSegment> = emptyList()
        var high: Long = 0
        var entered: String? = null

        /** What the connected relay says now; `null` when it has not said. */
        var privateHere: Boolean? = null

        fun rename(from: String, to: String): Boolean {
            val before: List<TimelineSegment> = segments
            segments = before.map { if (it.epoch == from) it.copy(epoch = to) else it }
            return segments != before
        }
    }

    private val lock: Any = Any()
    private val channels: MutableMap<String, Channel> = LinkedHashMap()
    private val changed: MutableSet<String> = LinkedHashSet()

    // Empty between dialling and WELCOME, when no numbering is known: sequences then pass through as they are.
    private var epoch: String = RETIRED

    /** The numbering of the connected relay; pass it back so late work cannot touch another relay's. */
    val currentEpoch: String get() = synchronized(lock) { epoch }

    fun load(timelines: Map<String, List<TimelineSegment>>): Unit = synchronized(lock) {
        for ((channelId: String, segments: List<TimelineSegment>) in timelines) get(channelId).segments = segments
    }

    /** Segments changed since the last call, to be persisted before any event is stored. */
    fun takeChanges(): Map<String, List<TimelineSegment>> = synchronized(lock) {
        changed.associateWith { get(it).segments }.also { changed.clear() }
    }

    /** Records local positions known from elsewhere (event store, app). */
    fun observe(localPositions: Map<String, Long>): Unit = synchronized(lock) {
        for ((channelId: String, local: Long) in localPositions) {
            val channel: Channel = get(channelId)
            channel.high = maxOf(channel.high, local)
        }
    }

    class Seen(val lastSequences: Map<String, Long>, val positions: Map<String, Map<String, Long>>)

    /**
     * Translates local positions for a HELLO to a relay whose epoch is not known yet: the position per known
     * epoch, plus the plain `lastSequences` for relays that do not announce one.
     */
    fun forHello(relay: String, localPositions: Map<String, Long>): Seen = synchronized(lock) {
        epoch = RETIRED
        for (channel: Channel in channels.values) channel.privateHere = null
        val lastSequences: MutableMap<String, Long> = LinkedHashMap()
        val positions: MutableMap<String, MutableMap<String, Long>> = LinkedHashMap()
        for ((channelId: String, local: Long) in localPositions) {
            val segments: List<TimelineSegment> = get(channelId).segments
            lastSequences[channelId] = if (segments.isEmpty()) local else positionIn(segments, urlEpoch(relay), local)
            for (known: String in segments.map { it.epoch }.distinct()) {
                if (known == RETIRED || known.startsWith(URL_PREFIX)) continue
                val position: Long = positionIn(segments, known, local)
                if (position > 0) positions.getOrPut(known) { LinkedHashMap() }[channelId] = position
            }
        }
        Seen(lastSequences, positions)
    }

    /** The relay said WELCOME: from here on, wire sequences are in its numbering. */
    fun enter(
        relay: String,
        relayEpoch: String?,
        channelIds: List<String>,
        latestSequences: Map<String, Long>,
        privateChannels: List<String>? = null,
    ): Unit = synchronized(lock) {
        val named: Boolean = !relayEpoch.isNullOrEmpty()
        epoch = if (named) relayEpoch.orEmpty() else urlEpoch(relay)

        // The relay behind this URL was upgraded and now names its epoch: same numbering, better name.
        if (named) {
            for ((channelId: String, channel: Channel) in channels) {
                if (channel.segments.any { it.epoch == epoch }) continue
                if (channel.rename(urlEpoch(relay), epoch)) changed += channelId
            }
        }

        for (channelId: String in channelIds) {
            val latest: Long? = latestSequences[channelId]
            enterChannel(channelId, get(channelId), latest)
            if (latest != null && privateChannels != null) noteVisibility(channelId, channelId in privateChannels)
        }
    }

    /** The connected relay said whether the channel is private there. */
    fun noteVisibility(channelId: String, isPrivate: Boolean): Unit = synchronized(lock) {
        currentChannel(channelId).privateHere = isPrivate
        update(channelId, epoch) { it.copy(private = it.private == true || isPrivate) }
    }

    /** True when any relay has ever reported the channel as private. */
    fun isPrivate(channelId: String): Boolean = synchronized(lock) { get(channelId).segments.any { it.private == true } }

    /** False only when the connected relay said the channel is not private there. */
    fun mayBePrivateHere(channelId: String): Boolean = synchronized(lock) { get(channelId).privateHere != false }

    fun forgetPrivate(channelId: String): Unit = synchronized(lock) {
        val channel: Channel = get(channelId)
        channel.segments = channel.segments.map { it.copy(private = false) }
        changed += channelId
    }

    /** The local sequences above [after], up to and including [through]. */
    data class Range(val after: Long, val through: Long)

    /**
     * The local ranges that came from other relays and have not been copied to this one. Stops at history that
     * may be private when this relay's channel is not: a channel nobody created explicitly is public, so
     * copying there would publish it to everyone.
     */
    fun copyRanges(channelId: String, target: String): List<Range> = synchronized(lock) {
        val segments: List<TimelineSegment> = get(channelId).segments
        val current: TimelineSegment? = segments.lastOrNull()
        if (target == RETIRED || current?.epoch != target) return emptyList()

        val copied: Long = segments.filter { it.epoch == target }.maxOf { it.copiedThrough }
        val ranges: MutableList<Range> = ArrayList()
        for ((index: Int, segment: TimelineSegment) in segments.dropLast(1).withIndex()) {
            if (segment.epoch == target) continue
            val range = Range(maxOf(copied, segment.localStart), localEnd(segments, index))
            if (range.through <= range.after) continue
            if (get(channelId).privateHere != true && segment.private != false) break
            ranges += range
        }
        ranges
    }

    fun markCopied(channelId: String, target: String, throughLocal: Long): Unit = synchronized(lock) {
        update(channelId, target) { it.copy(copiedThrough = maxOf(it.copiedThrough, throughLocal)) }
    }

    private fun update(channelId: String, target: String, change: (TimelineSegment) -> TimelineSegment) {
        val channel: Channel = get(channelId)
        val before: List<TimelineSegment> = channel.segments
        channel.segments = before.map { if (it.epoch == target) change(it) else it }
        if (channel.segments != before) changed += channelId
    }

    fun toLocal(channelId: String, relaySequence: Long): Long = synchronized(lock) {
        // 0 = volatile event or control ACK: no position.
        if (relaySequence <= 0) return relaySequence

        val channel: Channel = currentChannel(channelId)
        val segment: TimelineSegment? = channel.segments.lastOrNull { it.epoch == epoch && relaySequence > it.relayStart }
        val local: Long = if (segment == null) relaySequence else relaySequence - segment.relayStart + segment.localStart
        channel.high = maxOf(channel.high, local)
        local
    }

    /** The first sequence on the current relay that maps to [local] or later. */
    fun toRelayFrom(channelId: String, local: Long): Long = synchronized(lock) {
        if (local <= 0) return local

        val segments: List<TimelineSegment> = currentChannel(channelId).segments
        val index: Int = segments.indices.firstOrNull { segments[it].epoch == epoch && local <= localEnd(segments, it) } ?: return local
        segments[index].relayStart + maxOf(1L, local - segments[index].localStart)
    }

    /** The last sequence on the current relay that maps to [local] or earlier. */
    fun toRelayThrough(channelId: String, local: Long): Long = synchronized(lock) {
        val segments: List<TimelineSegment> = currentChannel(channelId).segments
        if (epoch == RETIRED) local else positionIn(segments, epoch, local)
    }

    private fun currentChannel(channelId: String): Channel {
        val channel: Channel = get(channelId)
        if (epoch != RETIRED && channel.entered != epoch) enterChannel(channelId, channel, null)
        return channel
    }

    private fun enterChannel(channelId: String, channel: Channel, latest: Long?) {
        val before: List<TimelineSegment> = channel.segments
        channel.entered = epoch

        val wasPrivate: Boolean = before.any { it.private == true }

        // A visit that brought nothing leaves no trace, so flapping between relays does not grow the list.
        channel.segments = channel.segments.dropLastWhile { it.epoch != epoch && it.localStart >= channel.high }

        // Except that the channel is private, which a zero-length segment keeps.
        if (wasPrivate && channel.segments.none { it.private == true }) {
            channel.segments = listOf(TimelineSegment(RETIRED, 0, 0, private = true)) + channel.segments
        }

        // Positions saved before epochs existed (or by a store that does not keep timelines) are taken to be
        // this relay's own, unless the check below proves otherwise.
        if (channel.segments.isEmpty()) channel.segments = listOf(TimelineSegment(epoch, 0, 0))

        var position: Long = positionIn(channel.segments, epoch, channel.high)
        if (latest != null && position > latest) {
            // Same name, but the relay has never numbered this far: its database was wiped or rolled back.
            channel.rename(epoch, RETIRED)
            position = 0
        }

        if (channel.segments.last().epoch != epoch) channel.segments += TimelineSegment(epoch, position, channel.high)
        if (channel.segments != before) changed += channelId
    }

    private fun get(channelId: String): Channel = channels.getOrPut(channelId) { Channel() }

    private companion object {
        const val RETIRED: String = ""
        const val URL_PREFIX: String = "url:"

        fun urlEpoch(relay: String): String = URL_PREFIX + relay

        fun localEnd(segments: List<TimelineSegment>, index: Int): Long =
            if (index + 1 < segments.size) segments[index + 1].localStart else Long.MAX_VALUE

        fun positionIn(segments: List<TimelineSegment>, epoch: String, local: Long): Long {
            var position = 0L
            for ((index: Int, segment: TimelineSegment) in segments.withIndex()) {
                if (segment.epoch != epoch || segment.localStart > local) continue
                position = segment.relayStart + minOf(local, localEnd(segments, index)) - segment.localStart
            }
            return position
        }
    }
}
