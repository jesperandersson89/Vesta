# Time Capsule format, version 1

Everything needed to open a capsule without the Android app, given a recovery phrase and the events (from a relay, an
event-store export or a phone's local store). Source of truth:
[`CapsuleProtocol.kt`](app/src/main/kotlin/io/github/jesperandersson89/timecapsule/data/CapsuleProtocol.kt) and
[`CapsuleBook.kt`](app/src/main/kotlin/io/github/jesperandersson89/timecapsule/data/CapsuleBook.kt).

Building blocks, all in every Vesta SDK (C#, TypeScript, Python, Kotlin) with shared test vectors, see
[docs/encryption.md](../../docs/encryption.md#building-blocks-for-your-own-schemes):

- `seal / open` (`Sealing`): ECDH between an ephemeral X25519 key and the recipient's X25519 key, then
  HKDF-SHA256(salt = `epk || recipientPub`, info = `"vesta-seal-v1"`), then AES-256-GCM with a caller AAD; JSON
  `{"epk","n","ct"}`, base64url without padding.
- `Shamir` over GF(256), polynomial 0x11B; a share is `index || value` bytes.
- HKDF below is HKDF-SHA256 with an empty salt. Strings are UTF-8. `\n` is a single line feed.

## Keys from the recovery phrase

The 24 words are BIP-39 English over a 32-byte seed (entropy only, no PBKDF2): `RecoveryPhrase.toSeed` in every SDK.

| Value | Derivation |
| --- | --- |
| `groupId` | lower-case hex of the first 16 bytes of `HKDF(seed, info = "vesta-timecapsule-group-v1")` |
| inbox private key | `HKDF(seed, info = "vesta-timecapsule-inbox-v1")`, 32 bytes, used as a raw X25519 private key |
| recovery identity | the seed as an Ed25519 private key; its public key is the person's `founderKey` |

## Person and contact card

```json
{ "groupId": "<32 hex>", "name": "Anna", "inboxKey": "<b64url X25519 pub>", "founderKey": "<b64url Ed25519 pub>" }
```

A card is `"vtc1." + b64url(JSON)` where the JSON is the person plus `"v": 1` and `"sig"`: an Ed25519 signature by the
founder key over `"vesta-timecapsule-card-v1\n" + JCS(person)` (RFC 8785, the four person fields only).

## Events

| Channel | Event type | Payload |
| --- | --- | --- |
| `timecapsule/m/{groupId}` | `note` | `{"v":1, "box": seal(note, inboxKey, "vesta-timecapsule-note-v1\n{groupId}")}` |
| `timecapsule/c/{capsuleId}` | `capsule` | `{"v":1, "body": {"n","ct"}, "envelopes": [box, …]}` |
| `timecapsule/r/{capsuleId}` | `release` | `{"v":1, "boxes": [box, …]}` |

A **note** opens to `{"kind":"capsule","capsuleId":…}` or `{"kind":"contact","card":…}`.

A **capsule**: `capsuleId` is a lower-case UUID. Each envelope box is sealed to one recipient with AAD
`"vesta-timecapsule-envelope-v1\n{capsuleId}\n{recipientGroupId}"`; try each with your inbox key. It opens to

```json
{
  "v": 1, "capsuleId": "…", "title": "…", "openAt": "2036-12-24T00:00:00Z",
  "author": { person }, "threshold": 2, "recipients": [ { person }, … ],
  "share": "<b64url index || value>"
}
```

The `body` is AES-256-GCM under the content key (`n` = 12-byte nonce, `ct` = ciphertext || 16-byte tag, base64url) with
AAD `"vesta-timecapsule-body-v1\n{capsuleId}"`, and decrypts to `{"text": "…"}`.

A **release** box is sealed to one recipient with AAD `"vesta-timecapsule-share-v1\n{capsuleId}\n{recipientGroupId}"`
and opens to `{"from": "<groupId>", "share": "<b64url index || value>"}`.

## Opening a capsule by hand

1. Derive `groupId` and the inbox key from the phrase.
2. Read `timecapsule/m/{groupId}`, open the notes, collect the capsule ids.
3. For each, open your envelope in the `capsule` event; that gives your share, `threshold` and the recipients.
4. Open the boxes addressed to you in `timecapsule/r/{capsuleId}`; you need `threshold` distinct shares in total,
   your own included.
5. `Shamir.combine(shares)` is the content key; decrypt `body`. A wrong or missing share makes the AES-GCM tag check
   fail rather than produce a wrong letter.

The app also checks who signed each event (a capsule by a phone in the author's device group, a release by a phone in
the sender's group, each as of the event's `receivedAt`, so a phone's signatures stop counting from its unlink on;
verified from the founder key, see
[`GroupVerifier.kt`](app/src/main/kotlin/io/github/jesperandersson89/timecapsule/data/GroupVerifier.kt)). A script
that skips this trusts the relay for authorship: a forged capsule could claim to come from someone else, and forged
shares can make opening fail. Neither reveals a real letter.
