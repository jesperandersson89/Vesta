# Vesta — Planning

Compact working reference: what Vesta is, the decisions that must not be re-litigated, what is
done/open, how to release, and the quirks that bite when switching machines. Full historical
rationale (storage comparison, device-group phases, every TODO row, original milestones) is
archived at [docs/archive/PLANNING-2026-10-01.md](docs/archive/PLANNING-2026-10-01.md); user-facing
how-to lives in [docs/](docs/README.md). Code is the source of truth when docs disagree.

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
- **#33 Per-channel encryption.** ✅ **Done end to end, 2026-10-29: A (relay), B (primitives), C (SDK glue), D (Atrium: per-tier caps, meter, pricing); unreleased.**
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

  ✅ **Phase A shipped (2026-10-29, unreleased — next `server-v0.4.0` / SDK `0.4.0`).** `CreateChannelMessage.Encrypted`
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
  app (deferred until SDK `0.4.0` is published, because examples pin the published packages); a `DecryptingReducer`
  convenience wrapper (apps currently wire `OnEvent` to `reducer.Apply` themselves); multi-admin key handoff; the
  admin GUI badge.

  ✅ **Phase D shipped in Atrium (2026-10-29, its D11).** Encrypted channels are capped per tier — Free 1, Pro 50,
  Realtime 100 — via `RelayAppQuotas.MaxEncryptedChannels`, with an "Encrypted channels n / N" meter on the app
  page and a Pricing line; a per-channel paid add-on is deferred with Atrium's other price decisions. **Release
  order:** `server-v0.4.0` (this relay) → Atrium bumps `relayImageTag` → Atrium portal deploy, in that order, because
  the portal now promises a cap the `0.3.1` relay does not enforce. **Release checklist for 0.4.0 (not done):** bump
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

- **Mobile & TLS (clarified 2026-10-29).** iOS (App Transport Security) and Android (cleartext traffic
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

**Deferred:** device-group phases 2–6; relay Layer C (re-seed empty relay from client logs);
admin scoped keys (read-only vs full), client-side importer for the export format; **mobile SDK
coverage** — validate `VestaProtocol.Client` (NSec native + SQLite) under .NET MAUI, Unity IL2CPP/Mono
and Godot C#, validate the TS SDK under React Native / Capacitor (needs a non-`localStorage` store),
and decide whether a Swift SDK is ever in scope (Kotlin/Android shipped, #34); point the README
Atrium link at the live portal URL; optional `examples/TrustedWriter` demo of the #26 pattern (a
non-game example such as the tool-library "librarian" from `docs/patterns.md`).

## Brainstorm: an impressive Android demo (2026-12-02, nothing decided)

A no-limits brainstorm session. `examples/todo-android` shows that the SDK works; this asks which app would
make someone *want* Vesta. Ideas are listed as they came up. A **Feature** marker means the idea needs something the
SDK or relay does not have yet. Those are listed separately at the end because they may be worth building anyway.

**What a demo should prove (the test for every idea):** (1) *pull the plug*: the relay dies, the app keeps working,
and it comes back on another relay with nothing lost; (2) *my data, my keys*: the operator sees only ciphertext and
the identity is a key on the phone, not an account in a database; (3) *the maker can leave*: the app keeps running
after its developer stops paying; (4) *it is just a protocol*: an Android phone, a browser and a Python script
share one channel. A demo that shows only (1) is "Firebase with extra steps"; a good one shows at least three.

### Ideas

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
- **C. Relay re-seed from client logs (Layer C, deferred).** An owner-authorised bulk import into an empty relay that
  keeps the original event ids and *relative* order. Open question: the new relay assigns fresh sequence numbers, so
  clients need a mapping or a "relay epoch" to avoid double-applying. Probably also an admin `/admin/import` for the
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

### Shortlist (opinion, to discuss)

| Idea | Wow | Effort | New features | Proves |
| --- | --- | --- | --- | --- |
| 1 Basecamp | high | high | A, D (+B, G, H) | 1, 2, 4 |
| 3 Lifeboat (as part of 1 or 6) | very high | medium | C (+B) | 1, 3 |
| 6 Live poll | high on stage | low–medium | none (manifest failover exists) | 1, 4 |
| 4 Sensor station | medium, DIY-perfect | low | (D for snapshots) | 4 |
| 5 Cross-SDK chess | medium | low | none | 4 |
| 2 Sneakernet | very high | high | B + local transport | 1, 2 |

Suggested path: **6 first** (cheap, needs no new protocol features, and is a talk demo with the plug-pull), then
**Basecamp** as the flagship, building Features A → D → B in that order. Each feature is useful outside the demo,
and **Lifeboat** ends the flagship demo. **Open questions:** does the flagship stay in `examples/` (pins published
packages, must stay self-contained) or get its own repo and a Play Store listing? Who runs relay B on stage (a second
local container vs. Atrium, without this repo referencing Atrium)? Does the Basecamp map need tiles that work
offline without Google Maps (osmdroid / MapLibre + OSM)?

## Releasing

- **Shared version lives in 4 manifests**: `Directory.Build.props` (`VersionPrefix`),
  `clients/vesta-client-ts/package.json`, `clients/vesta-client-py/vesta_client/__init__.py`
  (`pyproject.toml` reads it dynamically), `clients/vesta-client-android/gradle.properties` (`VERSION_NAME`).
  Also bump the `implementation("…:vesta-client:X.Y.Z")` snippets in the root `README.md` and the Android README.
  Current: **0.4.3** (0.4.1 was the first release with the Android SDK; 0.4.2 fixed Android `recoverIdentity`, which always threw in 0.4.1; **0.4.3 fixes `AndroidKeystoreFileCipher`, which always threw "Caller-provided IV not permitted" on a real Keystore in 0.4.1/0.4.2**; C#/TS/Python code is unchanged since **0.4.0**, which had encrypted channels, `REVOKE_ACCESS`,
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

- Shell is **Windows PowerShell 5.1**: chain with `;` not `&&`; `pwsh` is not installed — use
  `powershell -File` for the `.ps1` scripts.
- Python dev interpreter: `.venv` at the repo root (`.venv\Scripts\python.exe`; the Store `python` on PATH
  lacks `cryptography`). Run `python -m unittest discover -s tests` **from `clients/vesta-client-py`**
  (from the repo root the package is not importable). TS: `npm test` in `clients/vesta-client-ts`.
- Expected test totals (all green): C# 247 Core + 149 Client + 245 Server (incl. Testcontainers Postgres
  tests) + 9 AccountServer; TS 163; Py 180; Android 281 JVM (3 relay-interop tests skipped without `VESTA_RELAY_URL`) + 6 instrumented (`connectedDebugAndroidTest`, needs an emulator; not in CI). Docker **is** available in this dev environment, so run the full server suite
  (about 3–4 min); don't skip the Postgres tests. `build.yml` lists test projects explicitly: add new ones there.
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
- After a release, NuGet/npm indexing lags minutes: `dotnet restore --no-cache`; an
  `examples.yml` run right after may fail `ETARGET` — re-dispatch.
- `docker-compose.yml` is dev-only (open mode, host port 5150). Operator keypair:
  `dotnet run .github/scripts/new-relay-keypair.cs`.
- Archived PLANNING table rows exceed 2000 chars — `grep`/`read_file` truncate them; read with
  `Get-Content` + `Substring` if you need the tail.
