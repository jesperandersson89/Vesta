// Clients moving between relays that each number their channels from 1.
// Mirrors tests/VestaClient.Tests/RelayMoveTests.cs and SequenceTranslatorTests.cs.

import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { InMemoryClientEventStore } from "../dist/index.js";
import { FileClientEventStore } from "../dist/node.js";
import { SequenceTranslator } from "../dist/sequence-translator.js";
import { CHANNEL, makeEvent, NumberingRelay, open, settle } from "./numbering-relay.mjs";

const stored = async (store) => (await store.getEvents(CHANNEL, 0, 1000)).map((e) => e.event.id);

test("moving to an empty relay and back delivers and stores every event once", async () => {
    const relays = { "ws://one": new NumberingRelay("e1"), "ws://two": new NumberingRelay("e2") };
    relays["ws://one"].appendMany("old", 100);
    const store = new InMemoryClientEventStore();
    const { conn, received } = open(relays, store);
    await settle();
    assert.equal(received.length, 100);

    relays["ws://two"].appendMany("new", 5);
    received.length = 0;
    conn.switchRelay("ws://two");
    await settle();
    assert.deepEqual(received, ["new1", "new2", "new3", "new4", "new5"]);
    await conn.publish(makeEvent("mine"));
    await settle();

    relays["ws://one"].appendMany("missed", 2);
    received.length = 0;
    conn.switchRelay("ws://one");
    await settle();
    assert.deepEqual(received, ["missed1", "missed2"]);

    const ids = await stored(store);
    assert.equal(ids.length, 108);
    assert.deepEqual(ids.slice(-4), ["new5", "mine", "missed1", "missed2"]);
    conn.dispose();
});

test("an app restart keeps the position of each relay", async () => {
    const directory = mkdtempSync(join(tmpdir(), "vesta-move-"));
    try {
        const path = join(directory, "store.json");
        const relays = { "ws://two": new NumberingRelay("e2"), "ws://one": new NumberingRelay("e1") };
        relays["ws://one"].appendMany("old", 10);
        relays["ws://two"].appendMany("new", 5);
        const first = open(relays, new FileClientEventStore(path));
        await settle();
        first.conn.switchRelay("ws://one");
        await settle();
        first.conn.dispose();

        relays["ws://two"].appendMany("missed", 8);
        const store = new FileClientEventStore(path);
        const second = open(relays, store);
        second.conn.updateSequence(CHANNEL, await store.getLatestSequence(CHANNEL));
        await settle();

        assert.deepEqual(second.received, Array.from({ length: 8 }, (_, i) => `missed${i + 1}`));
        assert.equal((await stored(store)).length, 23);
        second.conn.dispose();
    } finally {
        rmSync(directory, { recursive: true });
    }
});

test("a volatile event does not reset the catch-up position", async () => {
    const relay = new NumberingRelay("e1");
    relay.appendMany("old", 3);
    const relays = { "ws://one": relay };
    const { conn, received } = open(relays, undefined);
    await settle();
    conn.handleMessage({ type: "EVENT", channelId: CHANNEL, event: makeEvent("cursor"), sequence: 0, receivedAt: "" });

    received.length = 0;
    conn.switchRelay("ws://one");
    await settle();

    assert.deepEqual(received, []);
    conn.dispose();
});

// ── SequenceTranslator ───────────────────────────────────────────────────────

const HOME = "wss://home.example/ws";
const AWAY = "wss://away.example/ws";

function seen(relay, epoch, sequence) {
    const translator = new SequenceTranslator();
    translator.enter(relay, epoch, [CHANNEL]);
    translator.toLocal(CHANNEL, sequence);
    return translator;
}

test("translator: a rolled-back relay with the same epoch is numbered after the old events", () => {
    const translator = seen(HOME, "e1", 100);
    translator.enter(HOME, "e1", [CHANNEL], { [CHANNEL]: 80 });

    assert.equal(translator.toLocal(CHANNEL, 1), 101);
    assert.equal(translator.toLocal(CHANNEL, 81), 181);
    assert.equal(translator.forHello(HOME, { [CHANNEL]: 181 }).positions.e1[CHANNEL], 81);
});

test("translator: relays without an epoch are told apart by URL, and keep the position once upgraded", () => {
    const translator = seen(HOME, null, 100);
    translator.enter(AWAY, null, [CHANNEL]);
    assert.equal(translator.toLocal(CHANNEL, 1), 101);
    assert.equal(translator.forHello(AWAY, { [CHANNEL]: 101 }).lastSequences[CHANNEL], 1);
    assert.equal(translator.forHello(HOME, { [CHANNEL]: 101 }).lastSequences[CHANNEL], 100);

    translator.enter(HOME, "e1", [CHANNEL], { [CHANNEL]: 103 });
    assert.equal(translator.toRelayFrom(CHANNEL, 102), 101);
    assert.equal(translator.forHello(AWAY, { [CHANNEL]: 101 }).positions.e1[CHANNEL], 100);
});

test("translator: flapping between relays without new events does not grow the timeline", () => {
    const translator = seen(HOME, "e1", 100);
    for (let i = 0; i < 5; i++) {
        translator.enter(AWAY, "e2", [CHANNEL], { [CHANNEL]: 0 });
        translator.enter(HOME, "e1", [CHANNEL], { [CHANNEL]: 100 });
    }
    assert.deepEqual(translator.takeChanges(), [[CHANNEL, [{ epoch: "e1", relayStart: 0, localStart: 0 }]]]);
});

test("translator: a range spanning several visits covers every visit to the current relay", () => {
    const translator = seen(HOME, "e1", 10);
    translator.enter(AWAY, "e2", [CHANNEL], { [CHANNEL]: 0 });
    translator.toLocal(CHANNEL, 5);
    translator.enter(HOME, "e1", [CHANNEL], { [CHANNEL]: 12 });

    assert.equal(translator.toLocal(CHANNEL, 11), 16);
    assert.equal(translator.toLocal(CHANNEL, 4), 4);
    assert.equal(translator.toRelayFrom(CHANNEL, 4), 4);
    assert.equal(translator.toRelayFrom(CHANNEL, 12), 11);
    assert.equal(translator.toRelayFrom(CHANNEL, 17), 12);
    assert.equal(translator.toRelayThrough(CHANNEL, 13), 10);
});
