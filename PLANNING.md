# Vesta — Planning

Compact working reference: what Vesta is, the decisions that must not be re-litigated, what is
done/open, how to release, and the quirks that bite when switching machines. Full historical
rationale (storage comparison, device-group phases, every TODO row, original milestones) is
archived at [docs/archive/PLANNING-2026-10-01.md](docs/archive/PLANNING-2026-10-01.md); user-facing
how-to lives in [docs/](docs/README.md). Code is the source of truth when docs disagree.

> **Not released: no real users yet**, so breaking changes are fine. The flag and what it means:
> [Release Status](.github/copilot-instructions.md#release-status).

## Vision

A protocol + runtime for networked apps where **the relay is like a git remote or torrent
tracker, not the authority**. Clients own their data (local SQLite log, self-sovereign Ed25519
identity); any relay can be swapped for another and the app runs unchanged.

### Target audience (decided 2026-10-28)

Vesta is for people who want to ship a connected app **without promising to run its backend
forever**. In order of priority:

1. **DIY / tinkerers** — side projects, tools for friends, clubs and households, IFTTT-style glue
   between a sensor and a dashboard. They cannot guarantee a server in five years and should not
   have to.
2. **Idealists** — the "software should outlive its maker" crowd (the *Stop Killing Games*
   sentiment, but for general applications): self-verifying logs, interchangeable relays, no
   dead-server lock-in, built in from the start.
3. **Companies seeking goodwill** — run a relay while it makes sense, hand users their data when
   it does not. They may self-host; Atrium is the convenience for those who would rather not.

**Explicitly not a target: fast-tick real-time games.** Without substantial refactoring (UDP /
binary transport, server-side simulation authority, tick-rate scheduling) a storing JSON-over-
WebSocket relay is the wrong shape, and we will not bend the core toward it. If it ever happens
it is a *separate flavour/version*, not a mode of this relay. Consequences: the docs use
general vocabulary (users, members, a trusted writer / service; not players, shopkeeper,
`mygame/`), the `README` has a "Who Vesta is for" + "Good fit / not a fit" table that says so,
and the #25–#32 hardening items below stay because they are general (ACL, limits, identity
proof) — they were merely *found* through a game evaluation. Turn-based / slow multiplayer is
fine and stays in the fit table. Atrium's hidden Realtime tier (its D10) remains scaffolded
and unpriced; its blurb no longer leads with games.

## Core principles (non-negotiable)

1. **Data belongs to the client.** The server stores and forwards signed, immutable events; it
   never interprets payloads (business logic is client-side).
2. **Server is a relay, not an authority.** It assigns per-channel sequence numbers and enforces
   operator policy (ACL, quotas) — nothing else.
3. **Protocol over platform.** Four reference SDKs (C#, TS, Python, Kotlin/Android) are peers; wire format is the
   contract.
4. **Offline-first.** Local cache + outbox; reconnect catch-up by sequence.
5. **Explicit conflict resolution.** SDK provides LWW/append-only primitives; apps choose.
6. **Endpoint fungibility.** Swap the relay URL (Atrium-managed ↔ self-hosted) and the app runs
   unchanged. This is the parity test for every feature.

## Boundaries

- **This repo is public and ships artifacts; it operates nothing.** No cloud infra, no deploy
  workflows, no cloud creds, and it never references Atrium internals.
- **Atrium** (`vesta_atrium`, proprietary, sibling folder) is the managed-cloud control plane. It
  consumes `VestaProtocol.Core` from NuGet and the relay image from GHCR, and talks to the relay
  only via `/admin/*`. Changing `VestaIdentity`, `Base64Url`,
  `AppId` (all in namespace `Vesta`), the `/admin/*` JSON, or the image contract (port 8080, non-root,
  `ConnectionStrings__Vesta`, `/health`, `/health/ready`) is a **cross-repo breaking change**.
- Relays are for **operators only**; app developers connect to one, never deploy one.

## Architecture

```
src/VestaCore     shared types, protocol messages, signing, projections, relay manifests
src/VestaServer   ASP.NET Core relay: WS /ws, /admin/*, /federation/*, /health*; Postgres
src/VestaClient   C# SDK (SQLite cache + outbox, relay directory, recovery picker)
clients/vesta-client-ts | vesta-client-py | vesta-client-android   peer SDKs (same behaviour, same tests)
examples/*        real apps proving the SDK (durable identity, local cache, offline, projection)
tests/*           xUnit; server integration tests use Testcontainers Postgres
```

- **Events:** `VestaEvent` (client-authored, signed) vs `SequencedEvent` (wraps it + server
  `sequence`/`receivedAt`). Composition, never inheritance.
- **Storage split:** raw Npgsql for the events hot path (append, range read, LISTEN/NOTIFY);
  EF Core for metadata (`channels`, `channel_access`, `apps`). Client side: SQLite. Export: JSON
  Lines. `IEventStore` is the abstraction (InMemory + Npgsql server-side, SQLite client-side).
- **Ordering:** server sequence = authoritative total order per channel (there is no separate
  cursor). Client wall-clock timestamp = LWW tiebreaker. Event ids are UUID v7.

## Protocol decisions

- Messages: HELLO/WELCOME, PUBLISH/EVENT/ACK, SUBSCRIBE, FETCH/EVENTS_BATCH, ERROR,
  CREATE_CHANNEL, GRANT_ACCESS/REVOKE_ACCESS, DELETE_CHANNEL (admin), REGISTER_APP. WELCOME carries an
  optional `features` list (`encrypted-channels`). Reserved `vesta.*` event types on app channels:
  `vesta.relay-manifest`, `vesta.channel-key-request`, `vesta.channel-key`. Details: [docs/protocol.md](docs/protocol.md).
- **Signing:** RFC 8785 JCS canonical JSON + Ed25519 over every client-authored field except
  `signature`; `sequence`, `receivedAt` and `metadata` are never signed. Libraries:
  `JsonCanonicalization` (C#), `canonicalize` (TS), `json-canonicalization` (Py).
- **Identity:** `clientId = base64url(sha256(publicKey))[:22]`. HELLO carries the public key;
  server verifies it derives to the announced `clientId`; PUBLISH must match the connection's
  `clientId`; signed events are verified. `Protocol:RequireSignedEvents=true` makes it strict. **HELLO alone proves nothing**: a client that sends
  `proofSupported` + `publicKey` is challenged (`CHALLENGE`/`PROVE`, #32) and only then gets an identity,
  admin status or a per-client-id connection cap; `Protocol:RequireHelloProof` makes it mandatory (off by
  default for old SDKs).
- **Positions belong to a relay epoch.** Every relay database has a random epoch (`relay_metadata`), sent in
  `WELCOME`; `HELLO.positions` carries the last sequence per epoch. SDKs expose one continuous *local* numbering
  per channel and translate at the wire. Design and rejected alternatives: *Relay moves* under Status.
- **Channels:** slug `[a-z0-9][a-z0-9\-/]*[a-z0-9]`, max 128; created implicitly in open mode;
  ACL modes open/private/broadcast via `CREATE_CHANNEL` (roles admin/member/reader); `encrypted: true`
  (private only) makes the relay require the `EncryptedPayload` envelope on every app event (#33). Soft-delete via `deleted_at`, hard-delete
  by `ChannelDeletionPrunerService` after a grace period.
- **Apps:** `AppId` = one slug segment, max 64. `REGISTER_APP` + `Protocol:RequireAppRegistration`
  gates everything per app (`UNKNOWN_APP`). Ten quotas in `AppQuotas` enforced hot-path +
  `AppQuotaPrunerService`; errors `QUOTA_EXCEEDED` / `RATE_LIMITED`.
- **App lifecycle (admin API):** apps are *soft-deleted* (`apps.deleted_at`) with their channels
  stamped with the same timestamp; restore undoes exactly that cascade. `AppDeletionPrunerService`
  purges after a grace period (default 7 d, opt-in); the id stays reserved until purge. Rename is
  deliberately absent: `AppId` is the immutable channel namespace. Quota alerts (`app_alerts`) are
  evaluated by the relay inside the quota sweep (80 % / 100 %); the relay never notifies — consumers
  (Atrium) poll `/admin/alerts`. Export is streamed JSON Lines (manifest + events); every mutating
  admin call lands in the durable `admin_audit` table. See `docs/server-configuration.md`.
- **Traffic control (admin API):** deleting an app also disconnects its subscribers (`UNKNOWN_APP`
  notice + close 1008; the SDK is one-app-per-connection). *Pause* (`paused_at`) refuses PUBLISH /
  CREATE_CHANNEL with `APP_PAUSED` — a transient limit in all three SDKs, so outboxes keep events
  until resume; reads keep working. *Throttle* (`throttle_per_minute`) is one shared per-app token
  bucket answering `RATE_LIMITED`, deliberately separate from `AppQuotas` so tier tooling (Atrium)
  never overwrites operator actions.
- **Metadata flags** (unsigned, in `metadata`): `ttlSeconds` (expires_at, excluded from
  catch-up, swept by `ExpiredEventCleanupService`), `volatile` (relayed, never stored),
  `replace`. See [docs/events.md](docs/events.md).
- **Reserved namespace:** `vesta/*` channels only accept `vesta.*` event types; `CREATE_CHANNEL`
  on them is rejected. Used by device groups (`vesta/identity/{groupId}`) and relay manifests
  (`{appId}/vesta/relays`).
- **Managed vs self-hosted parity:** limit errors must be classified identically everywhere
  (`VestaErrorCodes` / `classifyErrorCode` / `classify_error_code`; `OnLimited` / `limited` /
  `on_limited`; dead-lettering of permanently rejected outbox events).

## SDK primitives

- Projections (namespace `Vesta` + TS/Py mirrors): `EventReducer<T>`, `AppendOnlyLog<T>`,
  `LwwRegister<T>`, `LwwMap<K,V>`, `ProjectionCheckpoint`, snapshots via `IProjectionStore`.
  `Apply(SequencedEvent)` advances `LastSequence`; `ApplyLocal(VestaEvent)` does not.
  [docs/projections.md](docs/projections.md).
- Device groups (Phase 1 only): `IdentityLinkBuilder`, `DeviceGroupProjection`, `PairingPayload`,
  `VestaConnection.{CreateDeviceGroup,LinkDevice,JoinDeviceGroup,GetDeviceGroupMembers}Async`.
  Peer-equality trust; private keys never move. Phases 2–6 (revocation, rotation, cross-app,
  recovery, delegation) deferred; **server-mediated key transfer is rejected** (see archive).
- Identity backup & recovery (#30, `docs/identity.md`): `ExportEncrypted`/`ImportEncrypted` (Argon2id +
  AES-256-GCM), 24-word recovery phrase (BIP-39 wordlist on the raw seed), `RelayBackup` (key + channel from one
  Argon2id run over app/username/password). Byte-compatible across the three SDKs; the server-mediated
  plaintext key transfer stays rejected.
- Relay independence (#20): `VestaConnection` **requires** `VestaAppConfig { AppId,
  OwnerPublicKey, DefaultRelays }` (C# also accepts `(appId, ownerKeyBase64Url, params string[] relays)`);
  `RelayDirectory.CreateDefault` / `createDefault` / `create_default` caches under
  `~/.vesta/relays/`; owner-signed `RelayManifest` (`vesta.relay-manifest` events) adopted only
  for newer `version`; order = user override > manifest/escape fallbacks > app defaults.
  Default-on in all three SDKs: pass `appConfig`/`app_config` (+ `identity`) and the connection
  builds the directory, derives the client id and resolves relays itself. TS needs `vesta-client/node`
  imported to get file-backed stores (browsers fall back to `localStorage`, else in memory).
  `DiscoverRelaysAsync` and `PublishRelayManifestAsync` (`discoverRelays`/`publishRelayManifest`,
  `discover_relays`/`publish_relay_manifest`) wrap federation discovery and owner manifest publishing.
- **One namespace (0.2.0):** every public C# type in `VestaProtocol.Core` and
  `VestaProtocol.Client` is in `namespace Vesta;` (folders unchanged) so an app needs a single
  `using Vesta;`, matching `from "vesta-client"` / `from vesta_client import`. Package ids unchanged.
- **TS runtime (0.2.0):** `createSocket` is optional and defaults to the global `WebSocket`; engines
  `node >=22`, the `ws` peer dependency is gone (pass `createSocket` to use another implementation).
- Federation (#21): gossip pull over `/federation/{descriptor,peers,apps/{appId}}`, self-signed
  `ServerDescriptor`; dual opt-in (`Discovery:Enabled` + per-app `discoverable` column, never
  parsed from payloads). Discovered relays are **show-only**; `FederationClient` drops any whose
  `ownerClientId` mismatches the compiled-in owner key.
- Recovery (#24): `RelayRecoverySession` (headless state machine) after `RelayExhaustionPasses`
  (3) failed passes; console/web/loopback pickers in all SDKs; **never auto-adopts**.
  [docs/relay-recovery.md](docs/relay-recovery.md).
- Building blocks for encrypting to people (#35, 0.5.0): `Shamir` *k*-of-*n* over GF(256) and `Sealing` (a generic
  sealed box with caller AAD, HKDF info `vesta-seal-v1`), in all four SDKs with shared vectors. Pure functions, no
  protocol change. [docs/encryption.md](docs/encryption.md#building-blocks-for-your-own-schemes).

## Status

**Done:** TTL/metadata, projections (+ snapshots), ACL, signature verification, app registration
+ quotas, outbox/idempotency audit, channel delete + pruner, `/admin/*` HTTP API + GUI (challenge
→ Ed25519 sign → bearer; `Admin:BootstrapPublicKeys`), device groups Phase 1, relay
independence, federation, relay recovery, SDK publishing, **Android SDK (Kotlin, #34, unreleased)**, relay container image, CI, **admin v2**
(per-app dashboard, app soft-delete/restore/purge, JSON Lines export, quota alerts, audit log,
rate-limited `/admin/auth/*`, self-contained GUI with no CDN dependency).

**Open:** #14 observability (metrics, structured logging), #15 multi-server (scale-out sticky
sessions / shared rate-limit + token store); **the examples still pin the 0.2.0 SDK packages** (last checked
2026-12-02), so the Dependabot example bumps are real pending work, not waiting on a release: PRs #10 (C#
`ChatRoom.CLI`), #4 (npm, `chess-web` + `clipboard-ts`) and #3 (pip, `colorwheel-py` + `collab-edit-py`) are open,
and #3/#4 are a month old and probably target an older version than the current 0.4.3, so close and let Dependabot
reopen against the latest rather than merging them blindly. Merge each only after `examples.yml` is green for it. An
encrypted example app (an encrypted-channel demo, e.g. `examples/PrivateNotes` or an encrypted mode for
`ChatRoom.CLI`) is **unblocked** (encrypted channels have been published since 0.4.0) but needs those bumps first,
because an example must pin a published version that contains the feature. (#13 client READMEs: ✅ done — both have
getting-started, API, limits, persistence, snapshots, relay independence, federation and encrypted-channel sections.)

**Relay moves: positions tied to the relay that assigned them (built 2026-12-23, unreleased).**

- **The bug (external review of `464f15b`, confirmed end to end).** All four SDKs sent their last sequence to whichever
  relay they reached. A client at 100 joining a relay holding 1–5 asked for 101 onwards and got nothing. Every
  persistent store also has a unique (channel, sequence) with `INSERT OR IGNORE`, so new events whose numbers
  collided were dropped without an error. Automatic failover was enough to trigger it, as was a wiped database
  behind the same URL. It broke principle 6 (endpoint fungibility).
- **Design.** (1) *Relay epoch*: a random id in the new `relay_metadata` table, created at first start and shared by all
  instances on that database. `WELCOME.serverId` could not be used: it changes on every restart. (2) *HELLO offers a
  position per known epoch* (`positions`), because the client speaks before it knows who answered; `lastSequences` stays
  as the fallback for old relays. (3) *Ahead means elsewhere*: a position above the last assigned sequence is
  treated as 0 by the relay, and `WELCOME.latestSequences` lets the client agree. This also helps old SDKs, and catches
  a rolled-back database that kept its epoch. (4) *Local sequences*: `SequenceTranslator` (one per SDK, same logic and
  tests) maps relay numbers to one continuous numbering per channel, stored as a short list of
  `TimelineSegment(epoch, relayStart, localStart)`.
- **Why local sequences** rather than keying stored events by (relay, channel, sequence), as the review suggested: that
  leaves no order across relays, so `getEvents(from)`, `LastSequence`, snapshots and every app that pages the store
  would have needed a composite position. With local numbers none of those APIs change, snapshots need no
  migration, and an existing database is valid as it is (its numbers become the first segment).
- **Also rejected:** the relay URL as identity (one relay can have several URLs, and a wipe keeps the URL; used only for
  relays without an epoch); sending HELLO without positions and subscribing after WELCOME (an extra round trip on every
  connect); clearing the local cache on a move (throws away the user's only copy).
- **Not changed:** the outbox is still cleared after the insert without checking that a row was written. The
  collision was the reason inserts were lost, and `INSERT OR IGNORE` reports success either way.
- **Limits.** (a) History is not copied unless the app opts in (*History copy* below), and then only by returning authors. (b) A database from before this
  change whose *first* connection afterwards is to a different, longer-numbered relay is still taken at its word,
  because nothing recorded where its numbers came from. (c) A restored backup needs its epoch cleared
  (`docs/operating-a-relay.md`), or a client that returns after the relay has passed its position skips the
  events in between. (d) Custom event stores must implement the two optional timeline methods to remember moves across
  app restarts. (e) Delivery is at least once across moves; custom counting reducers must deduplicate by id.
- **Found on the way:** in TS, Python and Kotlin a `volatile` event (sequence 0) or a `FETCH` of old events moved the
  catch-up position *backwards*, causing needless re-delivery on the next reconnect. Received events now only move it
  forward; `updateSequence` still sets it to any value. `NpgsqlEventStore.GetLatestSequenceAsync` returned the highest
  *surviving* sequence, which drops when events expire; it now reads `channel_sequences`.
- **Release order:** either side can ship first. The full fix needs both; a new relay alone already delivers
  to old clients whose position is above its own numbering, but their stores still drop the colliding events.

**History copy: an app-level opt-in to bring history to a new relay (built 2026-12-23, unreleased).** First step of
Feature C. How to use it and what stays behind: `docs/protocol.md`, *Copying history to a new relay*.

- **Off by default, chosen by the app developer** (`VestaAppConfig.HistoryCopy` = `Off` | `OwnEvents`, plus a per-event
  filter), because some apps must not have old data brought back and some projections cannot take it late.
  `All` (other people's events) is deliberately not in the enum yet: it needs Feature B and its threat review.
- **No per-app flag on the relay**, although first proposed. A copied event is an ordinary signed publish by its author, so
  the relay could not enforce the flag. It would also have to be set by the owner on every new relay, which fails exactly
  when the owner is gone. Instead the *operator* can withdraw the `history-copy` feature
  (`Protocol:AllowHistoryCopy`), which well-behaved clients respect. `All` can and should have a real relay-side flag.
- **Only events this device published.** TTL and `replace` are unsigned hints that only the publisher still sees (the
  relay never returns them), so the store decides at ACK time (`StoreOwnEventAsync`). Events cached by older SDKs have
  unknown hints and are never copied.
- **Sent without `replace`.** With it, copying an old status after a new one was published would delete the new one.
- **Private history never lands in a public channel.** The first publish on a new relay creates a channel implicitly as
  *public*. `WELCOME.privateChannels` is remembered per relay, and unknown counts as private.
- **Progress per relay** is `TimelineSegment.CopiedThrough`, saved per event. Three `QUOTA_EXCEEDED` in a row stop the
  copy without moving past them; a single one is skipped as an oversized event.
- **Stores now save the position separately** (`positions` table) instead of deriving it from the highest stored event.
  Otherwise a relay holding copies of known events would re-deliver them on every connect.
- **Fixed on the way:** the C# outbox dropped `metadata`, `replace` and `volatile`, so an expiring event published offline
  became permanent (Python dropped `volatile`). A volatile event queued offline was re-sent on every connect, because it is
  never ACKed (TS, Kotlin); all four now send it once. `SqliteClientEventStore` (C#) now locks its shared connection.
- The leak of *new* private events after a move, found while building this, is fixed: see the next entry.

**Private channels across a move (built 2026-12-23, unreleased; security fix).**

- **The bug (reproduced against real relays, existed since relay independence).** Channels are not carried over by a
  move, and the first publish on a new relay creates the channel implicitly as public. Events for a private channel,
  including queued offline ones, were readable by anyone after a failover. Encrypted channels leaked only metadata.
- **Design.** The client remembers which channels any relay has called private (sticky on `TimelineSegment.Private`; a
  zero-length segment keeps it for a channel without events) and publishes to them with `PUBLISH.private`. The *relay*
  refuses with `CHANNEL_NOT_PRIVATE` before anything is created. Refused events return to the outbox.
- **Why the relay checks**, not only the client: WELCOME is a snapshot, and a channel can be deleted, purged or not yet
  created by the time of a publish. A client-only check would also never notice that the admin has re-created it.
- **Why true is sticky:** if the same relay later says "not private" (channel purged, app re-registered), forgetting
  would publish the next event openly. `AllowPublicChannel` is the deliberate way out.
- **Fail closed on old relays** (no `private-publish`): events are held although the channel may well be private. The
  alternative is a silent leak that cannot be undone. **Consequence:** ship the relay before the SDKs, and do not
  roll a relay back below this version once SDKs that have learned private channels are out.
- **Rejected:** re-creating the channel automatically (clients do not know the member list, and any member could make
  itself admin); throwing from publish (would lose events in apps that do not catch it, against offline-first).
- **Still open:** (a) carrying channel definitions and member lists to a new relay, for example as an admin-signed event the
  admin's SDK replays; needed before a move is painless for apps with private channels. (b) `private` does not say
  *whose*: on an open relay a stranger can create the channel first. (a) with a pinned admin key would close this.
  (c) C# does not re-subscribe channels added with `SubscribeAsync` after a reconnect, so it only learns from an
  `ACK` that such a channel is private; the other SDKs do.

**Open: versions and compatibility (noted 2026-12-23, not started; do before the release flag becomes YES).**

- **Today:** neither `HELLO` nor `WELCOME` carries a version, so a relay cannot tell which SDKs are in use or refuse a broken
  one. Compatibility rests on habit: new fields are optional, unknown fields are ignored, and clients check
  `WELCOME.features`. No test runs old SDKs against a new relay or the reverse.
- **Bug (confirmed on a running relay):** an unknown message `type` drops the connection. Deserialization throws
  `JsonException` before the `UNKNOWN_MESSAGE` reply in `ProtocolHandler` can be reached. From reading the code, the C#
  and Python SDKs also drop the connection on an unknown message; TS and Kotlin ignore it.
- **Proposed:** (1) a protocol version number in `HELLO` and `WELCOME`, raised only for breaking changes, with a clear
  "please upgrade" error on mismatch; (2) client name and version in `HELLO` (`vesta-ts/0.6.0`) for logs and statistics
  only, never for behaviour, because a client can send anything; (3) the relay and all SDKs survive unknown messages.
  Clients released without (1) and (2) can never be identified later.
- **At release:** add tests of old SDKs against a new relay and the reverse.
- **Optional cleanup while unreleased:** remove the code that only serves older versions: telling relays without an epoch
  apart by URL, holding private events back from relays without `private-publish`, and upgrading old local databases. The
  release-order notes in the entries above can go too.

**Open: Android SDK and `examples/todo-android` (#34)**, as of 0.4.3 (2026-12-02):

- **Compose relay picker.** The SDK ships the headless `RelayRecoverySession` (a `StateFlow` snapshot plus
  `retry` / `discover` / `adopt` / `useManual` / `clearOverride`) but no view; an app must build its own dialog.
  A reference Compose dialog would complete the relay-recovery story on Android. (The todo example uses a single
  compiled-in relay and no `VestaAppConfig`, so it never shows one.)
- **Member removal in the example.** `REVOKE_ACCESS` exists in the SDK (`revokeAccess`) but the todo app cannot remove
  a member. Needs a "remove" action in the People dialog, an owner-published `member-removed` event so the list view
  drops the member, and a decision about the removed member's local copy (they keep what they already read).
- **Instrumented tests are not in CI.** The 6 `AndroidKeystoreFileCipherTest` cases need an emulator
  (`gradlew :vesta-client:connectedDebugAndroidTest`). Options: `reactivecircus/android-emulator-runner` on a Linux
  runner (slow, needs KVM), or run them locally before each Android release. Until then, run them by hand whenever
  `AndroidKeystoreFileCipher` or anything else platform-bound changes.
- **Real-relay tests are not in CI.** `RelayInteropTests` (library) and `TwoUserFlowTests` (example) are skipped
  unless `VESTA_RELAY_URL` is set. CI could start the relay image as a service container
  (`UseInMemoryStore=true`) and set it, which would also exercise the SDK against the released relay image.
- **Room-based event store.** `SqliteClientEventStore` uses the platform SQLite directly; apps that already use Room
  have to implement `ClientEventStore` themselves.
- **`VestaTestClient`-style test helper for Kotlin**, so app developers can test against a fake relay without
  Robolectric or a real one (the library's own tests use a private `FakeSocketFactory`).
- **Todo example, smaller:** list renaming, deleting a list for everyone, end-to-end encrypted lists
  (`createEncryptedChannel` exists; lists are currently private to members but readable by the relay operator), and
  UI polish (dark theme check, tablet layout). Only the phone layout on one emulator has been seen.
- **TS `disconnect()` with the default `autoReconnect`** schedules a reconnect when the socket's `close` event arrives
  (reproduced with a fake socket); contradicts its doc comment. C# and Python not yet checked. Kotlin is unaffected.

**Hardening** (originally surfaced by a multiplayer-game-with-store evaluation, kept because every
item is general: signature verification, ACL, or operator-configurable limits, never payload logic;
games themselves are not a target, see *Target audience*):

- **#25 Channel write control.** ✅ **Done** (relay + docs + SDK types/docstrings; `ChannelWriteControlTests`,
  `NpgsqlChannelAccessStoreTests` against Postgres):
  `reader` role (`admin|member|reader`) and `broadcast` visibility (anyone subscribes/fetches, only
  members/admin publish; never implicit). `IChannelAccessStore.CanPublishAsync` is the write check
  (PUBLISH, volatile included); `CanAccessAsync` stays the read check for SUBSCRIBE/FETCH/HELLO. Visibility
  and role are free text columns, so **no migration**. `{appId}/vesta/relays` is owner-only-write for
  registered apps (`EnsureManifestPublisherIsOwnerAsync`). Write control is only as strong as the identity
  behind it — sound with `RequireSignedEvents=true`; read control is proof-backed with `RequireHelloProof=true` (#32). **Still open:** admin GUI could show role
  per member; Atrium `AppDetail` should display the new values (Atrium `RelayChannelMember.Role` /
  `RelayChannelSummary.Visibility` are plain strings, so nothing breaks).
- **#26 Trusted-writer recipe (docs).** ✅ **Done:** `docs/patterns.md` (indexed in `docs/README.md`) — service
  identity + `broadcast` channel + pinned signer key checked in every reducer, request/confirm purchase
  flow, what the relay never validates, `receivedAt` for time, and the developer-abandons case. It needed
  receive-side verification in every SDK, so `verifyEvent` (TS) and `verify_event` (Python) were added
  alongside C# `EventSigner.VerifyEvent` (tests: `verify-event.test.mjs`, `test_verify_event.py`).
  **Still open:** none for the relay. ✅ **Owner-only channel creation** (`apps.owner_only_channel_creation`,
  `PATCH /admin/apps/{id}/channel-creation`, enforced in `HandleCreateChannelAsync` and, for the implicit create,
  in `EnforcePublishQuotasAsync` via `GetVisibilityAsync`; `OwnerOnlyChannelCreationTests`). Decisions: a separate
  operator-set flag rather than a field of `AppQuotas` (quotas are replace-all, so a platform rewriting quotas would
  clobber a policy); a bool, not an `owner|anyone` enum, since there are only two states; operator-only because
  `REGISTER_APP` has no spare field and a wire change would touch all three SDKs for no client-visible gain
  (denials are plain `ACCESS_DENIED`). A stranger's *volatile* publish to a channel that does not exist yet is also
  denied. Left open: Atrium does not call the endpoint yet (see its PLANNING); an optional `examples/Shopkeeper` demo.
- **#27 Relay baseline limits.** ✅ **Done** (`Protocol:Defaults`, `RelayBaselineLimiter`,
  `BaselineLimitsTests`; documented in `docs/server-configuration.md`): default `PublishRatePerMinute`
  (600, per `(app, client)`, also for unregistered apps; an app quota wins),
  `MaxChannelsPerClientPerApp` (100, distinct channels published to — deliberately not "implicitly
  created", which would need a per-publish store lookup), `MaxSubscriptionsPerConnection` (100, new
  `CONNECTION_LIMITED`, classified in all three SDKs as a non-transient, non-event-fatal limit),
  `MaxConnectionsPerIp` and `ConnectionAttemptsPerMinutePerIp` (HTTP 429 before the upgrade; **off by
  default** because behind a proxy without `ForwardedHeaders:Enabled` every client shares one IP — Atrium's
  relay stack does not set it yet). `MaxConnectionsPerClientId` (10) was added with #32 and counts only
  proven connections.
  Relay-wide defaults for the other quotas (payload size etc.) are unchanged (null = unlimited).
  **Deviations from the original plan:** (1) the per-IP limits ship **off** — enabling them requires
  `ForwardedHeaders:Enabled` on the relay first, otherwise they cap every user behind the proxy at once
    (users behind one NAT also share an IP); (2) `MaxConnectionsPerClientId` waited for #32 because
  without a key proof it would let anyone lock out a known client id; (3)
  `MaxChannelsPerClientPerApp` counts distinct channels published to rather than implicitly created
  ones, and `HelloRatePerMinutePerIp` became `ConnectionAttemptsPerMinutePerIp` (enforced at the
  upgrade, before HELLO).
- **#28 Catch-up at scale.** ✅ **Server done:** `Protocol:MaxFetchLimit` (default 1000) clamps
  `FETCH`, and HELLO / SUBSCRIBE catch-up now pages in consecutive `EVENTS_BATCH` frames instead of
  silently truncating at 100 (`ProtocolHandler.SendCatchUpAsync`; `CatchUpPagingTests`). The SDKs already
  apply multiple batches, so catch-up needs no SDK change. ✅ **SDK paging helper:**
  `FetchAllAsync` (C#) / `fetchAll` (TS) / `fetch_all` (Python) page a manual `FETCH` to the end. Decisions: it
  stops on an **empty page**, not a short one, because the relay's clamp is invisible to the client (costs one
  extra round trip); batches and errors are matched by channel id, so it must not run beside a catch-up
  `SUBSCRIBE` for the same channel (documented, not enforced); the relay now puts the `channelId` on FETCH
  rejections (`ACCESS_DENIED`, `CHANNEL_DELETED`, `INVALID_CHANNEL`, `UNKNOWN_APP`, `APP_NOT_ALLOWED`) so a
  failed page is attributable. Tests: `FetchAllTests` (C#, scripted loopback relay), `fetch-all.test.mjs`,
  `test_fetch_all.py`. `VestaTestClient` was left alone (test-only client). ✅ **(b) fixed:** the one-shot
  `GetDeviceGroupMembers` helpers resolved on the first batch, wrong for a channel larger than `MaxFetchLimit`; they
  now `FetchAll` the identity channel and replay it (`DeviceGroupMembersTests`, `device-group-members.test.mjs`,
  `test_device_group_members.py`). Behaviour change: they no longer subscribe (the result is a snapshot, no live
  channel is left behind), the timeout is per page (default 10 s, was 5 s overall), and a relay that does not answer
  now throws instead of silently returning an empty group; an empty channel answers at once. ✅ **(c) done:**
  `docs/patterns.md` § Durable state and presence: separate channels (what goes volatile / replace / TTL, why presence
  gets its own channel, snapshot the durable projections but not presence, retention means a snapshot only helps a
  returning client so authority services republish a checkpoint).
- **#29 Realtime quota fields.** ✅ **Done** (`AppQuotas.MaxConnections` / `VolatileRatePerMinute`, `apps`
  columns `max_connections` / `volatile_rate_per_minute` via migration `AddAppRealtimeQuotas`, Npgsql store,
  admin GUI quota list; `RealtimeQuotaTests`, `NpgsqlAppStoreQuotaTests`; `docs/server-configuration.md`).
  `volatile_rate_per_minute` gives volatile events a bucket of their own (keyed `(app, client)`, `*v:` prefix);
  **null keeps the old behaviour** (volatile shares the publish bucket), so apps that set nothing — including
  every Atrium tier — are unchanged. `max_connections` counts connections that *joined* the app (first
  SUBSCRIBE / CREATE_CHANNEL / PUBLISH / HELLO channel) until disconnect; over the cap = `CONNECTION_LIMITED`.
  The `/admin/*` JSON gains `maxConnections` and `volatileRatePerMinute` automatically (additive).
  **Cross-repo:** `PATCH /admin/apps/{id}/quotas` is replace-all, so a client that does not know the new
  fields (older Atrium) resets them to null on every call; Atrium's `RelayAppQuotas` now mirrors them.
  **Still open:** the connection count is per relay process and unlocked (can overshoot a little; multi-host
  needs the shared backend of #15). ✅ **`max_connections` alerts + dashboard meter** (`connections` alert metric from
  the `AppQuotaPruner` sweep, `joinedConnections` on `GET /admin/apps/{id}`). Decision: the alert observes the
  **peak** joined count since the last sweep (`ConnectionManager.NoteJoined`/`TakePeakJoined`, tracked only for
  apps with a `max_connections` quota), not a snapshot, because a 5-minute sample would miss a game's login
  spike; the cost is that an alert clears one sweep late. Atrium's hidden Realtime tier now uses both quotas with
  indicative values (see its D10).
- **#30 Identity backup primitives.** ✅ **Done** in all three SDKs (`IdentityBackup` / `RelayBackup` /
  `RecoveryPhrase` in `VestaCore`; `vesta_client/backup.py`; `clients/vesta-client-ts/src/backup.ts`; new
  `docs/identity.md`, indexed). Encrypted export: Argon2id (64 MiB, 3 passes, p=1) → 64 bytes, first 32 =
  AES-256-GCM key, `clientId` bound as AAD, versioned JSON blob, NFKC password, cost caps on import (512 MiB /
  10 passes). Recovery phrase: 24 words, BIP-39 wordlist + checksum on the raw seed (no PBKDF2), BIP-39
  vectors in tests. Relay-stored backup: **lookup-id decision** — one Argon2id run over `(appId, username,
  password)` with a deterministic salt gives both the key and the channel (`vesta/identity-backup/{hex32}`,
  bytes 32–47), so neither the channel nor the user list is enumerable; published as a signed `replace` event
  of type `vesta.identity-backup`; `Restore` derives once, ignores foreign salts/costs and junk. Blobs, phrases
  and channels are **byte-for-byte interchangeable** (a Python-made blob and channel id are fixed vectors in the
  C# and TS tests; `IdentityBackupRecoveryFlowTests` runs the whole flow through a real relay). Python now
  needs `cryptography>=44` (Argon2id). **Gotcha:** NSec's `Argon2Parameters.MemorySize` is in KiB, not bytes
  — the cross-language vector caught it. ✅ **One-call recovery:** `VestaConnection.RecoverIdentityAsync` /
  `recoverIdentity` / `recover_identity` derive the keys, connect with a throwaway identity, page the backup
  channel with the #28 `FetchAll` helper and return the identity (or null), plus `RestoreIdentityAsync` /
  `restoreIdentity` / `restore_identity` on an existing connection. Decisions: it lives on `VestaConnection`, not on
  `RelayBackup`, because `VestaCore` has no client; the TS version loads `backup.js` with a dynamic `import()` so
  the Argon2 + word-list code stays out of bundles that never recover, and the Python version derives in a worker
  thread (about a second of CPU); wrong password and unknown username are both `null`, so recovery never leaks
  which usernames exist. Tests: `RecoverIdentityTests`, `recover-identity.test.mjs`, `test_recover_identity.py`
  (scripted relay with a real backup event). **Gotcha:** the Python SDK's best-effort peer-cache refresh makes a
  real HTTP call after any connect, which stalls `asyncio.run` for seconds on Windows when the relay URL is fake;
  tests patch `_refresh_peer_cache`. **Still open:** `VestaTestClient`; a UI/UX path (when to prompt, "pair a
  second device" nudge) belongs to the game / #31; the relay may prune `vesta/identity-backup/*` (not an app
  channel, so app retention does not apply) — decide a retention rule; password rotation leaves the old blob.
- **#31 Developer-hosted accounts.** ✅ **Done** (`examples/AccountServer`, `tests/AccountServer.Tests`, SDK
  support in all three languages, `docs/identity.md` § Developer-hosted accounts, root README). Goal: a game
  can require account + password so a player's identity follows them across devices and survives the
  developer abandoning the game. **Decisions:** (1) the account server stores an *opaque* blob and a verifier
  and **never sees the password or key**: the client derives `AuthSecret = HMAC-SHA256(material,
  "vesta-account-auth-v1")` from the same Argon2id output that encrypts the blob (`RelayBackup.AuthSecret`,
  `ExportBlob`, `ImportBlob` / `auth_secret`, `export_blob`, `import_blob` / `authSecret`, `exportBlob`,
  `importBlob`; shared vector `CLrdKDSa…jcQ` for `("game","alice","pw", 256 KiB, 1 pass)`); rejected
  alternative: sending the password (or a key-derived value that doubles as the key) to the server, which
  would let a breach decrypt identities; (2) I reused `RelayBackup` instead of a new type, because the
  derivation is identical and none of this was released yet; (3) the example has **no Vesta dependency** (so
  it builds against any SDK version and is not in `examples.yml`'s published-package matrix) and is tested
  from a separate project, since a second top-level `Program` cannot share an assembly with
  `VestaServer.Tests`'s; (4) the server verifier is `SHA-256(salt ‖ authSecret)` (the secret is already 256-bit
  random, so a slow hash adds nothing), stateless re-authentication on every call, identical `401` for unknown
  user and wrong secret, throttle 10 failures/user and 50/address per 15 min. **Known trade-offs:** a
  per-username throttle lets anyone lock a known username out for 15 minutes; a leaked database equals a
  leaked backup file (offline guessing, one Argon2id run per guess); signup is unthrottled. **Still open:**
  session tokens, email/recovery flows, signup abuse protection and a database are deliberately left to the
  game; an Atrium-managed account service is listed under Atrium's Later; the minimal API rejects an
  inferred body on `DELETE` (500 until `[FromBody]` is added).
- **#32 HELLO key-possession proof.** ✅ **Done** (core + relay + C#/TS/Python SDKs + docs; `HelloProofTests`
  in VestaCore/VestaServer, `HelloProofHandshakeTests` (C#), `hello-proof.test.mjs`, `test_hello_proof.py`).
  `HELLO` only checked that the announced `PublicKey` derives to the `clientId`, so a client id was a mere
  claim: anyone who knew a member's `clientId` + public key (both visible in event streams) could read
  their private channels, and an operator's (public) admin key announced in HELLO made a connection a
  server admin over WS (`DELETE_CHANNEL`). Now a client sending `proofSupported` + `publicKey` gets
  `CHALLENGE { nonce }` and answers `PROVE { signature }` over `vesta-hello-v1\n{nonce}\n{clientId}`
  (`HelloProof`; shared test vector in all three SDKs); no identity exists until it passes. Compatible by
  design: legacy clients are never challenged (older relays ignore the flag), `Protocol:RequireHelloProof`
  (default **off**) rejects clients that cannot prove and blocks everything but HELLO/PROVE until proven.
  **Behaviour change:** server-admin promotion over WebSocket now requires the proof (the old path was a
  privilege escalation); `DeleteChannelTests` do the proof. Also fixed: a failed HELLO no longer leaves the
  claimed `clientId` on the connection, and a repeated HELLO clears subscriptions/admin/identity.
  **Still open:** none for Atrium's relay: `server-v0.3.1` is released and Atrium's params pin it with
  `requireHelloProof = true` (its `vesta-provision.js` answers `CHALLENGE`, smoke-tested 2026-10-26); only the
  deploy remains, and proof binds the connection, not each message, so a TLS-terminating
  middlebox could still relay a live session; the federation HTTP and `/admin` surfaces are unchanged;
  `VestaTestClient` does not do the proof.
- **#33 Per-channel encryption.** ✅ **Done end to end, 2026-10-29: A (relay), B (primitives), C (SDK glue), D (Atrium: per-tier caps, meter, pricing); released as SDK `0.4.0` / `server-v0.4.0`.** Post-quantum follow-up: #36.
  (Audience decision 2026-10-28, design 2026-10-29.) Today every payload is stored in the clear, so the
  relay operator (and anyone with
  the database, and any *stranger's relay a user fails over to*) can read it; the README's fit table says
  so. The decision is that confidentiality is **configurable per channel**, not per app and not
  relay-wide: most channels (a noticeboard, presence) gain nothing from it, and encrypted channels cost
  more to operate (no readable export, key-distribution traffic, no payload-shape debugging), so an
  operator must be able to count and price them. **TLS is not this**: `wss://` protects the pipe and is
  already required (see *Mobile & TLS* below); #33 is about the relay never seeing plaintext, which is
  what makes relay fungibility safe for private data.

  **Design (reviewable, each bullet is a decision):**
  1. **Flag, not mode.** `CreateChannelMessage` gains `bool? Encrypted = null` (additive). `encrypted`
     **implies `private`** (keys are distributed by membership, so `public`/`broadcast` + encrypted is
     meaningless; relay rejects the combination with `INVALID_CHANNEL`). Never implicit, like `broadcast`.
     Stored as `channels.encrypted` (generated migration), returned on `GET /admin/channels*` and
     `GET /admin/apps/{id}` as `encryptedChannels` (count). `WELCOME` gains `features: ["encrypted-channels"]`
     (additive) so an SDK **refuses** to create an encrypted channel against a relay that does not advertise
     it — an old relay would silently ignore the unknown field and store plaintext.
  2. **Relay enforces shape, never content.** A `PUBLISH` to an encrypted channel must have a payload of
     exactly `{ "enc": 1, "kid": <int>, "n": "<b64url 12 B>", "ct": "<b64url>" }` or be a `vesta.*` control
     event; anything else → `ERROR { code: "ENCRYPTION_REQUIRED" }`. This is a cheap guard against a
     misconfigured client leaking plaintext, not a security boundary. Everything else on the relay is
     unchanged: `sequence`, `replace`, `volatile`, `ttlSeconds`, idempotency on `id`, ACL and signature
     verification all operate on cleartext fields. **`eventType` stays in the clear** (it drives `replace`
     and projections). Apps that must hide it publish one opaque type and carry the real type inside the
     plaintext, accepting coarser `replace`; documented, not special-cased.
  3. **Payload crypto.** AES-256-GCM (already in all three SDKs from #30 — deliberately not XChaCha, which
     Python `cryptography` lacks), 96-bit random nonce, AAD = `"vesta-enc-v1\n{channelId}\n{eventId}\n{eventType}"`
     so a ciphertext cannot be re-homed under another event. Plaintext is the canonical-JSON app payload.
     Signing is unchanged: the Ed25519 signature covers the ciphertext object, so authorship is still
     verifiable by the relay and by non-members. Random-nonce budget (2^32 per key) is enforced by
     rotation, not counting.
  4. **Keys.** A channel key is 32 random bytes with an integer `epoch` (= `kid`), starting at 1. Each
     identity gets an X25519 keypair **derived from its Ed25519 seed**, `HKDF-SHA256(ikm = seed, salt = "",
     info = "vesta-x25519-v1")` — derived, not converted, because Ed25519→X25519 conversion is not available
     in NSec / `cryptography` without extra libraries, and the derived public key is what gets announced
     anyway. Private keys never move, consistent with device groups.
  5. **Distribution — the relay stores no public keys** (`GRANT_ACCESS` is by `clientId`, a hash), so the
     sketch's "admin reads members' keys from `channel_access`" does not work. Instead, on the channel
     itself: a member publishes a signed `vesta.channel-key-request { x25519PublicKey }` (its `clientId`
     is derivable from the Ed25519 key in the signature check, so the request is self-authenticating); an
     **admin** answers with `vesta.channel-key { recipient, keys: [{ epoch, epk, n, ct }] }` where each key
     is sealed ECIES-style (ephemeral X25519 `epk` × recipient key → HKDF → AES-256-GCM). A new member
     receives *every* epoch so it can read history; after rotation existing members receive only the new
     one. Ordinary (non-`replace`) events; they ride the normal catch-up. **Admin must be online** to onboard
     a member; an admin may pre-seal for `initialMembers` when it already knows their X25519 keys (invite
     flow below). Recipients accept `vesta.channel-key` only from admins they trust: the **app passes the
     admin public key(s)** when opening the channel (exactly the trusted-writer pattern), or an invite
     (`ChannelInvite`, a `PairingPayload`-style b64url of `channelId + adminPublicKey + inviteeHint`) carries
     it. No trust-on-first-use.
  6. **Rotation & revocation.** Rotation = new epoch sealed to the remaining members. It is only
     meaningful with a `REVOKE_ACCESS` message, **which does not exist yet** — add it in the same release
     (admin-only, mirror of `GRANT_ACCESS`, audited). Revoked members keep what they could already read
     (no forward secrecy; accepted — they had it on disk anyway). Device groups: a member's other devices
     are separate `clientId`s and request keys themselves; the app treats the group as one person.
  7. **SDK surface (names tentative, identical in all three).** `connection.OpenEncryptedChannelAsync(
     channelId, adminPublicKeys, keyStore)` subscribes, sends the key request, decrypts incoming events
     (`EVENT`/`EVENTS_BATCH`) and encrypts on `PublishAsync`; `IChannelKeyStore` is **pluggable** like
     `IProjectionStore` (SQLite default on .NET, file / `localStorage`-`IndexedDB` in TS, file in Python)
     so mobile SDKs can back it with Keychain / Android Keystore. Projections get a decrypt step before the
     projector (`EncryptedReducer<T>` wrapper or a hook on `EventReducer`); local snapshots store plaintext
     (the device holds the key). Events that fail to decrypt (unknown epoch yet) are **buffered** until the
     key arrives, then applied in sequence order. Shared byte-exact vectors as in #30: X25519 derivation,
     sealing, payload encryption.
  8. **Rejected alternatives.** Relay-held or relay-escrowed keys (relay becomes the authority); app-wide
     encryption (every presence heartbeat pays); encrypting the whole event (breaks sequencing, `replace`,
     idempotency); Ed25519→X25519 conversion (library gaps); per-message ratchets / MLS (forward secrecy is
     out of scope for v1 and the operational cost is disproportionate for the audience); public/broadcast
     + encrypted (no membership → no key distribution).
  9. **Phasing.** (A) relay: flag, `REVOKE_ACCESS`, shape check, `features`, admin exposure,
     `max_encrypted_channels` quota → `server-v0.4`; (B) SDK primitives + vectors in all three; (C) key
     distribution events + `OpenEncryptedChannel` + an example (`examples/PrivateNotes` or an encrypted
     mode for `ChatRoom.CLI`) + `docs/encryption.md` (new file, indexed) → SDK `0.4.0`; (D) Atrium quota
     / add-on. A and B are independent; C needs both.

  ✅ **Phase A shipped (2026-10-29, released as `server-v0.4.0` / SDK `0.4.0`).** `CreateChannelMessage.Encrypted`
  (`bool?`, omitted when false so old relays see the old wire shape), `RevokeAccessMessage` (`REVOKE_ACCESS`),
  `WelcomeMessage.Features` (`["encrypted-channels"]`, `RelayFeatures` constants), `EncryptedPayload.IsEnvelope`
  (VestaCore, shared by relay and C# SDK), `channels.encrypted` + `apps.max_encrypted_channels` (migration
  `AddEncryptedChannels`), `IChannelAccessStore.{IsEncrypted,RevokeAccess,CountEncryptedChannelsByApp}Async`,
  `ChannelSummary.Encrypted`, `AppQuotas.MaxEncryptedChannels`, admin JSON `encrypted` / `encryptedChannels`,
  new error code `ENCRYPTION_REQUIRED` (classified event-fatal, not a limit, in all three SDKs). SDKs:
  `CreateChannelAsync(..., encrypted:)` / `createChannel({ encrypted })` / `create_channel(encrypted=)` refuse
  (throw) unless `Features` contains the capability; `RevokeAccessAsync` / `revokeAccess` / `revoke_access`;
  `Features` + `SupportsFeature`. Tests: `EncryptedChannelTests` (relay, 8), `EncryptedPayloadTests` (core, 16
  cases), Npgsql store round-trips, `EncryptedChannelClientTests` (C#, 6), `encrypted-channels.test.mjs` (6),
  `test_encrypted_channels.py` (7). **Decisions made while building:** (1) the shape check sits *after* ACL
  and before signature verification, so a non-member still gets `ACCESS_DENIED` first and the relay never
  spends a signature check on a plaintext leak; (2) the relay does the `IsEncryptedAsync` lookup only when
  the payload is *not* an envelope and the type is not `vesta.*`, so plain-channel publishes pay nothing;
  (3) `REVOKE_ACCESS` refuses self-revocation rather than tracking an admin count — the cheap invariant that
  a channel keeps at least one admin; (4) the in-memory `GrantAccessAsync` still auto-creates a private
  channel for unknown ids (pre-existing behaviour, left alone); (5) `CreateChannelAsync`'s store signature
  gained `encrypted` *before* the cancellation token — all callers are in the relay and tests. **Cross-repo:**
  Atrium's `RelayAppQuotas` must add `MaxEncryptedChannels` before its next deploy against a `0.4` relay, or
  every quota PATCH resets the column to null (replace-all). **Still open:** phases C–D; the admin GUI does
  not show the flag yet; `VestaTestClient` unchanged.

  ✅ **Phase B shipped (2026-10-29, unreleased).** The crypto primitives, byte-compatible across the three SDKs:
  C# `ChannelKeyPair` / `ChannelKey` / `SealedChannelKey` / `ChannelCrypto` (`VestaCore/Identity/ChannelCrypto.cs`),
  TS `channel-crypto.ts` (`ChannelKeyPair`, `encryptPayload`, `decryptPayload`, `sealKey`, `openKey`,
  `isEnvelope`, `readEpoch`, `generateChannelKey`), Python `channel_crypto.py` (same names, snake_case). Exact
  spec, now pinned by vectors: (1) X25519 scalar = `HKDF-SHA256(ikm = Ed25519 seed, salt = "", info =
  "vesta-x25519-v1", 32)`; (2) payload: plaintext = RFC 8785 canonical JSON of the app payload, AES-256-GCM,
  12-byte nonce, AAD = `"vesta-enc-v1\n{channelId}\n{eventId lower-case}\n{eventType}"`, ciphertext‖tag →
  `{enc:1,kid,n,ct}`; (3) sealing: ephemeral X25519 × recipient → raw shared secret → `HKDF-SHA256(salt = epk ‖
  recipientPub, info = "vesta-channel-key-seal-v1", 32)` → AES-256-GCM over the 32-byte key with AAD =
  `"vesta-channel-key-v1\n{channelId}\n{epoch}\n{recipientClientId}"` → `{epoch, epk, n, ct}` (48-byte ct).
  **Vectors** (seeds `0x00..0x1f` / `0x20..0x3f`, key `0x42×32`, fixed nonces and ephemeral `0x07×32`) were
  generated with Python `cryptography` and are pinned in `ChannelCryptoTests.cs`, `channel-crypto.test.mjs`,
  `test_channel_crypto.py`; the generator is not in the repo (one-off). **Decisions / gotchas:** (a) NSec's
  `SharedSecret` needs `SharedSecretCreationParameters { ExportPolicy = AllowPlaintextExport }` to hand out the raw
  X25519 bytes; with that, HKDF and AES-GCM use the .NET built-ins (`System.Security.Cryptography.HKDF`,
  `AesGcm`) and NSec is only the X25519 engine; (b) **TS gained a dependency**, `@noble/curves` (^1.9.7, same
  author as the existing `@noble/*`), because `@noble/ed25519` has no X25519 and WebCrypto X25519 is still
  uneven across browsers — HKDF is `@noble/hashes/hkdf`, AES-GCM stays WebCrypto, so encrypt/decrypt/seal/open
  are async in TS and sync elsewhere; (c) `JsonCanonicalizer` (C#) rejects a top-level scalar, so a scalar/array
  payload falls back to its raw JSON text (already canonical) — covered by a round-trip test in all three;
  (d) the event id is lower-cased in the AAD so C# `Guid` formatting and a TS/Py string agree; (e) AES-GCM
  failures surface as `AuthenticationTagMismatchException` (a `CryptographicException` subclass) in .NET —
  tests use `ThrowsAny`; (f) `is_envelope` in Python must exclude `bool` (a subclass of `int`). Tests: 10 / 11 / 11.
  Test totals now Core 243, TS 159, Py 176. **Still open:** phase C wires these into `VestaConnection`
  (`vesta.channel-key-request` / `vesta.channel-key` events, `OpenEncryptedChannel`, `IChannelKeyStore`,
  decrypting projections, buffering of events whose epoch key has not arrived) and phase D (Atrium).

  ✅ **Phase C shipped (2026-10-29, unreleased).** The glue, in all three SDKs: `ChannelKeyEvents`
  (`vesta.channel-key-request { publicKey, x25519PublicKey }`, self-authenticating; `vesta.channel-key { recipient,
  keys:[{epoch,epk,n,ct}] }`, accepted only from trusted admin keys), `IChannelKeyStore` (+ `InMemory`, `Sqlite` in C#;
  `InMemory`, `LocalStorage`, `File` in TS; `InMemory`, `File`, `Sqlite` in Py), `EncryptedChannel` with
  `VestaConnection.{CreateEncryptedChannel,OpenEncryptedChannel}Async` / `createEncryptedChannel` / `create_encrypted_channel`
  etc., and `docs/encryption.md` (indexed). **Decisions:** (1) *admins need no membership list*: the relay only lets
  members publish on a private channel, so any key request seen on the channel came from a member; an
  `ApproveKeyRequest` hook exists for apps that want to gate it anyway; (2) *trust is the trusted-writer pattern*: a
  member accepts grants only from `AdminPublicKeys` passed by the app (compiled in or from an invite), never
  trust-on-first-use; the admin's own key is added when `IsAdmin`; (3) *the first join needs an admin online* —
  accepted, documented, the "run the admin as a small service" answer; (4) *history replay in three passes*
  (grants, then requests, then app events) so an admin that restarts and replays the channel does not re-grant to
  members already covered — `_grantedEpochs` is rebuilt from the grants it sees, including its own echoes; (5)
  a new member is sealed **every** epoch (to read history), rotation seals only the new one; (6) `RemoveMember` =
  `REVOKE_ACCESS` + forget + rotate, and **no forward secrecy** (a removed member keeps what it had); (7) decrypted
  events are delivered as `DecryptedEvent { Event (plaintext payload), Sealed (original) }` so existing reducers
  consume `Event` unchanged while the signature stays verifiable on `Sealed`; (8) events whose epoch key has not
  arrived are buffered per epoch and flushed in sequence order; (9) `CreateEncryptedChannel` waits for the relay's
  control ACK, which needed the relay to stamp `channelId` on `CHANNEL_EXISTS` and the `max_channels`
  `QUOTA_EXCEEDED` (done, additive); (10) **Python** gained `add_listener("event"|"events_batch"|"ack"|"error", …)`
  — the connection now also emits raw traffic to the multi-listener bus, because the single `on_event` callback
  belongs to the app and the channel must not steal it; (11) key stores hold plaintext keys (the device already
  holds them; mobile backs the interface with Keychain/Keystore). **Tests:** C# `EncryptedChannelFlowTests` run two
  real `VestaConnection`s against the real relay on **Kestrel** via `WebApplicationFactory.UseKestrel()` +
  `StartServer()` (.NET 10; `Server` is unavailable in that mode, read the address from `IServer.Features`, and set
  `urls=http://127.0.0.1:0` or every test binds 5000) with `RequireSignedEvents=true`: create → join → both read
  plaintext → stranger `ACCESS_DENIED` → remove → rotate → removed member cannot read or publish; a late joiner
  reads two epochs in order; a duplicate create throws `CHANNEL_EXISTS`. TS and Python run the same scenarios plus
  an impostor-grant and an admin-reopen case through an in-test fake relay (`encrypted-channel.test.mjs`,
  `test_encrypted_channel.py`). Totals: Core 247, Client 149, Server 245, TS 163, Py 180. **Still open:** an example
  app (was deferred until SDK `0.4.0` was published, because examples pin the published packages; it is now); a `DecryptingReducer`
  convenience wrapper (apps currently wire `OnEvent` to `reducer.Apply` themselves); multi-admin key handoff; the
  admin GUI badge.

  ✅ **Phase D shipped in Atrium (2026-10-29, its D11).** Encrypted channels are capped per tier — Free 1, Pro 50,
  Realtime 100 — via `RelayAppQuotas.MaxEncryptedChannels`, with an "Encrypted channels n / N" meter on the app
  page and a Pricing line; a per-channel paid add-on is deferred with Atrium's other price decisions. **Release
  order:** `server-v0.4.0` (this relay) → Atrium bumps `relayImageTag` → Atrium portal deploy, in that order, because
  the portal now promises a cap the `0.3.1` relay does not enforce. **Release checklist for 0.4.0 (done, 2026-10-29):** bump
  the three SDK manifests + `Directory.Build.props`, `check-version.ps1`, tag `v0.4.0` and `server-v0.4.0`, then
  Dependabot bumps the examples; after that, add the encrypted example app and the TS/Py README sections (#13).

  **Cross-repo:** Atrium wants to **limit and/or charge per encrypted channel**: `AppQuotas.MaxEncryptedChannels`
  (`max_encrypted_channels`, enforced at `CREATE_CHANNEL`, `QUOTA_EXCEEDED`) and the `encryptedChannels`
  count on `GET /admin/apps/{id}`; the quota PATCH is replace-all, so Atrium's `RelayAppQuotas` must learn
  the field in the same release. Until shipped, docs tell developers not to put secrets in events.

- **#34 Android SDK (Kotlin).** ✅ **First milestone built, 2026-12-01; unreleased (ships with the next `vX.Y.Z`
  tag as `io.github.jesperandersson89:vesta-client`).** `clients/vesta-client-android`: a Gradle project with one AAR
  module `:vesta-client`, package `io.github.jesperandersson89.vesta` (one import, like the other SDKs). **Full parity
  with 0.4.0**: foundation (JCS, Ed25519 signing, identity, HELLO proof), `VestaConnection` (failover, outbox,
  limits, manifests, `adoptRelay`, namespace remapping, `fetchAll`), projections + snapshots, device groups, identity
  backup/recovery phrase/relay backup/`recoverIdentity`, relay directory + federation + headless
  `RelayRecoverySession`, channel crypto + `EncryptedChannel`, stores (`SqliteClientEventStore`, file stores,
  `AndroidKeystoreFileCipher`). **Decisions:** (1) *native Kotlin port, not a wrapper of the TS SDK* (rejected: RN /
  Capacitor needs a JS runtime and a non-`localStorage` store, and the three SDKs are peers by principle);
  (2) *single AAR from the start*, with the logic in plain Kotlin so unit tests run on the JVM; SQLite is covered
  through Robolectric; (3) *observation = `Flow`s*, each built on a `callbackFlow` over an internal listener set
  with an unlimited buffer (a `SharedFlow` would drop or suspend the socket thread), so a flow only sees what
  happens after collection starts; (4) crypto = BouncyCastle **lightweight** API (Ed25519, X25519, HKDF,
  Argon2id) + `javax.crypto` AES-GCM, never the `BC` JCE provider (Android ships a stripped one; the platform's own
  copy is repackaged so there is no class clash); JDK/Android `Ed25519` is API 33+, X25519 API 31+, and neither has
  Argon2; (5) JSON = `kotlinx.serialization.json` `JsonElement` by hand, no compiler plugin; (6) transport = OkHttp
  behind a tiny `VestaSocketFactory` seam (also the test double seam); (7) **no built-in relay picker view**: the
  headless session ships, a Compose/View picker is the app's (or a later add-on's) job; (8) `minSdk` 26 (java.time,
  java.nio.file, java.util.Base64 without desugaring), `compileSdk` 36, Java 17 bytecode; (9) **consumers' Kotlin
  floor**: built with `languageVersion/apiVersion` 2.2 and `coreLibrariesVersion` 2.2.21 and
  kotlinx.serialization 1.9 / coroutines 1.10 so apps on Kotlin 2.1+ can compile against it (2.4-built libraries
  need a 2.3+ compiler). Tests: 281 (3 skipped without a relay). `RelayInteropTests` runs against a real relay when
  `VESTA_RELAY_URL` is set and passed against a local strict relay (`UseInMemoryStore=true`,
  `Protocol__RequireSignedEvents=true`, `Protocol__RequireHelloProof=true`): signed publish across two clients, a
  strict-mode rejection, and an encrypted-channel create/grant/join/read round trip. ✅ **Example app done:**
  `examples/todo-android` (Compose; sign-up/sign-in, shared lists, invite + approve). Design decisions: (1) *"login" =
  `RelayBackup`* (username + password → Argon2id → the identity blob stored on the relay), so the same login opens the
  same identity on a tablet; rejected: a local-only identity (no multi-device) and device-group pairing (more
  ceremony for a todo list). Sign-up first tries to restore, so an existing pair is refused ("sign in instead"). (2)
  *Per-user private `home` channel lists the lists I belong to* (a new device finds them by replaying it) and a public
  `inbox` channel carries `join-request` / `join-approved`; channel ids are digests of the client id because slugs
  are lower-case and a client id is mixed-case base64url. (3) *Invite = code, then automatic ID return*: the owner
  shares a code (list id, title, owner id; not a secret), the invitee's app sends their member id back as a join
  request, the owner approves (`GRANT_ACCESS`), paste-an-id remains as a fallback. (4) *Trust rules the relay cannot
  enforce*: the requester is the event author, never a payload field; list members are believed only from the owner;
  an approval activates only a pending join whose owner is the one asked; the public inbox can be spammed (requests
  only show for lists you own; invitations carry no access). (5) Offline-first through the SDK outbox plus optimistic
  `applyLocal`. (6) **The relay is a developer decision, not a user one (user feedback, 2026-12-02):** the first cut had a
  "Relay" field on the login screen and the relay URL in the account dialog; both are removed. The relay is compiled in
  (`-PvestaRelay=wss://…` → `BuildConfig.RELAY_URL`; debug defaults to the emulator's `10.0.2.2:5150`; a release build
  **fails** without the property so a placeholder cannot ship) and user-facing text says "server", not "relay". The
  README opens with a "Choose your relay" section instead. Rejected: a hidden/advanced field (still a user-facing
  choice that invites support questions) and a default public relay (this repo operates nothing). Consequence worth
  stating to developers: all of an app's users, and everyone they invite, share one relay, because a list and an account
  backup live on one relay; moving later needs the SDK's relay-independence config (`VestaAppConfig` + owner-signed
  manifests), which the example deliberately does not use. **Gotchas found building it:** newest Compose BOM/AndroidX need `compileSdk` 37 (BOM 2026.06.01, lifecycle
  2.10, core 1.18 are the newest that compile against 36); `material-icons-core` is a separate dependency; a
  `public suspend fun f() = lock.withLock { ...private type... }` leaks its private return type, so use block bodies;
  the example caught the `recoverIdentity` bug above. Tests: 9 JVM + `TwoUserFlowTests` (two accounts and a second
  device against a real relay, `VESTA_RELAY_URL`; broken-assertion check confirmed it is not vacuous). CI:
  `examples.yml` `android` job waits for the version to appear on Maven Central (a new release took about 9 minutes
  to sync), then edits `gradle/libs.versions.toml` on the runner; Dependabot `gradle` entry keeps the pin current.
  **Run on an emulator (Pixel-sized, Android 36) against a local relay**: sign-up, list creation, items, tick/untick,
  the People dialog, a second account (driven from a scratch JVM test through the same repository) joining with the
  copied code, the owner approving in the UI, the guest's item appearing live, and a process restart restoring the
  session from the Keystore vault. It found, and the example now fixes or documents: (1) the SDK's
  `AndroidKeystoreFileCipher` bug (0.4.3); (2) **`.gitignore`'s `[Dd]ebug/` rule (written for .NET output) silently
  excluded `app/src/debug/AndroidManifest.xml`**, so the committed example had no cleartext permission and failed with
  "CLEARTEXT communication … not permitted" for anyone who cloned it (it only worked locally because the ignored file was
  on disk): negated for the example, and a fresh `git worktree` checkout is how to catch this class of bug; (3) the UI
  switched to the lists screen as soon as the runtime started, before sign-up was confirmed, then snapped back with the
  error: the runtime now publishes state to the UI only after sign-up/sign-in succeeds; (4) the login screen and the
  item input needed `safeDrawingPadding` / `navigationBarsPadding` with edge-to-edge. **Still open:** see the **Open:
  Android SDK** list in *Status* above; the interop tests are not in CI yet (start
  the relay container and set `VESTA_RELAY_URL`). **Bug in 0.4.1, fixed in 0.4.2 (found by the example app):**
  `recoverIdentity` completed its connect-wait with `null` for success and then `?: "Timed out…"` turned that success
  into a failure, so every recovery/sign-in threw. The suite had no test of it: the connection-level helpers
  (`recoverIdentity`, `restoreIdentity`, the device-group extensions) were written after the agent-ported units, and only
  those units had vector tests. **Lesson: every public SDK entry point needs at least one test through a fake or real
  socket.** `RecoverIdentityTests` now drives it end to end (found / wrong password / relay unreachable) and was
  verified to fail on the old code. **Second bug, found the first time the example ran on an emulator (fixed in 0.4.3):**
  `AndroidKeystoreFileCipher` encrypted with a caller-supplied nonce, but the Android Keystore refuses that for
  randomized-encryption keys ("Caller-provided IV not permitted"), so storing a session with it always threw; the
  JVM-testable `AesGcmFileCipher` cannot show this. Fix: let the Keystore choose the IV (`cipher.init(ENCRYPT_MODE, key)`,
  then `cipher.iv`), same `nonce || ciphertext || tag` layout so `decrypt` is unchanged. `AndroidKeystoreFileCipherTest`
  (6 instrumented tests: round trip, fresh nonce each time, tamper/truncation, another alias, a new instance like an app
  restart, `FileChannelKeyStore`) fails 6/6 on the old code and passes 6/6 on the new one
  (`gradlew :vesta-client:connectedDebugAndroidTest`, needs an emulator, not in CI). **Lesson: anything that touches the
  Keystore or the platform needs a device test; JVM green says nothing there.** **Found while porting:** the TS `disconnect()` with the default
  `autoReconnect` schedules a reconnect when the socket's `close` event arrives (a fake-socket repro opens a second
  socket 10 ms later), contradicting its doc comment; C#/Python not checked. Kotlin retires the attempt, so it does not.
  Also: `docs/protocol.md` said the discriminator is `$type`; the code (`ProtocolMessage.cs`) and all SDKs use `type`
  (doc fixed).

- **#35 Time Capsule example app (Android).** ✅ **Core built 2026-12-02** (designed the same day; chosen from the brainstorm
  below, idea 14; see *Built* at the end of this entry for what changed from the design). `examples/timecapsule-android`: write a letter to friends "to be opened on 2036-12-24". The app's
  promise *is* the project's promise: it has to work in ten years, after its developer, its relay and maybe the app
  store listing are gone. Decisions made with the user: **plan only for now; opening is enforced by Shamir *k*-of-*n*
  among the recipients; identity = device pairing + a 24-word recovery phrase; it lives in `examples/`** (pins the
  published SDK, self-contained, like `todo-android`).

  **Design (each bullet is a proposal to review before building):**
  1. **Threat model = honest friends.** Nobody can open a capsule *alone* before the date: not the author, not the
     relay operator, not one curious recipient. *k* recipients who collude with a modified app can open it early;
     this is stated in the app ("your friends promise not to peek"). Rejected: drand timelock (`tlock`), which really
     enforces the date but depends on the drand network still existing at the opening date, an external dependency for
     a ten-year promise; author-held release (nothing opens if the author's phones are gone, the exact failure the
     app exists to avoid); time-lock puzzles (sequential squaring cannot be calibrated across a decade of hardware).
     Clocks are the device's own; a recipient who sets the phone's date forward only releases *their* share early,
     which the threat model already allows.
  2. **A person is a device group, not a key.** `createDeviceGroup` on the first phone; more phones join through
     `PairingPayload` (QR on the existing phone, scanned by the new one → `joinDeviceGroup` → the existing phone
     shows "Pixel 8 wants to join", with a short code derived from both public keys to read aloud against hijacking
     → `linkDevice`). Lost phones are removed with `unlinkDevice`. Device private keys never move (Phase 1 rule).
     Matches the user's request; `todo-android` uses `RelayBackup` login, so the two examples teach the two identity
     stories.
  3. **Recovery phrase = a "paper device".** On first launch the app generates a *second* identity, links it into the
     group, shows its seed as the 24-word phrase (`RecoveryPhrase.fromSeed`), asks the user to confirm three words, and
     then **deletes it from the phone**. Restoring: type the phrase on a new phone → the paper identity comes back
     (same seed, same `clientId`, still a trusted member) → it links the new phone and is deleted again. This keeps
     the Phase 1 trust model (peer equality, every member may link) and needs no relay change; it is effectively a
     prototype of the deferred device-group **Phase 5 (recovery)**. Rejected: the phrase of the *first phone's* key
     (restoring it on a second phone makes two live devices share one key, and the phrase stops matching after that
     phone is unlinked).
  4. **One inbox key per person, derived from the paper seed.** Shares are sealed to a person, not to a phone, because
     the phone that receives a share in 2026 is not the phone that opens it in 2036. Inbox X25519 key =
     `HKDF(paperSeed, info = "vesta-timecapsule-inbox-v1")`; when a phone is linked, an existing member (a sibling
     phone or the restored paper device) seals the inbox private key to the new phone's derived X25519 key (the #33
     sealing scheme, end to end, as with channel keys; the relay sees only ciphertext). The phrase alone can always
     recreate it. This is an *app content key* moving between a person's own devices, not a device identity key, so it
     does not contradict "private keys never move". **Accepted cost:** an unlinked (lost) phone keeps the inbox key;
     rotating it would require every author to re-seal shares, so it is out of scope (no forward secrecy, same stance
     as #33).
  5. **Capsule format** (versioned, documented so a script can open it without the app in 2036): random 32-byte
     content key `CK`; body (text in v1; photos wait for Feature D) encrypted with AES-256-GCM, AAD binding capsule id
     and format version; `CK` split with **Shamir over GF(256)** into *n* shares, threshold *k*; each share sealed to a
     recipient's inbox key with AAD `capsuleId + recipient groupId`. `openAt`, title and author name are inside
     the per-recipient sealed envelope, so the relay sees neither the date nor the subject. The author is a recipient
     by default (a capsule to yourself is the simplest one) but holds at most one share and *k* ≥ 2 whenever *n* ≥ 2.
     Default *k* = ⌈*n*/2⌉, with a UI that says "opens even if *n*−*k* of you lose everything".
  6. **Channels, and why confidentiality comes from crypto, not the ACL.** Relay ACLs are per `clientId` (a phone),
     and a capsule must stay readable for phones that do not exist yet and after the author (the channel admin) is
     gone, so nobody could grant them access. Therefore: capsule `timecapsule/c/{capsuleId}` = **`broadcast`**
     (anyone reads ciphertext, only the author writes); person `timecapsule/p/{groupId}` = `broadcast`, written by the
     person's devices (inbox public key, display name, sealed inbox-key grants to their own new phones); releases
     `timecapsule/r/{capsuleId}` and mailboxes `timecapsule/m/{groupId}` = **open** (anyone may write, so recipients
     and authors need no grants); every event there is checked in the reducer against the author's device group
     (the trusted-writer pattern, #26: signer must be a member of the expected group). Spam on open channels is
     bounded by relay quotas and ignored by the reducers. **Metadata the relay still sees:** which phones write to
     which mailbox and when (the social graph), and sizes; documented, not hidden.
  7. **Contacts.** A contact card is a QR/link: `groupId + inbox public key + display name`, signed by one of the
     person's devices (verified against their device group). Adding a recipient = scanning their card. No directory,
     no usernames.
  8. **Sending.** The author publishes the sealed capsule on its channel, then a `capsule-addressed` notice
     (capsule id, sealed to the recipient's inbox key) into each recipient's mailbox. Every recipient phone stores
     the capsule and its own sealed share **locally** (SQLite event store), so the relay is not the only copy.
  9. **Opening.** No push is needed because the date is known in advance: when a capsule arrives, the app schedules a
     WorkManager job / notification for `openAt` ("A capsule from Anna opens today"). On or after `openAt`, opening the
     app publishes its share on the release channel, **re-sealed to every other recipient's inbox key** (never in
     the clear, so the relay cannot collect *k* shares). Once a phone holds *k* shares it rebuilds `CK` and shows the
     letter, with the author's signature verified ("written by Anna on 2026-12-02", the timestamp from the relay's
     `receivedAt`, which the author could not backdate). **No relay at all?** A released share can also be shown as a QR
     code, so *k* friends in one room can open a capsule with phones in airplane mode.
  10. **Lasting ten years (the point of the example).** (a) Unlike `todo-android`, it uses **`VestaAppConfig` + an
      owner-signed relay manifest** so the relay can move without an app update (the relay-independence showcase
      `todo-android` deliberately skipped); (b) **retention is the real enemy:** `AppQuotaPrunerService` deletes events
      older than the app's `retention_days` by `received_at`, and Atrium's tiers set 30 / 90 / 365 days, so a capsule
      on those tiers is gone long before it opens. The README must say "use a relay with no retention for this app",
      and it is the strongest argument yet for **Feature C** (re-seed a relay from clients' local logs) and for a
      per-channel retention exemption (an operator-visible "archive" flag, priced by Atrium); (c) an **"Export
      capsule"** file (`.vcapsule`: the sealed capsule plus this person's sealed share; useless without *k*−1 more shares)
      that can live in email or cloud storage; (d) the format document from bullet 5 plus a ~100-line reference
      opener script (Python, using the published `vesta-client`) so the capsule outlives the Android app itself.
  11. **Retracting.** Events are immutable; the author can publish `capsule-retracted`, and honest recipient apps then
      refuse to release their shares. Honest-friends model again; stated in the UI.

  **SDK work it needs (to decide: in the app first, or in all four SDKs):**
  - **Feature K, Shamir *k*-of-*n*** over GF(256). Recommended **in all four SDKs** with shared vectors, because it
    also gives **social recovery** of an identity (friends hold shares of your phrase, a natural #30 follow-up) and
    because the Python opener script needs it. Pure functions, no protocol change.
  - **A generic seal** `seal(bytes, recipientX25519, aad)` / `open`: the #33 `sealKey` is fixed to a 32-byte key and a
    channel-key AAD. A generic variant (same ECIES construction, a new HKDF `info` label so the two cannot be confused)
    serves inbox-key grants, shares and notices. All four SDKs, new vectors.
  - **Optional SDK helpers**, only if they are clearly reusable: the paper-device recovery (`createRecoveryKey` /
    `recoverWithPhrase` on top of device groups) and a pairing verification code. Otherwise they stay in the app.
  - **No relay change** for v1. Retention (bullet 10b) is documentation now and a possible relay feature later.

  **Test plan:** JVM tests for the capsule format round trip, Shamir with any *k* of *n* (and *k*−1 fails), refusal
  before `openAt` with an injected clock, release re-sealing, contact-card and grant verification against a device
  group (forged signer rejected); a `TwoUserFlowTests`-style run against a real relay: author + 3 recipients, *k* = 2,
  one recipient's phone replaced by phrase recovery before the date, then opening; the QR offline-open path; an
  emulator run of pairing and the Keystore-backed stores (JVM green says nothing about the Keystore, see #34).
  **Open questions:** maximum and minimum `openAt` (a 1-minute capsule is useful for testing; a 50-year one invites
  questions about whether the crypto will last: keep a `version` field and accept the risk); whether the author may
  see who has already released; photo support timing (Feature D); whether the Play Store is in scope (a sideloadable
  APK attached to the GitHub release may be enough).

  **Built (core scope, 2026-12-02).** Decided with the user before building: **SDK first** (Shamir + generic seal in
  all four SDKs with shared vectors, then the app pins the release that has them: **0.5.0**, bumped in the four
    manifests and **released 2026-12-02**); **core scope** (one phone per person + recovery phrase, cards, write/send,
  scheduled reminder, *k*-of-*n* release, tests); `openAt` minimum **1 minute in every build** and no maximum (the
  `v` field carries the risk); **releases are visible** to recipients ("✓ added their piece"). SDK: `Shamir.split` /
  `combine` (`splitSecret` / `combineShares`, `split_secret` / `combine_shares`) over GF(256) 0x11B, share bytes
  `index ‖ value`, deterministic overload takes the coefficient bytes; `Sealing.seal` / `open` (`seal` / `openSealed`,
  `seal` / `open_sealed`), HKDF info `vesta-seal-v1`, caller AAD not carried in the box. Vectors were generated with
  the Python reference and reproduced unchanged by C# (NSec / .NET), TS (`@noble` + WebCrypto) and Kotlin
  (BouncyCastle + JCA); GF(256) is also checked against the FIPS-197 products. Documented in
  `docs/encryption.md#building-blocks-for-your-own-schemes`. **Changes from the design, each for a reason:**
  (1) the **group id and inbox key are derived from the recovery seed** (HKDF labels in
  `examples/timecapsule-android/FORMAT.md`) and the **recovery identity founds the group** (not the phone), so the
  phrase alone finds everything: no stored group id, no inbox-key grants needed while there is one phone per person;
  restore links the new phone and **unlinks every other phone**. (2) **No person channel** (`timecapsule/p/`): the
  contact card carries the inbox key and is signed by the recovery key, and my own contacts are sealed notes in my own
  mailbox (so the phrase restores them); a contact is "Verified" once its group's founder matches the card's key.
  (3) **Envelopes and release boxes are unlabelled** (recipients trial-decrypt; `n` is small) and a release's `from`
  is inside the sealed box, so the capsule channel does not list group ids in the clear. (4) **Group membership is
  verified on the phone** (`GroupVerifier`): `DeviceGroupProjection` leaves signatures to the caller and an announce
  carries no public key, so the trust anchor is the founder key from a card or envelope, and only events signed by an
  already-trusted key are fed to the projection. (5) Opening/releasing happens when the app runs (foreground +
  15 s tick), the WorkManager job only notifies. **Code review fixes (same day):** (a) group membership is checked **as
  of the event's `receivedAt`** (`GroupVerifier` keeps former members with their unlink time): with "members as of
  now", a restore silently dropped every capsule the author had sent and every contact they had saved, because the old
  phone signed them; (b) an author's **name** is believed only from my own or a contact's card (`authorKnown`), since
  anyone with my card can sign a capsule from their own group as "Mom"; unverifiable capsules are shown only when they
  claim a known author; (c) a capsule for **one other person** without me is refused (one share = the key);
  (d) mailbox (at setup/restore) and release channel (at send) are **created as public** up front: an implicit
  channel can be claimed as private/broadcast by anyone who knows its id and then locks everyone out. **Tests:** 13 JVM (`CapsuleBookTests`: card, derivation, before/after
  the date, 1 vs 2 shares, forged capsule, forged release, stranger's contact note, forged link / other founder,
  restored phone replaces the old one, earlier signatures survive a restore, stranger claiming a name, capsule to
  self) + `TimeCapsuleFlowTests` against a real strict relay (three people, 2-of-3, Bo and Anna (the author) restore
  from their phrases before the date, all three open, Anna sees three releases), injected
  clock; both were checked to fail when the release-signer check or an expectation is broken. **On an emulator:** setup
  (phrase, `FLAG_SECURE` verified: the screenshot is blank, the 3-word check), Keystore vault save, online state, QR card,
  adding a JVM-side "Bo" by pasting his card ("Verified"). **Stopped there** because the emulator was shared: another
  session brought `todo-android` to the front mid-run. **Still open:** an emulator run of send → date → open and a
  process restart restoring from the Keystore vault; QR *scanning* with the camera (zxing-android-embedded, never run);
  the design's later bullets (pairing a second phone + inbox-key grants, `VestaAppConfig` + manifest, `.vcapsule`
  export, a Python opener script, offline QR open, retraction, photos); `examples.yml` builds the app only once 0.5.0
    is on Maven Central (it pins 0.5.0); it has been since the 2026-12-02 release, so that gate no longer applies.

  blocked since API 28) refuse plain `ws://` to public hosts, so a mobile app needs a **`wss://`** relay —
  which every real relay already is: the relay image does not terminate TLS by design, the operator's
  proxy/platform holds the certificate (Atrium's App Service URL is `wss://` with a platform cert; a
  self-hoster uses Caddy / nginx + Let's Encrypt / a CDN). Nothing in the protocol or relay changes for
  mobile; `docker-compose.yml`'s `ws://localhost` is dev-only. The **actual mobile gap is SDK platform
  coverage**: C# under .NET MAUI (NSec native + SQLite, unvalidated — same bucket as the deferred Unity/
  Godot item), TS under React Native / Capacitor (the browser code path; needs a non-`localStorage` store
  and a secure key store for #33), and no Swift/Kotlin SDK. Tracked under *Deferred*. **Update (#34):** a native
  Kotlin/Android SDK now exists (`clients/vesta-client-android`, Keystore-wrapped key store included); Swift/iOS
  and the RN/Capacitor/MAUI validations stay under *Deferred*.

- **#36 Post-quantum readiness (2026-12-07, analysis only, nothing built).** Triggered by an external review of
  the crypto surface. Findings, checked against the code:
  1. **Exposure.** Vesta uses no RSA. Everything asymmetric is elliptic-curve: Ed25519 (event signatures, HELLO
     proof) and X25519 (channel-key sealing in `ChannelCrypto`, the generic `Sealing` box). A large quantum computer
     (Shor) breaks both; AES-256-GCM, HKDF-SHA256, Argon2id and Shamir are not meaningfully affected (Shamir is
     information-theoretic). There is no ML-KEM / ML-DSA anywhere.
  2. **The real risk is harvest-now-decrypt-later on key sealing.** Sealed `vesta.channel-key` events are ordinary
     events that the relay stores (and a stranger's relay after failover sees). Whoever keeps them can unseal every
     epoch key once X25519 falls and read all ciphertext recorded under it. Signatures are the lesser problem: a
     forgery needs the quantum computer *at attack time*, and signing keys can be rotated going forward. Same for the
     Time Capsule (#35) boxes, which are meant to last ten years.
  3. **Wire format has no algorithm field.** `EncryptedPayload` carries `enc: 1`, but `SealedChannelKey`
     (`epoch, epk, n, ct`) and the `Sealing` box have only the HKDF label (`…-v1`) as a version, which is domain
     separation, not negotiation. These formats shipped in `0.4.0` / `0.5.0`, so any change must be **additive**: a
     new optional field that old clients reject cleanly, never a changed meaning for the old bytes.
  4. **Plan if/when built (not scheduled).** (a) Hybrid sealing, X25519 ‖ ML-KEM-768, secret = HKDF over both shared
     secrets, so an attacker must break both; new optional `alg` on sealed keys, advertised in the key request
     (`vesta.channel-key-request` gains the ML-KEM public key). (b) Hybrid Ed25519 + ML-DSA signatures later, as an
     additive `signature2` that is excluded from the signing input like `signature`; less urgent. (c) All four SDKs
     with shared vectors, as always (#33's rule). **Blocker to check first:** vetted ML-KEM in every runtime:
     .NET 10 has it (needs OS / OpenSSL support),      TS, Python and Kotlin would each need a dependency.
  5. **Rejected:** waiting for a published break (harvest-now-decrypt-later means the damage precedes the news);
     replacing X25519 outright with ML-KEM (immature compared with the hybrid; a flaw in either would break us);
     per-message ratchets (still out of scope, see #33).
  6. **An unverified claim is not a trigger.** The review cited a 5 December joint statement from two AI labs about
     weaknesses in unnamed cryptography. It could not be verified and names no algorithm; this entry rests on the
     long-standing quantum argument alone. Re-evaluate if a named primitive is affected.
  7. **Not ours:** TLS to relays (`wss://`) is the operator's / platform's certificate (Atrium: Azure); it protects
     the pipe, not the end-to-end payloads.      **Still open:** the whole of 4, and whether the docs should go further than the
          *Quantum computers* section in `docs/encryption.md` (which states the risk but does not advise against
          encrypted channels for multi-decade secrets).

**Deferred:** device-group phases 2–6; relay Layer C (re-seed empty relay from client logs);
admin scoped keys (read-only vs full), client-side importer for the export format; **mobile SDK
coverage** — validate `VestaProtocol.Client` (NSec native + SQLite) under .NET MAUI, Unity IL2CPP/Mono
and Godot C#, validate the TS SDK under React Native / Capacitor (needs a non-`localStorage` store),
and decide whether a Swift SDK is ever in scope (Kotlin/Android shipped, #34); point the README
Atrium link at the live portal URL; optional `examples/TrustedWriter` demo of the #26 pattern (a
non-game example such as the tool-library "librarian" from `docs/patterns.md`).

## Brainstorm: a second Android example app (2026-12-02, nothing decided)

A no-limits brainstorm session. **Scope (clarified by the user the same day): an installable example app in the
mould of `examples/todo-android`, more original and quirky, not a live or stage demo.** `todo-android` shows that the
SDK works; this asks which app would make someone *want* Vesta. A **Feature** marker means the idea needs something
the SDK or relay does not have yet. Those are listed separately at the end because they may be worth building anyway.

**What the app should make visible (the test for every idea):** (1) *offline is normal*: it keeps working without
a connection and syncs later; (2) *my data, my keys*: the operator sees only ciphertext and the identity is a key on
the phone, not an account in a database; (3) *the maker can leave*: the app keeps running after its developer stops
paying; (4) *it is just a protocol*: the same channel can be read by a browser or a script. A good idea makes at
least one of these the *point* of the app rather than a footnote.

### Round 1 (first pass; ideas 3, 6 and 12 assumed a stage demo and are kept only for their features)

1. **Basecamp: a group-trip field kit** *(front-runner)*. Hiking, sailing or festival groups: a shared map with
   waypoints, a packing list, an encrypted group chat and live positions. Live position = `volatile` (relayed, never
   stored); "share my location for 2 h" = `ttlSeconds` (it really disappears from catch-up); waypoints = `LwwMap`.
   It is offline-first by nature: no signal in the valley, everything is queued in the outbox and syncs at the hut.
   Joining by **NFC tap / QR** at the trailhead. Shows (1), (2) and (4) together, has no game vocabulary, and is
   something people want without Google/Apple location sharing. Needs **Feature A** (offline invite) and
   **Feature D** (photos); much better with **Feature B** (phone-to-phone sync in the valley).
2. **Sneakernet / mesh mode.** Two phones with no internet exchange signed events over Bluetooth / Wi-Fi Direct /
   Nearby Connections. Later, *either* phone uploads *both* users' events to the relay, and the signatures prove that
   neither phone forged anything. This is the most "only Vesta can do this" demo there is, because a central-database
   app cannot accept data that went past its server. Needs **Feature B**.
3. **Lifeboat: the developer-vanishes scenario on stage.** Run any demo app, then `docker rm -f` the relay *and
   delete its database*. One phone taps "Rescue this app" and re-seeds a new, empty relay (on a laptop or Atrium)
   from its local SQLite log; the other phones adopt it through the owner-signed manifest / recovery picker; history,
   signatures and sequence order survive. This turns the deferred **relay Layer C** into a visible feature and is the
   strongest demonstration of the *Stop Killing Games* idea for general apps. Needs **Feature C** (+ B for other
   authors' events).
4. **Drawer phone → sensor station** (DIY audience, low effort). An old Android phone in a drawer becomes a sensor:
   light, sound level, motion (accelerometer), battery temperature, a camera snapshot every N minutes, published to a
   `broadcast` channel as a trusted writer (#26). A second phone, the browser and a Python script show a live
   dashboard; `replace` keeps the latest reading cheap; TTL thins history. "IFTTT without an IFTTT account."
   It can be done with today's SDK, apart from snapshots (**Feature D**).
5. **Cross-SDK chess**: an Android client for the existing `examples/chess-web` game protocol, so a phone plays a
   browser in real time. It is cheap, proves principle 3 visually, and turn-based play stays in the fit table. Good as a
   *second* demo, not the flagship.
6. **Live poll / audience wall for talks.** The presenter's Android app is the trusted writer; the audience joins by QR
   from browsers or phones; votes or doodles stream onto a projected screen. Mid-talk, the presenter kills the relay;
   phones keep voting into their outbox, the manifest moves everyone to relay B, and the counts catch up. It is the
   most convincing way to do the "pull the plug" demo in front of an audience, and it gives the conference talk its demo.
7. **Time-machine whiteboard (tablet + stylus).** A shared drawing where a slider replays the canvas stroke by
   stroke, because state is only a projection over an immutable log. It is very visual on a tablet, explains event
   sourcing without words, and can mark strokes "signed by Alice". Needs **Feature E** (replay-to-sequence helper).
8. **Signed IOUs / shared household ledger.** A Splitwise-style app where an expense counts only when both parties'
   signatures are on it; a "verify" screen re-checks every signature and shows "this relay cannot alter your
   history". Export the channel to a file and import it on another relay. It is idealist-friendly but less visual.
   Needs **Feature F** (verify report) and the deferred client-side importer.
9. **Phone + watch as one person.** A Wear OS companion linked through device groups Phase 1: tick a todo or send "on
   my way" from the watch. Shows identity without accounts. Low wow per effort; a possible add-on to idea 1.
10. **Vesta Explorer (developer tool).** A "block explorer" for relays: connect to any relay, browse the channels you
    may read, inspect events, signature status, author and TTL, and see encrypted envelopes stay opaque. Not a
    consumer wow, but a very practical demo for developers, and a debugging tool for every other idea.
11. **Home screen presence.** A Glance widget and a Quick Settings tile showing "who's home" or the next shopping
    item, updated in the background. It exposes the real Android gap: **no push without FCM** (**Feature G**) and no
    background-sync helper (**Feature H**). Not a demo on its own, but whatever flagship we pick will hit it.
12. **Sunset ceremony.** In the demo the developer presses "Retire this app": a final owner-signed manifest names
    community relays and hands the owner role to a community key, and the app keeps running unchanged. This is the
    "maker can leave" property as a button. Needs **Feature I**.
13. *(Wilder, parked)* push-to-talk voice notes (volatile audio chunks: fast real-time, not a target, so voice
    *notes* only); a "digital legacy" vault released to family through the recovery phrase; an on-device AI agent
    that acts as a trusted writer summarising a channel. Listed so they are not suggested again without context.

### Round 2: quirky everyday apps (the `todo-android` shape)

Each idea is small enough for one example app, and its quirk is something only a signed, offline-first,
operator-blind log does well.

14. **Time Capsule** *(most on-message; ✅ **chosen 2026-12-02, designed as #35**, which supersedes the sketch
    below)*. Write a letter, photo or prediction to friends "to be opened on
    2036-12-24". The app's whole selling point is that it **must still work in ten years**, which is exactly the
    property Vesta has and a hosted app cannot promise. The content is encrypted; the key is **split among the
    recipients** (Shamir, *k* of *n*), and each recipient's app releases its share on the open date, so nobody (not
    the author, the relay or one impatient friend) can open it early alone. Shows (2) and (3) as the product itself.
    Needs **Feature K**; photos need **D**.
15. **The Chore Wheel / "who does the dishes"**. A household spinner for chores, picking a restaurant or deciding who
    pays the next round, that is **provably fair without a server**: everyone's phone commits a hidden random value,
    then reveals it, and the result is derived from all of them, so nobody, the relay included, can rig the spin
    (commit–reveal over the event log). A points ledger tracks who did what, and signatures settle "I did it
    yesterday!" arguments. It's funny on the surface but has real crypto underneath. Needs **Feature J** (or the
    app does it by hand as a reference implementation).
16. **Secret Santa that nobody knows** *(seasonal, it is December)*. Every Secret Santa app has an organiser or a
    server that sees the whole pairing. Here, nobody does: the draw is a small anonymous-shuffle protocol over an
    encrypted channel, so each person learns only their own recipient. It also handles wish lists, a budget and an
    "I've bought it" tick that only the giver sees. It is the hardest crypto here: the classic protocols are
    fiddly, and a simpler "fair enough" variant (commit–reveal + derangement with per-member sealed results) should
    be designed first. Needs **J** (+ the per-member sealing #33 already has).
17. **The Summer House Book** (*sommarstuga*). A cabin shared by a family or friends across generations: a booking
    calendar, a guestbook, "the water is turned off / the key is under the third stone" notes, a pantry list and
    meter readings. Two quirks: (a) **double bookings made offline** (two cousins book the same week with no signal)
    are a real merge conflict the app resolves *visibly* ("both of you booked week 28: who yields?"), the best
    showcase for principle 5 (apps choose conflict resolution); (b) the book is meant to outlive every app store
    listing, like the paper guestbook it replaces. Works with today's SDK (photos: **D**).
18. **Fridge Ledger / "who ate my yoghurt"**. A shared office or flat-share fridge: label your food, and the
    entry's `ttlSeconds` **is the best-before date**, so expired food literally vanishes from the log. A "rescue it"
    button offers soon-to-expire food to the others. It is the cutest legitimate use of TTL we have, and it works
    with today's SDK.
19. **Fed the dog?** A one-button app plus a home-screen widget for the classic household double-feeding
    problem: whoever presses gets "Alice fed Rex at 07:42" and everyone else's widget turns green. It is tiny,
    relatable and quick to build, and it is the forcing function for **G** (push without Google) and **H**
    (widget + background sync), the two gaps every real Android Vesta app will hit.
20. **Message in a Bottle / geo-notes**. Leave a note *at a place* that can be read only by someone who goes there:
    the note is encrypted with a key derived from a group secret plus the place's geohash cell, so the relay and
    people who never visited see nothing. Good for treasure hunts, a walking tour for friends or "I proposed here"
    notes. Weak as security (anyone who guesses the cell can read it), so it should be pitched as a game of
    curiosity, not a vault. Needs **Feature L** (a tiny helper; could live in the app).
21. **Recipe Family Tree**. Family recipes that *fork* like git: "Grandma's meatballs" → "Aunt Eva's, less salt" →
    "my vegan version", drawn as a lineage tree with `parentId`, each fork signed by whoever made it. A family
    cookbook is something that should last for generations, which matches (3). Works with today's SDK (photos: **D**).
22. **Borrowed! (lend-and-borrow tracker)**. "Who has my drill / my book / the camping stove." A handover is
    signed by both people (NFC tap or a QR scan of each other's screens), so "I gave it back!" can be settled.
    It is the friendly version of the tool-library "librarian" in `docs/patterns.md`, but peer-to-peer with no
    trusted writer. Needs **A**-style key exchange for the tap; otherwise today's SDK.
23. **Exquisite Corpse**. A collaborative story (or drawing) where each person sees only the last line written
    before their turn; everything else stays sealed until the end, then the whole thing is revealed at once
    (per-turn sealing to the next writer + a final key release). Asynchronous, turn-based and absurd. Needs
    nothing new beyond the #33 sealing primitives.
24. **Fridge Magnet Poetry**. A shared board of word magnets that the household drags around: `LwwMap` of word →
    position, with a history scrubber showing how the poem evolved. Visual and very little code, a good
    "first Compose + Vesta app" tutorial rather than a flagship. Scrubber needs **E**.
25. **Club Field Log** (birds, mushrooms, stars, trains). A club's shared sightings log with location, time and
    photos, where the data belongs to the members, not to a platform that may shut down or sell it. Membership is
    `broadcast` + `reader` (#25). It is close to Basecamp; listed for clubs and citizen-science groups.

### Features the brainstorm surfaced

- **A. Offline invite with a pre-sealed key** (`ChannelInvite`). #33 designed it (an invite carries `channelId +
  adminPublicKey`, the admin pre-seals for a known X25519 key) but only `initialMembers` exists; today the first join
  needs an admin online. NFC/QR exchange of both public keys at the trailhead would remove that. All four SDKs
  (the invite format is a cross-SDK contract).
- **B. Forwarding other authors' signed events.** The relay rejects a PUBLISH whose `clientId` is not the
  connection's. Allow it when `RequireSignedEvents` is on, the signature verifies, and the *author* has write access
  (idempotent on event id, so double delivery is harmless). This gives mesh sync (2), lifeboat re-seeding (3) and
  store-and-forward helpers. Needs a threat review: replaying a revoked member's old events, quota attribution
  (count against the author or the forwarder?), and `receivedAt` meaning "received by this relay", not "written".
  Paired with a pluggable **local transport** on Android (the `VestaSocketFactory` seam is the natural hook;
  Nearby Connections needs Play Services, Wi-Fi Direct does not).
- **C. Relay re-seed from client logs (Layer C; own events ✅, see *History copy* under Status).** An owner-authorised bulk import into an empty relay that
  keeps the original event ids and *relative* order. Fresh sequence numbers on the new relay are
  handled by relay epochs and local sequences (see *Relay moves* under Status): stores keep one copy per event id. A
  re-seeded relay does re-deliver known events once to each client. Probably also an admin `/admin/import` for the
  JSON Lines export.
- **D. Blobs / attachments.** Photos and snapshots do not belong in JSON events. Options: chunked `vesta.blob`
  events (simple, but costly for quotas), or a content-addressed side store on the relay (`PUT/GET /blobs/{sha256}`,
  quota-counted, encrypted client-side for encrypted channels, referenced by hash from a normal event). Leaning toward
  the side store; it is a relay surface change (Atrium pricing impact).
- **E. Replay helper.** `reducer.replayTo(sequence)` / a projection at a given sequence, on top of the local store.
  Small, and useful for debugging every app.
- **F. Verify report.** `verifyChannel()` → signature validity per event, unknown or revoked authors, sequence
  gaps. Wilder extension: per-author hash chains (each event names the author's previous event id) so a client can
  detect a relay *silently dropping* events, the one dishonesty the relay can still get away with today.
- **G. Push without Google.** An optional, payload-free "poke" from the relay to a **UnifiedPush** endpoint (open
  standard, self-hostable, FCM bridge available) when a channel gets an event, so the app wakes up and syncs. The relay
  still never sees plaintext; it sends only "channel X changed". This is the biggest real-world gap for mobile
  Vesta apps. It is a relay feature, opt-in per app, with registration through a new protocol message.
- **H. Android helpers.** A `vesta-android-ktx` / `vesta-compose` add-on: WorkManager periodic sync, a
  connection-state / outbox-badge composable, a QR + NFC invite sheet, and the already-open Compose relay picker.
  Keeps the core AAR UI-free (decision 7 of #34).
- **I. Owner-key handover / sunset manifest.** A manifest field that delegates (or adds) owner keys, so ownership
  can be handed over and an app keeps working after its developer leaves. It touches the trust root of relay
  independence (#20); needs a careful design.
- **J. Fair randomness (commit–reveal helper).** `FairDraw`: each participant publishes `hash(nonce)`, then the nonce;
  the result is derived from all the nonces once every reveal is in (or after a deadline, with non-revealers
  excluded and *named*, which is the protocol's known weakness: the last revealer can withhold). It is pure client
  logic over ordinary events, so the relay is unchanged; it may live in the example only, or become a projection
  primitive in all four SDKs if two apps need it (Chore Wheel, Secret Santa).
- **K. Threshold key sharing (Shamir *k*-of-*n*).** Split a channel or content key into shares sealed to members
  (the #33 sealing already does per-recipient encryption), released by a rule (a date, or a quorum agreeing).
  Also useful beyond Time Capsule: **social recovery** of an identity (three friends hold shares of your recovery
  phrase), which is a natural next step for #30. Cross-SDK vectors needed, like every crypto primitive.
- **L. Place-derived keys.** `HKDF(groupSecret, geohash(cell))` → a channel/content key. Small enough to stay in the
  app; listed so it is not mistaken for real access control.

### Shortlist (opinion, to discuss)

| Idea | Quirk / delight | Effort | Needs | Shows |
| --- | --- | --- | --- | --- |
| 1 Basecamp | offline map + expiring live location | high | A, D (+B, G, H) | 1, 2, 4 |
| 14 Time Capsule | "still works in 2036", no one can peek | medium | K (+D) | 2, 3 |
| 15 Chore Wheel | provably fair dishes duty | low–medium | J (in-app is fine) | 1, 2 |
| 17 Summer House Book | visible offline double-booking merge | medium | none (+D) | 1, 3 |
| 18 Fridge Ledger | TTL = best-before date | low | none | 1 |
| 19 Fed the dog? | one button + widget | low | G, H | 1 |
| 16 Secret Santa | nobody knows the pairing | high (crypto design) | J (+#33 sealing) | 2 |

Ranked by *pitch per effort*: **Chore Wheel** or **Fridge Ledger** are the quick, quirky next app with today's SDK
(Chore Wheel also proves the "relay cannot cheat" story). **Time Capsule** is the best single sentence for the
project's mission ("an app that promises to open in ten years") and justifies Feature K, which pays off again as
social recovery. **Basecamp** stays the ambitious flagship. **Open questions:** does the next app stay in `examples/`
(it pins published packages and must stay self-contained) or get its own repo and a Play Store listing? Should a
quirky app reuse the `todo-android` login (`RelayBackup` username + password) as the house style for examples, or
show device-group pairing instead, so the two examples teach different identity stories? Does the Basecamp map need
tiles that work offline without Google Maps (osmdroid / MapLibre + OSM)?

## Releasing

- **Shared version lives in 4 manifests**: `Directory.Build.props` (`VersionPrefix`),
  `clients/vesta-client-ts/package.json`, `clients/vesta-client-py/vesta_client/__init__.py`
  (`pyproject.toml` reads it dynamically), `clients/vesta-client-android/gradle.properties` (`VERSION_NAME`).
  Also bump the `implementation("…:vesta-client:X.Y.Z")` snippets in the root `README.md` and the Android README.
  Current: **0.5.0** published (tagged 2026-12-02; NuGet, npm, PyPI, Maven Central and the GitHub release all
  succeeded; adds `Shamir` + `Sealing` in all four SDKs for #35, which `examples/timecapsule-android` pins). Before that:
  (0.4.1 was the first release with the Android SDK; 0.4.2 fixed Android `recoverIdentity`, which always threw in 0.4.1; **0.4.3 fixes `AndroidKeystoreFileCipher`, which always threw "Caller-provided IV not permitted" on a real Keystore in 0.4.1/0.4.2**; C#/TS/Python code is unchanged since **0.4.0**, which had encrypted channels, `REVOKE_ACCESS`,
  `WELCOME.features`; relay image `server-v0.4.0` carries the same feature set and the `AddEncryptedChannels` migration).
- Bump all four → `powershell -File .github/scripts/check-version.ps1 -Tag vX.Y.Z` →
  `git tag vX.Y.Z && git push origin vX.Y.Z`. `release.yml` verifies, publishes NuGet
  (`VestaProtocol.Core`, `VestaProtocol.Client`), npm + PyPI (`vesta-client`) via OIDC trusted
  publishing (environment `release`, repo var `NUGET_USER`), the Android AAR to Maven Central (below), then a GitHub
  Release (the AAR is attached). Idempotent — safe to re-run. npm publishes directly via the trusted publisher — no
  manual approval on npmjs.com.
- **Android → Maven Central** (`maven` job, `./gradlew :vesta-client:publishAndReleaseToMavenCentral`, plugin
  `com.vanniktech.maven.publish`; coordinates `io.github.jesperandersson89:vesta-client`). **Unlike NuGet/npm/PyPI there
  is no OIDC trusted publishing on Central**, so it needs long-lived secrets. **One-time setup (not done yet):**
  (1) sign in at https://central.sonatype.com with the GitHub account and the namespace
  `io.github.jesperandersson89` verifies automatically (a custom domain would need a DNS TXT record instead);
  (2) *Account → Generate User Token*; (3) create a GPG key (`gpg --full-generate-key`), publish the public key
  (`gpg --keyserver keyserver.ubuntu.com --send-keys <id>`), export the private one
  (`gpg --export-secret-keys --armor <id>`); (4) add to the GitHub `release` environment the secrets
  `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` (the token pair), `MAVEN_SIGNING_KEY` (the armored key) and
  `MAVEN_SIGNING_KEY_PASSWORD`. Without them the job fails at publish; everything else (build, tests, AAR on the
  GitHub release) is unaffected. The job skips a version already on `repo1.maven.org`. A release is irrevocable and
  Central indexing (search, `repo1`) can lag by minutes to hours. `publishToMavenLocal` needs no credentials and is
  the dry run (check the AAR, sources, javadoc, `.module` and POM in `~/.m2`). Rejected: JitPack (builds from source on
  first request, no signing, weaker trust); GitHub Packages (needs auth even to read).
- **Relay image** is a separate tag line: `server-vX.Y.Z` → `release-server.yml` →
  `ghcr.io/jesperandersson89/vesta-server:X.Y.Z` (+`:latest`); `main` pushes get `:sha-<short>`.
- Only `VestaCore`/`VestaClient` pack (`IsPackable=false` default). Examples pin the published
  packages (C# `VestaProtocol.Client`, TS `^X.Y.Z` — regenerate lockfiles, Py `>=X.Y.Z`); bump
  them *after* the release is live (Dependabot or manual). `examples.yml` can be re-dispatched
  with `sdk_version`.
- **Expect the post-release `examples.yml` run to fail and re-dispatch it** (observed 0.4.0, 2026-10-29): it
  starts the moment `release.yml` finishes, but npm takes a few minutes to serve a new version and nuget.org
  indexes `VestaProtocol.Client` *before* its dependency `VestaProtocol.Core`, so the C# examples see
  `NU1102 … VestaProtocol.Core (>= X.Y.Z)` for ~15 minutes. PyPI is instant. Poll
  `https://api.nuget.org/v3-flatcontainer/vestaprotocol.core/index.json` until it lists the version, then
  `gh workflow run examples.yml -f sdk_version=X.Y.Z`.
- Atrium pins `VestaProtocol.Core` separately — bump it there after each release.
- **0.4.1 (2026-12-01) was the first release with the Android SDK** (C#/TS/Py code identical to 0.4.0). What happened:
  `verify` failed once on `VestaClient.Tests.EndToEndRoundTripTests.Client_ReceivesCatchUpEvents_OnConnect`
  (`Condition not met within 5000ms`; passes locally and in `build.yml`, so a timing flake on a shared runner) and
  `gh run rerun <id> --failed` went green with nothing published in between (publish jobs `need` verify). Maven job:
  signing + upload to the Central Portal worked first time (`Uploaded bundle … as AUTOMATIC, deployment id …`); Central
  then validates and releases **asynchronously**, so the job finishing green does not mean the artifact exists: check
  https://central.sonatype.com/publishing/deployments (status VALIDATING → PUBLISHING → PUBLISHED) and
  `https://repo1.maven.org/maven2/io/github/jesperandersson89/vesta-client/<v>/`. npm and NuGet took about 10 minutes
  to serve 0.4.1 as documented above. **Flaky test fixed (it also failed `verify` for 0.4.3):** the test attached its
  `OnEventsBatch` handler after `CreateClientAsync` returned, but the relay sends catch-up right after `WELCOME` and the
  receive loop starts then, so on a fast or slow-scheduled runner the batch arrived before anyone listened and the test
  waited 5 s for nothing. `CreateClientAsync` now takes a `beforeHandshake` hook and the test subscribes there. **Rule for
  tests that observe catch-up: subscribe before the handshake, never after.** (A `release.yml` `verify` failure with
  nothing published is safe to `gh run rerun <id> --failed`.)

## Conventions

net10.0, nullable, implicit usings, **no `var`**, file-scoped namespaces (one public namespace,
`Vesta`, for both SDK assemblies), no `#region`, records
for immutable data, switch expressions, `Async` suffix, tests `Method_Scenario_Expected`.
Port client-visible behaviour to **all four SDKs** (C#, TS, Python, Kotlin/Android; say so explicitly if C#-only). Sweep
examples when `VestaCore`/`VestaClient` surfaces change. Never hand-write EF migrations
(`dotnet ef migrations add` → both `.cs` + `.Designer.cs`). Update `docs/*.md` in the same
change (table in `.github/copilot-instructions.md`). Stop and ask on environment problems.

## Quirks & gotchas

- `.github/scripts/new-relay-keypair.cs` is a file-based app referencing `VestaCore`; it broke silently when the
  types moved to `namespace Vesta` (nothing builds it in CI). Fixed 2026-12-07 (`using Vesta;`); re-run it once
  after any VestaCore namespace change.
- Shell is **Windows PowerShell 5.1**: chain with `;` not `&&`; `pwsh` is not installed — use
  `powershell -File` for the `.ps1` scripts.
- Python dev interpreter: `.venv` at the repo root (`.venv\Scripts\python.exe`; the Store `python` on PATH
  lacks `cryptography`). Run `python -m unittest discover -s tests` **from `clients/vesta-client-py`**
  (from the repo root the package is not importable). TS: `npm test` in `clients/vesta-client-ts`.
- Expected test totals (all green): C# 255 Core + 175 Client + 251 Server (incl. Testcontainers Postgres
  tests) + 9 AccountServer; TS 186; Py 205; Android 313 JVM (3 relay-interop tests skipped without `VESTA_RELAY_URL`) + 6 instrumented (`connectedDebugAndroidTest`, needs an emulator; not in CI); `timecapsule-android` 13 JVM + 1 relay flow test (skipped without `VESTA_RELAY_URL`). Docker **is** available in this dev environment, so run the full server suite
  (about 3–4 min); don't skip the Postgres tests. `build.yml` lists test projects explicitly: add new ones there.
- **Linux dev box (Bazzite) with rootless Podman:** the full suites run with `DOTNET_ROOT=~/.dotnet`,
  `DOCKER_HOST=unix:///run/user/$UID/podman/podman.sock` and `TESTCONTAINERS_RYUK_DISABLED=true` for Testcontainers,
  and `JAVA_HOME` / `ANDROID_HOME` for Gradle. `dotnet ef` is a global tool in `~/.dotnet/tools`, which must be on `PATH`.
- **Testcontainers flake:** `57P01: terminating connection due to administrator command` from `InitializeAsync` is the
  Postgres image restarting itself after first-time setup while the test already connects. Seen once under load; rerun.
- **`WebApplicationFactory` on a real port** (for `VestaConnection`, which needs a real socket): `UseKestrel(port)` still
  bound the default 5000; `UseKestrel(o => o.Listen(IPAddress.Loopback, port))` works. See `RelayMoveTests`.
- **Android emulator (Windows, AMD/Intel with virtualization on and a hypervisor present):** `sdkmanager emulator
  "system-images;android-36;google_apis;x86_64"`, then `avdmanager create avd -n vesta_pixel -k "system-images;android-36;google_apis;x86_64"`.
  **Quirks:** (1) `avdmanager -d pixel_7` fails with "Could not load devices from …devices.xml" because the image has none;
  create without `-d` and the AVD comes out as a 320×640 / 160 dpi / GPU-off template, so edit
  `~/.android/avd/<name>.avd/config.ini` (`hw.lcd.width=1080`, `hw.lcd.height=2400`, `hw.lcd.density=420`,
  `hw.gpu.enabled=yes`, `hw.ramSize=3072`). (2) A stale AVD from an older Android Studio may point at a system image that
  is not installed; ignore or delete it. (3) Start it detached: `emulator.exe -avd vesta_pixel -no-snapshot -no-audio
  -no-boot-anim -gpu auto` (about 75 s to boot; poll `adb shell getprop sys.boot_completed`). (4) The host is `10.0.2.2` from
  the emulator, so a relay on `0.0.0.0:5150` is `ws://10.0.2.2:5150/ws`. (5) Drive and look at the UI without a window:
  `adb exec-out screencap -p`, `adb shell uiautomator dump` (parse `bounds` of nodes by text; an extended FAB is not exposed,
  tap it by coordinate) and `adb shell input tap|text|keyevent`; `keyevent 279` pastes the clipboard into the focused field,
  which is how to read an invite code out of the app. `adb shell pm clear <pkg>` resets the app. (6) The Keystore and Compose
  rendering only exist on a device: JVM tests passed while the first real sign-up crashed.
- **Android toolchain (Windows dev box):** JDK 17 (`winget install Microsoft.OpenJDK.17`; the default `java` on PATH was
  11, so set `$env:JAVA_HOME = 'C:\Program Files\Microsoft\jdk-17…'` per shell), Android SDK in
  `%LOCALAPPDATA%\Android\Sdk` (`cmdline-tools` + `platforms;android-36` + `build-tools`; `$env:ANDROID_HOME` or a
  git-ignored `local.properties` with an escaped `sdk.dir=C\:\\Users\\…`, which lint flags if unescaped). Build with
  the wrapper from `clients/vesta-client-android`: `.\gradlew.bat :vesta-client:testDebugUnitTest`
  (reports in `vesta-client\build\test-results\testDebugUnitTest\*.xml`; PowerShell hides Gradle's test summary
  when you filter output, so read the XML). Real-relay check: start the relay detached with
  `UseInMemoryStore=true` and `ASPNETCORE_URLS=http://127.0.0.1:5199` (redirect its output to a file: piping it
  through `Select-Object -First N` closes the pipe and kills it), then `$env:VESTA_RELAY_URL = "ws://127.0.0.1:5199/ws"`.
  **`dotnet run` needs `--no-launch-profile` for that**: otherwise `Properties/launchSettings.json`'s `applicationUrl`
  wins over `ASPNETCORE_URLS` and the relay listens on 5150 (where the emulator's apps then connect to your test relay);
  the todo README's command had this bug (fixed with #35).
- **Building an example against an unreleased SDK** (examples pin published versions): `.\gradlew.bat
  :vesta-client:publishToMavenLocal` in `clients/vesta-client-android`, then build the example with an init script
  that is never committed: `settingsEvaluated { dependencyResolutionManagement.repositories.mavenLocal() }`, passed
  as `--init-script <file>`. The example stays self-contained and CI stays on Maven Central.
- **An implicit (first-publish) channel can be squatted.** Anyone who knows a channel id can `CREATE_CHANNEL` it as
  private/broadcast before the app first publishes there, and from then on the app is refused. An app that derives
  channel ids from public data (a group id on a contact card, a capsule id) must create its open channels explicitly
  as `public` as soon as the id exists (#35 does this for mailboxes and release channels).
- **Device-group membership is time-dependent.** Checking an old event against the group *now* drops everything a
  since-unlinked device signed (after a restore: all sent capsules, saved contacts). Check against the membership when
  the relay received the event (`receivedAt` vs the unlink's `receivedAt`), as #35's `GroupVerifier` does; a candidate
  for the SDK's `DeviceGroupProjection` if a second app needs it.
- **The emulator may be shared.** During #35 another session brought `todo-android` to the front while a UI script was
  driving the Time Capsule app; check `adb shell dumpsys window | Select-String mCurrentFocus` before each tap batch and
  stop (do not tap "through" someone else's app) if the focused package is not yours.
- **SDK listener flows are lazy** (`VestaConnection.acks` / `errors` / `events` are `callbackFlow`s): the listener
  registers when the collecting coroutine first runs, not at `launch`. To wait for the ACK of a request, collect into a
  long-lived `MutableSharedFlow` from the moment the connection is created (both Android examples do), then subscribe
  to that with `CoroutineStart.UNDISPATCHED` before sending. Compose lint: cast-free `LocalActivity.current`, not
  `LocalContext.current as Activity` (`ContextCastToActivity` is an error).
- **Android build gotchas:** AGP 9 has built-in Kotlin (do not apply `kotlin-android`) but its default compiler is
  older than what current libraries ship; declaring `org.jetbrains.kotlin.android` with `apply false` in the root
  puts the newer KGP on the classpath. OkHttp 5.4+ has `minCompileSdk` 36 and 5.5+ 37, which forces **every consuming
  app** to raise its `compileSdk`, so it is pinned to 5.3.2 (check `aar-metadata.properties` before bumping any
  AndroidX/OkHttp dependency). `explicitApi()` is on. **Kotlin block comments nest**: a KDoc containing `/*` (for
  example `/federation/*`) swallows the rest of the file. Tests that collect a flow with `async` must let the
  collector register (a short `delay`) before triggering the event, or a fast loopback relay races the listener;
  a test that points at a just-closed MockWebServer port is flaky (another test can grab the port), use
  `ws://127.0.0.1:1/ws`. Kotlin `async { }` written as `kotlinx.coroutines.async(...)` resolves to a deprecated
  top-level function: import and call it inside the scope.
- PowerShell wraps a native command's stderr as `NativeCommandError` and shows `Exit code: 1` even when
  the run passed (Python `unittest` writes its result to stderr): read the `OK` / `FAILED` line, not the
  exit code, and don't pipe through `Select-String` patterns containing unescaped quotes.
- **Crypto interop:** pin cross-language vectors computed by an *independent* implementation (Python's
  OpenSSL-backed `cryptography`, or `@noble/*`) in all three SDKs' tests. That is what caught NSec's
  `Argon2Parameters.MemorySize` being in **KiB** (not bytes), which silently asked for gigabytes. Shared
  vectors live in `HelloProofTests`/`hello-proof.test.mjs`/`test_hello_proof.py` (seed `32 × 0x00`) and
  `IdentityBackupTests`/`backup.test.mjs`/`test_backup.py`.
- TS 5.7+ types `Uint8Array` as `Uint8Array<ArrayBufferLike>`: pass it to WebCrypto with `as BufferSource`.
  Use `argon2idAsync` (not `argon2id`) so a 64 MiB derivation doesn't freeze the event loop/UI.
- `src/VestaCore/Identity/Bip39WordList.cs`, `clients/vesta-client-ts/src/bip39-wordlist.ts` and
  `vesta_client/_bip39_words.py` are **generated** from the BIP-39 English list (SHA-256
  `2f5eed53…dbda`, https://github.com/bitcoin/bips/blob/master/bip-0039/english.txt); regenerate, don't
  hand-edit.
- `VestaConnection` always opens a real `ClientWebSocket`, so TestServer sockets can't drive it. Test the
  SDK handshake against a scripted loopback Kestrel relay (`HelloProofHandshakeTests`); `VestaTestClient`
  is a separate lightweight client and does not do the HELLO proof.
- Server integration tests: `factory.WithWebHostBuilder(b => b.UseSetting("Protocol:…", "…"))` per test
  (options bind from the `Protocol` section); `volatile` publishes are never ACKed, so the first reply
  after a volatile burst is the first error; register apps and set quotas through `IAppStore` from
  `factory.Services`.
- `dotnet ef` (global tool) works from the repo root: `dotnet ef migrations add <Name> --project
  src/VestaServer/VestaServer.csproj`; check both `.cs` + `.Designer.cs` and the snapshot.
- `PATCH /admin/apps/{id}/quotas` is **replace-all** (missing fields become null), and any client that
  does not know a newly added quota field resets it — mirror new `AppQuotas` fields in Atrium first.
- By default the relay does not restrict who may create channels under an app namespace (only the creator becomes
  channel admin); the per-app `owner_only_channel_creation` flag (#26) closes the squatting hole when set.
- SDK gotcha (2026-10-28 pause test), **fixed:** when a relay answers HELLO with an `ERROR` (for example
  `UNKNOWN_APP` because a channel in the HELLO belongs to an unregistered namespace), the attempt's failure reason
  in `RelaysExhaustedError` / `RelaysExhaustedException` was only "Expected WELCOME, got ErrorMessage" (Python), the
  socket close reason (TS) or "Connection closed during handshake" (C#): the code and message were dropped, which
  made a registration script look like a connectivity failure. All three now report `CODE: message`
  (`RefusedHelloTests`, `relay-recovery.test.mjs`, `HelloProofHandshakeTests`). Registering still needs
  `channels=[]` first.
- A registered app namespace with no quotas still has the relay's default 600 events/min per client, and its
  publishes are counted toward the monthly message total, so usage can be pre-loaded before Atrium applies a tier.
- SDK gotcha (found by the 2026-10-28 live smoke test), **fixed:** `REGISTER_APP`, `CREATE_CHANNEL`,
  `GRANT_ACCESS` and `DELETE_CHANNEL` are answered with an ACK whose event id is the nil GUID. C# always raised it
  through `OnAck`, but the TS and Python SDKs swallowed it, so `registerApp` / `createChannel` gave no success
  signal. They now emit it through `ack` / `on_ack` like C# (the internal register-first handshake still consumes
  its own); `control-ack.test.mjs`, `test_control_ack.py`, `ControlAckTests`. Decision: surface the existing ACK
  rather than make `registerApp` / `createChannel` return promises, because a promise a caller ignores turns a
  relay error into an unhandled rejection. Promise helpers (`createChannelAndWait`) remain a possible follow-up.
- Pre-existing build warnings, ignore: NU1902 `Microsoft.Build.Tasks.Git` 8.0.0, NU1903 `SSH.NET`
  2025.1.0 (VestaServer.Tests).
- C# relay picker opens a loopback web page; tests disable it via
  `VestaConnection.RelayPickerEnabled = false` (`TestEnvironment.cs`). `WebRelayPickerTests`
  inject an offline `FederationClient` to avoid a 10 s DNS-timeout flake.
- Python `sign_event()` enforces `event.client_id == identity.client_id`; TS does not — intentional.
- Python connection tests patch `vesta_client.connection.websockets.connect` with a `FakeSocket`
  (`asyncio.Queue`) + `wait_until` helper.
- Server integration tests need Docker (Testcontainers Postgres). Relay needs Postgres
  LISTEN/NOTIFY — never swap the store for Azure SQL; Azure Flexible Server caps at major 16.
- The admin GUI (`wwwroot/admin/`) is no-build plain CSS/JS under a strict CSP (`script-src 'self'`,
  no inline styles/handlers): set widths via JS (`data-pct`), never `style=` attributes. The
  vendored `noble-ed25519-2.1.0.js` is ESM saved as `.js` — to run it in Node copy it to `.mjs`.
  Editing assets with PowerShell 5.1 `Get-Content`/`Set-Content` without `-Encoding UTF8` double-encodes
  non-ASCII (`…`, `—`, `→`); use the edit tools.
- **Admin GUI look (2026-12-02): dark-only, same rules as the Atrium site's "unslop" pass.** Square corners
  everywhere (no radius tokens at all), a 2px ember top rule on cards (red on `.card-danger`) instead of
  shadows, 4px coloured left rules on alerts (blue info, green success, amber warning, red danger), square
  non-pill badges, blue (`badge-blue`, `.kbd`) for secondary info and ember kept as the one accent, and a
  left-aligned header with the nav beside the wordmark and a 2px ember underline on the active link
  (`.header-main`, `-1px` margin so it sits on the header border). Dark is the only theme: components use the
  semantic variables (`--bg`, `--surface`, `--border`, `--text*`) rather than the raw stone scale, so a
  future light/auto theme only has to swap those. Decision: the primary button is `ember-600` (white text
  4.7:1) with `ember-700` on hover; Atrium's `ember-500` + white is only ~3.6:1, which is too low on a dark
  page for 14px text. Rejected: `prefers-color-scheme` auto-switching (an operator console, one tested look).
  No logo mark: Atrium's square mark is Atrium's brand and this repo must not reference it. The sample for
  checking it by eye is a relay with `UseInMemoryStore=true` and a throwaway `Admin__BootstrapPublicKeys__0`.
  Tests are unaffected (static assets only).
- `build.yml` skips pushes and PRs that touch only `docs/**` or `*.md` (`paths-ignore`, 2026-12-07), so a docs-only
  change runs no CI and no `:sha-<short>` relay image is pushed for it. If a Markdown file ever becomes a build input
  (the packed `src/*/README.md` already is, but only for `release.yml`), remove it from the ignore list. No branch
  protection or ruleset requires these checks; adding a required check would make a skipped run block the merge.
- After a release, NuGet/npm indexing lags minutes: `dotnet restore --no-cache`; an
  `examples.yml` run right after may fail `ETARGET` — re-dispatch.
- `docker-compose.yml` is dev-only (open mode, host port 5150). Operator keypair:
  `dotnet run .github/scripts/new-relay-keypair.cs`.
- Archived PLANNING table rows exceed 2000 chars — `grep`/`read_file` truncate them; read with
  `Get-Content` + `Substring` if you need the tail.
