# vesta-client

TypeScript client library for the [Vesta protocol](../../PLANNING.md).

## Installation

```bash
npm install vesta-client
```

Requires Node.js 22+ (for the built-in global `WebSocket`) or any modern browser.

## Usage

```typescript
import { VestaConnection, VestaIdentity, createEvent } from "vesta-client";

const identity = VestaIdentity.generate();

const connection = new VestaConnection({
  appConfig: {
    appId: "myapp",
    ownerPublicKey: identity.publicKeyB64,
    defaultRelays: ["ws://localhost:5150/ws"],
  },
  identity,
  channels: ["myapp/chat"],
});

connection.on("connected", (welcome) => console.log("Connected to", welcome.serverId));
connection.on("event", (msg) => console.log("Event:", msg.event.eventType, msg.event.payload));

connection.connect();

connection.publish(createEvent("myapp/chat", identity, "app.chat.message", { text: "Hello!" }));
```

The connection builds a default `RelayDirectory` from `appConfig`, resolves its relays,
derives `clientId` from the identity and uses the global `WebSocket`. In Node.js, also
`import "vesta-client/node"` (or any of its stores) to persist relay overrides and manifests under
`~/.vesta/relays/`; browsers use `localStorage` automatically.

To use a different WebSocket implementation (e.g. the `ws` package), pass `createSocket`:
`createSocket: (url) => new WebSocket(url)`.

## API

### `VestaConnection`

The main class for managing a WebSocket connection to a Vesta server.

#### Constructor options

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `appConfig` | `VestaAppConfig` | — | App id, owner public key and default relays. Builds a default `RelayDirectory` and resolves relays from it. |
| `serverUrl` | `string` | — | WebSocket URL (alternative to `appConfig`) |
| `relays` | `string[]` | — | Explicit ordered relay list (overrides `serverUrl` / `appConfig` defaults) |
| `clientId` | `string` | `identity.clientId` | Unique client identifier |
| `channels` | `string[]` | — | Channels to subscribe on connect |
| `createSocket` | `(url: string) => VestaSocket` | global `WebSocket` | WebSocket factory |
| `autoReconnect` | `boolean` | `true` | Auto-reconnect on disconnect |
| `initialReconnectDelay` | `number` | `1000` | Initial backoff in ms |
| `maxReconnectDelay` | `number` | `30000` | Max backoff in ms |
| `lastSequences` | `Record<string, number>` | `{}` | Catch-up positions |
| `publicKey` | `string` | — | Ed25519 public key (base64url) |
| `identity` | `VestaIdentity` | — | Full Ed25519 identity. Enables device-group helpers; `publicKey` is derived from it automatically. |
| `localStore` | `ClientEventStore` | — | Local event cache + offline outbox. See "Offline & persistence" below. |
| `relayDirectory` | `RelayDirectory` | — | Owner-signed manifest verification + relay failover. See "Relay independence" below. |

#### Methods

- `connect()` — Open the connection
- `disconnect()` — Gracefully close
- `dispose()` — Permanently dispose (cannot reuse)
- `publish(event)` — Publish a VestaEvent
- `subscribe(channelId, fromSequence?)` — Subscribe to a channel
- `unsubscribe(channelId)` — Unsubscribe from a channel
- `fetch(channelId, fromSequence, options?)` — Fetch one page of historical events (answered through the `eventsBatch` event)
- `fetchAll(channelId, options?)` — Fetch a channel's whole history by paging until the relay returns an empty page (`options`: `fromSequence`, `toSequence`, `pageSize`, `pageTimeoutMs`); resolves with the `SequencedEvent`s and rejects if the relay refuses or a page never arrives. Don't run it while a catch-up `subscribe` for the same channel is in flight
- `restoreIdentity(backup)` / `VestaConnection.recoverIdentity({ username, password, connection })` — Get a lost identity back from a relay-stored backup (`RelayBackup`); `recoverIdentity` does the whole thing in one call and resolves `null` when no backup matches. See [identity.md](../../docs/identity.md#relay-stored-backup)
- `updateSequence(channelId, sequence)` — Update catch-up position
- `deleteChannel(channelId)` — Soft-delete a channel
- `registerApp(appId)` — Register an app namespace (needed when the relay runs with `Protocol:RequireAppRegistration=true`)
- `setUserRelayOverride(url)` / `clearUserRelayOverride()` — Persist or clear the user's manual relay choice (requires `relayDirectory`)
- `switchRelay(url)` — Switch to a specific relay from the current candidate list and reconnect
- `discoverRelays({ all? })` — Ask a reachable relay which relays host this app (or, with `all`, every relay it knows); show-only
- `publishRelayManifest(relays)` — Sign and publish an owner relay manifest (the connection's `identity` must be the app owner)

**Device group helpers** (require `identity` in constructor options):

- `createDeviceGroup(deviceName?)` — Create a new group, publish an announce, return `groupId`
- `linkDevice(groupId, targetPublicKey, reason?)` — Vouch for another device
- `joinDeviceGroup(groupId, deviceName?)` — Announce this device joining an existing group
- `unlinkDevice(groupId, targetPublicKey, reason?)` — Remove a device from the group
- `getDeviceGroupMembers(groupId, timeoutMs?)` — Fetch the whole identity channel (all pages) and return current membership as `DeviceGroup`; a snapshot, it does not subscribe

#### Events

- `connected(welcome)` — Connection established
- `reconnected(welcome)` — Fired instead of/alongside `connected` when this is a *subsequent* WELCOME after the connection had already reached one before
- `event(msg)` — Real-time event received
- `eventsBatch(msg)` — Batch of events received
- `ack(msg)` — Publish acknowledged
- `error(msg)` — Raw server error
- `limited(notice)` — Semantic "your app is being limited" signal — see "Limit notices" below
- `disconnected(reason)` — Connection lost
- `reconnecting(attempt)` — Reconnection attempt starting
- `relaySwitched(url)` — The active relay changed
- `manifestApplied(manifest)` — A newer owner-signed relay manifest was adopted

### Limit notices

When the relay refuses a publish (quota, rate limit, unregistered app, ACL), the raw `ErrorMessage`
is still emitted via `error`, but `classifyErrorCode(code)` (also run internally) tells you whether
it's worth surfacing to the user and whether retrying can ever succeed:

```typescript
connection.on("limited", (notice) => {
  console.log(notice.code, notice.message, "transient:", notice.isTransient);
});
```

When a `localStore` is configured and the limit is **not transient** (e.g. `QUOTA_EXCEEDED`,
`UNKNOWN_APP`, `ACCESS_DENIED`), the matching outbox entry is automatically marked `"rejected"` so
it is dead-lettered instead of retried forever.

### Offline & persistence

`ClientEventStore` caches received events and queues outbox publishes made while disconnected.
The package ships `InMemoryClientEventStore` (works everywhere, not durable) and, for Node.js,
`FileClientEventStore` from the `vesta-client/node` subpath (durable across restarts; demo-scale,
not high-throughput):

```typescript
import { FileClientEventStore } from "vesta-client/node";

const localStore = new FileClientEventStore("./my-app-cache.json");
```

### Projection snapshots

Every built-in reducer (`AppendOnlyLog`, `LwwRegister`, `LwwMap`) supports `snapshot()` /
`restore()` so a projection can resume from its last sequence instead of replaying the whole
channel on cold start. Persist snapshots with a `ProjectionStore` — `InMemoryProjectionStore` or
`LocalStorageProjectionStore` from the package root, or `FileProjectionStore` from
`vesta-client/node`:

```typescript
import { saveProjection, restoreProjection, InMemoryProjectionStore, LwwMap } from "vesta-client";

const store = new InMemoryProjectionStore();
const presence = new LwwMap(project);

await restoreProjection(store, channelId, "presence", presence);
connection.fetch(channelId, presence.lastSequence + 1);
// ...later, e.g. on shutdown:
await saveProjection(store, channelId, "presence", presence);
```

A reducer that hasn't opted in throws `SnapshotNotSupportedError` — override `snapshot()` /
`restore()` on a custom `EventReducer` subclass to add support.

### Relay independence

A move leaves history on the old relay unless the app config sets `historyCopy: "ownEvents"` (off by default), which
re-publishes what this device wrote; `historyCopyFilter` narrows it. Read
[Copying history to a new relay](../../docs/protocol.md#copying-history-to-a-new-relay) before turning it on.

`RelayDirectory` resolves an ordered relay candidate list from a user override, the latest
verified owner-signed manifest, and the app's compiled-in defaults (`VestaAppConfig`). Passing
`appConfig` to `VestaConnection` attaches one for you (`RelayDirectory.createDefault(appConfig)`),
which gives manifest verification/adoption and `setUserRelayOverride()` / `clearUserRelayOverride()`.

Persistence follows the platform: file-backed under `~/.vesta/relays/` once `vesta-client/node` is
imported (the same layout as the C# client), `localStorage` in browsers, otherwise in memory. To
control it, build the directory yourself and pass `relayDirectory`:

```typescript
import { RelayDirectory, InMemoryManifestStore, InMemoryRelayOverrideStore } from "vesta-client";

const relayDirectory = new RelayDirectory(appConfig, new InMemoryRelayOverrideStore(), new InMemoryManifestStore());

const connection = new VestaConnection({ relayDirectory, identity, channels });
```

The store classes are `FileRelayOverrideStore` / `FileManifestStore` (from `vesta-client/node`) and
`LocalStorageRelayOverrideStore` / `LocalStorageManifestStore` (package root).

### Federation (server-to-server discovery)

When every relay in the candidate list is failing and no fresher manifest is available,
`FederationClient` asks any reachable discovery-enabled relay which relays host your app:

```typescript
import { FederationClient } from "vesta-client";

const federation = new FederationClient(appConfig);
const base = FederationClient.toFederationBaseUrl("wss://relay.example/ws"); // "https://relay.example/"
const relays = await federation.discoverRelaysForApp(base);
// Show-only: the user adopts one manually via connection.setUserRelayOverride(url).
```

Every descriptor is verified (self-signature) and cross-checked against the app's owner
(`ownerClientId` must match `deriveClientId(appConfig.ownerPublicKey)`) — a relay cannot spoof
hosting your app under a different owner.

### Encrypted channels

A channel created with `encrypted: true` is private **and** end-to-end encrypted: the relay stores only
ciphertext and cannot read it. Members hold the keys; an admin hands them out over the channel itself.

```typescript
// Admin: create the channel, hold epoch 1, add members with grantAccess()
const channel = await connection.createEncryptedChannel("household/notes", {
    members: [partnerClientId],
    keyStore: new FileChannelKeyStore("~/.vesta/keys.json"), // from "vesta-client/node"; LocalStorageChannelKeyStore in browsers
});
channel.on("event", (e) => console.log(e.event.event.payload)); // plaintext; e.sealed is the original
await channel.publish("app.note", { text: "buy milk" });

// Member: needs the admin's Ed25519 public key (compiled in or from an invite)
const channel = await connection.openEncryptedChannel("household/notes", { adminPublicKeys: [adminPublicKey] });
await channel.waitForKey(); // an admin must be online the first time
await channel.publish("app.note", { text: "done" });

// Admin: remove someone — REVOKE_ACCESS + forget + rotate to a new epoch
await channel.removeMember(partnerClientId);
```

Requires a relay that advertises `encrypted-channels` in `WELCOME` (`connection.supportsFeature(RelayFeatures.EncryptedChannels)`);
`createChannel({ encrypted: true })` throws otherwise so an old relay never stores plaintext by mistake.
The primitives (`ChannelKeyPair`, `encryptPayload`, `sealKey`, …) are exported too. Full guide: `docs/encryption.md`
in the Vesta repo.

### `createEvent(channelId, clientId, eventType, payload, options?)`

Helper to create a `VestaEvent` with a UUID and timestamp.

### `loadOrCreateIdentity(prefix)`

Persists a stable clientId in `~/.vesta/{prefix}-identity.json`.
