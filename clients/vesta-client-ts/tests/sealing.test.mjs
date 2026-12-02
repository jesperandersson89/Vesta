// Shared #35 sealed-box vectors; identical to SealingTests.cs, test_sealing.py and SealingTests.kt.
// Run after `npm run build` — imports the compiled output from `dist/`.

import { test } from "node:test";
import assert from "node:assert/strict";

import { ChannelCryptoError, ChannelKeyPair, openSealed, seal } from "../dist/index.js";
import { base64UrlToBytes, bytesToBase64Url } from "../dist/signing.js";

const encoder = new TextEncoder();
const SEED_B = Uint8Array.from({ length: 32 }, (_, i) => 32 + i);
const X25519_PUB_B = "N1z9KAjpCNOuEulV1jAnYyChQxyuXMaA5ILsIluV7ms";
const EPH_PRIV = new Uint8Array(32).fill(0x07);
const EPH_PUB = "E75P6uryBMf9M1j8nAByGIHRdCeBKCJ-xnTzf3_pe20";
const NONCE = Uint8Array.from({ length: 12 }, (_, i) => 16 + i);
const PLAINTEXT = encoder.encode("hello sealed box");
const AAD = encoder.encode("vesta-test-aad");
const EXPECTED_CT = "13B0KwaQSZ5UepiXNTWyWQkBk2llnhNFcvfmehOtOcQ";

test("seal with a fixed ephemeral key and nonce matches the vector", async () => {
    const box = await seal(PLAINTEXT, base64UrlToBytes(X25519_PUB_B), AAD, ChannelKeyPair.fromPrivateKey(EPH_PRIV), NONCE);
    assert.deepEqual(box, { epk: EPH_PUB, n: bytesToBase64Url(NONCE), ct: EXPECTED_CT });
    assert.deepEqual(await openSealed(box, ChannelKeyPair.fromSeed(SEED_B), AAD), PLAINTEXT);
});

test("a random box round-trips through JSON", async () => {
    const recipient = ChannelKeyPair.generate();
    const box = JSON.parse(JSON.stringify(await seal(new Uint8Array(0), recipient.publicKey, new Uint8Array(0))));
    assert.deepEqual(await openSealed(box, recipient, new Uint8Array(0)), new Uint8Array(0));
});

test("a wrong recipient, AAD or tampering fails", async () => {
    const box = { epk: EPH_PUB, n: bytesToBase64Url(NONCE), ct: EXPECTED_CT };
    const recipient = ChannelKeyPair.fromSeed(SEED_B);
    const flipped = base64UrlToBytes(EXPECTED_CT);
    flipped[0] ^= 1;
    await assert.rejects(openSealed(box, ChannelKeyPair.generate(), AAD), ChannelCryptoError);
    await assert.rejects(openSealed(box, recipient, encoder.encode("other-aad")), ChannelCryptoError);
    await assert.rejects(openSealed({ ...box, ct: bytesToBase64Url(flipped) }, recipient, AAD), ChannelCryptoError);
    await assert.rejects(openSealed({ ...box, n: "AAAA" }, recipient, AAD), ChannelCryptoError);
});
