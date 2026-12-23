/**
 * Node.js-only persistent stores — file-backed implementations of `ClientEventStore`,
 * `ProjectionStore`, `RelayOverrideStore`, and `ManifestStore`.
 *
 * Import from `vesta-client/node`, NOT the package root — this module statically imports
 * Node built-ins (`node:fs`, `node:os`, `node:path`) and will fail to bundle for the browser.
 * Browser apps should use the `LocalStorage*` stores from the package root instead.
 */

import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";

import { updateOwn } from "./storage.js";
import type { ClientEventStore, OutboxEntry, OutboxStatus } from "./storage.js";
import type { TimelineSegment } from "./sequence-translator.js";
import type { SequencedEvent, VestaEvent } from "./types.js";
import type { ProjectionSnapshot } from "./projections/index.js";
import type { ProjectionStore } from "./projection-store.js";
import type { ChannelKey } from "./channel-crypto.js";
import { decodeRecord, encodeRecord } from "./channel-key-store.js";
import type { ChannelKeyStore, ChannelKeyStoreRecord } from "./channel-key-store.js";
import { parseRelayOverride, RelayDirectory, setDefaultRelayDirectoryFactory } from "./relay.js";
import type {
    ManifestStore,
    PeerCacheStore,
    RelayManifest,
    RelayOverride,
    RelayOverrideStore,
    VestaAppConfig,
} from "./relay.js";
import type { DiscoveredRelay } from "./federation.js";
import { setRelayPickerFactory } from "./connection.js";
import { NodeWebRelayPicker } from "./node-relay-picker.js";

export { NodeWebRelayPicker, openSystemBrowser } from "./node-relay-picker.js";
export type { PickerLauncher } from "./node-relay-picker.js";

// Importing the Node entry point wires the built-in loopback web picker into every VestaConnection.
setRelayPickerFactory((host, config) => new NodeWebRelayPicker(host, config));

function ensureDirFor(path: string): void {
    mkdirSync(dirname(path), { recursive: true });
}

function readJson<T>(path: string): T | null {
    if (!existsSync(path)) return null;
    try {
        return JSON.parse(readFileSync(path, "utf-8")) as T;
    } catch {
        return null;
    }
}

function writeJson(path: string, value: unknown): void {
    ensureDirFor(path);
    writeFileSync(path, JSON.stringify(value, null, 2));
}

/** Default directory Vesta's Node.js file-backed stores persist under: `~/.vesta`. */
export function defaultVestaDir(): string {
    return join(homedir(), ".vesta");
}

// ─── Relay stores ────────────────────────────────────────────────────────────

/** A JSON-file-backed relay override store — the Node.js counterpart to `LocalStorageRelayOverrideStore`. */
export class FileRelayOverrideStore implements RelayOverrideStore {
    constructor(private readonly path: string) {}

    getOverride(): RelayOverride | null {
        return parseRelayOverride(readJson<unknown>(this.path));
    }

    setOverride(override: RelayOverride): void {
        writeJson(this.path, {
            relay: override.relay,
            appId: override.appId ?? null,
            registerApp: override.registerApp ?? false,
        });
    }

    clearOverride(): void {
        if (existsSync(this.path)) writeFileSync(this.path, JSON.stringify(null));
    }
}

/** A JSON-file-backed manifest cache — the Node.js counterpart to `LocalStorageManifestStore`. */
export class FileManifestStore implements ManifestStore {
    constructor(private readonly path: string) {}

    getCached(): RelayManifest | null {
        return readJson<RelayManifest>(this.path);
    }

    save(manifest: RelayManifest): void {
        writeJson(this.path, manifest);
    }
}

/** A JSON-file-backed peer cache — the Node.js counterpart to `LocalStoragePeerCacheStore`. */
export class FilePeerCacheStore implements PeerCacheStore {
    constructor(private readonly path: string) {}

    load(): DiscoveredRelay[] {
        const parsed: unknown = readJson<unknown>(this.path);
        return Array.isArray(parsed) ? (parsed as DiscoveredRelay[]) : [];
    }

    save(peers: DiscoveredRelay[]): void {
        writeJson(this.path, peers.slice(0, 64));
    }
}

/** Sanitize an app id for use as a filename segment. */
function sanitizeForFileName(id: string): string {
    return id.replace(/[<>:"/\\|?*]/g, "_");
}

/** Build the default `FileRelayOverrideStore` + `FileManifestStore` pair for an app, under `~/.vesta/relays/`. */
export function defaultRelayStorePaths(appId: string): { overridePath: string; manifestPath: string; peersPath: string } {
    const dir = join(defaultVestaDir(), "relays");
    const safeAppId = sanitizeForFileName(appId);
    return {
        overridePath: join(dir, `${safeAppId}.override.json`),
        manifestPath: join(dir, `${safeAppId}.manifest.json`),
        peersPath: join(dir, `${safeAppId}.peers.json`),
    };
}

// Importing the Node entry point makes `RelayDirectory.createDefault` (and so every VestaConnection
// built from an `appConfig`) persist overrides/manifests under `~/.vesta/relays/`.
setDefaultRelayDirectoryFactory((config: VestaAppConfig) => {
    const paths = defaultRelayStorePaths(config.appId);
    return new RelayDirectory(
        config,
        new FileRelayOverrideStore(paths.overridePath),
        new FileManifestStore(paths.manifestPath),
        new FilePeerCacheStore(paths.peersPath),
    );
});

// ─── Projection store ────────────────────────────────────────────────────────

interface ProjectionFile {
    snapshots: Record<string, ProjectionSnapshot>;
}

function keyFor(channelId: string, projectionId: string): string {
    return `${channelId}\u0000${projectionId}`;
}

/** A single-JSON-file-backed `ProjectionStore` for Node.js CLI / server apps. */
export class FileProjectionStore implements ProjectionStore {
    constructor(private readonly path: string) {}

    private readAll(): ProjectionFile {
        return readJson<ProjectionFile>(this.path) ?? { snapshots: {} };
    }

    async save(channelId: string, projectionId: string, snapshot: ProjectionSnapshot): Promise<void> {
        const file = this.readAll();
        file.snapshots[keyFor(channelId, projectionId)] = snapshot;
        writeJson(this.path, file);
    }

    async load(channelId: string, projectionId: string): Promise<ProjectionSnapshot | null> {
        return this.readAll().snapshots[keyFor(channelId, projectionId)] ?? null;
    }

    async delete(channelId: string, projectionId: string): Promise<void> {
        const file = this.readAll();
        delete file.snapshots[keyFor(channelId, projectionId)];
        writeJson(this.path, file);
    }
}

// ─── Client event store ──────────────────────────────────────────────────────

/** A single-JSON-file-backed `ChannelKeyStore` for Node.js apps (one record per channel). */
export class FileChannelKeyStore implements ChannelKeyStore {
    constructor(private readonly path: string) {}

    private readAll(): Record<string, ChannelKeyStoreRecord> {
        return readJson<Record<string, ChannelKeyStoreRecord>>(this.path) ?? {};
    }

    private read(channelId: string): { keys: Map<number, Uint8Array>; members: Map<string, Uint8Array> } {
        return decodeRecord(this.readAll()[channelId] ?? null);
    }

    private write(channelId: string, keys: Map<number, Uint8Array>, members: Map<string, Uint8Array>): void {
        const all = this.readAll();
        all[channelId] = encodeRecord(keys, members);
        writeJson(this.path, all);
    }

    async loadKeys(channelId: string): Promise<ChannelKey[]> {
        return [...this.read(channelId).keys].map(([epoch, key]) => ({ epoch, key }));
    }

    async saveKey(channelId: string, key: ChannelKey): Promise<void> {
        const { keys, members } = this.read(channelId);
        keys.set(key.epoch, Uint8Array.from(key.key));
        this.write(channelId, keys, members);
    }

    async loadMembers(channelId: string): Promise<Map<string, Uint8Array>> {
        return this.read(channelId).members;
    }

    async saveMember(channelId: string, clientId: string, x25519PublicKey: Uint8Array): Promise<void> {
        const { keys, members } = this.read(channelId);
        members.set(clientId, Uint8Array.from(x25519PublicKey));
        this.write(channelId, keys, members);
    }

    async removeMember(channelId: string, clientId: string): Promise<void> {
        const { keys, members } = this.read(channelId);
        members.delete(clientId);
        this.write(channelId, keys, members);
    }
}

// ─── Client event store ──────────────────────────────────────────────────────

interface ClientEventStoreFile {
    events: Record<string, SequencedEvent[]>;
    outbox: Record<string, { event: VestaEvent; createdAt: string; status: OutboxStatus; seq: number }>;
    nextOutboxSeq: number;
    timelines?: Record<string, TimelineSegment[]>;
    own?: string[];
    positions?: Record<string, number>;
}

// Files written before `positions` existed only have the events to go by.
function latestIn(file: ClientEventStoreFile, channelId: string): number {
    return Math.max(file.positions?.[channelId] ?? 0, file.events[channelId]?.at(-1)?.sequence ?? 0);
}

/**
 * A single-JSON-file-backed `ClientEventStore` for Node.js CLI apps — durable across restarts,
 * unlike `InMemoryClientEventStore`. Not designed for high write volume (rewrites the whole file
 * on every mutation); fine for demo-scale examples.
 */
export class FileClientEventStore implements ClientEventStore {
    constructor(private readonly path: string) {}

    private readAll(): ClientEventStoreFile {
        return readJson<ClientEventStoreFile>(this.path) ?? { events: {}, outbox: {}, nextOutboxSeq: 0 };
    }

    private writeAll(file: ClientEventStoreFile): void {
        writeJson(this.path, file);
    }

    async storeEvent(sequenced: SequencedEvent): Promise<void> {
        const file = this.readAll();
        const { channelId } = sequenced.event;
        const list = file.events[channelId] ?? [];
        const position = latestIn(file, channelId);
        const known = list.some((e) => e.sequence === sequenced.sequence || e.event.id === sequenced.event.id);
        if (known && sequenced.sequence <= position) return;

        file.positions = { ...file.positions, [channelId]: Math.max(position, sequenced.sequence) };
        if (!known) {
            list.push(sequenced);
            list.sort((a, b) => a.sequence - b.sequence);
            file.events[channelId] = list;
        }
        this.writeAll(file);
    }

    async storeOwnEvent(sequenced: SequencedEvent): Promise<void> {
        await this.storeEvent(sequenced);
        const file = this.readAll();
        file.own = updateOwn(file.own ?? [], file.events[sequenced.event.channelId] ?? [], sequenced.event);
        this.writeAll(file);
    }

    async getOwnEvents(channelId: string, after: number, through: number, limit = 100): Promise<SequencedEvent[]> {
        const file = this.readAll();
        const own = new Set(file.own);
        return (file.events[channelId] ?? [])
            .filter((e) => e.sequence > after && e.sequence <= through && own.has(e.event.id))
            .slice(0, limit);
    }

    async storeEvents(events: SequencedEvent[]): Promise<void> {
        for (const e of events) {
            await this.storeEvent(e);
        }
    }

    async getEvents(channelId: string, fromSequence: number, limit = 100): Promise<SequencedEvent[]> {
        const list = this.readAll().events[channelId] ?? [];
        return list.filter((e) => e.sequence >= fromSequence).slice(0, limit);
    }

    async getLatestSequence(channelId: string): Promise<number> {
        return latestIn(this.readAll(), channelId);
    }

    async getChannelPositions(): Promise<Record<string, number>> {
        const file = this.readAll();
        return Object.fromEntries(Object.keys(file.events).map((channelId) => [channelId, latestIn(file, channelId)]));
    }

    async getTimelines(): Promise<Record<string, TimelineSegment[]>> {
        return this.readAll().timelines ?? {};
    }

    async saveTimeline(channelId: string, segments: TimelineSegment[]): Promise<void> {
        const file = this.readAll();
        file.timelines = { ...file.timelines, [channelId]: segments };
        this.writeAll(file);
    }

    async enqueueOutbox(event: VestaEvent): Promise<void> {
        const file = this.readAll();
        if (file.outbox[event.id]) return;
        file.outbox[event.id] = {
            event,
            createdAt: new Date().toISOString(),
            status: "pending",
            seq: file.nextOutboxSeq++,
        };
        this.writeAll(file);
    }

    async getPendingOutbox(): Promise<OutboxEntry[]> {
        const file = this.readAll();
        return Object.values(file.outbox)
            .filter((e) => e.status === "pending" || e.status === "sent")
            .sort((a, b) => a.seq - b.seq)
            .map(({ event, createdAt, status }) => ({ event, createdAt, status }));
    }

    async markOutboxSent(eventId: string): Promise<void> {
        const file = this.readAll();
        const entry = file.outbox[eventId];
        if (entry) {
            entry.status = "sent";
            this.writeAll(file);
        }
    }

    async markOutboxConfirmed(eventId: string): Promise<void> {
        const file = this.readAll();
        if (file.outbox[eventId]) {
            delete file.outbox[eventId];
            this.writeAll(file);
        }
    }

    async markOutboxRejected(eventId: string, code: string): Promise<void> {
        const file = this.readAll();
        const entry = file.outbox[eventId];
        if (entry) {
            entry.status = "rejected";
            this.writeAll(file);
        }
        void code; // recorded for parity with the C#/Python stores; not surfaced by this minimal file format
    }
}
