/**
 * Generic sealed box: encrypt arbitrary bytes to one recipient's X25519 public key.
 *
 * The same ECIES construction as `sealKey` in `channel-crypto.ts`, generalised to any plaintext and a
 * caller-chosen AAD, with its own HKDF label so a sealed box and a sealed channel key can never be confused:
 * ephemeral X25519 key combined with the recipient's X25519 key, then HKDF-SHA256(salt = epk || recipientPub, info = "vesta-seal-v1"), then
 * AES-256-GCM(plaintext, aad). Byte-compatible with the C# `Sealing`, `sealing.py` and the Kotlin `Sealing`;
 * vectors in `tests/sealing.test.mjs`.
 *
 * The AAD is not carried in the box: bind the context (ids, purpose, recipient) into it so a box cannot be
 * replayed somewhere else.
 */

import { hkdf } from "@noble/hashes/hkdf";
import { sha256 } from "@noble/hashes/sha256";

import { ChannelCryptoError, ChannelKeyPair, NONCE_BYTES } from "./channel-crypto.js";
import { base64UrlToBytes, bytesToBase64Url } from "./signing.js";

const TAG_BYTES = 16;
const SEAL_INFO = new TextEncoder().encode("vesta-seal-v1");

/** Bytes sealed to one recipient: ephemeral public key, nonce and AES-256-GCM ciphertext (all base64url). */
export interface SealedBox {
    epk: string;
    n: string;
    ct: string;
}

/** Seal `plaintext` to `recipientPublicKey` under `aad`. `ephemeral` / `nonce` are random unless pinned. */
export async function seal(
    plaintext: Uint8Array,
    recipientPublicKey: Uint8Array,
    aad: Uint8Array,
    ephemeral?: ChannelKeyPair,
    nonce?: Uint8Array,
): Promise<SealedBox> {
    if (recipientPublicKey.length !== 32) throw new Error("Recipient X25519 public key must be 32 bytes.");
    const eph: ChannelKeyPair = ephemeral ?? ChannelKeyPair.generate();
    const iv: Uint8Array = nonce ?? globalThis.crypto.getRandomValues(new Uint8Array(NONCE_BYTES));
    if (iv.length !== NONCE_BYTES) throw new Error(`Nonce must be ${NONCE_BYTES} bytes.`);
    const key: CryptoKey = await wrapKey(eph.agree(recipientPublicKey), eph.publicKey, recipientPublicKey, "encrypt");
    const ct = new Uint8Array(
        await globalThis.crypto.subtle.encrypt(
            { name: "AES-GCM", iv: iv as BufferSource, additionalData: aad as BufferSource, tagLength: TAG_BYTES * 8 },
            key,
            plaintext as BufferSource,
        ),
    );
    return { epk: bytesToBase64Url(eph.publicKey), n: bytesToBase64Url(iv), ct: bytesToBase64Url(ct) };
}

/** Open a box with the recipient's pair; throws `ChannelCryptoError` on a wrong recipient, AAD or tampering. */
export async function openSealed(box: SealedBox, recipient: ChannelKeyPair, aad: Uint8Array): Promise<Uint8Array> {
    let epk: Uint8Array;
    let iv: Uint8Array;
    let ct: Uint8Array;
    try {
        epk = base64UrlToBytes(box.epk);
        iv = base64UrlToBytes(box.n);
        ct = base64UrlToBytes(box.ct);
    } catch {
        throw new ChannelCryptoError("Malformed sealed box.");
    }
    if (epk.length !== 32 || iv.length !== NONCE_BYTES || ct.length < TAG_BYTES) {
        throw new ChannelCryptoError("Malformed sealed box.");
    }
    try {
        const key: CryptoKey = await wrapKey(recipient.agree(epk), epk, recipient.publicKey, "decrypt");
        return new Uint8Array(
            await globalThis.crypto.subtle.decrypt(
                { name: "AES-GCM", iv: iv as BufferSource, additionalData: aad as BufferSource, tagLength: TAG_BYTES * 8 },
                key,
                ct as BufferSource,
            ),
        );
    } catch {
        throw new ChannelCryptoError("Sealed box was not sealed to this recipient or AAD.");
    }
}

async function wrapKey(
    sharedSecret: Uint8Array,
    ephemeralPublicKey: Uint8Array,
    recipientPublicKey: Uint8Array,
    usage: "encrypt" | "decrypt",
): Promise<CryptoKey> {
    const salt = new Uint8Array(ephemeralPublicKey.length + recipientPublicKey.length);
    salt.set(ephemeralPublicKey, 0);
    salt.set(recipientPublicKey, ephemeralPublicKey.length);
    const raw: Uint8Array = hkdf(sha256, sharedSecret, salt, SEAL_INFO, 32);
    return globalThis.crypto.subtle.importKey("raw", raw as BufferSource, "AES-GCM", false, [usage]);
}
