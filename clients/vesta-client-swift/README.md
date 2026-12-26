# Vesta for Swift

Swift client library for the [Vesta protocol](../../docs/protocol.md): self-sovereign Ed25519 identity, signed events, offline-first sync against any Vesta relay, relay failover, end-to-end encrypted channels, identity backup and device groups. It is a peer of the C#, TypeScript, Python and Kotlin SDKs, with the same wire format and the same test vectors.

- iOS 16, macOS 13 or later, Swift 6 toolchain (Xcode 16)
- Dependencies: Apple's [swift-crypto](https://github.com/apple/swift-crypto) and the Argon2 reference implementation, which is included
- Builds on Linux too, where it needs `libsqlite3-dev`, and a libcurl with WebSocket support to connect

## Installation

In Xcode, choose *File > Add Package Dependencies* and enter `https://github.com/jesperandersson89/Vesta`. In a `Package.swift`:

```swift
dependencies: [
    .package(url: "https://github.com/jesperandersson89/Vesta", from: "X.Y.Z"),
],
targets: [
    .target(name: "MyApp", dependencies: [.product(name: "Vesta", package: "Vesta")]),
]
```

There is no registry in between: Swift Package Manager reads the release tags of this repository. The first release with the Swift client is the one after 0.7.0.

iOS refuses `ws://` to public hosts, so a relay for a real app must be `wss://`. For a relay on your own machine, set `NSAllowsLocalNetworking` under `NSAppTransportSecurity` in the app's `Info.plist` and connect to `ws://localhost:5150/ws`.

## Quick start

```swift
import Vesta

let identity = try Keychain(service: "com.example.myapp").identity()
let store = try SQLiteClientEventStore(url: .applicationSupportDirectory.appending(path: "vesta/events.db"))

let connection = try VestaConnection(
    VestaConnectionOptions(
        channels: ["myapp/chat"],
        identity: identity,
        appConfig: VestaAppConfig(
            appId: "myapp",
            ownerPublicKey: "<the app owner's base64url public key>",
            defaultRelays: ["wss://relay.example.com/ws"]),
        relayStateDirectory: .applicationSupportDirectory.appending(path: "vesta"),
        localStore: store))

let events = connection.events
await connection.connect()
try await connection.publish("app.chat.message", ["text": "Hello!"], to: "myapp/chat")

for await message in events {
    print(message.event.eventType, message.event.payload)
}
```

`VestaConnection` is an actor. What happens on it is delivered through `AsyncStream`s: `events`, `eventBatches` (history), `acks`, `errors`, `limits`, `states`, `connected`, `reconnected`, `disconnected`, `relaySwitched`, `manifestApplied`, `relayAttemptFailed` and `relaysExhausted`. Each use of such a property makes a new stream, which delivers everything from that moment on. Make the streams before you call `connect()`, or you miss the first page of history. `close()` ends them.

## Identity

An identity is a 32-byte Ed25519 seed, and losing it means losing the account. `Keychain` keeps it on this device only: it is not in backups and does not move to a new phone. Offer a backup as well; the formats are shared with the other SDKs ([docs/identity.md](../../docs/identity.md)):

```swift
let words = identity.recoveryPhrase                                  // 24 words
let same = try VestaIdentity(recoveryPhrase: words)

let blob = try await identity.exportEncrypted(password: "correct horse")
let restored = try await VestaIdentity.importEncrypted(blob, password: "correct horse")

let backup = try await RelayBackup(appId: "myapp", username: "alice", password: "correct horse")
try await connection.publish(backup.event(for: identity))
let recovered = try await recoverIdentity(username: "alice", password: "correct horse", connection: options)
```

Everything with a password takes about a second and 64 MiB, on purpose. It does not block the caller's actor.

## Offline

With a `localStore`, every event is saved before it is sent and sent again on the next connect until a relay has confirmed it, so it survives a lost connection and a closed app. Relays ignore an event id they already have, so nothing is stored twice. Events that a relay refuses for good, for example with `QUOTA_EXCEEDED`, are set aside (`rejectedOutbox()`) and reported on `limits`. Without a store, `publish` throws `VestaError.notConnected` when offline, and an event that was on its way when the connection broke is lost.

A connection asks for a channel's history from the beginning unless you say what the app has already. An app that reads its history from the store does that with:

```swift
await connection.updateSequences(try await store.channelPositions())
```

iOS closes the sockets of an app in the background. The connection comes back by itself, but call `reconnect()` when the app becomes active to skip the wait.

## Projections

Reducers turn events into state ([docs/projections.md](../../docs/projections.md)). They are values, so SwiftUI follows them when they are in a `@State` or `@Observable` property:

```swift
var names = LWWMap<String, String> { event in
    event.payload["name"]?.stringValue.map { .set(event.clientId, $0) }
}
names.apply(message)
print(names.state)
```

`AppendOnlyLog`, `LWWRegister` and `LWWMap` are included, and `EventReducer` is the protocol for your own. A `FileProjectionStore` keeps snapshots, so a restart only needs the events after them.

## Encrypted channels

See [docs/encryption.md](../../docs/encryption.md) for the model.

```swift
let keys = try FileChannelKeyStore(
    directory: .applicationSupportDirectory.appending(path: "vesta"),
    encryptionKey: Keychain(service: "com.example.myapp").symmetricKey(named: "channel-keys"))

let secret = try await connection.createEncryptedChannel(
    "myapp/secret", options: EncryptedChannelOptions(keyStore: keys, members: [bobClientId]))

// On Bob's device, which knows Alice's public key from an invite:
let secret = try await connection.openEncryptedChannel(
    "myapp/secret", options: EncryptedChannelOptions(keyStore: keys, adminPublicKeys: [alicePublicKey]))
let notes = secret.events
try await secret.waitForKey()
```

An admin's keys exist only in its key store. Losing them means that nobody new can be let in, so keep more than one admin for a channel that matters. After a move to another relay, create the channel again with the same key store and it keeps its keys.

## When a relay disappears

Relays come from the user's own choice, then owner-signed manifests, then `defaultRelays`. When all of them fail, `relaysExhausted` reports it once and reconnecting goes on. `RelayRecoverySession` finds other relays and moves to the one the user picks ([docs/relay-recovery.md](../../docs/relay-recovery.md)). It has no user interface: draw its `snapshots` in a sheet and call `retry`, `discover`, `adopt`, `useManual`, `clearOverride` and `dismiss`.

History stays behind on a move unless the app config sets `historyCopy: .ownEvents`. Read [Copying history to a new relay](../../docs/protocol.md#copying-history-to-a-new-relay) first.

## Development

`Package.swift` is at the root of the repository, because Swift Package Manager only looks there. Run `swift test` from the root. The tests that talk to a real relay run when `VESTA_RELAY_URL` names one; [CONTRIBUTING.md](../../CONTRIBUTING.md) shows how to start it.

An example app is in [examples/geocache-ios](../../examples/geocache-ios/README.md).
