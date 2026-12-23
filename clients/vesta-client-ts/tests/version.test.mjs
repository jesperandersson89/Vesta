// Protocol and SDK versions in the handshake, and messages this SDK does not know.
// Mirrors tests/VestaClient.Tests/VersionHandshakeTests.cs.

import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

import { PROTOCOL_VERSION, SDK_VERSION, VestaConnection } from "../dist/index.js";
import { WELCOME } from "./welcome.mjs";

class FakeSocket {
    readyState = 0;
    sent = [];
    listeners = {};
    addEventListener(name, listener) {
        this.listeners[name] = listener;
    }
    send(data) {
        this.sent.push(JSON.parse(data));
    }
    close(code, reason) {
        this.readyState = 3;
        this.listeners.close({ code, reason });
    }
    open() {
        this.readyState = 1;
        this.listeners.open();
    }
    inject(message) {
        this.listeners.message({ data: JSON.stringify(message) });
    }
}

function dial() {
    const socket = new FakeSocket();
    const conn = new VestaConnection({
        serverUrl: "ws://test",
        clientId: "c",
        channels: [],
        autoReconnect: false,
        createSocket: () => socket,
    });
    const failures = [];
    conn.on("relayAttemptFailed", (attempt) => failures.push(attempt.reason));
    conn.connect();
    socket.open();
    return { conn, socket, failures };
}

test("SDK_VERSION equals the package version", () => {
    const manifest = JSON.parse(readFileSync(new URL("../package.json", import.meta.url), "utf8"));
    assert.equal(SDK_VERSION, manifest.version);
});

test("HELLO announces the protocol version and the client software", () => {
    const { socket } = dial();
    assert.equal(socket.sent[0].protocolVersion, PROTOCOL_VERSION);
    assert.equal(socket.sent[0].client, `vesta-ts/${SDK_VERSION}`);
});

test("a relay with another protocol version is given up on, with the reason", () => {
    const { protocolVersion: _, ...unversioned } = WELCOME;
    for (const [welcome, advice] of [
        [unversioned, "Upgrade the relay."],
        [{ ...WELCOME, protocolVersion: 99 }, "Upgrade the client."],
    ]) {
        const { conn, socket, failures } = dial();
        socket.inject({ ...welcome, serverId: "s", channels: [] });
        assert.equal(conn.isConnected, false);
        assert.equal(failures.length, 1);
        assert.match(failures[0], new RegExp(`^PROTOCOL_VERSION_MISMATCH: .* ${advice}$`));
    }
});

test("messages of an unknown type are skipped, before and after WELCOME", () => {
    const { conn, socket } = dial();
    socket.inject({ type: "FROM_THE_FUTURE", x: 1 });
    socket.inject({ ...WELCOME, serverId: "s", channels: [] });
    socket.inject({ type: "FROM_THE_FUTURE", x: 1 });
    assert.equal(conn.isConnected, true);
});
