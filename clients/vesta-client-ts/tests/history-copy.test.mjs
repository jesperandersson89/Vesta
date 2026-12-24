// Clients bringing their own events along to another relay (VestaAppConfig.historyCopy).
// Mirrors tests/VestaClient.Tests/HistoryCopyTests.cs.

import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import {
    InMemoryClientEventStore,
    InMemoryRelayOverrideStore,
    RelayDirectory,
} from "../dist/index.js";
import { historyCopyTiming } from "../dist/connection.js";
import { FileClientEventStore } from "../dist/node.js";
import { CHANNEL, makeEvent, NumberingRelay, open } from "./numbering-relay.mjs";

historyCopyTiming.intervalMs = 0;
historyCopyTiming.retryMs = 1;

const wait = (ms = 60) => new Promise((resolve) => setTimeout(resolve, ms));

function connect(relays, store, config = {}) {
    const appConfig = { appId: "move", ownerPublicKey: "unused", defaultRelays: [], historyCopy: "ownEvents", ...config };
    const relayDirectory = new RelayDirectory(appConfig, new InMemoryRelayOverrideStore());
    const opened = open(relays, store, { relayDirectory });
    opened.acks = [];
    opened.errors = [];
    opened.conn.on("ack", (m) => opened.acks.push(m.eventId));
    opened.conn.on("error", (m) => opened.errors.push(m.code));
    return opened;
}

async function published(conn, ...events) {
    for (const event of events) await conn.publish(event);
    await wait(20);
}

test("own events are copied once, silently, and other people's are not", async () => {
    const relays = { "ws://one": new NumberingRelay("e1"), "ws://two": new NumberingRelay("e2") };
    relays["ws://one"].append(makeEvent("theirs", { clientId: "someone-else" }));
    const store = new InMemoryClientEventStore();
    const { conn, acks, received } = connect(relays, store);
    await wait();
    await published(conn, makeEvent("mine1"), makeEvent("mine2"));
    acks.length = received.length = 0;

    conn.switchRelay("ws://two");
    await wait();
    assert.deepEqual(relays["ws://two"].ids, ["mine1", "mine2"]);
    conn.switchRelay("ws://one");
    await wait();
    conn.switchRelay("ws://two");
    await wait();

    assert.deepEqual(relays["ws://two"].ids, ["mine1", "mine2"]);
    assert.deepEqual(relays["ws://one"].ids, ["theirs", "mine1", "mine2"]);
    assert.deepEqual([acks, received], [[], []]);
    assert.deepEqual((await store.getEvents(CHANNEL, 0)).map((e) => e.event.id), ["theirs", "mine1", "mine2"]);
    conn.dispose();
});

test("nothing is copied unless both the app and the relay allow it", async () => {
    for (const [config, features] of [[{ historyCopy: undefined }, ["history-copy"]], [{}, []]]) {
        const relays = { "ws://one": new NumberingRelay("e1"), "ws://two": new NumberingRelay("e2", { features }) };
        const { conn } = connect(relays, new InMemoryClientEventStore(), config);
        await wait();
        await published(conn, makeEvent("mine"));
        conn.switchRelay("ws://two");
        await wait();
        assert.deepEqual(relays["ws://two"].ids, []);
        conn.dispose();
    }
});

test("expiring, replaced and filtered events stay behind, and the copy cannot replace newer ones", async () => {
    const relays = { "ws://one": new NumberingRelay("e1"), "ws://two": new NumberingRelay("e2") };
    const { conn } = connect(relays, new InMemoryClientEventStore(), {
        historyCopyFilter: (event) => event.id !== "secret",
    });
    await wait();
    await published(
        conn,
        makeEvent("status1", { eventType: "status", replace: true }),
        makeEvent("secret"),
        makeEvent("status2", { eventType: "status", replace: true }),
        makeEvent("typing", { metadata: { ttlSeconds: 60 } }),
        makeEvent("kept"),
    );
    conn.switchRelay("ws://two");
    await wait();
    assert.deepEqual(relays["ws://two"].ids, ["status2", "kept"]);
    assert.equal(relays["ws://two"].log[0].event.replace, undefined);
    conn.dispose();
});

test("private history waits until the channel is private on the new relay", async () => {
    const two = new NumberingRelay("e2");
    const relays = { "ws://one": new NumberingRelay("e1", { privateChannels: [CHANNEL] }), "ws://two": two };
    const { conn } = connect(relays, new InMemoryClientEventStore());
    await wait();
    await published(conn, makeEvent("confidential"));
    conn.switchRelay("ws://two");
    await wait();
    assert.deepEqual(two.ids, []);

    two.privateChannels = [CHANNEL];
    conn.switchRelay("ws://two");
    await wait();
    assert.deepEqual(two.ids, ["confidential"]);
    conn.dispose();
});

test("refusals: retries a rate limit, skips an oversized event, and resumes after a full stop", async () => {
    const directory = mkdtempSync(join(tmpdir(), "vesta-copy-"));
    try {
        let limited = 2;
        const refuse = (event) => {
            if (event.id === "big") return "QUOTA_EXCEEDED";
            return event.id === "b" && limited-- > 0 ? "RATE_LIMITED" : null;
        };
        const relays = {
            "ws://one": new NumberingRelay("e1"),
            "ws://two": new NumberingRelay("e2", { refuse }),
            "ws://full": new NumberingRelay("e3", { refuse: (event) => (event.id === "a" ? null : "QUOTA_EXCEEDED") }),
        };
        const path = join(directory, "store.json");
        const first = connect(relays, new FileClientEventStore(path));
        await wait();
        await published(first.conn, ...["a", "big", "b", "c", "d"].map((id) => makeEvent(id)));
        first.conn.switchRelay("ws://two");
        await wait();
        assert.deepEqual(relays["ws://two"].ids, ["a", "b", "c", "d"]);
        first.conn.switchRelay("ws://full");
        await wait();
        assert.deepEqual(relays["ws://full"].ids, ["a"]);
        assert.deepEqual(first.errors, []);
        // The relay has an event before the client has saved that it was copied.
        const saved = async () => (await new FileClientEventStore(path).getTimelines())[CHANNEL] ?? [];
        for (let i = 0; i < 100 && !(await saved()).some((s) => s.epoch === "e3" && s.copiedThrough >= 1); i++) await wait(10);
        first.conn.dispose();

        relays["ws://full"].refuse = () => null;
        const second = connect({ "ws://full": relays["ws://full"] }, new FileClientEventStore(path));
        await wait();
        assert.deepEqual(relays["ws://full"].ids, ["a", "big", "b", "c", "d"]);
        second.conn.dispose();
    } finally {
        rmSync(directory, { recursive: true });
    }
});
