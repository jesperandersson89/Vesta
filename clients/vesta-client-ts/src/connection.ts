import { SequenceTranslator } from "./sequence-translator.js";
import type { ClientEventStore } from "./storage.js";
import type {
    AckMessage,
    ClientMessage,
    ErrorMessage,
    EventMessage,
    EventsBatchMessage,
    PublishMessage,
    SequencedEvent,
    ServerMessage,
    VestaEvent,
    WelcomeMessage,
} from "./types.js";
import { RelayFeatures } from "./types.js";
import { EncryptedChannel } from "./encrypted-channel.js";
import type { EncryptedChannelOptions } from "./encrypted-channel.js";
import { VestaIdentity } from "./identity.js";
import type { IdentityBackupOptions, RelayBackup } from "./backup.js";
import {
    buildAnnounce,
    buildLink,
    buildUnlink,
    DeviceGroupProjection,
    deviceGroupChannel,
    generateGroupId,
} from "./device-groups.js";
import type { DeviceGroup } from "./device-groups.js";
import { classifyErrorCode, VestaErrorCodes } from "./limits.js";
import type { VestaLimitNotice } from "./limits.js";
import { FederationClient } from "./federation.js";
import type { DiscoveredRelay } from "./federation.js";
import { createEvent } from "./events.js";
import { manifestChannelFor, RELAY_MANIFEST_EVENT_TYPE, RelayDirectory, signManifest } from "./relay.js";
import type {
    RelayAttempt,
    RelayManifest,
    RelayOverride,
    RelaysExhaustedInfo,
    VestaAppConfig,
} from "./relay.js";
import { signEvent, signHelloProof } from "./signing.js";
import { RelayRecoverySession } from "./relay-recovery.js";
import type { RelayAdoptResult, RelayRecoveryHost } from "./relay-recovery.js";
import { mountRelayPickerOverlay } from "./relay-picker.js";

// ── Built-in relay picker wiring ─────────────────────────────────────────────
// The picker is part of the connection: when every relay is exhausted the connection prompts the
// user itself. Node registers a loopback web page (node.ts); browsers get the overlay element.

/** A UI that can prompt the user to pick another relay. */
export interface RelayPickerHandle {
    show(info: RelaysExhaustedInfo): Promise<boolean>;
    dispose(): void;
}

type RelayPickerFactory = (host: RelayRecoveryHost, config: VestaAppConfig) => RelayPickerHandle;

let relayPickerFactory: RelayPickerFactory | null = null;
let relayPickerEnabled = true;

/** Register the platform picker used when relays are exhausted (called by `node.ts` on import). */
export function setRelayPickerFactory(factory: RelayPickerFactory | null): void {
    relayPickerFactory = factory;
}

/** Enable or disable the built-in relay picker globally (on by default). Mainly for tests. */
export function setRelayPickerEnabled(enabled: boolean): void {
    relayPickerEnabled = enabled;
}

/** Error codes that mean "the relay does not accept this app namespace". */
export const NAMESPACE_ERROR_CODES: ReadonlySet<string> = new Set([
    "APP_NOT_ALLOWED",
    "UNKNOWN_APP",
    "INVALID_APP",
    "APPS_NOT_SUPPORTED",
    "INVALID_CHANNEL",
    "ACCESS_DENIED",
]);

/** How long a freshly adopted relay must stay free of namespace errors before it is committed. */
export const RELAY_ADOPT_PROBATION_MS = 1500;

/** Pacing of the history copy; it leaves most of the per-client rate limit to live events. */
export const historyCopyTiming = { intervalMs: 200, replyTimeoutMs: 30_000, retryMs: 5_000, maxRetryMs: 300_000 };
const MAX_REFUSED_COPIES = 3;

const NIL_EVENT_ID = "00000000-0000-0000-0000-000000000000";

/** Rewrite the first path segment of a channel id from `from` to `to` (protocol channels are left alone). */
export function remapChannel(
    channelId: string,
    from: string | null,
    to: string | null,
): string {
    if (!from || !to || from === to) return channelId;
    if (channelId.startsWith("vesta/")) return channelId;
    if (channelId === from) return to;
    return channelId.startsWith(from + "/") ? to + channelId.slice(from.length) : channelId;
}

/** A promise that rejects on abort or timeout, and never leaves a timer behind to keep the process alive. */
function abortable<T>(signal: AbortSignal, timeoutMs: number | null, start: (resolve: (value: T) => void) => void): Promise<T> {
    return new Promise<T>((resolve, reject) => {
        const settle = (finish: () => void): void => {
            clearTimeout(timer);
            signal.removeEventListener("abort", onAbort);
            finish();
        };
        const onAbort = (): void => settle(() => reject(new Error("Connection closed")));
        const timer = timeoutMs === null ? undefined : setTimeout(() => settle(() => reject(new Error("No reply"))), timeoutMs);
        if (signal.aborted) {
            onAbort();
            return;
        }
        signal.addEventListener("abort", onAbort);
        try {
            start((value) => settle(() => resolve(value)));
        } catch (error) {
            settle(() => reject(error));
        }
    });
}

function pause(signal: AbortSignal, ms: number): Promise<void> {
    let timer: ReturnType<typeof setTimeout> | undefined;
    return abortable<void>(signal, null, (resolve) => {
        timer = setTimeout(resolve, ms);
    }).finally(() => clearTimeout(timer));
}

function notPrivateReason(channelId: string): string {
    return `Channel '${channelId}' is private, but not confirmed to be private on this relay. Its events are held back.`;
}

function mapKeys(source: Record<string, number>, map: (key: string) => string): Record<string, number> {
    return Object.fromEntries(Object.entries(source).map(([key, value]) => [map(key), value]));
}

// ── WebSocket abstraction ────────────────────────────────────────────────────
// The global `WebSocket` (browsers, Node.js 22+) is used by default; any object with this
// shape (e.g. the `ws` package) can be supplied through the `createSocket` option instead.

export interface VestaSocket {
    readonly readyState: number;
    send(data: string): void;
    close(code?: number, reason?: string): void;
    addEventListener(event: "open", listener: () => void): void;
    addEventListener(
        event: "close",
        listener: (ev: { code: number; reason: string }) => void,
    ): void;
    addEventListener(event: "error", listener: (ev: unknown) => void): void;
    addEventListener(
        event: "message",
        listener: (ev: { data: unknown }) => void,
    ): void;
    removeEventListener(
        event: string,
        listener: (...args: unknown[]) => void,
    ): void;
}

export type SocketFactory = (url: string) => VestaSocket;

function defaultSocketFactory(): SocketFactory {
    const ctor = (globalThis as { WebSocket?: new (url: string) => unknown }).WebSocket;
    if (!ctor) {
        throw new Error(
            "No global WebSocket is available (browsers and Node.js 22+ provide one). Pass 'createSocket' to supply your own.",
        );
    }
    return (url: string): VestaSocket => new ctor(url) as VestaSocket;
}

// ── Connection options ───────────────────────────────────────────────────────

export interface VestaConnectionOptions {
    /**
     * The app's relay-independence config (id, owner key, default relays). With it the connection
     * builds a default {@link RelayDirectory} and resolves its relays itself, so `serverUrl`,
     * `relays` and `relayDirectory` are all optional.
     */
    appConfig?: VestaAppConfig;

    /** The WebSocket URL to connect to (e.g. "ws://localhost:5150/ws"). Use this OR `relays`. */
    serverUrl?: string;

    /**
     * Ordered list of candidate relay URLs to try, in priority order. On failover the
     * connection walks this list. Supersedes `serverUrl` when provided. Typically the
     * resolved output of a {@link RelayDirectory}.
     */
    relays?: string[];

    /** Unique client identifier. Defaults to `identity.clientId`. */
    clientId?: string;

    /** Channels to subscribe to on connect. */
    channels: string[];

    /**
     * Factory function that creates a WebSocket instance. Defaults to the global `WebSocket`
     * (browsers and Node.js 22+); pass `(url) => new WebSocket(url)` from a package such as `ws`
     * to use another implementation.
     */
    createSocket?: SocketFactory;

    /** Enable automatic reconnection on disconnect. Default: true. */
    autoReconnect?: boolean;

    /**
     * How many full, failed passes over the relay candidate list count as "exhausted" under
     * `autoReconnect`, firing `relaysExhausted`. Default: 3.
     */
    relayExhaustionPasses?: number;

    /** Initial reconnect delay in ms. Default: 1000. */
    initialReconnectDelay?: number;

    /** Maximum reconnect delay in ms. Default: 30000. */
    maxReconnectDelay?: number;

    /**
     * Known last sequences per channel. Used for catch-up on connect.
     * Channels not listed here default to 0 (full catch-up).
     */
    lastSequences?: Record<string, number>;

    /** Optional Ed25519 public key (base64url). */
    publicKey?: string;

    /**
     * Optional identity. When provided, enables device-group convenience
     * methods (`createDeviceGroup`, `linkDevice`, etc.).
     * The `publicKey` option is automatically derived from it if not set explicitly.
     */
    identity?: VestaIdentity;

    /**
     * Optional local store. When provided, events published while disconnected
     * are enqueued and flushed on the next WELCOME. Events received from the
     * server (EVENT, EVENTS_BATCH, ACK) are also cached locally.
     *
     * Server-side appends are idempotent on event id, so a publish that died
     * between SEND and ACK is safely retried on reconnect.
     */
    localStore?: ClientEventStore;

    /**
     * Optional relay directory. When provided, the connection subscribes to the app's manifest
     * channel, verifies owner-signed manifests, and refreshes its relay candidate list when a
     * newer manifest is accepted (emitting `manifestApplied`).
     */
    relayDirectory?: RelayDirectory;
}

// ── Event emitter types ──────────────────────────────────────────────────────

export interface VestaConnectionEvents {
    event: (msg: EventMessage) => void;
    eventsBatch: (msg: EventsBatchMessage) => void;
    /**
     * A `PUBLISH` was stored, or (with the nil event id `00000000-0000-0000-0000-000000000000` and sequence 0) a
     * control request succeeded: `registerApp`, `createChannel`, `grantAccess`, `deleteChannel`.
     */
    ack: (msg: AckMessage) => void;
    error: (msg: ErrorMessage) => void;
    /** A semantic "your app is being limited" signal — see {@link classifyErrorCode}. */
    limited: (notice: VestaLimitNotice) => void;
    connected: (msg: WelcomeMessage) => void;
    /** Fires after WELCOME when this connection had previously reached WELCOME at least once. */
    reconnected: (msg: WelcomeMessage) => void;
    disconnected: (reason: string) => void;
    reconnecting: (attempt: number) => void;
    relaySwitched: (url: string) => void;
    manifestApplied: (manifest: RelayManifest) => void;
    /** One connection attempt against one relay candidate failed before WELCOME. */
    relayAttemptFailed: (attempt: RelayAttempt) => void;
    /**
     * Fires once per outage when every candidate has failed `relayExhaustionPasses` full passes.
     * Auto-reconnect keeps retrying in the background; surface a recovery prompt
     * (see `RelayRecoverySession`).
     */
    relaysExhausted: (info: RelaysExhaustedInfo) => void;
}

type EventKey = keyof VestaConnectionEvents;

// ── VestaConnection ──────────────────────────────────────────────────────────

export class VestaConnection {
    private socket: VestaSocket | null = null;
    private listeners = new Map<EventKey, Set<(...args: unknown[]) => void>>();
    private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
    private reconnectAttempt = 0;
    private disposed = false;
    private _isConnected = false;
    private _serverId: string | null = null;
    private _features: string[] = [];
    private hasReachedWelcomeOnce = false;
    private _channels: string[];
    private relayCandidates: string[];
    private activeRelayIndex = 0;
    private notifiedRelayIndex = -1;
    private attemptReachedWelcome = false;
    /** The relay's ERROR (code: message) received before WELCOME on the current attempt, kept as its failure reason. */
    private attemptHandshakeError: string | null = null;
    private consecutiveFailures = 0;
    private exhaustionRaised = false;
    private readonly lastAttempts = new Map<string, string>();
    private readonly retiredSockets = new WeakSet<VestaSocket>();
    private federation: FederationClient | undefined;
    private remoteAppId: string | null = null;
    private registerOnConnect = false;
    private namespaceConfirmed = false;
    private probationFail: ((reason: string) => void) | null = null;
    private registration: { resolve(): void; reject(error: Error): void } | null = null;
    private picker: RelayPickerHandle | null = null;
    private overlayDispose: (() => void) | null = null;
    private pickerShown = false;

    /** The attached relay directory, if any. */
    relayDirectory: RelayDirectory | undefined;

    /** Whether the connection reconnects on its own after a drop. */
    readonly autoReconnect: boolean;

    private readonly clientId: string;
    private readonly createSocket: SocketFactory;
    private readonly relayExhaustionPasses: number;
    private readonly initialReconnectDelay: number;
    private readonly maxReconnectDelay: number;
    private readonly lastSequences: Record<string, number>;
    private readonly publicKey: string | undefined;
    private readonly identity: VestaIdentity | undefined;
    private readonly localStore: ClientEventStore | undefined;
    private readonly pendingPublishes = new Map<string, VestaEvent>();
    private readonly sequences = new SequenceTranslator();
    private timelinesLoading: Promise<void> | null = null;
    private timelinesLoaded: boolean;
    private dialledRelay = "";
    private copyInFlight: { event: VestaEvent; reply(error: ErrorMessage | null): void } | null = null;
    private copyAbort: AbortController | null = null;
    private readonly heldChannels = new Set<string>();

    constructor(options: VestaConnectionOptions) {
        const directory: RelayDirectory | undefined =
            options.relayDirectory ??
            (options.appConfig ? RelayDirectory.createDefault(options.appConfig) : undefined);
        const candidates =
            options.relays && options.relays.length > 0
                ? [...options.relays]
                : options.serverUrl
                  ? [options.serverUrl]
                  : (directory?.resolveCandidates() ?? []);
        if (candidates.length === 0) {
            throw new Error(
                "VestaConnection requires an 'appConfig' (or 'relayDirectory') with default relays, a 'serverUrl', or a non-empty 'relays' list.",
            );
        }
        const clientId: string | undefined = options.clientId ?? options.identity?.clientId;
        if (!clientId) {
            throw new Error("VestaConnection requires a 'clientId' or an 'identity'.");
        }
        this.relayCandidates = candidates;
        this.clientId = clientId;
        this._channels = [...options.channels];
        this.createSocket = options.createSocket ?? defaultSocketFactory();
        this.autoReconnect = options.autoReconnect ?? true;
        this.relayExhaustionPasses = Math.max(1, options.relayExhaustionPasses ?? 3);
        this.initialReconnectDelay = options.initialReconnectDelay ?? 1000;
        this.maxReconnectDelay = options.maxReconnectDelay ?? 30000;
        this.lastSequences = { ...options.lastSequences };
        this.identity = options.identity;
        this.publicKey = options.publicKey ?? options.identity?.publicKeyB64;
        this.localStore = options.localStore;
        this.timelinesLoaded = !options.localStore;
        this.relayDirectory = directory;

        // Default all channels to sequence 0
        for (const ch of this._channels) {
            if (!(ch in this.lastSequences)) {
                this.lastSequences[ch] = 0;
            }
        }
    }

    /** Whether the connection is currently open and has received WELCOME. */
    get isConnected(): boolean {
        return this._isConnected;
    }

    /** The server ID from the WELCOME message. */
    get serverId(): string | null {
        return this._serverId;
    }

    /** Optional relay capabilities advertised in WELCOME (see `RelayFeatures`); empty on older relays. */
    get features(): readonly string[] {
        return this._features;
    }

    /** True when the connected relay advertised `feature` in WELCOME. */
    supportsFeature(feature: string): boolean {
        return this._features.includes(feature);
    }

    /** Currently subscribed channels. */
    get channels(): readonly string[] {
        return this._channels;
    }

    /** The relay the connection is currently using (or last attempted). */
    get activeRelay(): string {
        return this.relayCandidates[this.activeRelayIndex]!;
    }

    /** The ordered relay candidate list tried on connect/failover. */
    get relays(): readonly string[] {
        return this.relayCandidates;
    }

    /**
     * Attach a relay directory so the connection discovers, verifies, and adopts owner-signed
     * manifests. Call BEFORE `connect()`. Accepted manifests refresh the candidate list and emit
     * `manifestApplied`; the new relays take effect on the next failover, or call `switchRelay()`.
     */
    attachRelayDirectory(directory: RelayDirectory): void {
        this.relayDirectory = directory;
    }

    /**
     * Replace the relay candidate list (e.g. after a newer manifest). Keeps the active relay if
     * still present, else resets to the top. Does not reconnect.
     */
    updateRelayCandidates(relays: string[]): void {
        if (relays.length === 0) {
            throw new Error("At least one relay URL is required.");
        }
        const active = this.activeRelay;
        this.relayCandidates = [...relays];
        const idx = this.relayCandidates.indexOf(active);
        this.activeRelayIndex = idx >= 0 ? idx : 0;
        if (idx < 0) this.notifiedRelayIndex = -1;
    }

    /**
     * Switch to a specific relay (must be in the candidate list) and reconnect immediately.
     */
    switchRelay(url: string): void {
        const idx = this.relayCandidates.indexOf(url);
        if (idx < 0) {
            throw new Error(`Relay '${url}' is not in the current candidate list.`);
        }
        this.activeRelayIndex = idx;
        this.restart();
    }

    // ── Connection lifecycle ─────────────────────────────────────────────────

    /** Open the WebSocket connection. */
    connect(): void {
        if (this.disposed) throw new Error("Connection has been disposed");
        if (this.socket) return;

        this.attemptReachedWelcome = false;
        this.attemptHandshakeError = null;
        const attemptedRelay: string = this.activeRelay;
        this.dialledRelay = attemptedRelay;
        this.heldChannels.clear();
        this.resolveActiveNamespace(attemptedRelay);
        const socket: VestaSocket = this.createSocket(attemptedRelay);
        this.socket = socket;
        let attemptError: string | null = null;

        const greet = (): void => {
            // Registering first: greet with no channels so nothing is requested before the namespace exists.
            const registerFirst: boolean = this.registerOnConnect;
            this.sequences.observe(this.lastSequences);
            const seen = this.sequences.forHello(attemptedRelay, this.lastSequences);
            this.sendRaw({
                type: "HELLO",
                clientId: this.clientId,
                channels: registerFirst ? [] : this._channels,
                ...(registerFirst ? { lastSequences: {} } : seen),
                publicKey: this.publicKey ?? null,
                ...(this.identity ? { proofSupported: true } : {}),
            });
        };

        this.socket.addEventListener("open", () => {
            if (this.retiredSockets.has(socket)) return;
            if (this.timelinesLoaded) {
                greet();
                return;
            }
            this.loadTimelines().then(
                () => {
                    if (this.socket === socket && socket.readyState === 1 /* OPEN */) greet();
                },
                (error: unknown) => {
                    attemptError = `Local store: ${error instanceof Error ? error.message : String(error)}`;
                    socket.close(1000, "Local store unavailable");
                },
            );
        });

        this.socket.addEventListener("message", (ev) => {
            if (this.retiredSockets.has(socket)) return;
            const data =
                typeof ev.data === "string" ? ev.data : ev.data?.toString?.();
            if (!data) return;

            let msg: ServerMessage;
            try {
                msg = JSON.parse(data as string) as ServerMessage;
            } catch {
                return;
            }

            this.handleMessage(msg);
        });

        this.socket.addEventListener("close", (ev) => {
            if (this.retiredSockets.has(socket)) return;
            this.copyAbort?.abort();
            this._isConnected = false;
            this.socket = null;
            const reached = this.attemptReachedWelcome;
            this.emit("disconnected", ev.reason || "Connection closed");

            if (!reached && !this.disposed) {
                this.recordAttemptFailure(
                    attemptedRelay,
                    attemptError ?? this.attemptHandshakeError ?? (ev.reason || "Connection closed before the relay accepted it"),
                );
            }

            if (this.autoReconnect && !this.disposed) {
                // If this attempt never reached WELCOME, the relay is unreachable —
                // fail over to the next candidate before retrying.
                if (!reached && this.relayCandidates.length > 1) {
                    this.activeRelayIndex =
                        (this.activeRelayIndex + 1) % this.relayCandidates.length;
                }
                this.scheduleReconnect();
            }
        });

        this.socket.addEventListener("error", (ev) => {
            // The close event will follow and handles reconnect; just remember why.
            const message: unknown = (ev as { message?: unknown } | null)?.message;
            if (typeof message === "string" && message) attemptError = message;
        });
    }

    private loadTimelines(): Promise<void> {
        const store: ClientEventStore = this.localStore!;
        this.timelinesLoading ??= (async () => {
            this.sequences.load((await store.getTimelines?.()) ?? {});
            this.sequences.observe(await store.getChannelPositions());
            this.timelinesLoaded = true;
        })().finally(() => {
            this.timelinesLoading = null;
        });
        return this.timelinesLoading;
    }

    /**
     * Close the current socket (if any) and connect again right now, walking the candidate list.
     * Resolves true once WELCOME arrives, false once a full pass (or one attempt when
     * `autoReconnect` is off) has failed. Auto-reconnect keeps retrying in the background.
     */
    reconnect(): Promise<boolean> {
        if (this.disposed) return Promise.resolve(false);
        if (this._isConnected) return Promise.resolve(true);
        const outcome = this.waitForOutcome(this.autoReconnect ? this.relayCandidates.length : 1);
        this.restart();
        return outcome;
    }

    /**
     * Move to the relay (and app namespace) the user chose. The override is applied provisionally:
     * it is only persisted once the relay is reachable and stays free of namespace errors for a
     * short probation; otherwise the previous state is restored and the reason is returned.
     * Requires an attached {@link RelayDirectory}.
     */
    async adoptRelay(override: RelayOverride): Promise<RelayAdoptResult> {
        const directory = this.relayDirectory;
        if (!directory) {
            throw new Error("No relayDirectory attached — cannot set a relay override.");
        }

        const probation: { reason: string | null } = { reason: null };
        let signalFailure: () => void = () => {};
        const failure = new Promise<void>((resolve) => {
            signalFailure = resolve;
        });
        this.probationFail = (reason: string): void => {
            if (probation.reason !== null) return;
            probation.reason = reason;
            signalFailure();
        };
        this.namespaceConfirmed = false;

        try {
            directory.setUserOverride(override, false);
            this.updateRelayCandidates(directory.resolveCandidates());
            const index: number = this.relayCandidates.indexOf(override.relay);
            this.activeRelayIndex = index >= 0 ? index : 0;
            const outcome: Promise<boolean> = this.waitForOutcome(1);
            this.restart();
            const connected: boolean = await outcome;
            const onTarget: boolean = connected && this.activeRelay === override.relay;

            let reason: string | null;
            if (onTarget) {
                if (probation.reason === null && !this.namespaceConfirmed) {
                    let timer: ReturnType<typeof setTimeout> | undefined;
                    const elapsed = new Promise<void>((resolve) => {
                        timer = setTimeout(resolve, RELAY_ADOPT_PROBATION_MS);
                    });
                    await Promise.race([failure, elapsed]);
                    if (timer) clearTimeout(timer);
                }
                if (probation.reason === null) {
                    directory.commitPendingOverride();
                    return { connected: true, failureReason: null };
                }
                reason = probation.reason;
            } else {
                reason = this.lastAttempts.get(override.relay) ?? "Could not connect";
            }

            directory.discardPendingOverride();
            this.updateRelayCandidates(directory.resolveCandidates());
            if (onTarget && !this.disposed) {
                this.activeRelayIndex = 0;
                const again: Promise<boolean> = this.waitForOutcome(
                    this.autoReconnect ? this.relayCandidates.length : 1,
                );
                this.restart();
                await again;
            }
            return { connected: false, failureReason: reason };
        } finally {
            this.probationFail = null;
        }
    }

    /** Clear the user relay override and reconnect using the freshly resolved candidates. */
    clearRelayOverride(): Promise<boolean> {
        const directory = this.relayDirectory;
        if (!directory) {
            return Promise.reject(new Error("No relayDirectory attached — cannot clear a relay override."));
        }
        directory.clearUserOverride();
        this.updateRelayCandidates(directory.resolveCandidates());
        return this.reconnect();
    }

    /**
     * Ask a reachable relay which relays host this app (federation gossip), or — with `all` —
     * which relays it knows about at all. Show-only: descriptors are signature-checked and
     * owner-matched, but never adopted automatically.
     */
    async discoverRelays(options?: { all?: boolean }): Promise<DiscoveredRelay[]> {
        const directory = this.relayDirectory;
        if (!directory) {
            throw new Error("No relayDirectory attached — pass 'appConfig' or 'relayDirectory'.");
        }
        const baseUrl: string | null = FederationClient.toFederationBaseUrl(this.activeRelay);
        if (!baseUrl) {
            throw new Error("The active relay URL cannot be used for federation discovery.");
        }
        this.federation ??= new FederationClient(directory.config);
        return options?.all
            ? this.federation.listAllRelays(baseUrl)
            : this.federation.discoverRelaysForApp(baseUrl);
    }

    /**
     * Sign and publish a new owner relay manifest steering every client of this app to `relays`
     * (in preference order). Requires the connection's `identity` to be the app owner — the key
     * matching `appConfig.ownerPublicKey`.
     */
    publishRelayManifest(relays: string[]): RelayManifest {
        const directory = this.relayDirectory;
        if (!directory) {
            throw new Error("No relayDirectory attached — pass 'appConfig' or 'relayDirectory'.");
        }
        const identity = this.identity;
        if (!identity || identity.publicKeyB64 !== directory.config.ownerPublicKey) {
            throw new Error("Only the app owner's identity can publish a relay manifest.");
        }
        if (relays.length === 0) {
            throw new Error("At least one relay URL is required.");
        }

        const appId: string = directory.config.appId;
        const manifest: RelayManifest = signManifest(
            {
                appId,
                version: (directory.currentManifest?.version ?? 0) + 1,
                issuedAt: new Date().toISOString(),
                relays: relays.map((url, priority) => ({ url, priority })),
                ownerPublicKey: "",
            },
            identity,
        );
        this.publish(createEvent(manifestChannelFor(appId), identity, RELAY_MANIFEST_EVENT_TYPE, manifest));
        return manifest;
    }

    /** Gracefully disconnect. Does not trigger auto-reconnect. */
    disconnect(): void {
        this.cancelReconnect();
        if (this.socket) {
            this.socket.close(1000, "Client disconnecting");
            this.socket = null;
        }
        this._isConnected = false;
    }

    /** Dispose the connection permanently. Cannot be reused after this. */
    dispose(): void {
        this.disposed = true;
        this.disconnect();
        this.picker?.dispose();
        this.picker = null;
        this.overlayDispose?.();
        this.overlayDispose = null;
        this.listeners.clear();
    }

    // ── Publishing ───────────────────────────────────────────────────────────

    /**
     * Publish a pre-built event to its channel.
     *
     * If connected, sends immediately and — when a `localStore` is configured —
     * caches the event on ACK.
     *
     * If disconnected and a `localStore` is configured, the event is enqueued
     * in the outbox and flushed on the next WELCOME.
     *
     * If disconnected and no `localStore` is configured, throws.
     */
    publish(event: VestaEvent): void {
        if (this._isConnected && this.socket?.readyState === 1) {
            if (this.sequences.isPrivate(event.channelId) && !this.supportsFeature(RelayFeatures.PrivatePublish)) {
                this.hold(event);
                return;
            }
            if (this.localStore) {
                this.pendingPublishes.set(event.id, event);
            }
            this.sendRaw(this.toPublish(event));
            return;
        }

        if (this.localStore) {
            void this.localStore.enqueueOutbox(event);
            return;
        }

        throw new Error(
            "Not connected and no localStore configured for offline publishing",
        );
    }

    /**
     * Accept that a channel this device knows as private is public from now on. Without this, events for it are
     * held back from every relay where the channel is not private. Sends what was held.
     */
    async allowPublicChannel(channelId: string): Promise<void> {
        this.sequences.forgetPrivate(channelId);
        this.saveTimelines();
        this.heldChannels.delete(channelId);
        if (this._isConnected) await this.flushOutbox();
    }

    private toPublish(event: VestaEvent): PublishMessage {
        const message: PublishMessage = { type: "PUBLISH", channelId: event.channelId, event };
        return this.sequences.isPrivate(event.channelId) ? { ...message, private: true } : message;
    }

    // This relay predates `PublishMessage.private`, so it would create the channel as public without a word.
    private hold(event: VestaEvent): void {
        const { channelId } = event;
        const message = notPrivateReason(channelId);
        if (!event.volatile) {
            if (!this.localStore) throw new Error(`${VestaErrorCodes.ChannelNotPrivate}: ${message}`);
            void this.localStore.enqueueOutbox(event);
        }
        this.heldChannels.add(channelId);
        this.emit("error", { type: "ERROR", code: VestaErrorCodes.ChannelNotPrivate, message, eventId: event.id, channelId });
    }

    // ── Subscriptions ────────────────────────────────────────────────────────

    /** Subscribe to a new channel (after initial connect). */
    subscribe(channelId: string, fromSequence?: number): void {
        if (!this._channels.includes(channelId)) {
            this._channels.push(channelId);
        }
        this.sendRaw({
            type: "SUBSCRIBE",
            channelId,
            fromSequence: fromSequence ?? null,
        });
    }

    /** Unsubscribe from a channel. */
    unsubscribe(channelId: string): void {
        this._channels = this._channels.filter((ch) => ch !== channelId);
        this.sendRaw({
            type: "UNSUBSCRIBE",
            channelId,
        });
    }

    /** Fetch historical events from a channel. */
    fetch(
        channelId: string,
        fromSequence: number,
        options?: { toSequence?: number; limit?: number },
    ): void {
        this.sendRaw({
            type: "FETCH",
            channelId,
            fromSequence,
            toSequence: options?.toSequence ?? null,
            limit: options?.limit ?? null,
        });
    }

    /**
     * Fetch every event of a channel from `fromSequence` (through `toSequence` when set), one FETCH page at a
     * time, and resolve with them in sequence order.
     *
     * The relay caps a page at its `Protocol:MaxFetchLimit` (default 1000), which the client cannot know, so
     * paging continues until the relay answers with an empty page. Batches are matched by channel id: do not
     * run this on a channel while another fetch or a catch-up `subscribe` for it is in flight.
     * Rejects with the relay's error (for example `ACCESS_DENIED`) or when a page does not arrive in
     * `pageTimeoutMs` (default 10 000).
     */
    async fetchAll(
        channelId: string,
        options?: { fromSequence?: number; toSequence?: number; pageSize?: number; pageTimeoutMs?: number },
    ): Promise<SequencedEvent[]> {
        const pageSize = options?.pageSize ?? 1000;
        if (pageSize < 1) throw new RangeError("pageSize must be at least 1");
        const timeoutMs = options?.pageTimeoutMs ?? 10_000;
        const toSequence = options?.toSequence;

        const fetchPage = (fromSequence: number): Promise<SequencedEvent[]> =>
            new Promise((resolve, reject) => {
                const cleanup = () => {
                    clearTimeout(timer);
                    this.off("eventsBatch", onBatch);
                    this.off("error", onError);
                };
                const onBatch = (msg: EventsBatchMessage) => {
                    if (msg.channelId !== channelId) return;
                    cleanup();
                    resolve(msg.events);
                };
                const onError = (msg: ErrorMessage) => {
                    if (msg.channelId !== channelId) return;
                    cleanup();
                    reject(new Error(`${msg.code}: ${msg.message}`));
                };
                const timer = setTimeout(() => {
                    cleanup();
                    reject(new Error(`No FETCH page for '${channelId}' from sequence ${fromSequence} within ${timeoutMs} ms.`));
                }, timeoutMs);

                this.on("eventsBatch", onBatch);
                this.on("error", onError);
                try {
                    this.fetch(channelId, fromSequence, { toSequence, limit: pageSize });
                } catch (error) {
                    cleanup();
                    reject(error);
                }
            });

        const all: SequencedEvent[] = [];
        let next = options?.fromSequence ?? 0;
        while (toSequence === undefined || next <= toSequence) {
            const events = await fetchPage(next);
            if (events.length === 0) break;
            all.push(...events);
            next = events[events.length - 1].sequence + 1;
        }
        return all;
    }

    /**
     * Fetch the channel of `backup` (every page) and resolve with the identity from the first blob that
     * decrypts under its keys, or `null` if the relay holds no backup for that (app, username, password).
     * This connection's own identity is irrelevant: a throwaway one is fine. See {@link fetchAll} for the
     * paging rules and rejections.
     */
    async restoreIdentity(backup: RelayBackup, options?: { pageTimeoutMs?: number }): Promise<VestaIdentity | null> {
        const events = await this.fetchAll(backup.channelId, { pageTimeoutMs: options?.pageTimeoutMs });
        return backup.restore(events.map((e) => e.event));
    }

    /**
     * One call for "I lost every device": derives the backup keys from (app, `username`, `password`),
     * connects to a relay with a throwaway identity, fetches the backup and resolves with the player's real
     * identity, or `null` if there is no matching backup (a wrong password is indistinguishable from an
     * unknown username). The derivation takes about a second of CPU. Rejects if no relay can be reached.
     *
     * `connection` takes the usual relay options (`appConfig`, `serverUrl`, `relays`, `createSocket`);
     * `appId` defaults to `appConfig.appId`.
     */
    static async recoverIdentity(args: {
        username: string;
        password: string;
        appId?: string;
        connection: Omit<VestaConnectionOptions, "channels" | "identity" | "clientId" | "autoReconnect">;
        backupOptions?: IdentityBackupOptions;
        connectTimeoutMs?: number;
        pageTimeoutMs?: number;
    }): Promise<VestaIdentity | null> {
        const appId = args.appId ?? args.connection.appConfig?.appId;
        if (!appId) throw new Error("recoverIdentity needs an appId or connection.appConfig.");
        const { RelayBackup: Backup } = await import("./backup.js"); // keeps Argon2 out of bundles that never recover
        const backup = await Backup.derive(appId, args.username, args.password, args.backupOptions);

        const connection = new VestaConnection({
            ...args.connection,
            channels: [],
            identity: VestaIdentity.generate(),
            autoReconnect: false,
        });
        const connectTimeoutMs = args.connectTimeoutMs ?? 15_000;
        try {
            await new Promise<void>((resolve, reject) => {
                const timer = setTimeout(() => finish(() => reject(new Error("Timed out connecting to the relay."))), connectTimeoutMs);
                const finish = (settle: () => void) => {
                    clearTimeout(timer);
                    connection.off("connected", onConnected);
                    connection.off("disconnected", onDisconnected);
                    settle();
                };
                const onConnected = () => finish(resolve);
                const onDisconnected = (reason: string) =>
                    finish(() => reject(new Error(`Could not connect to the relay: ${reason}`)));
                connection.on("connected", onConnected);
                connection.on("disconnected", onDisconnected);
                connection.connect();
            });
            return await connection.restoreIdentity(backup, { pageTimeoutMs: args.pageTimeoutMs });
        } finally {
            connection.disconnect();
        }
    }

    // ── Channel management (ACL) ─────────────────────────────────────────────

    /**
     * Create a channel with explicit visibility and initial members.
     * `private`: only the caller (admin) and listed members can read or publish.
     * `broadcast`: anyone can subscribe/fetch, only the caller and listed members can publish.
     * `encrypted` marks the channel end-to-end encrypted (requires `private`): the relay then refuses
     * any app payload that is not an encrypted envelope (`ENCRYPTION_REQUIRED`). Throws when the
     * connected relay does not advertise `RelayFeatures.EncryptedChannels`, because an older relay
     * would silently ignore the flag and store plaintext.
     * The caller is auto-subscribed.
     */
    createChannel(
        channelId: string,
        options?: { visibility?: "public" | "private" | "broadcast"; members?: string[]; encrypted?: boolean },
    ): void {
        if (options?.encrypted && !this.supportsFeature(RelayFeatures.EncryptedChannels)) {
            throw new Error(
                `The connected relay does not support encrypted channels (missing '${RelayFeatures.EncryptedChannels}' in WELCOME).`,
            );
        }
        this.sendRaw({
            type: "CREATE_CHANNEL",
            channelId,
            visibility: options?.visibility ?? "private",
            initialMembers: options?.members ?? [],
            ...(options?.encrypted ? { encrypted: true } : {}),
        });
    }

    /**
     * Grant a client access to a private or broadcast channel. Caller must be the channel admin.
     * `reader` may read a private channel but never publish.
     */
    grantAccess(
        channelId: string,
        clientId: string,
        role: "member" | "admin" | "reader" = "member",
    ): void {
        this.sendRaw({
            type: "GRANT_ACCESS",
            channelId,
            clientId,
            role,
        });
    }

    /**
     * Remove a client's access to a private or broadcast channel. Caller must be the channel admin
     * and cannot revoke itself. Idempotent. On an encrypted channel, rotate the channel key afterwards.
     * Needs a relay that advertises `RelayFeatures.EncryptedChannels` (older relays answer `UNKNOWN_MESSAGE`).
     */
    revokeAccess(channelId: string, clientId: string): void {
        this.sendRaw({
            type: "REVOKE_ACCESS",
            channelId,
            clientId,
        });
    }

    /**
     * Create an end-to-end encrypted (private) channel with this identity as admin, wait for the relay to
     * confirm it, generate the first epoch key and return the channel ready to publish. Add members with
     * `grantAccess`; they receive keys when they open the channel. Requires an identity and a relay that
     * advertises `RelayFeatures.EncryptedChannels`.
     */
    async createEncryptedChannel(
        channelId: string,
        options?: EncryptedChannelOptions & { members?: string[] },
    ): Promise<EncryptedChannel> {
        const identity = this.requireIdentity("createEncryptedChannel");
        const adminOptions: EncryptedChannelOptions = { ...options, isAdmin: true };
        await this.awaitControlAck(
            channelId,
            () => this.createChannel(channelId, { visibility: "private", members: options?.members, encrypted: true }),
            options?.createTimeoutMs ?? 10_000,
        );
        const channel = new EncryptedChannel(this, identity, channelId, adminOptions);
        try {
            await channel.createInitialKey();
            await channel.initialize();
        } catch (error) {
            channel.close();
            throw error;
        }
        return channel;
    }

    /**
     * Open an existing encrypted channel. A member passes the admin public keys it trusts; it subscribes,
     * publishes a key request if it holds no key yet, and starts decrypting once an admin answers
     * (`channel.waitForKey()`). An admin re-opening its channel sets `isAdmin` and brings the same key store.
     */
    async openEncryptedChannel(channelId: string, options: EncryptedChannelOptions): Promise<EncryptedChannel> {
        const identity = this.requireIdentity("openEncryptedChannel");
        const channel = new EncryptedChannel(this, identity, channelId, options);
        try {
            await channel.initialize();
        } catch (error) {
            channel.close();
            throw error;
        }
        return channel;
    }

    /** Send a control request and wait for the relay's nil-event-id ACK for `channelId`, or throw on an error that names it (or no channel). */
    private awaitControlAck(channelId: string, send: () => void, timeoutMs: number): Promise<void> {
        return new Promise<void>((resolve, reject) => {
            const cleanup = (): void => {
                clearTimeout(timer);
                this.off("ack", onAck);
                this.off("error", onError);
            };
            const onAck = (ack: AckMessage): void => {
                if (ack.eventId === NIL_EVENT_ID && ack.channelId === channelId) {
                    cleanup();
                    resolve();
                }
            };
            const onError = (error: ErrorMessage): void => {
                if (error.channelId == null || error.channelId === channelId) {
                    cleanup();
                    reject(new Error(`${error.code}: ${error.message}`));
                }
            };
            const timer = setTimeout(() => {
                cleanup();
                reject(new Error(`Timed out waiting for the relay to acknowledge '${channelId}'.`));
            }, timeoutMs);
            this.on("ack", onAck);
            this.on("error", onError);
            try {
                send();
            } catch (error) {
                cleanup();
                reject(error);
            }
        });
    }

    /**
     * Register an app namespace. The first slug segment of every channel ID belongs to an app.
     * When the server is configured with `Protocol:RequireAppRegistration=true`, the app must
     * be registered before publishing or subscribing on any channel in its namespace.
     * The connecting client becomes the owner.
     */
    registerApp(appId: string): void {
        this.sendRaw({
            type: "REGISTER_APP",
            appId,
        });
    }

    /**
     * Soft-delete a channel. Requires the connection's public key to be in the
     * server's `Admin:BootstrapPublicKeys` allow-list. Existing events are
     * retained for a future hard-delete sweep; further PUBLISH / SUBSCRIBE /
     * FETCH / CREATE_CHANNEL for that channel are rejected with `CHANNEL_DELETED`.
     * Idempotent: deleting an already-deleted channel succeeds.
     */
    deleteChannel(channelId: string): void {
        this.sendRaw({
            type: "DELETE_CHANNEL",
            channelId,
        });
    }

    // ── Device group convenience methods ─────────────────────────────────────

    /**
     * Create a new device group with this connection's identity as the founder.
     * Publishes a `vesta.identity.announce` event and returns the generated `groupId`.
     * Requires `identity` to be set in connection options.
     */
    createDeviceGroup(deviceName?: string): string {
        const identity = this.requireIdentity("createDeviceGroup");
        const groupId = generateGroupId();
        this.publish(buildAnnounce(identity, groupId, deviceName));
        return groupId;
    }

    /**
     * Vouch for another device as a member of the given group.
     * Publishes a `vesta.identity.link` event signed by this connection's identity.
     * Requires `identity` to be set in connection options.
     */
    linkDevice(groupId: string, targetPublicKey: Uint8Array, reason?: string): void {
        const identity = this.requireIdentity("linkDevice");
        this.publish(buildLink(identity, groupId, targetPublicKey, reason));
    }

    /**
     * Announce this connection's identity as joining an existing group.
     * Publishes a `vesta.identity.announce` event.
     * Requires `identity` to be set in connection options.
     */
    joinDeviceGroup(groupId: string, deviceName?: string): void {
        const identity = this.requireIdentity("joinDeviceGroup");
        this.publish(buildAnnounce(identity, groupId, deviceName));
    }

    /**
     * Remove a device from the group. Publishes a `vesta.identity.unlink` event.
     * Requires `identity` to be set in connection options.
     */
    unlinkDevice(groupId: string, targetPublicKey: Uint8Array, reason?: string): void {
        const identity = this.requireIdentity("unlinkDevice");
        this.publish(buildUnlink(identity, groupId, targetPublicKey, reason));
    }

    /**
     * Fetch the full history of the group's identity channel (every page, see {@link fetchAll}), replay it into
     * a `DeviceGroupProjection`, and resolve with the current membership.
     *
     * This is a one-shot convenience method for occasional inspection and does not subscribe, so the result
     * is a snapshot. For continuous tracking, subscribe to the channel directly and feed events into your own
     * `DeviceGroupProjection`. `timeoutMs` is the wait per page; a relay that does not answer rejects.
     */
    async getDeviceGroupMembers(groupId: string, timeoutMs = 10_000): Promise<DeviceGroup> {
        const projection = new DeviceGroupProjection(groupId);
        const events = await this.fetchAll(deviceGroupChannel(groupId), { pageTimeoutMs: timeoutMs });
        projection.applyBatch(events);
        return projection.state;
    }
    private requireIdentity(methodName: string): VestaIdentity {
        if (!this.identity) {
            throw new Error(
                `${methodName}() requires the VestaConnection to be constructed with an 'identity' option.`,
            );
        }
        return this.identity;
    }

    // ── Sequence tracking ────────────────────────────────────────────────────

    /** Update the last known sequence for a channel (used on reconnect for catch-up). */
    updateSequence(channelId: string, sequence: number): void {
        this.lastSequences[channelId] = sequence;
    }

    // Never backwards: volatile events have no sequence, and FETCH re-reads old ones.
    private advanceSequence(channelId: string, sequence: number): void {
        this.lastSequences[channelId] = Math.max(this.lastSequences[channelId] ?? 0, sequence);
    }

    // ── Event emitter ────────────────────────────────────────────────────────

    on<K extends EventKey>(event: K, listener: VestaConnectionEvents[K]): this {
        if (!this.listeners.has(event)) {
            this.listeners.set(event, new Set());
        }
        this.listeners
            .get(event)!
            .add(listener as (...args: unknown[]) => void);
        return this;
    }

    off<K extends EventKey>(
        event: K,
        listener: VestaConnectionEvents[K],
    ): this {
        this.listeners
            .get(event)
            ?.delete(listener as (...args: unknown[]) => void);
        return this;
    }

    // ── Internals ────────────────────────────────────────────────────────────

    private handleMessage(raw: ServerMessage): void {
        const msg: ServerMessage = this.toLocalSequences(this.mapInbound(raw));
        if (msg.type === "ACK" && typeof msg.private === "boolean") {
            this.sequences.noteVisibility(msg.channelId, msg.private);
            if (msg.private && this.heldChannels.delete(msg.channelId)) void this.flushOutbox();
        }
        this.saveTimelines();
        if (this.handleCopyReply(msg)) return;
        switch (msg.type) {
            case "CHALLENGE":
                // Prove we hold the key behind the announced clientId; WELCOME follows on success.
                if (this.identity) {
                    this.sendRaw({
                        type: "PROVE",
                        signature: signHelloProof(msg.nonce, this.clientId, this.identity.privateKey),
                    });
                }
                break;

            case "WELCOME": {
                const wasReconnect = this.hasReachedWelcomeOnce;
                const registerFirst: boolean = this.registerOnConnect;
                const requested: string[] = this._channels;
                this.sequences.enter(this.dialledRelay, msg.epoch, requested, msg.latestSequences, msg.privateChannels);
                this.saveTimelines();
                this.namespaceConfirmed =
                    !registerFirst &&
                    msg.channels.length > 0 &&
                    msg.channels.some((c: string) => requested.includes(c));
                this._isConnected = true;
                this._serverId = msg.serverId;
                this._features = msg.features ? [...msg.features] : [];
                if (!registerFirst) this._channels = [...msg.channels];
                this.pickerShown = false;
                this.reconnectAttempt = 0;
                this.attemptReachedWelcome = true;
                this.hasReachedWelcomeOnce = true;
                this.consecutiveFailures = 0;
                this.exhaustionRaised = false;
                this.lastAttempts.clear();
                if (this.activeRelayIndex !== this.notifiedRelayIndex) {
                    this.notifiedRelayIndex = this.activeRelayIndex;
                    this.emit("relaySwitched", this.activeRelay);
                }
                this.emit("connected", msg);
                if (wasReconnect) {
                    this.emit("reconnected", msg);
                }
                if (registerFirst) {
                    void this.registerThenSubscribe();
                    void this.refreshPeerCache(this.activeRelay);
                    break;
                }
                if (
                    this.relayDirectory &&
                    !this._channels.includes(this.relayDirectory.manifestChannel)
                ) {
                    this.subscribe(this.relayDirectory.manifestChannel, 0);
                }
                if (this.localStore) {
                    void this.flushOutbox().then(() => this.copyHistory());
                }
                void this.refreshPeerCache(this.activeRelay);
                break;
            }

            case "EVENT":
                this.advanceSequence(msg.channelId, msg.sequence);
                if (this.localStore) {
                    void this.localStore.storeEvent({
                        event: msg.event,
                        sequence: msg.sequence,
                        receivedAt: msg.receivedAt,
                    });
                }
                this.maybeApplyManifestEvent(msg.channelId, msg.event);
                this.emit("event", msg);
                break;

            case "EVENTS_BATCH":
                if (msg.events.length > 0) {
                    const lastSeq = msg.events[msg.events.length - 1].sequence;
                    this.advanceSequence(msg.channelId, lastSeq);
                }
                if (this.localStore && msg.events.length > 0) {
                    void this.localStore.storeEvents(msg.events);
                }
                if (this.relayDirectory && msg.channelId === this.relayDirectory.manifestChannel) {
                    for (const se of msg.events) {
                        this.maybeApplyManifestEvent(msg.channelId, se.event);
                    }
                }
                this.emit("eventsBatch", msg);
                break;

            case "ACK":
                if (msg.eventId === NIL_EVENT_ID) {
                    // Control ACK (REGISTER_APP, CREATE_CHANNEL, GRANT_ACCESS, DELETE_CHANNEL): no event, no sequence.
                    // The internal register-first handshake consumes its own; everything else is the app's to see.
                    if (this.registration) this.registration.resolve();
                    else this.emit("ack", msg);
                    break;
                }
                this.advanceSequence(msg.channelId, msg.sequence);
                if (this.localStore) {
                    void this.cacheEventOnAck(msg);
                }
                this.emit("ack", msg);
                break;

            case "ERROR":
                if (!this.attemptReachedWelcome) this.attemptHandshakeError = `${msg.code}: ${msg.message}`;
                if (this.registration) {
                    if (msg.code === "DUPLICATE_APP") this.registration.resolve();
                    else this.registration.reject(new Error(`${msg.code}: ${msg.message}`));
                    break;
                }
                if (this.probationFail && NAMESPACE_ERROR_CODES.has(msg.code)) {
                    this.probationFail(`${msg.code}: ${msg.message}`);
                }
                this.emit("error", msg);
                this.handlePossibleLimit(msg);
                break;
        }
    }

    /** Decide which app namespace (if any) applies to `candidate`, from the active override. */
    private resolveActiveNamespace(candidate: string): void {
        const localAppId: string | undefined = this.relayDirectory?.config.appId;
        const active: RelayOverride | null | undefined = this.relayDirectory?.activeOverride;
        const applies: boolean = !!active && active.relay === candidate;
        const ns: string | null | undefined = applies ? active?.appId : null;
        this.remoteAppId = !ns || ns === localAppId ? null : ns;
        this.registerOnConnect = applies && active?.registerApp === true;
    }

    /** After a register-first handshake: claim the namespace, then subscribe and flush as usual. */
    private async registerThenSubscribe(): Promise<void> {
        const appId: string | undefined = this.remoteAppId ?? this.relayDirectory?.config.appId;
        try {
            if (!appId) throw new Error("No app id to register");
            await new Promise<void>((resolve, reject) => {
                this.registration = { resolve, reject };
                this.sendRaw({ type: "REGISTER_APP", appId });
            });
        } catch (error) {
            const reason: string = error instanceof Error ? error.message : String(error);
            this.registration = null;
            if (this.probationFail) this.probationFail(reason);
            else this.emit("error", { type: "ERROR", code: "REGISTER_APP_FAILED", message: reason });
            return;
        }
        this.registration = null;
        try {
            for (const channelId of this._channels) {
                const last: number = this.lastSequences[channelId] ?? 0;
                this.sendRaw({ type: "SUBSCRIBE", channelId, fromSequence: last + 1 });
            }
            if (
                this.relayDirectory &&
                !this._channels.includes(this.relayDirectory.manifestChannel)
            ) {
                this.sendRaw({
                    type: "SUBSCRIBE",
                    channelId: this.relayDirectory.manifestChannel,
                    fromSequence: 0,
                });
            }
            this.namespaceConfirmed = true;
            if (this.localStore) await this.flushOutbox();
            void this.copyHistory();
        } catch {
            // Socket dropped mid-setup; the next connect repeats the handshake.
        }
    }

    private saveTimelines(): void {
        for (const [channelId, segments] of this.sequences.takeChanges()) {
            void this.localStore?.saveTimeline?.(channelId, segments);
        }
    }

    private toRelaySequences(msg: ClientMessage): ClientMessage {
        const { sequences } = this;
        switch (msg.type) {
            case "SUBSCRIBE":
                return msg.fromSequence == null
                    ? msg
                    : { ...msg, fromSequence: sequences.toRelayFrom(msg.channelId, msg.fromSequence) };
            case "FETCH":
                return {
                    ...msg,
                    fromSequence: sequences.toRelayFrom(msg.channelId, msg.fromSequence),
                    toSequence: msg.toSequence == null ? msg.toSequence : sequences.toRelayThrough(msg.channelId, msg.toSequence),
                };
            default:
                return msg;
        }
    }

    private toLocalSequences(msg: ServerMessage): ServerMessage {
        const { sequences } = this;
        switch (msg.type) {
            case "EVENT":
            case "ACK":
                return { ...msg, sequence: sequences.toLocal(msg.channelId, msg.sequence) };
            case "EVENTS_BATCH":
                return {
                    ...msg,
                    events: msg.events.map((se) => ({ ...se, sequence: sequences.toLocal(msg.channelId, se.sequence) })),
                };
            default:
                return msg;
        }
    }

    private mapOutbound(msg: ClientMessage): ClientMessage {
        const remote: string | null = this.remoteAppId;
        const local: string | undefined = this.relayDirectory?.config.appId;
        if (!remote || !local) return msg;
        const map = (channelId: string): string => remapChannel(channelId, local, remote);
        switch (msg.type) {
            case "HELLO": {
                const mapped: ClientMessage = {
                    ...msg,
                    channels: msg.channels.map(map),
                    lastSequences: mapKeys(msg.lastSequences, map),
                };
                if (msg.positions) {
                    mapped.positions = Object.fromEntries(
                        Object.entries(msg.positions).map(([epoch, seen]) => [epoch, mapKeys(seen, map)]),
                    );
                }
                return mapped;
            }
            case "PUBLISH": {
                const channelId: string = map(msg.channelId);
                if (channelId === msg.event.channelId) return { ...msg, channelId };
                const event: VestaEvent = { ...msg.event, channelId };
                delete event.signature;
                if (this.identity) signEvent(event, this.identity.privateKey);
                return { ...msg, channelId, event };
            }
            case "SUBSCRIBE":
            case "UNSUBSCRIBE":
            case "FETCH":
            case "CREATE_CHANNEL":
            case "GRANT_ACCESS":
            case "REVOKE_ACCESS":
            case "DELETE_CHANNEL":
                return { ...msg, channelId: map(msg.channelId) };
            default:
                return msg;
        }
    }

    private mapInbound(msg: ServerMessage): ServerMessage {
        const remote: string | null = this.remoteAppId;
        const local: string | undefined = this.relayDirectory?.config.appId;
        if (!remote || !local) return msg;
        const map = (channelId: string): string => remapChannel(channelId, remote, local);
        switch (msg.type) {
            case "WELCOME":
                return {
                    ...msg,
                    channels: msg.channels.map(map),
                    latestSequences: msg.latestSequences ? mapKeys(msg.latestSequences, map) : msg.latestSequences,
                    privateChannels: msg.privateChannels?.map(map),
                };
            case "EVENT":
                return {
                    ...msg,
                    channelId: map(msg.channelId),
                    event: { ...msg.event, channelId: map(msg.event.channelId) },
                };
            case "EVENTS_BATCH":
                return {
                    ...msg,
                    channelId: map(msg.channelId),
                    events: msg.events.map((se) => ({
                        ...se,
                        event: { ...se.event, channelId: map(se.event.channelId) },
                    })),
                };
            case "ACK":
                return { ...msg, channelId: map(msg.channelId) };
            case "ERROR":
                return msg.channelId ? { ...msg, channelId: map(msg.channelId) } : msg;
            default:
                return msg;
        }
    }

    private maybeApplyManifestEvent(channelId: string, event: VestaEvent): void {
        const directory = this.relayDirectory;
        if (!directory || channelId !== directory.manifestChannel) return;
        if (event.eventType !== RELAY_MANIFEST_EVENT_TYPE) return;

        const manifest = event.payload as RelayManifest;
        if (!directory.tryApplyManifest(manifest)) return;

        this.updateRelayCandidates(directory.resolveCandidates());
        this.emit("manifestApplied", manifest);
    }

    private async cacheEventOnAck(ack: AckMessage): Promise<void> {
        if (!this.localStore) return;
        const evt = this.pendingPublishes.get(ack.eventId);
        if (evt) {
            this.pendingPublishes.delete(ack.eventId);
            const sequenced: SequencedEvent = { event: evt, sequence: ack.sequence, receivedAt: new Date().toISOString() };
            await (this.localStore.storeOwnEvent?.(sequenced) ?? this.localStore.storeEvent(sequenced));
        }
        await this.localStore.markOutboxConfirmed(ack.eventId);
    }

    private handlePossibleLimit(msg: ErrorMessage): void {
        const classification = classifyErrorCode(msg.code);
        if (classification.isLimit) {
            this.emit("limited", {
                code: msg.code,
                message: msg.message,
                channelId: msg.channelId,
                eventId: msg.eventId,
                isTransient: classification.isTransient,
            });
        }
        if (msg.code === VestaErrorCodes.ChannelNotPrivate && msg.eventId && this.localStore) {
            // Not lost: wait in the outbox until the channel is private here.
            const held = this.pendingPublishes.get(msg.eventId);
            this.pendingPublishes.delete(msg.eventId);
            if (held && !held.volatile) {
                void this.localStore.enqueueOutbox(held);
                this.heldChannels.add(held.channelId);
            }
        }
        if (classification.isEventFatal && msg.eventId && this.localStore) {
            this.pendingPublishes.delete(msg.eventId);
            void this.localStore.markOutboxRejected(msg.eventId, msg.code);
        }
    }

    private async flushOutbox(): Promise<void> {
        if (!this.localStore) return;
        const pending = await this.localStore.getPendingOutbox();
        for (const entry of pending) {
            const { channelId } = entry.event;
            const checked = this.supportsFeature(RelayFeatures.PrivatePublish) && this.sequences.mayBePrivateHere(channelId);
            if (this.sequences.isPrivate(channelId) && !checked) {
                // One notice per channel and connection, so the app learns that the channel must be re-created.
                if (!this.heldChannels.has(channelId)) {
                    this.heldChannels.add(channelId);
                    this.emit("error", {
                        type: "ERROR",
                        code: VestaErrorCodes.ChannelNotPrivate,
                        message: notPrivateReason(channelId),
                        channelId,
                    });
                }
                continue;
            }

            this.pendingPublishes.set(entry.event.id, entry.event);
            try {
                this.sendRaw(this.toPublish(entry.event));
                if (entry.event.volatile) {
                    // Relayed, never stored, never ACKed: there is nothing to wait for.
                    this.pendingPublishes.delete(entry.event.id);
                    await this.localStore.markOutboxConfirmed(entry.event.id);
                } else {
                    await this.localStore.markOutboxSent(entry.event.id);
                }
            } catch {
                // Socket dropped mid-flush. The remaining entries stay in the
                // outbox and will be picked up on the next WELCOME.
                this.pendingPublishes.delete(entry.event.id);
                return;
            }
        }
    }

    /**
     * Re-publish this device's own events that came from other relays (`VestaAppConfig.historyCopy`). Progress is
     * saved per event, and appends are idempotent on event id, so an interrupted copy continues on the next connect.
     */
    private async copyHistory(): Promise<void> {
        const config: VestaAppConfig | undefined = this.relayDirectory?.config;
        const store = this.localStore;
        if (config?.historyCopy !== "ownEvents" || !store?.getOwnEvents) return;
        if (!this._isConnected || !this.supportsFeature(RelayFeatures.HistoryCopy)) return;

        const abort = new AbortController();
        this.copyAbort = abort;
        const epoch: string = this.sequences.currentEpoch;
        try {
            for (const channelId of [...this._channels]) {
                await this.copyChannel(channelId, epoch, store.getOwnEvents.bind(store), abort.signal, config);
            }
        } catch {
            // Connection or store went away: the next connect resumes from the saved position.
        }
    }

    private async copyChannel(
        channelId: string,
        epoch: string,
        getOwnEvents: NonNullable<ClientEventStore["getOwnEvents"]>,
        signal: AbortSignal,
        config: VestaAppConfig,
    ): Promise<void> {
        let refused = 0;
        for (const { after, through } of this.sequences.copyRanges(channelId, epoch)) {
            let cursor = after;
            for (;;) {
                const page = await getOwnEvents(channelId, cursor, through);
                if (page.length === 0) break;
                for (const { event, sequence } of page) {
                    cursor = sequence;
                    if (event.clientId === this.clientId && config.historyCopyFilter?.(event) !== false) {
                        const refusal = await this.copyEvent(event, signal);

                        // QUOTA_EXCEEDED can mean this one event is too big, or that nothing fits any more.
                        // Anything else is about the channel or the app, so trying further events is pointless.
                        if (refusal && (refusal.code !== "QUOTA_EXCEEDED" || ++refused >= MAX_REFUSED_COPIES)) return;
                        if (refusal) continue;
                        refused = 0;
                    }
                    if (refused > 0) continue;
                    this.sequences.markCopied(channelId, epoch, sequence);
                    this.saveTimelines();
                }
            }
            if (refused > 0) return;
            this.sequences.markCopied(channelId, epoch, through);
            this.saveTimelines();
        }
    }

    /** Resolves with null once the relay has the event, or with the error if it will never take it. */
    private async copyEvent(event: VestaEvent, signal: AbortSignal): Promise<ErrorMessage | null> {
        // Sent without `replace`: it would remove a newer event of this type published here already.
        const { replace: _replace, metadata: _metadata, volatile: _volatile, ...plain } = event;
        let retryMs: number = historyCopyTiming.retryMs;
        for (;;) {
            const error = await abortable<ErrorMessage | null>(signal, historyCopyTiming.replyTimeoutMs, (resolve) => {
                this.copyInFlight = { event, reply: resolve };
                this.sendRaw(this.toPublish(plain));
            }).finally(() => {
                if (this.copyInFlight?.event === event) this.copyInFlight = null;
            });
            if (error && (error.code === VestaErrorCodes.ChannelNotPrivate || !classifyErrorCode(error.code).isTransient)) {
                return error;
            }


            await pause(signal, error ? retryMs : historyCopyTiming.intervalMs);
            if (!error) return null;
            retryMs = Math.min(retryMs * 2, historyCopyTiming.maxRetryMs);
        }
    }

    /** Replies to copied events are the SDK's own business: the app never published them now. */
    private handleCopyReply(msg: ServerMessage): boolean {
        const copy = this.copyInFlight;
        if (!copy || (msg.type !== "ACK" && msg.type !== "ERROR") || msg.eventId !== copy.event.id) return false;
        if (msg.type === "ERROR") {
            copy.reply(msg);
            return true;
        }
        // Already stored under its original sequence; this records the position on the new relay.
        this.advanceSequence(msg.channelId, msg.sequence);
        void this.localStore?.storeEvent({ event: copy.event, sequence: msg.sequence, receivedAt: new Date().toISOString() });
        copy.reply(null);
        return true;
    }

    private sendRaw(msg: ClientMessage): void {
        if (!this.socket || this.socket.readyState !== 1 /* OPEN */) {
            throw new Error("Not connected");
        }
        this.socket.send(JSON.stringify(this.mapOutbound(this.toRelaySequences(msg))));
    }

    private emit<K extends EventKey>(
        event: K,
        ...args: Parameters<VestaConnectionEvents[K]>
    ): void {
        const set = this.listeners.get(event);
        if (!set) return;
        for (const fn of set) {
            try {
                fn(...args);
            } catch {
                // Listener errors should not break the connection
            }
        }
    }

    private restart(): void {
        this.cancelReconnect();
        this.copyAbort?.abort();
        if (this.socket) {
            this.retiredSockets.add(this.socket);
            this.socket.close(1000, "Reconnecting");
            this.socket = null;
        }
        this._isConnected = false;
        this.connect();
    }

    private waitForOutcome(maxFailures: number): Promise<boolean> {
        return new Promise<boolean>((resolve) => {
            let failures = 0;
            const finish = (ok: boolean): void => {
                this.off("connected", onConnected);
                this.off("relayAttemptFailed", onFailed);
                resolve(ok);
            };
            const onConnected = (): void => finish(true);
            const onFailed = (): void => {
                failures++;
                if (failures >= maxFailures) finish(false);
            };
            this.on("connected", onConnected);
            this.on("relayAttemptFailed", onFailed);
        });
    }

    private recordAttemptFailure(relay: string, reason: string): void {
        this.lastAttempts.set(relay, reason);
        this.consecutiveFailures++;
        this.emit("relayAttemptFailed", { relay, reason });

        const threshold: number = this.relayExhaustionPasses * this.relayCandidates.length;
        if (this.autoReconnect && !this.exhaustionRaised && this.consecutiveFailures >= threshold) {
            this.exhaustionRaised = true;
            const attempts: RelayAttempt[] = this.relayCandidates
                .filter((url) => this.lastAttempts.has(url))
                .map((url) => ({ relay: url, reason: this.lastAttempts.get(url)! }));
            const info: RelaysExhaustedInfo = {
                attempts,
                passes: Math.floor(this.consecutiveFailures / this.relayCandidates.length),
            };
            this.emit("relaysExhausted", info);
            void this.maybeShowPicker(info);
        }
    }

    /** Prompt the user (once per outage) to pick another relay, using the platform's built-in picker. */
    private async maybeShowPicker(info: RelaysExhaustedInfo): Promise<void> {
        if (!relayPickerEnabled || this.disposed || this.pickerShown) return;
        const directory: RelayDirectory | undefined = this.relayDirectory;
        if (!directory) return;
        this.pickerShown = true;
        try {
            if (relayPickerFactory) {
                this.picker ??= relayPickerFactory(this, directory.config);
                await this.picker.show(info);
                return;
            }
            if (!this.overlayDispose) {
                const session = new RelayRecoverySession(this);
                const dispose: (() => void) | null = mountRelayPickerOverlay(session);
                if (!dispose) {
                    session.dispose();
                    return;
                }
                this.overlayDispose = (): void => {
                    dispose();
                    session.dispose();
                };
                session.reportExhausted(info);
            }
        } catch {
            // A picker failure must never disturb reconnecting.
        }
    }

    // Best-effort: remember verified federation peers so recovery has hints if every known relay dies.
    private async refreshPeerCache(relay: string): Promise<void> {
        const directory = this.relayDirectory;
        const cache = directory?.peerCache;
        if (!directory || !cache) return;
        const baseUrl: string | null = FederationClient.toFederationBaseUrl(relay);
        if (!baseUrl) return;
        try {
            this.federation ??= new FederationClient(directory.config);
            const peers = await this.federation.listAllRelays(baseUrl);
            if (peers.length > 0) cache.save(peers);
        } catch {
            // Cache refresh must never disturb a healthy connection.
        }
    }

    private scheduleReconnect(): void {
        this.cancelReconnect();
        this.reconnectAttempt++;
        const delay = Math.min(
            this.initialReconnectDelay * 2 ** (this.reconnectAttempt - 1),
            this.maxReconnectDelay,
        );
        this.emit("reconnecting", this.reconnectAttempt);
        this.reconnectTimer = setTimeout(() => this.connect(), delay);
    }

    private cancelReconnect(): void {
        if (this.reconnectTimer) {
            clearTimeout(this.reconnectTimer);
            this.reconnectTimer = null;
        }
    }
}
