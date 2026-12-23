# vesta-client (Android)

Kotlin / Android client library for the [Vesta protocol](../../docs/protocol.md): self-sovereign Ed25519 identity,
signed events, offline-first sync (local cache + outbox) against any Vesta relay, relay failover, per-channel
end-to-end encryption, identity backup and device groups. A peer of the C#, TypeScript and Python SDKs: same wire
format, same behaviour, same cross-language test vectors.

- Artifact: `io.github.jesperandersson89:vesta-client` (AAR, Maven Central)
- Package: `io.github.jesperandersson89.vesta` (one import for everything)
- `minSdk` 26 (Android 8.0), Kotlin 2.1+ consumers, Java 17 bytecode
- Dependencies: OkHttp (WebSocket), BouncyCastle lightweight crypto (Ed25519, X25519, Argon2id), kotlinx.coroutines, kotlinx.serialization.json

## Installation

```kotlin
// build.gradle.kts (app)
dependencies {
    implementation("io.github.jesperandersson89:vesta-client:0.5.0")
}
```

The library declares `android.permission.INTERNET` in its manifest. **Relays must be `wss://`**: Android blocks
cleartext `ws://` to public hosts (API 28+), so a plain-`ws://` dev relay only works against an emulator/localhost
with `android:usesCleartextTraffic="true"` or a network security config for that host.

## Quick start

```kotlin
import io.github.jesperandersson89.vesta.*

val identity: VestaIdentity = VestaIdentity.generate() // persist it, see "Identity" below

val connection = VestaConnection(
    VestaConnectionOptions(
        appConfig = VestaAppConfig(
            appId = "myapp",
            ownerPublicKey = "<the app owner's base64url public key>",
            defaultRelays = listOf("wss://relay.example.com/ws"),
        ),
        identity = identity,
        channels = listOf("myapp/chat"),
        relayStateDirectory = File(context.filesDir, "vesta"), // relay override, manifest, peer cache
        localStore = SqliteClientEventStore(context),          // event cache + offline outbox
    ),
)

lifecycleScope.launch { connection.events.collect { println("${it.event.eventType}: ${it.event.payload}") } }
lifecycleScope.launch { connection.limits.collect { showUpgradePrompt(it) } }

connection.connect()
connection.publish(createEvent("myapp/chat", identity, "app.chat.message", buildJsonObject { put("text", "Hello!") }))
```

Everything observable is a `Flow` on the connection (`events`, `eventBatches`, `acks`, `errors`, `limits`,
`connected`, `reconnected`, `disconnected`, `relaySwitched`, `manifestApplied`, `relayAttemptFailed`,
`relaysExhausted`) plus `state: StateFlow<ConnectionState>`. A flow delivers everything that happens after you
start collecting and never drops an item for a slow collector. Call `dispose()` when you are done (for example
from `ViewModel.onCleared`); the connection owns a coroutine scope and a socket.

`VestaConnectionOptions` mirrors the TypeScript options: `appConfig` / `relayDirectory` / `relays` / `serverUrl`,
`autoReconnect`, `relayExhaustionPasses`, `initialReconnectDelayMs`, `maxReconnectDelayMs`, `lastSequences`,
`socketFactory` (swap the transport or share an `OkHttpClient`) and `coroutineContext`.

## Identity

An identity is a 32-byte Ed25519 seed. **Losing it means losing the account**, so persist it:

```kotlin
val identity: VestaIdentity = prefs.getString("identity", null)?.let(VestaIdentity::fromJson)
    ?: VestaIdentity.generate().also { prefs.edit().putString("identity", it.toJson()).apply() }
```

Keep the JSON in app-private storage that is backed by the Keystore (for example
`EncryptedSharedPreferences`) rather than plain `SharedPreferences`. Backup and recovery are built in and
byte-compatible with the other SDKs ([docs/identity.md](../../docs/identity.md)):

```kotlin
val blob: String = identity.exportEncrypted("correct horse")                  // Argon2id + AES-256-GCM
val restored: VestaIdentity = VestaIdentity.importEncrypted(blob, "correct horse")
val phrase: String = identity.toRecoveryPhrase()                              // 24 words
val same: VestaIdentity = VestaIdentity.fromRecoveryPhrase(phrase)

val backup: RelayBackup = RelayBackup.derive("myapp", "alice", "pw")           // relay-stored backup
connection.publish(backup.createEvent(identity))
val found: VestaIdentity? = recoverIdentity("alice", "pw", connectionOptions)  // after losing every device
```

`derive`, `exportEncrypted`, `importEncrypted` and `recoverIdentity` are `suspend` and run Argon2id (64 MiB,
about a second) off the main thread.

## Offline-first

With a `localStore`, `publish` queues events while disconnected and flushes them on the next `WELCOME`; the relay
appends idempotently on event id, so a publish that died before its ACK is safely retried. Events the relay
refuses for a reason a retry cannot fix (`QUOTA_EXCEEDED`, `ACCESS_DENIED`, ...) are dead-lettered, and the same
classification feeds `connection.limits` (`VestaLimitNotice.isTransient`). Without a store, `publish` throws
`VestaNotConnectedException` when offline.

`SqliteClientEventStore` uses the platform SQLite; `InMemoryClientEventStore` is for tests. Implement
`ClientEventStore` to use Room or anything else.

## Projections

`AppendOnlyLog`, `LwwRegister`, `LwwMap` and `EventReducer` ([docs/projections.md](../../docs/projections.md))
turn the event stream into state; `ProjectionStore` (`InMemoryProjectionStore`, `FileProjectionStore`) persists
snapshots so a restart replays only the tail. Provide a `SnapshotCodec` to make a projection snapshottable.

## Relay independence and recovery

A move leaves history on the old relay unless the app config sets `historyCopy = HistoryCopy.OWN_EVENTS` (off by default), which
re-publishes what this device wrote; `historyCopyFilter` narrows it. Read
[Copying history to a new relay](../../docs/protocol.md#copying-history-to-a-new-relay) before turning it on.

Relays come from `VestaAppConfig.defaultRelays`, owner-signed manifests and the user's override, in that
precedence ([docs/relay-recovery.md](../../docs/relay-recovery.md)). When every relay fails for
`relayExhaustionPasses` passes, `connection.relaysExhausted` fires once and reconnecting continues in the
background. Android has no built-in picker UI: drive the headless `RelayRecoverySession(connection)` (a
`StateFlow<RelayRecoverySnapshot>` plus `retry`, `discover`, `adopt`, `useManual`, `clearOverride`) from a
Compose dialog or a `DialogFragment`. It never adopts a relay without the user's confirmation.

## Encrypted channels

End-to-end encrypted private channels ([docs/encryption.md](../../docs/encryption.md)): the relay stores only
ciphertext and needs to advertise `RelayFeatures.ENCRYPTED_CHANNELS`.

```kotlin
val keyStore = FileChannelKeyStore(File(context.filesDir, "vesta"), AndroidKeystoreFileCipher.create("vesta-channel-keys"))

// Admin: create the channel, then let members in
val channel: EncryptedChannel = connection.createEncryptedChannel("myapp/secrets", EncryptedChannelOptions(keyStore = keyStore))
connection.grantAccess("myapp/secrets", memberClientId)
channel.publish("app.note", buildJsonObject { put("text", "members only") })

// Member: trust only the admin keys the app ships with (no trust-on-first-use)
val joined: EncryptedChannel = connection.openEncryptedChannel(
    "myapp/secrets",
    EncryptedChannelOptions(keyStore = keyStore, adminPublicKeys = listOf(adminPublicKey)),
)
joined.waitForKey()
joined.events.collect { println(it.event.event.payload) }   // DecryptedEvent: plaintext in .event, original in .sealed
```

The first join needs an admin online to answer the key request. `removeMember(clientId)` revokes access and
rotates the key (no forward secrecy: a removed member keeps what it already read). The key store holds plaintext
keys unless you give `FileChannelKeyStore` a `FileCipher`; `AndroidKeystoreFileCipher` wraps the file with an
AES-256 key that never leaves the Android Keystore.

## Device groups and channel management

`createDeviceGroup`, `joinDeviceGroup`, `linkDevice`, `unlinkDevice` and `getDeviceGroupMembers` are extension
functions on `VestaConnection`; `createChannel`, `grantAccess`, `revokeAccess`, `registerApp`, `deleteChannel` and
`fetchAll` are members.

## Testing

Unit tests run on the JVM (SQLite through Robolectric), so no emulator is needed:

```powershell
$env:JAVA_HOME = "<JDK 17>"; $env:ANDROID_HOME = "<Android SDK>"
.\gradlew.bat :vesta-client:testDebugUnitTest
```

Cross-language vectors (client id, HELLO proof, canonical signing bytes and event signature, backup blobs,
channel-key crypto) are pinned in the tests; a mismatch with the C#/TS/Python SDKs fails the build.

## Publishing

Maintainers: see the Releasing section of [CONTRIBUTING.md](../../CONTRIBUTING.md#releasing). The version lives in
`gradle.properties` (`VERSION_NAME`) and must agree with the other SDKs (`.github/scripts/check-version.ps1`).
