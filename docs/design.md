# Design

This page explains what Vesta is built to do, the decisions behind the protocol, and what it deliberately leaves out. It is the "why" companion to the reference pages in this folder.

## The idea

A Vesta app keeps its state on its users' devices as a local log of signed, immutable events. A relay sits in the middle, much like a git remote or a torrent tracker: it accepts events, puts them in order, stores them and forwards them to subscribers. It is not the authority. If the relay goes away, the app still works locally, and the same app can connect to any other relay and carry on, because everything the relay knew can be rebuilt from the clients' logs.

That property, that you can swap the relay URL and nothing else changes, is the test applied to every feature. If something only works against one particular relay, it does not belong in the protocol.

## Who it is for

People who want to ship a connected app without promising to run its backend forever: hobby projects and tools for friends and clubs, developers who want their software to outlive them, and companies that would rather hand users their data than lock it in. The [README](../README.md) has the longer version, including what Vesta is *not* a good fit for.

It is not meant for fast-tick real-time games. A relay that stores JSON events over WebSockets is the wrong shape for physics-rate state, and bending the core toward that would make it worse for everything else. Turn-based and slow multiplayer is fine.

## Principles

1. Data belongs to the client. The relay stores and forwards signed events and does not look inside payloads. Business rules run in clients.
2. The relay is not an authority. It assigns a sequence number per channel and enforces the operator's policy (access control, quotas). Nothing else.
3. The protocol is the product. The C#, TypeScript, Python, Kotlin and Swift clients are peers; the wire format is the contract between them.
4. Offline first: clients keep a local cache and an outbox, and catch up by sequence number after reconnecting.
5. Conflict resolution is the app's decision. The SDK offers last-writer-wins and append-only building blocks; it does not pick a policy for you.
6. Relays are interchangeable, as described above.

## Who runs what

The repository publishes artifacts and operates nothing. It contains no cloud infrastructure and no deployment workflows. The relay ships as a container image for operators, and app developers only ever connect to a relay someone operates. Hosted relays (for example Atrium, a managed relay service) are built on the same image and the same public admin API as a self-hosted one, so there is no private extension to the protocol.

## Architecture

- `VestaCore` holds everything shared by relay and clients: message types, the event shape, signing, identity, projections and relay manifests.
- `VestaServer` is the relay: a WebSocket endpoint, an admin API, relay-to-relay discovery endpoints and PostgreSQL storage.
- The client libraries add a local cache, an outbox for offline publishing, relay selection and recovery.

Two event types keep responsibilities apart. A `VestaEvent` is authored and signed by a client. A `SequencedEvent` wraps one with what the relay adds (its sequence number and receive time). They are separate types, composed rather than inherited, so that code cannot confuse what a client claimed with what the relay recorded.

Storage is split by workload. Appending events, range reads and change notification are the hot path and use Npgsql directly (including `LISTEN`/`NOTIFY`). Metadata such as channels, access control and app settings is ordinary relational data and uses EF Core. Clients store events in SQLite and can export them as JSON Lines. Both sides implement the same `IEventStore` abstraction.

## Protocol decisions

**Ordering.** The server's per-channel sequence number is the one authoritative order. There is no separate cursor concept: a position in a channel is a sequence number. The client's wall-clock timestamp is only used as the tie-breaker for last-writer-wins. Event ids are UUID v7.

**Signing.** The signature is an Ed25519 signature over the RFC 8785 canonical JSON of every client-authored field except the signature itself. Canonical JSON gives every language the same bytes to sign. The sequence number, receive time and `metadata` are added or changed after signing and are therefore not covered.

**Identity.** A client id is derived from its public key (`base64url(sha256(publicKey))`, first 22 characters). The relay checks that the key sent in `HELLO` derives to the announced id and that each published event comes from that id. Announcing a key proves nothing by itself, so a client that supports it is challenged to sign a nonce before the relay grants it an identity, admin rights or a per-client connection allowance.

**Channels.** A channel id is a human-readable slug (`[a-z0-9][a-z0-9\-/]*[a-z0-9]`, at most 128 characters). In open mode a channel comes into existence on its first publish or subscribe. Channels can instead be created explicitly as public, private or broadcast, with admin, member and reader roles. An encrypted channel is a private channel on which the relay requires every app payload to be an encrypted envelope; see [encryption.md](encryption.md).

Implicit creation has a catch: anyone who knows a channel id can create it as private before the app first publishes there, and the app is then refused. Apps that derive channel ids from public data should create their open channels explicitly as soon as the id exists, and an operator can restrict channel creation per app.

**Apps and quotas.** An app id is one slug segment and is the namespace for its channels. Ids are not unique across relays, so clients also send a [fingerprint](protocol.md#which-app-a-client-is) derived from the id and the original owner key, and a relay turns away clients of an app it does not host. App versions are not part of it: every release would have to be registered on every relay, and nobody could do that once the developer is gone. Operators can require apps to be registered and can set quotas per app. Limit errors are classified identically in every SDK, so an app behaves the same against a managed and a self-hosted relay, and events a relay can never accept are dead-lettered instead of retried forever. Events refused only because the relay does not host the app are kept for one that does.

**Metadata flags.** Unsigned `metadata` carries `ttlSeconds` (excluded from catch-up once expired and swept later), `volatile` (relayed but never stored) and `replace`. See [events.md](events.md).

**Reserved namespace.** Channels under `vesta/` accept only `vesta.*` event types and cannot be created through `CREATE_CHANNEL`. They carry device groups and relay manifests.

## Building blocks in the SDK

**Projections.** An `EventReducer` folds a channel's events into state. `AppendOnlyLog`, `LwwRegister` and `LwwMap` cover the two policies most apps need, and checkpoints and snapshots avoid replaying a whole channel on every start. See [projections.md](projections.md).

**Identity backup.** Identities can be exported encrypted (Argon2id and AES-256-GCM) or written down as a 24-word recovery phrase, and a relay-held backup can be derived from an app, a username and a password. Moving a plaintext key through the relay was rejected: the relay would then hold a secret that lets it impersonate users. See [identity.md](identity.md).

**Device groups.** Several devices of one person can be linked by events on a reserved channel, with every device an equal peer. Private keys never move between devices. Membership depends on time: an event must be checked against the group as it was when the relay received the event, otherwise everything signed by a device that was later unlinked would be dropped.

**Relay independence.** An app is configured with its id, the owner's public key and a list of default relays. The owner can publish a signed relay manifest, and clients adopt only a manifest with a higher version. Relays can also find each other through an opt-in gossip protocol, and discovered relays are only offered to the user, never adopted automatically. When every known relay has failed, a recovery flow lets the user choose. See [relay-recovery.md](relay-recovery.md) and [protocol.md](protocol.md).

**Cryptographic helpers.** Shamir secret sharing and a generic sealed box are exposed for apps that encrypt to people rather than to a channel, with test vectors shared by all four SDKs.

## What is left out on purpose

- The relay does not validate payloads. Rules live in clients or in a small service you run that signs the authoritative events ([patterns.md](patterns.md)).
- There are no queries or joins. A channel is an ordered stream, and state is derived on the client.
- Large blobs are out. Payloads are JSON with a size cap, so keep media elsewhere and sync references.
- Encrypted channels have no forward secrecy: a removed member keeps what it already received. Key distribution also relies on X25519, which a large quantum computer would break; see [encryption.md](encryption.md#quantum-computers).
- Clients never switch automatically to relays they do not know. Choosing where data goes stays a user decision.
