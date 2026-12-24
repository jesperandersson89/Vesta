// A client only joins relays that host its app, and nothing written meanwhile is lost.
// Mirrors tests/VestaClient.Tests/AppClaimMoveTests.cs.

import { test } from "node:test";
import assert from "node:assert/strict";

import { InMemoryClientEventStore, VestaIdentity } from "../dist/index.js";
import { CHANNEL, makeEvent, NumberingRelay, open, settle } from "./numbering-relay.mjs";

const owner = VestaIdentity.fromPrivateKey(new Uint8Array(32));
const appConfig = (fields = {}) => ({ appId: "todo", ownerPublicKey: owner.publicKeyB64, defaultRelays: ["ws://one"], ...fields });

/** Records what the client sends, and refuses every HELLO like a relay with a namesake when `refusal` is set. */
function tap(relay, refusal) {
    const sent = [];
    const connect = () => {
        const socket = relay.connect();
        const { send, addEventListener } = socket;
        const listeners = {};
        socket.addEventListener = (name, listener) => {
            listeners[name] = listener;
            addEventListener(name, listener);
        };
        socket.send = (data) => {
            const msg = JSON.parse(data);
            sent.push(msg);
            if (msg.type !== "HELLO" || !refusal) return send(data);
            setImmediate(() => {
                listeners.message({ data: JSON.stringify({ type: "ERROR", code: refusal, message: "not here" }) });
                socket.readyState = 3;
                listeners.close({ reason: "App not accepted" });
            });
        };
        return socket;
    };
    return { sent, connect };
}

test("HELLO and REGISTER_APP name the app by its fingerprint", async () => {
    for (const [fields, fingerprint] of [
        [{}, "ocY-ai3Vs0FkgrL_yxRv8q"], // the vector every SDK checks
        [{ fingerprint: "fingerprint-of-old-key" }, "fingerprint-of-old-key"],
    ]) {
        const relay = tap(new NumberingRelay("e1"));
        const { conn } = open({ "ws://one": relay }, new InMemoryClientEventStore(), { appConfig: appConfig(fields) });
        await settle();
        conn.registerApp("todo");
        conn.registerApp("another-app");

        assert.deepEqual(relay.sent[0].app, { id: "todo", fingerprint });
        const registrations = relay.sent.filter((m) => m.type === "REGISTER_APP");
        assert.deepEqual(registrations, [
            { type: "REGISTER_APP", appId: "todo", fingerprint },
            { type: "REGISTER_APP", appId: "another-app" },
        ]);
        conn.dispose();
    }
});

test("a relay with a namesake is skipped and offline events reach the right one", async () => {
    const store = new InMemoryClientEventStore();
    await store.enqueueOutbox(makeEvent("offline"));
    const right = new NumberingRelay("e2");
    const relays = { "ws://one": tap(new NumberingRelay("e1"), "APP_MISMATCH"), "ws://two": right };
    const { conn } = open(relays, store, { appConfig: appConfig(), autoReconnect: true, reconnectDelay: 1, initialReconnectDelay: 1 });
    for (let i = 0; i < 100 && right.ids.length === 0; i++) await new Promise((resolve) => setTimeout(resolve, 20));

    assert.deepEqual(right.ids, ["offline"]);
    conn.dispose();
});

test("a refusal that names only the channel puts its unconfirmed events back in the outbox", async () => {
    const store = new InMemoryClientEventStore();
    const relay = new NumberingRelay("e1");
    const { conn } = open({ "ws://one": relay }, store);
    await settle();
    conn.publish(makeEvent("confirmed"));
    await settle();
    conn.publish(makeEvent("refused"));
    conn.publish(makeEvent("elsewhere", { channelId: "todo/other" }));
    conn.handleMessage({ type: "ERROR", code: "UNKNOWN_APP", message: "gone", channelId: CHANNEL });

    const pending = await store.getPendingOutbox();
    assert.deepEqual(pending.map((entry) => entry.event.id), ["refused"]);
    conn.dispose();
});
