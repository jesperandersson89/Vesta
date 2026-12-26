# Encrypted channels

An **encrypted channel** is a private channel whose payloads the relay cannot read. Members encrypt before publishing and decrypt after receiving; the relay stores and forwards ciphertext, assigns sequences, enforces membership and refuses anything that is not an encrypted envelope. If a user ever fails over to a relay you do not operate, that relay sees nothing either, which is what makes relay fungibility safe for private data.

Use it for: a household's shared notes, a club committee's minutes, a support group's chat, anything you would not want a relay operator (including a managed one) to be able to read. Do **not** use it for presence or a public noticeboard: encryption costs a key handshake per member and makes payloads opaque to every tool, and the operator may [count and price](server-configuration.md#app-quotas--rate-limits) encrypted channels.

> **Status.** Relay, crypto primitives and the SDK glue described here are built in all SDKs (C#, TypeScript, Python, Kotlin/Android, Swift). Byte-compatible across languages. Released since SDK `0.4.0` / `server-v0.4.0`. Not in this version: post-quantum protection of key distribution (see [Quantum computers](#quantum-computers)), forward secrecy (a removed member keeps what it already received), multi-admin key management, and an example app.

## The model in one paragraph

Each encrypted channel has one or more **admins** (the creator, plus anyone granted the `admin` role). An admin holds the **channel key** for the current **epoch** (an integer, starting at 1). A **member** derives an X25519 key pair from its own Ed25519 identity, publishes a signed **key request** on the channel, and an online admin answers with a **key grant**: the channel key for every epoch, **sealed** to that member's X25519 key. Members encrypt and decrypt app payloads with the epoch key. To remove a member, the admin revokes it on the relay and **rotates** to a new epoch, sealing the new key only to the remaining members. Trust is anchored the same way as the [trusted-writer pattern](patterns.md#one-trusted-writer-everyone-reads): the app knows the admin's public key (compiled in, or carried by an invite) and accepts key grants from nobody else.

## Quick start

**Admin** (creates the channel, holds the key):

```csharp
await using EncryptedChannel channel = await connection.CreateEncryptedChannelAsync(
    "household/notes",
    initialMembers: [partnerClientId],
    new EncryptedChannelOptions { KeyStore = new SqliteChannelKeyStore("Data Source=keys.db") });

channel.OnEvent += e => Console.WriteLine(e.Event.Event.Payload.GetProperty("text"));
await channel.PublishAsync("app.note", JsonSerializer.SerializeToElement(new { text = "buy milk" }));
```

**Member** (joins later, needs the admin's public key):

```csharp
await using EncryptedChannel channel = await connection.OpenEncryptedChannelAsync("household/notes", new EncryptedChannelOptions
{
    AdminPublicKeys = [adminPublicKey],
    KeyStore = new SqliteChannelKeyStore("Data Source=keys.db"),
});
await channel.WaitForKeyAsync(TimeSpan.FromSeconds(10));   // an admin must be online the first time
channel.OnEvent += e => ...;
await channel.PublishAsync("app.note", payload);
```

TypeScript and Python mirror this:

| Step                 | C#                                             | TypeScript                                            | Python                                                       |
| -------------------- | ---------------------------------------------- | ----------------------------------------------------- | ------------------------------------------------------------ |
| Create (admin)       | `CreateEncryptedChannelAsync(id, members, opts)` | `createEncryptedChannel(id, { members, ...opts })`   | `create_encrypted_channel(id, members=, options=)`           |
| Open (member/admin)  | `OpenEncryptedChannelAsync(id, opts)`           | `openEncryptedChannel(id, opts)`                      | `open_encrypted_channel(id, options)`                        |
| Wait for a key       | `WaitForKeyAsync(timeout)`                      | `await waitForKey(ms)`                                | `await wait_for_key(timeout)`                                |
| Publish              | `PublishAsync(type, payload, replace, metadata)` | `publish(type, payload, { replace, metadata })`      | `publish(type, payload, replace_previous=, metadata=)`       |
| Receive plaintext    | `OnEvent += (DecryptedEvent e)`                 | `on("event", (e) => …)`                               | `on_event(callback)`                                         |
| Rotate (admin)       | `RotateKeyAsync()`                              | `rotateKey()`                                         | `rotate_key()`                                               |
| Remove member (admin)| `RemoveMemberAsync(clientId)`                   | `removeMember(clientId)`                              | `remove_member(client_id)`                                   |
| Key stores           | `InMemoryChannelKeyStore`, `SqliteChannelKeyStore` | `InMemoryChannelKeyStore`, `LocalStorageChannelKeyStore`, `FileChannelKeyStore` (`vesta-client/node`) | `InMemoryChannelKeyStore`, `FileChannelKeyStore`, `SqliteChannelKeyStore` |

Kotlin (Android, [clients/vesta-client-android](../clients/vesta-client-android/README.md)) uses extension functions on `VestaConnection`: `createEncryptedChannel(id, EncryptedChannelOptions(members = …))`, `openEncryptedChannel(id, options)`, and on the `EncryptedChannel`: `waitForKey(ms)`, `publish(type, payload)`, the `events: Flow<DecryptedEvent>`, `rotateKey()`, `removeMember(clientId)`. Key stores: `InMemoryChannelKeyStore` and `FileChannelKeyStore(directory, cipher)`, where `AndroidKeystoreFileCipher.create(alias)` wraps the file with a key held in the Android Keystore.

Swift ([clients/vesta-client-swift](../clients/vesta-client-swift/README.md)) has the same calls on the `VestaConnection` actor: `createEncryptedChannel(id, options:)`, `openEncryptedChannel(id, options:)`, and on the `EncryptedChannel`: `waitForKey(timeout:)`, `publish(type, payload)`, the `events` stream, `rotateKey()`, `removeMember(clientId)`. Key stores: `InMemoryChannelKeyStore` and `FileChannelKeyStore(directory:encryptionKey:)`, which is always encrypted; take the key from `Keychain.symmetricKey(named:)`.

A `DecryptedEvent` carries the event with its **plaintext payload** (`Event` / `event`) and the **original ciphertext event** (`Sealed` / `sealed`). Feed the plaintext one to your projections; keep the sealed one if you need to re-verify the signature (the signature covers the ciphertext, not the plaintext).

## How a member gets keys

```
member ──(vesta.channel-key-request { publicKey, x25519PublicKey })──▶ channel
                                                                        │  admin verifies: Ed25519 key derives the
                                                                        │  author's clientId, signature checks out
member ◀──(vesta.channel-key { recipient, keys:[{epoch,epk,n,ct}…] })── admin
```

- A member publishes a request only when its key store holds no key for the channel (or `AlwaysRequestKeys` is set). The request is **self-authenticating**: anyone can check that the embedded Ed25519 key derives the author's client id and signed the event.
- An admin answers every request it sees from a client that is not itself, unless the app's `ApproveKeyRequest` hook says no. It does not need a membership list: the relay only lets members publish on a private channel, so a request on the channel already came from a member. It remembers the member's X25519 key in its key store so it can seal future epochs to it.
- A member accepts a grant only if the event was signed by one of `AdminPublicKeys` (the admin's own key is added automatically when `IsAdmin` is set) and is addressed to its own client id. Grants from anyone else are ignored, even if the relay delivered them.
- A new member receives **every** epoch, so it can read the whole history; after a rotation existing members receive only the new epoch.
- Events whose epoch key has not arrived yet are **buffered** and delivered in sequence order once it does, so a member joining a busy channel sees history in order.
- An admin re-opening the channel replays the history (from `FromSequence`, default 0) and answers only requests that have no grant covering the current epoch, so a restart does not re-grant to everyone. Give it the same key store it had before; without it, it has lost the channel key.

**The first join needs an admin online.** This is the price of the relay not holding keys. For an app where that is awkward, run the admin as a small always-on service (the trusted-writer pattern again) or pre-seal keys for `initialMembers` whose X25519 keys you already know.

## Removing a member

`RemoveMemberAsync(clientId)` does three things: `REVOKE_ACCESS` on the relay (the relay now refuses the member's publishes and fetches), forgets the member's X25519 key, and `RotateKeyAsync()`, which creates a new epoch sealed to everyone still in the store. The removed member can still decrypt what it already had (it held those keys; there is **no forward secrecy** in this version), but nothing published afterwards.

Rotate on its own whenever a key may have leaked. Rotation is cheap: one `vesta.channel-key` event per remaining member.

## What the relay enforces, and what it cannot

| The relay…                                                                 | So…                                                                                                   |
| -------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------- |
| requires `encrypted` channels to be `private`                              | key distribution always has a membership to lean on                                                   |
| refuses any non-`vesta.*` payload that is not `{enc, kid, n, ct}` (`ENCRYPTION_REQUIRED`) | a misconfigured client cannot leak plaintext by accident; this is a guard, not a security boundary |
| never sees a key, cannot decrypt, cannot tell real ciphertext from random  | your users' data is safe from the operator and from a database leak                                   |
| still enforces membership, sequencing, signatures, `replace`, `ttlSeconds` | everything else in Vesta works unchanged                                                              |
| sees `eventType` and the author                                            | metadata leaks: who wrote how many events of which type, and when. Use one opaque type if that matters |

Key material lives on the device in the key store you choose (SQLite file by default on .NET). Protect that file like any other secret; on mobile, back the store interface with Keychain / Keystore.

## Quantum computers

Message payloads (AES-256-GCM) and key derivation (HKDF-SHA256) are not meaningfully weakened by quantum computers. The **key distribution is**: channel keys are sealed with X25519, and a large quantum computer would break X25519 (and Ed25519 signatures). Anyone who recorded a channel's `vesta.channel-key` events, for example an operator or a network observer, could open the sealed keys later and then read everything recorded under them. This "harvest now, decrypt later" risk applies to data that must stay confidential for many years. No quantum computer capable of this exists today, and there is no post-quantum (ML-KEM / ML-DSA) option in this version. A hybrid X25519 + ML-KEM sealing format would be an additive change, but it is not scheduled.

## Wire details

The primitives are exposed as `ChannelCrypto` / `channel-crypto.ts` / `channel_crypto.py`, with shared test vectors, for apps that need to build something the glue does not cover. All four SDKs produce identical bytes. The exact formats:

**X25519 key pair.** The private scalar is `HKDF-SHA256(ikm = Ed25519 seed, salt = "", info = "vesta-x25519-v1", length = 32)`. It is derived rather than converted from the Ed25519 key because the conversion is not available in every runtime. The public key is the X25519 public key of that scalar.

**Payload encryption.** The plaintext is the RFC 8785 canonical JSON of the app payload (a top-level scalar or array uses its raw JSON text, which is already canonical). The cipher is AES-256-GCM with the 32-byte epoch key and a random 12-byte nonce. The associated data is the UTF-8 string

```
vesta-enc-v1\n{channelId}\n{eventId}\n{eventType}
```

with the event id in lower case, so a ciphertext cannot be moved to another channel, event or type. The result (ciphertext followed by the 16-byte tag) goes into the envelope `{ "enc": 1, "kid": <epoch>, "n": <nonce>, "ct": <ciphertext> }`, with `n` and `ct` base64url encoded.

**Key sealing.** To seal a channel key for a member, generate an ephemeral X25519 key pair (`epk`), compute the raw shared secret with the member's X25519 public key, and derive the wrapping key with `HKDF-SHA256(ikm = shared secret, salt = epk || recipientPublicKey, info = "vesta-channel-key-seal-v1", length = 32)`. Encrypt the 32-byte channel key with AES-256-GCM and a random nonce, using the associated data

```
vesta-channel-key-v1\n{channelId}\n{epoch}\n{recipientClientId}
```

The sealed key is `{ "epoch", "epk", "n", "ct" }` (base64url fields, a 48-byte `ct`). It is what a `vesta.channel-key` event carries for each epoch.

**Test vectors.** The vectors use identity seeds `0x00..0x1f` and `0x20..0x3f`, a channel key of `0x42` repeated 32 times, fixed nonces and an ephemeral key of `0x07` repeated 32 times. They were generated with Python's `cryptography` package and live in `ChannelCryptoTests.cs`, `channel-crypto.test.mjs`, `test_channel_crypto.py` and the Kotlin tests.

## Building blocks for your own schemes

Two lower-level primitives, in all four SDKs with shared test vectors, for apps that encrypt to *people* rather than to a
channel (a letter only its recipients can open, a backup split among friends). Neither touches the relay or the
protocol; they are pure functions.

| | C# / Kotlin | TypeScript | Python |
| --- | --- | --- | --- |
| Sealed box | `Sealing.Seal` / `Sealing.Open` (`seal` / `open`), `SealedBox` | `seal`, `openSealed`, `SealedBox` | `seal`, `open_sealed`, `SealedBox` |
| Shamir *k*-of-*n* | `Shamir.Split` / `Shamir.Combine` (`split` / `combine`), `ShamirShare` | `splitSecret`, `combineShares`, `ShamirShare` | `split_secret`, `combine_shares`, `ShamirShare` |

- A sealed box encrypts any bytes to one X25519 public key (`ChannelKeyPair.publicKey`, derived from an identity or
  from any 32-byte seed). Same construction as channel-key sealing (ephemeral X25519, HKDF-SHA256 with salt
  `epk || recipientPub`, AES-256-GCM) but with HKDF info `vesta-seal-v1` and **your** associated data. The AAD is not
  stored in the box: put everything that identifies the context in it (what it is, which object, which recipient), so a
  box cannot be cut out and replayed elsewhere. JSON form `{ "epk", "n", "ct" }`, all base64url.
- Shamir over GF(256) (AES field, polynomial 0x11B) splits a secret into *n* <= 255 shares, any *k* of which rebuild
  it; *k* - 1 shares reveal nothing about it. A share's byte form is `index || value` (one index byte 1..255, then one byte
  per secret byte), so it fits straight into a sealed box. `combine` **cannot detect too few or wrong shares**: it returns
  a wrong secret, not an error. Split a random key rather than the data itself, and encrypt the data with an
  authenticated cipher under that key, so a bad combination fails loudly.

The [Time Capsule example](../examples/timecapsule-android/README.md) uses both: a letter encrypted under a random key,
the key split among the recipients, each share sealed to one recipient.

See also: [events.md](events.md#payloads-on-encrypted-channels), [protocol.md](protocol.md#encrypted-channels), [patterns.md](patterns.md#one-trusted-writer-everyone-reads), [server-configuration.md](server-configuration.md#app-quotas--rate-limits).
