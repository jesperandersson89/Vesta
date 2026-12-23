# Vesta — Copilot Instructions

## Project Overview

Vesta is a protocol and runtime for building networked applications without surrendering ownership to a central service. The server is a relay (like a git remote or torrent tracker), not the authority. Clients own their data.

Read `PLANNING.md` at the repo root for full architecture decisions.

## Release Status

**RELEASED: NO** (set 2026-12-23)

Vesta has no real users yet. Packages and relay images are published, but only for our own testing. Only
the maintainer changes this flag; do not infer a release from version numbers, tags or published packages.

While it says **NO**:

- **Break things freely.** Wire format, public API, database schema and local store formats may change without
  deprecation, fallbacks or upgrade paths. Prefer the simplest design over a compatible one, and remove
  compatibility code when you touch it.
- **Assume one version everywhere.** Relay and all four SDKs are upgraded together. Do not write code or tests for
  older relays, older SDKs or existing client databases, and do not plan release order around them.
- **Do not raise compatibility or migration as a concern** in plans, reviews or summaries.

This does **not** relax: security and privacy, correctness, tests, parity between the SDKs, generated (never
hand-written) EF migrations, or asking before deleting data or touching a deployed environment.

When it changes to **YES**: compatibility rules apply from that version on. First review what became hard to change
(wire format, signing input, encryption envelopes, local store schemas), then replace this section with the policy.

## Tech Stack

- **Language**: C# (.NET 10), with TypeScript/JS, Python and Kotlin (Android) clients
- **Server**: ASP.NET Core minimal API + WebSocket
- **Server DB**: PostgreSQL 18 (via raw Npgsql for events, EF Core for metadata)
- **Client DB**: SQLite (via Microsoft.Data.Sqlite)
- **Serialization**: System.Text.Json
- **Identity**: Ed25519 keypairs (self-sovereign)
- **Transport**: WebSocket (primary), HTTP fallback
- **Packaging**: Docker image of the relay (`src/VestaServer/Dockerfile`) published to GHCR

## Solution Structure

```
Vesta/
├── .github/workflows/          # build, SDK release (v*), relay image release (server-v*)
├── docker-compose.yml          # local dev relay (Postgres + relay, open mode)
├── src/                        # Core infrastructure (the "product")
│   ├── VestaCore/              # Shared types, protocol, serialization
│   ├── VestaServer/            # ASP.NET Core host (relay + persistence)
│   └── VestaClient/            # C# client library
├── clients/                    # Client libraries in other languages
│   ├── vesta-client-ts/        # TypeScript client (npm)
│   ├── vesta-client-py/        # Python client (pip)
│   └── vesta-client-android/   # Kotlin/Android client (AAR, Maven Central)
├── examples/                   # Demo apps consuming the client libraries
│   ├── ChatRoom.CLI/           # C# chat demo
│   ├── TodoList.CLI/           # C# todo demo
│   ├── Presence.CLI/           # C# presence/heartbeat demo (TTL + LwwMap showcase)
│   ├── chess-web/              # TS browser multiplayer chess demo
│   ├── clipboard-ts/           # TS shared clipboard demo
│   ├── colorwheel-py/          # Python colorwheel demo
│   └── collab-edit-py/         # Python collaborative editor demo
└── tests/
    ├── VestaCore.Tests/
    ├── VestaServer.Tests/
    └── VestaClient.Tests/
```

**Key distinction**: `src/` + `clients/` = the SDK. `examples/` = proof it works.

## Code Conventions

- **Target**: net10.0
- **Nullable**: enable (all projects)
- **Implicit usings**: enable
- **Naming**: PascalCase for public members, \_camelCase for private fields, camelCase for local variables
- **No `var`**: Always use explicit types — never use `var` for variable declarations
- **Async**: All I/O methods should be async, suffixed with `Async`
- **Records**: Prefer records for immutable data types (events, protocol messages)
- **Pattern matching**: Prefer switch expressions over if/else chains
- **File-scoped namespaces**: Always use file-scoped (`namespace X;`)
- **Primary constructors**: Use where appropriate for DI
- **No regions**: Never use `#region`

## Architecture Rules

1. **Events are immutable** — never modify an event after creation
2. **Server doesn't interpret payloads** — it stores and forwards; business logic is client-side
3. **All protocol messages go through VestaCore types** — server and client share the same message definitions
4. **IEventStore interface** is the storage abstraction — implementations differ (Npgsql server-side, SQLite client-side)
5. **EF Core** handles metadata tables (channels, cursors, access control) — NOT the events table
6. **Raw Npgsql** handles the event hot path (append, range reads, LISTEN/NOTIFY)
7. **Conflict resolution** is app-defined — VestaCore provides LWW and append-only helpers, apps choose

## Key Types (VestaCore)

- `VestaEvent` — client-authored immutable event record (id, channelId, timestamp, clientId, type, payload, parentId, signature)
- `SequencedEvent` — wraps `VestaEvent` + server-assigned metadata (sequence, receivedAt). Composition, not inheritance.
- `Channel` — channel metadata
- `ProtocolMessage` — base type for all wire messages (HELLO, PUBLISH, EVENT, ACK, etc.)
- `IEventStore` — storage abstraction (accepts `VestaEvent`, returns `SequencedEvent`)
- `VestaIdentity` — Ed25519 keypair wrapper

**Important**: `VestaEvent` is what clients create/sign. `SequencedEvent` is what the server stores/broadcasts. Never mix them up — the type system enforces this.

## Protocol Key Decisions

- **Sequence** = per-channel monotonic BIGINT assigned by the server. This IS the ordering/position mechanism. No separate "cursor" concept.
- **Channel IDs** are human-readable string slugs (e.g., `"myapp/todo-list"`), not UUIDs. Validated: `[a-z0-9][a-z0-9\-/]*[a-z0-9]`, max 128 chars.
- **Event signing** uses RFC 8785 (JSON Canonicalization Scheme) for the signing input, Ed25519 for the signature. Sign all client-authored fields except `signature` itself.
- **Ephemeral events** carry `metadata.ttlSeconds` — persisted normally but excluded from catch-up queries when expired.
- **Channel creation** is implicit in open mode (first PUBLISH/SUBSCRIBE creates it).

## Testing

- Use xUnit for all test projects
- Prefer integration tests that test the full event round-trip (publish → store → receive)
- Use `Testcontainers` for PostgreSQL in server integration tests
- Name tests: `MethodName_Scenario_ExpectedBehavior`

## When Making Changes

- Always check `PLANNING.md` for architectural decisions before proposing alternatives
- Keep the protocol generic — don't add app-specific logic to VestaCore or VestaServer
- When adding a new protocol message, update both the C# types AND the message type documentation
- Run `dotnet build` after changes to verify compilation
- Event payloads are always `JsonElement` or `JsonDocument` — never strongly-typed app models in core
- **Record what you learn in `PLANNING.md`, in the same change, without being asked.** A non-obvious
  decision (and the alternative you rejected) goes into the relevant TODO entry or section; a gotcha,
  tooling quirk, surprising default, cross-repo effect or security finding goes into `Quirks & gotchas`
  (or the TODO it belongs to, marked **Still open** if unfinished). Keep the expected test totals there
  current. `PLANNING.md` is for *why* and *watch out*; user-facing *how* goes in `docs/`. When a finding
  affects `vesta_atrium`, add a matching note to its `PLANNING.md`.

## Keeping Clients and Examples in Sync

> **Un-shelved (2026-09-28).** TS and Python were previously allowed to drift while the C# SDK
> churned; that churn (relay independence, federation) has settled, and a catch-up sweep brought
> all three SDKs to parity. Treat **all three clients as reference implementations** — port new
> client-visible behavior (outbox/dead-letter logic, limit classification, snapshotting, relay
> resolution, etc.) to all three unless there's a specific reason not to. If a change is
> genuinely C#-only for now, say so explicitly in the response instead of silently skipping TS/Py.

When you change anything in `src/VestaCore/` (protocol messages, `VestaEvent` shape, signing rules, metadata semantics, channel ACL, etc.) or in `src/VestaClient/`, sweep the examples before declaring the task done:

- **TypeScript client** — `clients/vesta-client-ts/src/` — port the behavior; run `npm test`.
- **Python client** — `clients/vesta-client-py/vesta_client/` — port the behavior; run the unittest suite.
- **Android client (Kotlin)** — `clients/vesta-client-android/vesta-client/src/main/kotlin/` — port the behavior; run `.\gradlew.bat :vesta-client:testDebugUnitTest` from `clients/vesta-client-android` (needs JDK 17 + Android SDK, see `PLANNING.md` quirks).
- **C# examples** — every `examples/*.CLI/` project that uses the changed surface. Build each affected project.
- **TS/JS examples** — `examples/chess-web/`, `examples/clipboard-ts/`.
- **Python examples** — `examples/colorwheel-py/`, `examples/collab-edit-py/`.

Rules of thumb:

- If you added a wire-level field (e.g. `metadata` on `VestaEvent`), all three clients must serialize / deserialize it round-trip and exclude it from signing input where applicable.
- If you added an SDK primitive (e.g. `LwwMap`/`Projections`), pick at least one example per language to refactor onto it as a smoke test — don't leave the primitive unused.
- If an example would need a large rewrite, note that explicitly in the response instead of silently leaving it stale.
- After edits, run `dotnet build Vesta.sln`, `npm test` / `npm run build` in the touched TS packages, and `python -m unittest discover -s clients/vesta-client-py/tests` (or `python -m compileall` for examples) to confirm nothing rotted.

## Publishing (NuGet / npm / PyPI)

`VestaProtocol.Core` + `VestaProtocol.Client` (NuGet), `vesta-client` (npm), `vesta-client` (PyPI) are real
published packages under one shared version (see TODO #22 and the `## Releasing` runbook in
`PLANNING.md`). Practical implications:

- **Version is committed, not derived.** It lives in four places that must agree:
  `Directory.Build.props` (`VersionPrefix`), `clients/vesta-client-ts/package.json` (`version`),
  `clients/vesta-client-py/vesta_client/__init__.py` (`__version__`),
  `clients/vesta-client-android/gradle.properties` (`VERSION_NAME`, published to Maven Central). Run
  `pwsh .github/scripts/check-version.ps1` after bumping any of them.
- **Only `VestaCore`/`VestaClient` pack.** `Directory.Build.props` defaults `IsPackable=false`;
  don't flip it on for `VestaServer` or the test/example projects.
- **Examples now consume the published packages** (`PackageReference VestaProtocol.Client` in the C#
  CLIs, `"vesta-client": "^0.1.0"` in the TS examples, `vesta-client>=0.1.0` in the Python
  examples), each a plain pinned reference so a copied line looks like any external library.
  Don't bump them in the SDK-bump change: Dependabot (`.github/dependabot.yml`) opens a PR
  per registry once the new version is live (a `v*` tag push publishes, via `release.yml`).
- **Examples have their own pipeline** (`.github/workflows/examples.yml`): builds every example
  against the published packages, runs after each release, on `examples/**` PRs, and can be
  re-run manually with an optional `sdk_version` (`latest` or `X.Y.Z`) without committing anything.
  Keep each example self-contained (no `ProjectReference`, `file:` or `-e ../..`).
- **`vesta_atrium` depends on `VestaProtocol.Core`** from NuGet (`PackageReference` in
  `Atrium.Web.csproj`, TODO #19/#22) — it no longer reimplements any primitives locally. Bumping
  `VestaIdentity`, `Base64Url`, or `AppId` (all in namespace `Vesta`)
  is a cross-repo breaking change: Atrium's `VestaProtocol.Core` package reference needs a matching bump
  after the next Vesta release, not just an internal refactor.

## Documentation

User-facing documentation lives in `docs/` (entry point: [docs/README.md](../docs/README.md)). Architectural rationale lives in [PLANNING.md](../PLANNING.md). User-facing setup lives in [README.md](../README.md). Keep all three in sync when behaviour changes.

When you change something that has user-visible impact, update the relevant doc in the same change:

| You changed...                                                                   | Update                                |
| -------------------------------------------------------------------------------- | ------------------------------------- |
| `VestaEvent` shape, signing rules, `replace` / `volatile` / `metadata` semantics | `docs/events.md`                      |
| Projection primitives (new primitive, new method, semantics)                     | `docs/projections.md`                 |
| Encrypted channels (key handshake, `EncryptedChannel` API, key stores, rotation) | `docs/encryption.md`                  |
| Protocol message types, `$type` discriminators, wire format                      | `docs/protocol.md`                    |
| Server config keys (`appsettings.json`), hosted services, ACL behaviour          | `docs/server-configuration.md`        |
| Anything user-visible at the SDK or CLI surface                                  | `README.md` if it affects quick-start |
| Architecture decision (why, not how)                                             | `PLANNING.md`                         |

Rules of thumb:

- Code is the source of truth. If a doc disagrees with the code, fix the doc, not the code (unless the code is wrong).
- Don't create new top-level doc files without a reason — extend the existing four first. If a new file is genuinely needed, add it to the index table in `docs/README.md`.
- Link to source files (`[src/.../X.cs](../src/.../X.cs)`) instead of pasting large code blocks — they go stale.
- When marking a TODO ✅ in `PLANNING.md`, also update the affected doc — `PLANNING.md` is for "why we chose this", not for "how to use it".
- Do NOT create separate "changelog" or "release notes" markdown files to document changes you just made unless the user explicitly asks for them.

## Problem Handling

- **Stop and ask** when encountering environment/infrastructure problems (Docker not running, database not reachable, missing tools, permission errors, etc.) — do NOT silently work around them
- Do not substitute a different tool or approach just because the expected one isn't available — ask the user to fix the environment first
- If a test or command fails due to external dependencies being unavailable, report the issue clearly and wait for confirmation before proceeding

## Relay Image & Deployment Boundary

This repo is public and **ships artifacts; it does not operate anything.** It contains no cloud
infrastructure (no Bicep/Terraform, no deploy workflows, no cloud credentials) and must never
reference Atrium.

- **Relays are for operators only.** App developers connect to a relay; they never deploy one.
  Keep that framing first in any relay-related doc ([docs/operating-a-relay.md](../docs/operating-a-relay.md)).
- The relay is published as a container image: `ghcr.io/jesperandersson89/vesta-server`, built by
  `.github/workflows/release-server.yml` on **`server-vX.Y.Z`** tags (separate from the SDK `v*`
  tags): `:X.Y.Z` plus `:latest` for non-prereleases. `main` pushes get `:sha-<short>`, never
  `:latest`. `build.yml` builds the image on every PR.
- The image listens on **8080** as a non-root user and needs `ConnectionStrings__Vesta` (or
  `UseInMemoryStore=true` for dev). Health: `/health`, `/health/ready`. Keep the Dockerfile,
  `docker-compose.yml` and `docs/operating-a-relay.md` in sync when the server config surface
  changes.
- `docker-compose.yml` is **dev only** (open mode). Never present it as a production setup.
- Atrium (proprietary `vesta_atrium` repo) runs this image in its own Bicep stack. Changing the
  image contract (port, env var names, health paths, non-root user) is a cross-repo breaking
  change: call it out and bump the pinned tag in Atrium deliberately.
- Azure PostgreSQL Flexible Server tops out at major **16**; the relay needs PostgreSQL
  `LISTEN`/`NOTIFY`.

## EF Core Migrations

**NEVER hand-write migration files.** Always generate them with `dotnet ef migrations add <Name> --project src/VestaServer/VestaServer.csproj`.

- A migration consists of TWO files that must agree: `<timestamp>_<Name>.cs` AND `<timestamp>_<Name>.Designer.cs`. The `.Designer.cs` carries the `[Migration]` attribute and the model snapshot at that revision — without it, EF will not discover the migration and `Database.MigrateAsync()` silently skips it. CI then fails with `column "..." does not exist`.
- If `dotnet ef` is unavailable, Docker/Postgres is down, or the generation produces an empty `Up`/`Down`, **STOP and ask the user** — do not paper over it by writing migration bodies by hand.
- If a generated migration is wrong, fix it by adjusting the model + running `dotnet ef migrations remove` and re-adding it. Manual tweaks are only acceptable for cosmetic details on the body (e.g. adding `filter:` to an index) — never for inventing the migration itself or its Designer file.
- Always verify both files exist (`ls src/VestaServer/Data/Migrations/`) and that `VestaDbContextModelSnapshot.cs` reflects the new schema before committing.
