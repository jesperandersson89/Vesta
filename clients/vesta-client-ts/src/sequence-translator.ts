/**
 * One stretch of a channel's local history that was read from a single relay numbering: relay sequence
 * `relayStart + n` is local sequence `localStart + n` (n >= 1), up to where the next segment begins. A channel
 * that has only ever lived on one relay has a single segment starting at 0/0, so both numbers are equal.
 */
export interface TimelineSegment {
    /** The relay epoch, `url:<relay>` for a relay that does not announce one, or `""` for a numbering that is gone. */
    epoch: string;
    relayStart: number;
    localStart: number;
    /** Whether the channel was private on that relay; absent when it did not say. Once true it stays true. */
    private?: boolean;
    /** Older history up to this local sequence has been copied to this relay. */
    copiedThrough?: number;
}

interface Channel {
    segments: TimelineSegment[];
    high: number;
    entered: string | null;
    /** What the connected relay says now; absent when it has not said. */
    privateHere?: boolean;
}

const RETIRED = "";
const urlEpoch = (relay: string): string => `url:${relay}`;

/**
 * Gives every channel one continuous local numbering, whichever relays its events came from.
 *
 * A relay's sequence only means something on that relay. Everything above the wire (event store,
 * projections, snapshots, `fromSequence` arguments) uses local sequences; this class converts at the
 * wire and remembers which local range belongs to which relay epoch.
 */
export class SequenceTranslator {
    private readonly channels = new Map<string, Channel>();
    private readonly changed = new Set<string>();

    // Empty between dialling and WELCOME, when no numbering is known: sequences then pass through as they are.
    private epoch: string = RETIRED;

    /** The numbering of the connected relay; pass it back so late work cannot touch another relay's. */
    get currentEpoch(): string {
        return this.epoch;
    }

    load(timelines: Record<string, TimelineSegment[]>): void {
        for (const [channelId, segments] of Object.entries(timelines)) {
            this.get(channelId).segments = segments.map((s) => ({ ...s }));
        }
    }

    /** Segments changed since the last call, to be persisted before any event is stored. */
    takeChanges(): [string, TimelineSegment[]][] {
        const changes: [string, TimelineSegment[]][] = [...this.changed].map((channelId) => [
            channelId,
            this.get(channelId).segments.map((s) => ({ ...s })),
        ]);
        this.changed.clear();
        return changes;
    }

    /** Record local positions known from elsewhere (event store, app). */
    observe(localPositions: Record<string, number>): void {
        for (const [channelId, local] of Object.entries(localPositions)) {
            const channel = this.get(channelId);
            channel.high = Math.max(channel.high, local);
        }
    }

    /**
     * Translate local positions for a HELLO to a relay whose epoch is not known yet: the position per known
     * epoch, plus the plain `lastSequences` for relays that do not announce one.
     */
    forHello(
        relay: string,
        localPositions: Record<string, number>,
    ): { lastSequences: Record<string, number>; positions?: Record<string, Record<string, number>> } {
        this.epoch = RETIRED;
        for (const channel of this.channels.values()) channel.privateHere = undefined;
        const lastSequences: Record<string, number> = {};
        const positions: Record<string, Record<string, number>> = {};
        for (const [channelId, local] of Object.entries(localPositions)) {
            const { segments } = this.get(channelId);
            lastSequences[channelId] = segments.length === 0 ? local : positionIn(segments, urlEpoch(relay), local);

            for (const { epoch } of segments) {
                if (epoch === RETIRED || epoch.startsWith("url:")) continue;
                const position = positionIn(segments, epoch, local);
                if (position > 0) (positions[epoch] ??= {})[channelId] = position;
            }
        }
        return Object.keys(positions).length > 0 ? { lastSequences, positions } : { lastSequences };
    }

    /** The relay said WELCOME: from here on, wire sequences are in its numbering. */
    enter(
        relay: string,
        epoch: string | null | undefined,
        channels: readonly string[],
        latestSequences?: Record<string, number> | null,
        privateChannels?: readonly string[] | null,
    ): void {
        this.epoch = epoch || urlEpoch(relay);

        // The relay behind this URL was upgraded and now names its epoch: same numbering, better name.
        if (epoch) {
            for (const [channelId, channel] of this.channels) {
                if (channel.segments.some((s) => s.epoch === epoch)) continue;
                if (rename(channel, urlEpoch(relay), epoch)) this.changed.add(channelId);
            }
        }

        for (const channelId of channels) {
            const latest = latestSequences?.[channelId];
            this.enterChannel(channelId, this.get(channelId), latest);
            if (latest !== undefined && privateChannels) {
                this.noteVisibility(channelId, privateChannels.includes(channelId));
            }
        }
    }

    /** The connected relay said whether the channel is private there. */
    noteVisibility(channelId: string, isPrivate: boolean): void {
        this.current(channelId).privateHere = isPrivate;
        for (const segment of this.segmentsOf(channelId, this.epoch)) {
            if (segment.private || segment.private === isPrivate) continue;
            segment.private = isPrivate;
            this.changed.add(channelId);
        }
    }

    /** True when any relay has ever reported the channel as private. */
    isPrivate(channelId: string): boolean {
        return this.get(channelId).segments.some((s) => s.private);
    }

    /** False only when the connected relay said the channel is not private there. */
    mayBePrivateHere(channelId: string): boolean {
        return this.get(channelId).privateHere !== false;
    }

    forgetPrivate(channelId: string): void {
        for (const segment of this.get(channelId).segments) segment.private = false;
        this.changed.add(channelId);
    }

    /**
     * The local ranges (after, through] that came from other relays and have not been copied to this one.
     * Stops at history that may be private when this relay's channel is not: a channel nobody created
     * explicitly is public, so copying there would publish it to everyone.
     */
    copyRanges(channelId: string, epoch: string): { after: number; through: number }[] {
        const { segments, privateHere } = this.get(channelId);
        const target = segments[segments.length - 1];
        if (epoch === RETIRED || target?.epoch !== epoch) return [];

        const copied = Math.max(...this.segmentsOf(channelId, epoch).map((s) => s.copiedThrough ?? 0));
        const ranges: { after: number; through: number }[] = [];
        for (const [i, segment] of segments.slice(0, -1).entries()) {
            if (segment.epoch === epoch) continue;
            const range = { after: Math.max(copied, segment.localStart), through: localEnd(segments, i) };
            if (range.through <= range.after) continue;
            if (privateHere !== true && segment.private !== false) break;
            ranges.push(range);
        }
        return ranges;
    }

    markCopied(channelId: string, epoch: string, throughLocal: number): void {
        for (const segment of this.segmentsOf(channelId, epoch)) {
            if ((segment.copiedThrough ?? 0) >= throughLocal) continue;
            segment.copiedThrough = throughLocal;
            this.changed.add(channelId);
        }
    }

    private segmentsOf(channelId: string, epoch: string): TimelineSegment[] {
        return this.get(channelId).segments.filter((s) => s.epoch === epoch);
    }

    toLocal(channelId: string, relaySequence: number): number {
        // 0 = volatile event or control ACK: no position.
        if (relaySequence <= 0) return relaySequence;

        const channel = this.current(channelId);
        const segment = channel.segments.filter((s) => s.epoch === this.epoch && relaySequence > s.relayStart).pop();
        const local = segment ? relaySequence - segment.relayStart + segment.localStart : relaySequence;
        channel.high = Math.max(channel.high, local);
        return local;
    }

    /** The first sequence on the current relay that maps to `local` or later. */
    toRelayFrom(channelId: string, local: number): number {
        if (local <= 0) return local;

        const { segments } = this.current(channelId);
        const index = segments.findIndex((s, i) => s.epoch === this.epoch && local <= localEnd(segments, i));
        if (index < 0) return local;
        const segment = segments[index]!;
        return segment.relayStart + Math.max(1, local - segment.localStart);
    }

    /** The last sequence on the current relay that maps to `local` or earlier. */
    toRelayThrough(channelId: string, local: number): number {
        const { segments } = this.current(channelId);
        return this.epoch === RETIRED ? local : positionIn(segments, this.epoch, local);
    }

    private current(channelId: string): Channel {
        const channel = this.get(channelId);
        if (this.epoch !== RETIRED && channel.entered !== this.epoch) this.enterChannel(channelId, channel);
        return channel;
    }

    private enterChannel(channelId: string, channel: Channel, latest?: number): void {
        const { segments } = channel;
        const before = JSON.stringify(segments);
        channel.entered = this.epoch;

        const wasPrivate = segments.some((s) => s.private);

        // A visit that brought nothing leaves no trace, so flapping between relays does not grow the list.
        while (
            segments.length > 0 &&
            segments[segments.length - 1]!.epoch !== this.epoch &&
            segments[segments.length - 1]!.localStart >= channel.high
        ) {
            segments.pop();
        }

        // Except that the channel is private, which a zero-length segment keeps.
        if (wasPrivate && !segments.some((s) => s.private)) {
            segments.unshift({ epoch: RETIRED, relayStart: 0, localStart: 0, private: true });
        }

        // Positions saved before epochs existed (or by a store that does not keep timelines) are taken to be
        // this relay's own, unless the check below proves otherwise.
        if (segments.length === 0) segments.push({ epoch: this.epoch, relayStart: 0, localStart: 0 });

        let position = positionIn(segments, this.epoch, channel.high);
        if (latest !== undefined && position > latest) {
            // Same name, but the relay has never numbered this far: its database was wiped or rolled back.
            rename(channel, this.epoch, RETIRED);
            position = 0;
        }

        if (segments[segments.length - 1]!.epoch !== this.epoch) {
            segments.push({ epoch: this.epoch, relayStart: position, localStart: channel.high });
        }

        if (JSON.stringify(segments) !== before) this.changed.add(channelId);
    }

    private get(channelId: string): Channel {
        let channel = this.channels.get(channelId);
        if (!channel) {
            channel = { segments: [], high: 0, entered: null };
            this.channels.set(channelId, channel);
        }
        return channel;
    }
}

function localEnd(segments: TimelineSegment[], index: number): number {
    return segments[index + 1]?.localStart ?? Infinity;
}

function positionIn(segments: TimelineSegment[], epoch: string, local: number): number {
    let position = 0;
    segments.forEach((segment, i) => {
        if (segment.epoch !== epoch || segment.localStart > local) return;
        position = segment.relayStart + Math.min(local, localEnd(segments, i)) - segment.localStart;
    });
    return position;
}

function rename(channel: Channel, from: string, to: string): boolean {
    let changed = false;
    for (const segment of channel.segments) {
        if (segment.epoch !== from) continue;
        segment.epoch = to;
        changed = true;
    }
    return changed;
}
