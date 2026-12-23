// A scripted relay with its own numbering, shared by the relay-move and history-copy tests.

import { VestaConnection } from "../dist/index.js";

export const CHANNEL = "move/log";

// The fake relay only ever defers with setImmediate, so draining that queue settles everything.
export async function settle() {
    for (let i = 0; i < 20; i++) await new Promise((resolve) => setImmediate(resolve));
}

/** Numbers and catches up like the real relay (ProtocolHandler.CompleteHelloAsync). */
export class NumberingRelay {
    constructor(epoch, { features = ["history-copy", "private-publish"], privateChannels = [], refuse = () => null } = {}) {
        this.epoch = epoch;
        this.features = features;
        this.privateChannels = privateChannels;
        this.refuse = refuse;
        this.log = [];
    }

    get ids() {
        return this.log.map((e) => e.event.id);
    }

    append(event) {
        const sequenced = { event, sequence: this.log.length + 1, receivedAt: "2026-01-01T00:00:00Z" };
        this.log.push(sequenced);
        return sequenced;
    }

    appendMany(prefix, count) {
        for (let i = 1; i <= count; i++) this.append(makeEvent(prefix + i));
    }

    connect() {
        const listeners = {};
        const reply = (msg) => setImmediate(() => listeners.message?.({ data: JSON.stringify(msg) }));
        const catchUp = (from) => {
            const events = this.log.slice(Math.max(from, 1) - 1);
            if (events.length > 0) reply({ type: "EVENTS_BATCH", channelId: CHANNEL, events });
        };
        const socket = {
            readyState: 0,
            addEventListener: (name, listener) => (listeners[name] = listener),
            close: () => (socket.readyState = 3),
            send: (data) => {
                const msg = JSON.parse(data);
                if (msg.type === "HELLO") {
                    reply({
                        type: "WELCOME",
                        serverId: "fake",
                        channels: msg.channels,
                        epoch: this.epoch,
                        features: this.features,
                        privateChannels: this.privateChannels,
                        latestSequences: { [CHANNEL]: this.log.length },
                    });
                    const seen = msg.positions?.[this.epoch]?.[CHANNEL] ?? msg.lastSequences[CHANNEL];
                    catchUp(seen > this.log.length ? 1 : seen + 1);
                } else if (msg.type === "CREATE_CHANNEL") {
                    this.privateChannels = [CHANNEL];
                    const eventId = "00000000-0000-0000-0000-000000000000";
                    reply({ type: "ACK", channelId: CHANNEL, eventId, sequence: 0, private: true });
                } else if (msg.type === "PUBLISH") {
                    const isPrivate = this.privateChannels.includes(CHANNEL);
                    const refused = msg.private && !isPrivate && this.features.includes("private-publish");
                    const code = refused ? "CHANNEL_NOT_PRIVATE" : this.refuse(msg.event);
                    if (code) {
                        reply({ type: "ERROR", code, message: code, eventId: msg.event.id, channelId: CHANNEL });
                        return;
                    }
                    const { sequence } = this.append(msg.event);
                    reply({ type: "ACK", channelId: CHANNEL, eventId: msg.event.id, sequence, private: isPrivate });
                } else if (msg.type === "SUBSCRIBE" && msg.fromSequence != null) {
                    catchUp(msg.fromSequence);
                }
            },
        };
        setImmediate(() => {
            socket.readyState = 1;
            listeners.open?.();
        });
        return socket;
    }
}

export function makeEvent(name, fields = {}) {
    return {
        id: name,
        channelId: CHANNEL,
        timestamp: "2026-01-01T00:00:00.000Z",
        clientId: "app",
        eventType: "test.evt",
        payload: {},
        ...fields,
    };
}

export function open(relays, store, options = {}) {
    const received = [];
    const conn = new VestaConnection({
        relays: Object.keys(relays),
        clientId: "app",
        channels: [CHANNEL],
        autoReconnect: false,
        localStore: store,
        createSocket: (url) => relays[url].connect(),
        ...options,
    });
    conn.on("event", (m) => received.push(m.event.id));
    conn.on("eventsBatch", (m) => received.push(...m.events.map((e) => e.event.id)));
    conn.connect();
    return { conn, received };
}
