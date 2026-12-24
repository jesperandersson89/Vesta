# vesta-client (Python)

Python client library for the [Vesta protocol](../../docs/protocol.md).

## Installation

```bash
pip install vesta-client
```

## Usage

```python
import asyncio
from vesta_client import VestaAppConfig, VestaConnection, create_event, load_or_create_identity

async def main():
    identity = load_or_create_identity("myapp-main-alice")

    conn = VestaConnection(
        app_config=VestaAppConfig(
            app_id="myapp",
            owner_public_key=identity.public_key_b64,
            default_relays=["ws://localhost:5150/ws"],
        ),
        identity=identity,
        channels=["myapp/chat"],
    )

    conn.on_event(lambda msg: print(f"Event: {msg.event.event_type}"))
    conn.on_connected(lambda welcome: print(f"Connected to {welcome.server_id}"))

    await conn.connect()

    # Publish
    await conn.publish(create_event(
        "myapp/chat", identity.client_id, "app.chat.message",
        {"text": "Hello!", "username": "alice"}, identity=identity,
    ))

    # Keep running
    await asyncio.Event().wait()

asyncio.run(main())
```

`app_config` gives the connection a default file-backed `RelayDirectory` (override, manifest and
peer cache under `~/.vesta/relays/`), resolves its relays from it and derives `client_id` from the
identity. For a quick local test you can still pass `server_url="ws://localhost:5150/ws"` and a
`client_id` instead.

## API

### `VestaConnection`

Async WebSocket connection with auto-reconnect.

#### Constructor

```python
VestaConnection(
    server_url: str | None = None,   # or pass app_config / relay_directory / relays
    client_id: str | None = None,    # defaults to identity.client_id
    channels: list[str] | None = None,
    *,
    app_config: VestaAppConfig | None = None,  # builds a default RelayDirectory and resolves relays
    relays: list[str] | None = None,
    auto_reconnect: bool = True,
    initial_reconnect_delay: float = 1.0,
    max_reconnect_delay: float = 30.0,
    last_sequences: dict[str, int] | None = None,
    public_key: str | None = None,
    identity: VestaIdentity | None = None,  # enables device-group helpers
    local_store: ClientEventStore | None = None,  # offline outbox + event cache
    relay_directory: RelayDirectory | None = None,  # manifest verification + relay failover
)
```

#### Methods

- `await connect()`: open the connection and handshake
- `await disconnect()`: gracefully close
- `await dispose()`: permanently dispose
- `await publish(event)`: publish a VestaEvent
- `await subscribe(channel_id, from_sequence=None)`: subscribe to a channel
- `await unsubscribe(channel_id)`: unsubscribe from a channel
- `await fetch(channel_id, from_sequence, to_sequence=None, limit=None)`: fetch history (one page, answered through `on_events_batch`)
- `await fetch_all(channel_id, from_sequence=0, to_sequence=None, page_size=1000, page_timeout=10.0)`: fetch a channel's whole history by paging until the relay returns an empty page. It returns the `SequencedEvent`s, raises `RuntimeError` if the relay refuses and `TimeoutError` if a page never arrives. Don't run it while a catch-up `subscribe` for the same channel is in flight
- `await restore_identity(backup)` / `await VestaConnection.recover_identity(app_config, username, password)`: get a lost identity back from a relay-stored backup (`RelayBackup`). `recover_identity` does the whole thing in one call and returns `None` when no backup matches. See [identity.md](../../docs/identity.md#relay-stored-backup)
- `update_sequence(channel_id, sequence)`: update the catch-up position
- `await delete_channel(channel_id)`: soft-delete a channel
- `await register_app(app_id)`: register an app namespace (needed when the relay requires app registration)
- `set_user_relay_override(url)` / `clear_user_relay_override()`: persist or clear the user's manual relay choice (requires `relay_directory`)
- `await switch_relay(url)`: switch to a specific relay from the current candidate list and reconnect
- `await discover_relays(include_all=False)`: ask a reachable relay which relays host this app (or every relay it knows); show-only
- `await publish_relay_manifest(relays)`: sign and publish an owner relay manifest (`identity` must be the app owner)

**Device group helpers** (require `identity` in constructor):

- `await create_device_group(device_name=None)`: create a new group, publish an announce and return `group_id`
- `await link_device(group_id, target_public_key, reason=None)`: vouch for another device
- `await join_device_group(group_id, device_name=None)`: announce this device joining an existing group
- `await unlink_device(group_id, target_public_key, reason=None)`: remove a device from the group
- `await get_device_group_members(group_id, timeout=10.0)`: fetch the whole identity channel (all pages) and return current membership as `DeviceGroup`. It is a snapshot and does not subscribe

#### Event callbacks

- `on_event(callback)`: real-time event received
- `on_events_batch(callback)`: batch of events received
- `on_ack(callback)`: publish acknowledged
- `on_error(callback)`: raw server error
- `on_limited(callback)`: semantic "your app is being limited" signal, see "Limit notices" below
- `on_connected(callback)`: connection established
- `on_reconnected(callback)`: fired instead of/alongside `on_connected` on a *subsequent* WELCOME
- `on_disconnected(callback)`: connection lost
- `on_relay_switched(callback)`: the active relay changed
- `on_manifest_applied(callback)`: a newer owner-signed relay manifest was adopted

### Limit notices

When the relay refuses a publish (quota, rate limit, unregistered app, ACL), the raw error is
still delivered via `on_error`, but `classify_error_code(code)` (also run internally) tells you
whether it's worth surfacing to the user and whether retrying can ever succeed:

```python
conn.on_limited(lambda notice: print(notice.code, notice.message, "transient:", notice.is_transient))
```

When `local_store` is configured and the limit is not transient (e.g. `QUOTA_EXCEEDED`,
`ACCESS_DENIED`), the matching outbox entry is automatically marked `"rejected"`
via `mark_outbox_rejected` so it is dead-lettered instead of retried forever. A relay that does not host
the app (`UNKNOWN_APP`, `APP_NOT_ALLOWED`, `APP_MISMATCH`) rejects nothing for good: those events stay in
the outbox for the next relay.

### Offline & persistence

`ClientEventStore` caches received events and queues outbox publishes made while disconnected.
The package ships `InMemoryClientEventStore` (non-persistent) and `SqliteClientEventStore`
(stdlib `sqlite3`, durable across restarts):

```python
from vesta_client import SqliteClientEventStore

local_store = SqliteClientEventStore("my-app-cache.db")
conn = VestaConnection(server_url="ws://localhost:5150/ws", client_id=client_id,
                       channels=["myapp/chat"], local_store=local_store)
```

### Projection snapshots

Every built-in reducer (`AppendOnlyLog`, `LwwRegister`, `LwwMap`) supports `snapshot()` /
`restore()` so a projection can resume from its last sequence instead of replaying the whole
channel on cold start. Persist snapshots with a `ProjectionStore`: `InMemoryProjectionStore` or
`SqliteProjectionStore`:

```python
from vesta_client import LwwMap, restore_projection, save_projection
from vesta_client.projection_store import SqliteProjectionStore

store = SqliteProjectionStore("my-app-snapshots.db")
presence = LwwMap(project)

await restore_projection(store, channel_id, "presence", presence)
await conn.fetch(channel_id, presence.last_sequence + 1)
# ...later, e.g. on shutdown:
await save_projection(store, channel_id, "presence", presence)
```

A reducer that hasn't opted in raises `SnapshotNotSupportedError`. Override `snapshot()` /
`_restore_state()` on a custom `EventReducer` subclass to add support.

### Relay independence

A move leaves history on the old relay unless the app config sets `history_copy="own_events"` (off by default), which
re-publishes what this device wrote; `history_copy_filter` narrows it. Read
[Copying history to a new relay](../../docs/protocol.md#copying-history-to-a-new-relay) before turning it on.

`RelayDirectory` resolves an ordered relay candidate list from a user override, the latest
verified owner-signed manifest, and the app's compiled-in defaults (`VestaAppConfig`). Passing
`app_config` to `VestaConnection` attaches `RelayDirectory.create_default(app_config)` for you,
which gives manifest verification/adoption and `set_user_relay_override()` / `clear_user_relay_override()`.

To control persistence, build the directory yourself and pass `relay_directory`:

```python
from vesta_client import InMemoryManifestStore, InMemoryRelayOverrideStore, RelayDirectory, VestaAppConfig

app_config = VestaAppConfig(app_id="myapp", owner_public_key="...", default_relays=["wss://relay.example/ws"])
relay_directory = RelayDirectory(app_config, InMemoryRelayOverrideStore(), InMemoryManifestStore())

conn = VestaConnection(relay_directory=relay_directory, identity=identity, channels=["myapp/chat"])
```

`FileRelayOverrideStore` / `FileManifestStore` / `FilePeerCacheStore` are the file-backed
equivalents used by `create_default`.

### Federation (server-to-server discovery)

When every relay in the candidate list is failing and no fresher manifest is available,
`FederationClient` asks any reachable discovery-enabled relay which relays host your app:

```python
from vesta_client import FederationClient

federation = FederationClient(app_config)
base = FederationClient.to_federation_base_url("wss://relay.example/ws")  # "https://relay.example/"
relays = await federation.discover_relays_for_app(base)
# Show-only: the user adopts one manually via conn.set_user_relay_override(url).
```

Every descriptor is verified (self-signature) and cross-checked against the app's owner
(`owner_client_id` must match `derive_client_id(app_config.owner_public_key)`), so a relay cannot
spoof hosting your app under a different owner. It uses the stdlib `urllib.request` internally, so
there is no extra dependency.

### Encrypted channels

A channel created with `encrypted=True` is private and end-to-end encrypted: the relay stores only
ciphertext and cannot read it. Members hold the keys; an admin hands them out over the channel itself.

```python
from vesta_client import EncryptedChannelOptions, SqliteChannelKeyStore

# Admin: create the channel, hold epoch 1, add members with grant_access()
channel = await conn.create_encrypted_channel(
    "household/notes",
    members=[partner_client_id],
    options=EncryptedChannelOptions(key_store=SqliteChannelKeyStore("~/.vesta/keys.db")),
)
channel.on_event(lambda e: print(e.event.event.payload))  # plaintext; e.sealed is the original
await channel.publish("app.note", {"text": "buy milk"})

# Member: needs the admin's Ed25519 public key (compiled in or from an invite)
channel = await conn.open_encrypted_channel(
    "household/notes", EncryptedChannelOptions(admin_public_keys=[admin_public_key])
)
await channel.wait_for_key()  # an admin must be online the first time
await channel.publish("app.note", {"text": "done"})

# Admin: remove someone (REVOKE_ACCESS + forget + rotate to a new epoch)
await channel.remove_member(partner_client_id)
```

Requires a relay that advertises `encrypted-channels` in `WELCOME` (`conn.supports_feature(RelayFeatures.ENCRYPTED_CHANNELS)`);
`create_channel(..., encrypted=True)` raises `NotSupportedError` otherwise so an old relay never stores plaintext
by mistake. The primitives (`ChannelKeyPair`, `encrypt_payload`, `seal_key`, and so on) are exported too. Full guide:
`docs/encryption.md` in the Vesta repo.

### `create_event(channel_id, client_id, event_type, payload, **kwargs)`

Create a `VestaEvent` with a UUID and current timestamp.

### `load_or_create_identity(prefix)`

Persist a stable clientId in `~/.vesta/{prefix}-identity.json`.
