// Shared #35 Shamir vectors; identical to ShamirTests.cs, test_shamir.py and ShamirTests.kt.
// Run after `npm run build` — imports the compiled output from `dist/`.

import { test } from "node:test";
import assert from "node:assert/strict";

import { combineShares, ShamirShare, splitSecret } from "../dist/index.js";

const SECRET = new TextEncoder().encode("vesta-shamir-v1!");
const COEFFICIENTS = Uint8Array.from({ length: 32 }, (_, i) => 0x80 + i);
const SHARES_HEX = [
    "0177647275602c7269606c68732c773020",
    "025f404249783872652828382f5403504c",
    "035e414348793973642929392e5502514d",
    "0488b3ddf23f5b7d4ec4e09caf285b645c",
    "0589b2dcf33e5a7c4fc5e19dae295a655d",
];

const hex = (bytes) => Buffer.from(bytes).toString("hex");
const fromHex = (h) => Uint8Array.from(Buffer.from(h, "hex"));
const subsets = (items, size) =>
    size === 0 ? [[]] : items.flatMap((item, i) => subsets(items.slice(i + 1), size - 1).map((rest) => [item, ...rest]));

test("splitSecret with fixed coefficients matches the vector", () => {
    assert.deepEqual(splitSecret(SECRET, 5, 3, COEFFICIENTS).map((s) => hex(s.toBytes())), SHARES_HEX);
});

test("any threshold shares combine and fewer do not", () => {
    const shares = SHARES_HEX.map((h) => ShamirShare.fromBytes(fromHex(h)));
    for (const subset of subsets(shares, 3)) assert.deepEqual(combineShares(subset), SECRET);
    assert.deepEqual(combineShares(shares), SECRET);
    for (const subset of subsets(shares, 2)) assert.notDeepEqual(combineShares(subset), SECRET);
});

test("random split round-trips for every threshold", () => {
    const secret = Uint8Array.from({ length: 33 }, (_, i) => i);
    for (let n = 1; n <= 6; n++) {
        for (let k = 1; k <= n; k++) {
            assert.deepEqual(combineShares(splitSecret(secret, n, k).slice(n - k)), secret);
        }
    }
});

test("invalid arguments are rejected", () => {
    for (const [n, k] of [[3, 0], [2, 3], [256, 2]]) assert.throws(() => splitSecret(SECRET, n, k));
    assert.throws(() => splitSecret(new Uint8Array(0), 3, 2));
    assert.throws(() => splitSecret(SECRET, 3, 2, new Uint8Array([1])));
    const share = ShamirShare.fromBytes(fromHex(SHARES_HEX[0]));
    assert.throws(() => combineShares([share, share]));
    assert.throws(() => combineShares([share, new ShamirShare(2, new Uint8Array([0]))]));
    assert.throws(() => ShamirShare.fromBytes(new Uint8Array([0, 1])));
});
