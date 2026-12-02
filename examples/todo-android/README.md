# todo-android

A shared todo list for Android: **log in** with a username and password, keep lists that sync between your own
devices, and **invite other people** to a list. Jetpack Compose UI on top of the published
[`vesta-client`](../../clients/vesta-client-android/README.md) library, with no app server of your own: all
sharing is Vesta's private-channel access control on any relay.

The app consumes the SDK exactly as an outside project would: `io.github.jesperandersson89:vesta-client` from
Maven Central (see [`gradle/libs.versions.toml`](gradle/libs.versions.toml)).

## Choose your relay (this is your decision as the developer)

**The app has no relay setting, on purpose.** Which relay an app talks to is something *you* decide when you build
it, like the URL of a backend. Your users never see it and are never asked: every install of your build talks to the
relay you compiled in, and they just log in. (Vesta is built so you can change that decision later without an app
update; see [Moving to another relay](#moving-to-another-relay).)

A relay is the server the app connects to: it stores and forwards events and enforces who may read which channel, but
it never sees a password or an account key, and it is not an authority over your users' data. You can:

- **use a managed relay** (for example one from [Atrium](../../PLANNING.md#boundaries)), or
- **run your own**: see [docs/operating-a-relay.md](../../docs/operating-a-relay.md). A relay must be `wss://`
  (TLS) for a real app, because Android blocks cleartext `ws://` to public hosts.

You give the build its relay as a Gradle property:

```powershell
.\gradlew.bat :app:assembleRelease -PvestaRelay=wss://relay.example.com/ws
```

or put `vestaRelay=wss://relay.example.com/ws` in `~/.gradle/gradle.properties`. It ends up in
`BuildConfig.RELAY_URL` and nowhere in the UI. Defaults, so the example runs without ceremony:

| Build | `-PvestaRelay` not given |
| --- | --- |
| debug | `ws://10.0.2.2:5150/ws`: the emulator's address for a relay on your own machine (cleartext is allowed in debug builds only, see [`app/src/debug/AndroidManifest.xml`](app/src/debug/AndroidManifest.xml)) |
| release | **the build fails**, so a placeholder can never ship by accident |

Two practical consequences: all your users (and therefore the people they invite) must be on the same relay, because
a list lives on one relay; and the account and its lists are tied to it, so a user's login only works against the
relay the account was created on.

### Moving to another relay

The point of Vesta is that this choice is not a trap. An app that wants to be able to move relays after release
configures relay independence in the SDK (`VestaAppConfig` with owner-signed relay manifests, see
[docs/relay-recovery.md](../../docs/relay-recovery.md)); this example keeps it simple and compiles in one relay.

## Run it

You need a relay. For development, from the repository root:

```powershell
docker compose up --build        # ws://localhost:5150/ws, open mode, dev only
```

Then open this folder in Android Studio (JDK 17, Android SDK 36) and run the `app` configuration on an emulator; the
debug default above points it at that relay. From a shell: `.\gradlew.bat :app:assembleDebug` (needs `JAVA_HOME` =
JDK 17 and `ANDROID_HOME`). To try a different relay in a debug build, pass `-PvestaRelay=...`. Two emulators (or an
emulator and a phone) on the same relay are enough to try the sharing flow.

## How "login" works (and what it is not)

Vesta has no server accounts. Your identity is an Ed25519 key, and the app turns *username + password* into
something that behaves like an account using the SDK's relay-stored identity backup
([docs/identity.md](../../docs/identity.md)):

- **Create account** generates a key and stores it on the relay, encrypted under a key derived from
  `(app, username, password)` with Argon2id (64 MiB, about a second on a phone). The relay never sees the password or
  the key.
- **Sign in** on a new device (your tablet) derives the same keys, finds the blob and recovers the *same* identity,
  so the tablet is you: same member id, same lists. Your lists are found again because the app keeps an index of
  them in a private channel that only your identity can read.
- The session on a device is kept in a file encrypted with an Android Keystore key. The password is never stored.

Know the limits before you copy this:

- **There is no "forgot password".** Nobody can reset it. Whoever can fetch the blob can also guess passwords offline
  (Argon2id slows that down, it does not stop it), so the app requires 8+ characters and a real product should
  enforce more and offer the [recovery phrase](../../docs/identity.md#recovery-phrase).
- A username is not globally unique: the *pair* (username, password) is the account. Signing up with an existing
  pair is refused ("sign in instead"), but the same username with another password is a different account.
- The relay may prune the blob; this is a convenience, not durable storage. Back up the recovery phrase too.

## How sharing works

Everything is a channel, and the relay only enforces who may read and write:

| Channel | Visibility | Holds |
| --- | --- | --- |
| `todo/home-<digest>` | private (just you) | `list-entry` events: the lists I belong to, so a new device finds them |
| `todo/inbox-<digest>` | public | `join-request` addressed to me, `join-approved` from list owners |
| `todo/list-<uuid>` | private (members) | `item-set` / `item-removed`, and `member-added` from the owner |

(`<digest>` is a hash of the member id: channel ids must be lower-case, a member id is mixed-case.) Event types and
payloads are in [`TodoProtocol.kt`](app/src/main/kotlin/io/github/jesperandersson89/vestatodo/data/TodoProtocol.kt).

**Inviting** is a two-way exchange that the app automates:

1. The owner opens *People* on a list and shares the **invite code** (a pointer: list id, title, owner id; not a
   secret).
2. The invitee pastes it under *Join a list*. The app sends their **member id** and name back as a join request to
   the owner's inbox, and shows the list as "waiting for approval".
3. The owner sees the request under *People* and taps **Approve**: the app grants that member id access to the
   list channel (`GRANT_ACCESS`), announces them in the list, and drops an approval in their inbox. The list appears
   on the invitee's devices and they can read the history and write.

If the invitee cannot send a request, the owner can paste their **member id** (account menu → copy) under *People
→ Add by member id*; the invitee gets an invitation to accept.

Trust rules, because the relay never looks at payloads:

- A join request's requester is the event's **author**, never a payload field, so nobody can request on someone
  else's behalf.
- A list's member list is only believed from the **list owner's** events; an approval only activates a pending join
  whose owner is the one you asked.
- The inbox is public, so anyone can drop requests or invitations into it. Requests only show for lists you own,
  and an invitation is a pointer that gives no access: the relay's ACL is the only thing that does. Treat spam there
  as the cost of not running an account server.
- A relay that requires app registration (`Protocol:RequireAppRegistration`) needs the `todo` app registered; open
  mode (the dev relay) works as is.

## Offline behaviour

Every action is applied to the local projection immediately and published through the SDK's outbox, so the UI never
waits for the network. Items added offline are sent when the connection comes back. Creating a list, inviting and
approving need the relay (they must confirm an ACL change) and tell you so when offline.

## Tests

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

Nine JVM tests cover the invite code, channel naming and the trust rules above. `TwoUserFlowTests` runs the whole
story against a real relay (sign up, share, approve, sync both ways, sign in on a second device) and is skipped unless
`VESTA_RELAY_URL` is set, for example to a local strict relay:

```powershell
$env:UseInMemoryStore = "true"; $env:ASPNETCORE_URLS = "http://127.0.0.1:5199"
$env:Protocol__RequireSignedEvents = "true"; $env:Protocol__RequireHelloProof = "true"
dotnet run --no-launch-profile --project src/VestaServer/VestaServer.csproj          # in the repo root, then in another shell:
$env:VESTA_RELAY_URL = "ws://127.0.0.1:5199/ws"; .\gradlew.bat :app:testDebugUnitTest
```

## Not in this example

Removing a member (`REVOKE_ACCESS`), renaming lists, and end-to-end encrypted lists (the SDK has
`createEncryptedChannel`; lists here are private to members but readable by the relay operator). Rich UI polish was
left out on purpose.
