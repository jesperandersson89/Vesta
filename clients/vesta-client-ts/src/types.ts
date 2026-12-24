/**
 * Vesta Protocol: TypeScript type definitions
 *
 * Mirrors VestaCore.Protocol and VestaCore.Events from the C# implementation.
 */

// Events

/** A client-authored immutable event. */
export interface VestaEvent {
    id: string;
    channelId: string;
    timestamp: string;
    clientId: string;
    eventType: string;
    payload: unknown;
    parentId?: string | null;
    signature?: string | null;
    /** Transport hint: don't store in the DB, just relay to current subscribers. */
    volatile?: boolean | null;
    replace?: boolean;
    metadata?: Record<string, unknown> | null;
}

/**
 * A VestaEvent wrapped with its position in the channel. `VestaConnection` hands out local sequences: one
 * continuous numbering that carries on across relays (equal to the relay's own while there has been only one).
 */
export interface SequencedEvent {
    event: VestaEvent;
    sequence: number;
    receivedAt: string;
}

// Protocol messages

/** Client to server: Initial handshake. */
export interface HelloMessage {
    type: "HELLO";
    protocolVersion: number;
    /** Name and version of the client software, for the operator's logs and statistics only. */
    client?: string;
    clientId: string;
    channels: string[];
    lastSequences: Record<string, number>;
    /**
     * Last-seen sequence per channel, per relay epoch. The client does not know which numbering it will meet
     * before WELCOME, so it offers what it has; the relay picks its own epoch or falls back to `lastSequences`.
     */
    positions?: Record<string, Record<string, number>>;
    publicKey?: string | null;
    /** Advertises that the client can answer a CHALLENGE with a PROVE; relays only challenge clients that set it. */
    proofSupported?: boolean;
    /**
     * The app this client is. A relay that hosts a different app under that id, or requires registration and does
     * not know it, answers with an error and closes the connection before WELCOME.
     */
    app?: AppClaim;
}

/** Which app a client says it is. */
export interface AppClaim {
    /** The app namespace the client uses on this relay. */
    id: string;
    /** See `computeAppFingerprint`. */
    fingerprint: string;
}

/** Client to server: Signature over the relay's CHALLENGE nonce, proving the client holds its key. */
export interface ProveMessage {
    type: "PROVE";
    /** base64url Ed25519 signature over `buildHelloProofInput(nonce, clientId)`. */
    signature: string;
}

/** Server to client: Nonce the client must sign (and return as PROVE) before WELCOME. */
export interface ChallengeMessage {
    type: "CHALLENGE";
    nonce: string;
}

/** Client to server: Publish an event. */
export interface PublishMessage {
    type: "PUBLISH";
    channelId: string;
    event: VestaEvent;
    /**
     * Set when the client knows the channel as private: the relay must then refuse the event with
     * `CHANNEL_NOT_PRIVATE` unless the channel is private here, instead of creating it as public.
     */
    private?: boolean;
}

/** Client to server: Subscribe to a channel. */
export interface SubscribeMessage {
    type: "SUBSCRIBE";
    channelId: string;
    fromSequence?: number | null;
}

/** Client to server: Unsubscribe from a channel. */
export interface UnsubscribeMessage {
    type: "UNSUBSCRIBE";
    channelId: string;
}

/** Client to server: Fetch historical events. */
export interface FetchMessage {
    type: "FETCH";
    channelId: string;
    fromSequence: number;
    toSequence?: number | null;
    limit?: number | null;
}

/**
 * Client to server: Create a channel with explicit visibility and initial members.
 * `encrypted` marks the channel end-to-end encrypted (must be `private`): the relay then requires
 * every non-`vesta.*` payload to be an encrypted envelope and never holds a key. Only send it to a
 * relay that advertises `RelayFeatures.EncryptedChannels` in WELCOME.
 */
export interface CreateChannelMessage {
    type: "CREATE_CHANNEL";
    channelId: string;
    visibility: "public" | "private" | "broadcast";
    initialMembers: string[];
    encrypted?: boolean | null;
}

/** Client to server: Grant access to a private channel (admin only). */
export interface GrantAccessMessage {
    type: "GRANT_ACCESS";
    channelId: string;
    clientId: string;
    role: "member" | "admin" | "reader";
}

/**
 * Client to server: Remove a client's access entry from a private or broadcast channel (admin only).
 * Idempotent; an admin cannot revoke itself. Needs a relay with `RelayFeatures.EncryptedChannels`.
 */
export interface RevokeAccessMessage {
    type: "REVOKE_ACCESS";
    channelId: string;
    clientId: string;
}

/** Client to server: Register an app namespace. The connecting client becomes the owner. */
export interface RegisterAppMessage {
    type: "REGISTER_APP";
    appId: string;
    /** Which app to host; the relay derives it from `appId` and the connecting client when absent. */
    fingerprint?: string;
}

/**
 * Client to server: Soft-delete a channel. Server admin only: the connection's
 * public key must be in the server's `Admin:BootstrapPublicKeys` allow-list.
 * Existing events are retained for a future hard-delete sweep; further
 * PUBLISH / SUBSCRIBE / FETCH / CREATE_CHANNEL for that channel are rejected
 * with `CHANNEL_DELETED`.
 */
export interface DeleteChannelMessage {
    type: "DELETE_CHANNEL";
    channelId: string;
}

/**
 * Server to client: Handshake confirmation. `features` names optional relay capabilities (see
 * `RelayFeatures`).
 */
export interface WelcomeMessage {
    type: "WELCOME";
    serverId: string;
    channels: string[];
    protocolVersion: number;
    features: string[];
    /** Identifies the sequence numbering of this relay's database. */
    epoch: string;
    /** The last sequence assigned in each channel subscribed by the HELLO. */
    latestSequences: Record<string, number>;
    /** Which of `channels` are private here. */
    privateChannels: string[];
}

/** Names of optional relay capabilities advertised in `WelcomeMessage.features`. */
export const RelayFeatures = {
    /**
     * The relay understands `CreateChannelMessage.encrypted`, enforces the encrypted envelope on
     * encrypted channels and supports `REVOKE_ACCESS`. Never create an encrypted channel on a relay
     * that does not advertise this: it would ignore the flag and store plaintext.
     */
    EncryptedChannels: "encrypted-channels",
    /** The operator accepts clients re-publishing their own older events after a move from another relay. */
    HistoryCopy: "history-copy",
} as const;

/** Server to client: A single real-time event. */
export interface EventMessage {
    type: "EVENT";
    channelId: string;
    event: VestaEvent;
    sequence: number;
    receivedAt: string;
}

/** Server to client: A batch of sequenced events (catch-up or fetch response). */
export interface EventsBatchMessage {
    type: "EVENTS_BATCH";
    channelId: string;
    events: SequencedEvent[];
}

/** Server to client: Acknowledgement that a publish was accepted. */
export interface AckMessage {
    type: "ACK";
    channelId: string;
    eventId: string;
    sequence: number;
    /** Whether the channel is private here; sent for CREATE_CHANNEL and the first publish WELCOME did not cover. */
    private?: boolean | null;
}

/** Server to client: Error response. */
export interface ErrorMessage {
    type: "ERROR";
    code: string;
    message: string;
    /** The event the error applied to, when the relay correlated it (e.g. publish rejections). */
    eventId?: string;
    /** The channel the failed request targeted, when the relay stamped it. */
    channelId?: string;
}

/** Union of all client-to-server messages. */
export type ClientMessage =
    | HelloMessage
    | PublishMessage
    | SubscribeMessage
    | UnsubscribeMessage
    | FetchMessage
    | CreateChannelMessage
    | GrantAccessMessage
    | RevokeAccessMessage
    | RegisterAppMessage
    | DeleteChannelMessage
    | ProveMessage;

/** Union of all server-to-client messages. */
export type ServerMessage =
    | ChallengeMessage
    | WelcomeMessage
    | EventMessage
    | EventsBatchMessage
    | AckMessage
    | ErrorMessage;
