// A private channel does not exist on the next relay, where the first publish would create it as public.
// Mirrors tests/VestaClient.Tests/PrivateChannelMoveTests.cs.

import { test } from "node:test";
import assert from "node:assert/strict";

import { InMemoryClientEventStore } from "../dist/index.js";
import { CHANNEL, makeEvent, NumberingRelay, open, settle } from "./numbering-relay.mjs";

async function movedAdmin(two, store = new InMemoryClientEventStore()) {
    const relays = { "ws://one": new NumberingRelay("e1", { privateChannels: [CHANNEL] }), "ws://two": two };
    const { conn } = open(relays, store);
    const errors = [];
    conn.on("error", (e) => errors.push(e.code));
    await settle();
    conn.switchRelay("ws://two");
    await settle();
    return { conn, store, errors };
}

test("events for a private channel are held after a move, and sent once it is private there", async () => {
    const two = new NumberingRelay("e2");
    const { conn, store, errors } = await movedAdmin(two);
    conn.publish(makeEvent("held1"));
    conn.publish(makeEvent("held2"));
    await settle();
    assert.deepEqual([two.ids, errors], [[], ["CHANNEL_NOT_PRIVATE", "CHANNEL_NOT_PRIVATE"]]);

    conn.createChannel(CHANNEL);
    await settle();
    assert.deepEqual(two.ids, ["held1", "held2"]);
    assert.deepEqual(await store.getPendingOutbox(), []);
    conn.dispose();
});

test("events queued offline are held with one notice, also after an app restart", async () => {
    const store = new InMemoryClientEventStore();
    const first = open({ "ws://one": new NumberingRelay("e1", { privateChannels: [CHANNEL] }) }, store);
    await settle();
    first.conn.dispose();
    await store.enqueueOutbox(makeEvent("offline1"));
    await store.enqueueOutbox(makeEvent("offline2"));

    const two = new NumberingRelay("e2");
    const { conn } = open({ "ws://two": two }, store);
    const errors = [];
    conn.on("error", (e) => errors.push(e.code));
    await settle();
    assert.deepEqual([two.ids, errors], [[], ["CHANNEL_NOT_PRIVATE"]]);
    assert.equal((await store.getPendingOutbox()).length, 2);
    conn.dispose();
});

test("a relay that cannot check gets nothing; without a store, publish throws", async () => {
    const old = () => new NumberingRelay("e2", { features: [] });
    const relay = old();
    const { conn, store, errors } = await movedAdmin(relay);
    conn.publish(makeEvent("confidential"));
    conn.publish(makeEvent("typing", { volatile: true }));
    await settle();
    assert.deepEqual([relay.ids, errors.length], [[], 2]);
    assert.deepEqual((await store.getPendingOutbox()).map((e) => e.event.id), ["confidential"]);
    conn.dispose();

    const storeless = await movedAdmin(old(), undefined);
    storeless.conn.localStore = undefined;
    assert.throws(() => storeless.conn.publish(makeEvent("confidential")), /CHANNEL_NOT_PRIVATE/);
    storeless.conn.dispose();
});

test("allowPublicChannel sends what was held and stops holding", async () => {
    const two = new NumberingRelay("e2");
    const { conn } = await movedAdmin(two);
    conn.publish(makeEvent("held"));
    await settle();
    await conn.allowPublicChannel(CHANNEL);
    conn.publish(makeEvent("open"));
    await settle();
    assert.deepEqual(two.ids, ["held", "open"]);
    conn.dispose();
});
