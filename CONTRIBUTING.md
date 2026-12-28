# Contributing

Thanks for looking. This file covers how to build and test each part of the repository, the conventions the code follows, and how releases are cut. For what Vesta is and why it is shaped this way, read [docs/design.md](docs/design.md). User-facing documentation is indexed in [docs/README.md](docs/README.md).

## Layout

| Path                | What it is                                                                      |
| ------------------- | ------------------------------------------------------------------------------- |
| `src/VestaCore`     | Shared types: protocol messages, signing, identity, projections, relay manifests |
| `src/VestaServer`   | The relay: ASP.NET Core host, PostgreSQL storage, admin API                      |
| `src/VestaClient`   | C# client library (SQLite cache and outbox)                                      |
| `clients/`          | TypeScript, Python, Kotlin/Android and Swift client libraries                    |
| `examples/`         | Demo apps that consume the *published* client packages                           |
| `tests/`            | xUnit projects for Core, Server and Client                                       |

`src/` and `clients/` are the SDK. `examples/` shows that it works and is deliberately self-contained: no project references, `file:` dependencies or editable installs, so that a copied line looks like it would in any other project.

## Building and testing

You need the .NET 10 SDK. Docker is required for the server tests, which start PostgreSQL through Testcontainers.

```
dotnet build Vesta.sln
dotnet test Vesta.sln
```

The server suite takes a few minutes. `build.yml` lists the test projects explicitly, so a new test project has to be added there. Each of its jobs runs only when files it depends on have changed; a new dependency outside those paths has to be added to its `changes` job. Run the workflow by hand to run every job.

| Part               | Command                                                                              |
| ------------------ | ------------------------------------------------------------------------------------ |
| TypeScript client  | `npm test` and `npm run build` in `clients/vesta-client-ts`                           |
| Python client      | `python -m unittest discover -s tests` from `clients/vesta-client-py`                 |
| Android client     | `./gradlew :vesta-client:testDebugUnitTest` from `clients/vesta-client-android`       |
| Swift client       | `swift test` (`Package.swift` is at the root)                                         |
| Examples           | Build each one you touched; the README in each folder says how                        |

The Python tests need the `cryptography` package, and they must run from `clients/vesta-client-py`, otherwise the package is not importable. The Android build needs JDK 17 and an Android SDK (`ANDROID_HOME`, or a git-ignored `local.properties` with `sdk.dir`).

Running a relay on a port of your choice:

```
ASPNETCORE_URLS=http://127.0.0.1:5199 UseInMemoryStore=true \
  dotnet run --no-launch-profile --project src/VestaServer/VestaServer.csproj
```

Without `--no-launch-profile` the `applicationUrl` in `launchSettings.json` wins and the relay listens on 5150. Tests that talk to a real relay (the Android interop tests, for example) read `VESTA_RELAY_URL`, such as `ws://127.0.0.1:5199/ws`.

## Conventions

C# targets net10.0 with nullable reference types and implicit usings.

- Always write the type explicitly; do not use `var`.
- File-scoped namespaces, no `#region`. Both SDK assemblies share the single public namespace `Vesta`.
- PascalCase for public members, `_camelCase` for private fields.
- I/O methods are async and end in `Async`.
- Records for immutable data, switch expressions instead of long if/else chains.
- Tests are named `Method_Scenario_ExpectedBehavior`. Prefer tests that exercise the full round trip (publish, store, receive).

Rules that follow from the design:

- Events are immutable. `VestaEvent` is what a client creates and signs, `SequencedEvent` is what the relay stores; the types are not interchangeable on purpose.
- The relay never interprets payloads, and `VestaCore` and `VestaServer` contain no application logic.
- Every protocol message is a `VestaCore` type shared by relay and clients, and a new one is documented in [docs/protocol.md](docs/protocol.md).
- Payloads are `JsonElement` or `JsonDocument` in the core, never app-specific models.
- Hand-written comments explain why something is done, not what the next line does.

### Keeping the SDKs in step

The C#, TypeScript, Python, Kotlin and Swift clients are peers. Behaviour that clients can observe (outbox and dead-letter handling, limit classification, snapshots, relay resolution, wire fields) is implemented in all of them, with shared test vectors where bytes must match. If a change really is C#-only for now, say so in the pull request.

A new wire-level field must round-trip in every client and be left out of the signing input where applicable. When you change `VestaCore` or `VestaClient`, check each example that uses the changed surface still builds.

### Documentation

Update the relevant page in `docs/` in the same change: `events.md` for the event shape and signing, `protocol.md` for message types, `encryption.md` for encrypted channels, `projections.md`, `server-configuration.md` for configuration keys and access control. Code is the source of truth; if a page disagrees with it, fix the page. Link to source files rather than pasting long listings.

### Database migrations

Relay metadata lives in EF Core migrations, and they are generated, never written by hand:

```
dotnet ef migrations add <Name> --project src/VestaServer/VestaServer.csproj
```

A migration is two files that must agree, `<timestamp>_<Name>.cs` and `<timestamp>_<Name>.Designer.cs`. The designer file carries the `[Migration]` attribute; without it EF skips the migration silently and the schema is wrong. If a generated migration is wrong, fix the model, run `dotnet ef migrations remove` and add it again. Check that `VestaDbContextModelSnapshot.cs` changed as expected.

The events table is not managed by EF; the relay creates and queries it with Npgsql directly.

## The relay image

The relay is published as `ghcr.io/jesperandersson89/vesta-server` by `release-server.yml` when a `server-vX.Y.Z` tag is pushed. It gets the tag `:X.Y.Z`, plus `:latest` for releases that are not prereleases. Pushes to `main` that change the relay publish `:sha-<short>` only.

The image listens on port 8080 as a non-root user and needs `ConnectionStrings__Vesta` (or `UseInMemoryStore=true` for development). Health endpoints are `/health` and `/health/ready`. Changing any of this affects everyone who runs the image, so keep the Dockerfile, `docker-compose.yml` and [docs/operating-a-relay.md](docs/operating-a-relay.md) in step. The compose file is for local development only.

The relay needs PostgreSQL `LISTEN`/`NOTIFY`, so it cannot run on a database without it.

## Releasing

The five SDKs share one version, committed in six places that must agree:

- `Directory.Build.props` (`VersionPrefix`)
- `clients/vesta-client-ts/package.json`
- `clients/vesta-client-ts/src/version.ts` (sent to the relay in `HELLO`)
- `clients/vesta-client-py/vesta_client/__init__.py` (`pyproject.toml` reads it)
- `clients/vesta-client-android/gradle.properties` (`VERSION_NAME`)
- `clients/vesta-client-swift/Sources/Vesta/Version.swift`

Also update the `implementation("...:vesta-client:X.Y.Z")` snippets in the READMEs. Then:

```
pwsh .github/scripts/check-version.ps1 -Tag vX.Y.Z
git tag vX.Y.Z
git push origin vX.Y.Z
```

`release.yml` runs the full test suite, then publishes `VestaProtocol.Core` and `VestaProtocol.Client` to NuGet, `vesta-client` to npm and PyPI (all three through OIDC trusted publishing from the `release` environment) and the Android library to Maven Central, and finally creates the GitHub release with the AAR attached. The workflow is idempotent and can be re-run. If `verify` fails before anything is published (the end-to-end tests occasionally flake on a loaded runner), re-run the failed jobs.

The Swift package needs no publishing step: Swift Package Manager reads the `vX.Y.Z` tag and `Package.swift` at the root. The tag is public as soon as it is pushed, before `verify` has passed, so make sure `main` is green first. Never move a tag, because clients remember its commit.

Maven Central has no trusted publishing, so the `release` environment needs `MAVEN_CENTRAL_USERNAME` and `MAVEN_CENTRAL_PASSWORD` (a user token from central.sonatype.com for the `io.github.jesperandersson89` namespace), plus `MAVEN_SIGNING_KEY` and `MAVEN_SIGNING_KEY_PASSWORD` (an armored GPG private key whose public half is on a keyserver). The job skips a version that is already on Central. Central validates and releases asynchronously, so a green job does not yet mean the artifact exists: check the deployment status on central.sonatype.com. `./gradlew :vesta-client:publishToMavenLocal` needs no credentials and is a good dry run.

Only `VestaCore` and `VestaClient` are packable; `IsPackable` is false everywhere else and should stay that way.

After a release is live, bump the packages the examples pin by hand. Do not do it in the release commit, where they cannot resolve yet. `examples.yml` starts as soon as `release.yml` ends, which is usually too early: npm takes a few minutes to serve a new version, and nuget.org lists `VestaProtocol.Client` before its dependency `VestaProtocol.Core`. Expect that first run to fail, wait until the packages resolve, and re-run it with `gh workflow run examples.yml -f sdk_version=X.Y.Z`.

## Things that have caught people out

- The BIP-39 word lists (`Bip39WordList.cs`, `bip39-wordlist.ts`, `_bip39_words.py`) are generated from the official English list. Regenerate them instead of editing.
- Cross-language crypto tests pin vectors produced by an independent implementation (Python's `cryptography`, or `@noble/*`). Argon2 memory sizes, for instance, are in KiB in NSec, and only independent vectors caught that.
- Tests that observe catch-up events must subscribe before the handshake, not after: the relay sends catch-up straight after `WELCOME`.
- `PATCH /admin/apps/{id}/quotas` replaces all quotas; fields a client does not know about are reset.
- The relay needs `type` to be the first field of a message. A client that sorts its JSON keys has to write it first by hand.
- Foundation on Linux sends `Connection: keep-alive` with a WebSocket upgrade, which servers refuse. `VestaSocket.swift` sets the header itself.
- Kotlin block comments nest, so a doc comment containing `/*` (for example `/federation/*`) swallows the rest of the file.
- Raising OkHttp past 5.3.x forces every consuming app to raise its `compileSdk`. Check `aar-metadata.properties` before bumping AndroidX or OkHttp.
- TypeScript 5.7 and later types `Uint8Array` as `Uint8Array<ArrayBufferLike>`; cast with `as BufferSource` when passing it to WebCrypto.
- Use `argon2idAsync` rather than `argon2id` in the TypeScript client so a 64 MiB derivation does not freeze the UI.
