/**
 * Client-side local storage abstraction.
 *
 * Mirrors the C# `VestaClient.Storage.IClientEventStore` 1:1: caches sequenced
 * events received from the server and manages an outbox for events created
 * while disconnected.
 *
 * Ships an `InMemoryClientEventStore` default implementation that is suitable
 * for tests, SSR, and short-lived sessions. Persistent stores (IndexedDB for
 * the browser, sqlite / fs for Node) can implement the same interface — see
 * `docs/projections.md` and `clients/vesta-client-ts/README.md`.
 */

import type { TimelineSegment } from "./sequence-translator.js";
import type { SequencedEvent, VestaEvent } from "./types.js";

export type OutboxStatus = "pending" | "sent" | "confirmed" | "rejected";

/** An entry in the client outbox — an event created offline pending sync. */
export interface OutboxEntry {
    event: VestaEvent;
    /** ISO-8601 timestamp of when the entry was enqueued. */
    createdAt: string;
    status: OutboxStatus;
}

export interface ClientEventStore {
    // ── Event cache ──────────────────────────────────────────────────────────

    /**
     * Store a sequenced event received from the server.
     * Must be idempotent — duplicate (channelId, sequence) pairs are ignored.
     */
    storeEvent(sequenced: SequencedEvent): Promise<void>;

    /** Batch variant of {@link storeEvent}. */
    storeEvents(events: SequencedEvent[]): Promise<void>;

    /**
     * Read cached events for a channel starting at `fromSequence` (inclusive),
     * up to `limit` entries, ordered ascending.
     */
    getEvents(
        channelId: string,
        fromSequence: number,
        limit?: number,
    ): Promise<SequencedEvent[]>;

    /**
     * Store an event this device published, once the relay confirmed it. Only the publisher still sees the
     * transport hints, so this is where the store learns what `getOwnEvents` may return: `replace` withdraws the
     * client's older events of that type, and an event with a TTL never qualifies. A store without these two
     * methods works, but has no history to copy.
     */
    storeOwnEvent?(sequenced: SequencedEvent): Promise<void>;

    /** Events stored with `storeOwnEvent` that a relay would still hold, in (after, through], ascending. */
    getOwnEvents?(channelId: string, after: number, through: number, limit?: number): Promise<SequencedEvent[]>;

    /**
     * Latest sequence received for a channel, or 0 if none. Counts events that were already stored under an
     * earlier sequence; otherwise a relay would deliver those again on every connect.
     */
    getLatestSequence(channelId: string): Promise<number>;

    /** Map of channelId → latest cached sequence, for reconnect catch-up. */
    getChannelPositions(): Promise<Record<string, number>>;

    /**
     * The saved timeline of every channel: which local sequences came from which relay numbering. Without
     * `getTimelines` / `saveTimeline` the connection remembers this only while it lives, and may skip events
     * when the app restarts after moving between relays.
     */
    getTimelines?(): Promise<Record<string, TimelineSegment[]>>;

    /** Replace the saved timeline of a channel. Always called before events from a new relay are stored. */
    saveTimeline?(channelId: string, segments: TimelineSegment[]): Promise<void>;

    // ── Outbox ───────────────────────────────────────────────────────────────

    /** Append an event to the outbox (created offline, pending sync). */
    enqueueOutbox(event: VestaEvent): Promise<void>;

    /**
     * Outbox entries that have not yet been confirmed, ordered by `createdAt`.
     * Returns both `"pending"` (never sent) AND `"sent"` (sent but the process
     * died before the ACK landed) — server-side appends are idempotent on event
     * id, so re-sending a `"sent"` entry on reconnect is safe.
     */
    getPendingOutbox(): Promise<OutboxEntry[]>;

    /** Mark an outbox entry as sent (awaiting server confirmation). */
    markOutboxSent(eventId: string): Promise<void>;

    /**
     * Mark an outbox entry as confirmed (server ACK received).
     * Removes it from the outbox.
     */
    markOutboxConfirmed(eventId: string): Promise<void>;

    /**
     * Mark an outbox entry as permanently rejected by the server (dead-letter).
     * The entry is retained for inspection but excluded from {@link getPendingOutbox}
     * so it is never retried. Used when the relay refuses an event for a reason a
     * retry cannot fix (e.g. `QUOTA_EXCEEDED`, `ACCESS_DENIED`, `UNKNOWN_APP`).
     */
    markOutboxRejected(eventId: string, code: string): Promise<void>;
}

/** The ids of own events a relay would still hold, after `published` was confirmed (see `storeOwnEvent`). */
export function updateOwn(own: string[], channel: SequencedEvent[], published: VestaEvent): string[] {
    const replaced = new Set(
        published.replace
            ? channel
                  .filter((e) => e.event.clientId === published.clientId && e.event.eventType === published.eventType)
                  .map((e) => e.event.id)
            : [],
    );
    const kept = own.filter((id) => !replaced.has(id) && id !== published.id);
    if (published.metadata?.ttlSeconds == null) kept.push(published.id);
    return kept;
}

// ── InMemoryClientEventStore ─────────────────────────────────────────────────

interface StoredOutboxEntry {
    event: VestaEvent;
    createdAt: string;
    status: OutboxStatus;
    seq: number; // insertion order tiebreaker
    rejectionCode?: string;
}

/**
 * In-memory `ClientEventStore`. Persists nothing across page reloads or process
 * restarts — but is sufficient to prove protocol-level correctness in tests
 * and is a safe default for transient sessions.
 */
export class InMemoryClientEventStore implements ClientEventStore {
    private readonly events = new Map<string, SequencedEvent[]>();
    private readonly outbox = new Map<string, StoredOutboxEntry>();
    private readonly timelines = new Map<string, TimelineSegment[]>();
    private readonly positions = new Map<string, number>();
    private own = new Set<string>();
    private nextOutboxSeq = 0;

    async storeEvent(sequenced: SequencedEvent): Promise<void> {
        const { channelId } = sequenced.event;
        this.positions.set(channelId, Math.max(this.positions.get(channelId) ?? 0, sequenced.sequence));
        const list = this.events.get(sequenced.event.channelId) ?? [];
        if (list.some((e) => e.sequence === sequenced.sequence || e.event.id === sequenced.event.id)) {
            return;
        }
        list.push(sequenced);
        list.sort((a, b) => a.sequence - b.sequence);
        this.events.set(sequenced.event.channelId, list);
    }

    async storeEvents(events: SequencedEvent[]): Promise<void> {
        for (const e of events) {
            await this.storeEvent(e);
        }
    }

    async getEvents(
        channelId: string,
        fromSequence: number,
        limit = 100,
    ): Promise<SequencedEvent[]> {
        const list = this.events.get(channelId) ?? [];
        return list.filter((e) => e.sequence >= fromSequence).slice(0, limit);
    }

    async storeOwnEvent(sequenced: SequencedEvent): Promise<void> {
        await this.storeEvent(sequenced);
        this.own = new Set(updateOwn([...this.own], this.events.get(sequenced.event.channelId) ?? [], sequenced.event));
    }

    async getOwnEvents(channelId: string, after: number, through: number, limit = 100): Promise<SequencedEvent[]> {
        return (this.events.get(channelId) ?? [])
            .filter((e) => e.sequence > after && e.sequence <= through && this.own.has(e.event.id))
            .slice(0, limit);
    }

    async getLatestSequence(channelId: string): Promise<number> {
        return this.positions.get(channelId) ?? 0;
    }

    async getChannelPositions(): Promise<Record<string, number>> {
        return Object.fromEntries(this.positions);
    }

    async getTimelines(): Promise<Record<string, TimelineSegment[]>> {
        return Object.fromEntries(this.timelines);
    }

    async saveTimeline(channelId: string, segments: TimelineSegment[]): Promise<void> {
        this.timelines.set(channelId, segments);
    }

    async enqueueOutbox(event: VestaEvent): Promise<void> {
        if (this.outbox.has(event.id)) return;
        this.outbox.set(event.id, {
            event,
            createdAt: new Date().toISOString(),
            status: "pending",
            seq: this.nextOutboxSeq++,
        });
    }

    async getPendingOutbox(): Promise<OutboxEntry[]> {
        const entries = [...this.outbox.values()]
            .filter((e) => e.status === "pending" || e.status === "sent")
            .sort((a, b) => a.seq - b.seq);
        return entries.map(({ event, createdAt, status }) => ({
            event,
            createdAt,
            status,
        }));
    }

    async markOutboxSent(eventId: string): Promise<void> {
        const entry = this.outbox.get(eventId);
        if (entry) entry.status = "sent";
    }

    async markOutboxConfirmed(eventId: string): Promise<void> {
        this.outbox.delete(eventId);
    }

    async markOutboxRejected(eventId: string, code: string): Promise<void> {
        const entry = this.outbox.get(eventId);
        if (entry) {
            entry.status = "rejected";
            entry.rejectionCode = code;
        }
    }
}
