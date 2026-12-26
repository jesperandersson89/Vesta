"""Vesta WebSocket connection with auto-reconnect."""

from __future__ import annotations

import asyncio
import json
import logging
from collections.abc import Awaitable, Callable
from dataclasses import replace
from datetime import datetime, timezone
from typing import Any

import websockets
from websockets.asyncio.client import ClientConnection

from vesta_client import __version__
from vesta_client.encrypted_channel import EncryptedChannel, EncryptedChannelOptions
from vesta_client.events import create_event
from vesta_client.federation import DiscoveredRelay, FederationClient
from vesta_client.identity import VestaIdentity
from vesta_client.limits import VestaErrorCodes, VestaLimitNotice, classify_error_code
from vesta_client.relay import (
    RELAY_MANIFEST_EVENT_TYPE,
    RelayAttempt,
    RelayDirectory,
    RelayEndpoint,
    RelayManifest,
    RelayOverride,
    RelaysExhaustedError,
    RelaysExhaustedInfo,
    VestaAppConfig,
    manifest_channel_for,
    sign_manifest,
)
from vesta_client.relay_recovery import RelayAdoptResult
from vesta_client.sequence_translator import SequenceTranslator
from vesta_client.signing import sign_event, sign_hello_proof
from vesta_client.storage import ClientEventStore
from vesta_client.types import (
    PROTOCOL_VERSION,
    PROTOCOL_VERSION_MISMATCH,
    AckMessage,
    ChallengeMessage,
    ErrorMessage,
    EventMessage,
    EventsBatchMessage,
    RelayFeatures,
    SequencedEvent,
    ServerMessage,
    VestaEvent,
    WelcomeMessage,
    describe_version_mismatch,
    parse_server_message,
)

logger = logging.getLogger("vesta_client")

# Pacing of the history copy; it leaves most of the per-client rate limit to live events.
_HISTORY_COPY_INTERVAL = 0.2
_COPY_REPLY_TIMEOUT = 30.0
_COPY_RETRY_DELAY = 5.0
_COPY_MAX_RETRY_DELAY = 300.0
_MAX_REFUSED_COPIES = 3


class NotSupportedError(RuntimeError):
    """The connected relay does not advertise a capability the requested operation needs."""


def _not_private(channel_id: str, event_id: str | None = None) -> ErrorMessage:
    return ErrorMessage(
        code=VestaErrorCodes.CHANNEL_NOT_PRIVATE,
        message=(
            f"Channel '{channel_id}' is private, but not on this relay. "
            "Its events are held back until it is."
        ),
        event_id=event_id,
        channel_id=channel_id,
    )


# Error codes meaning "the relay does not accept this app namespace".
NAMESPACE_ERROR_CODES = frozenset(
    {
        "APP_NOT_ALLOWED",
        "UNKNOWN_APP",
        "APP_MISMATCH",
        "INVALID_APP",
        "APPS_NOT_SUPPORTED",
        "INVALID_CHANNEL",
        "ACCESS_DENIED",
    }
)
RELAY_ADOPT_PROBATION = 1.5  # seconds
NIL_EVENT_ID = "00000000-0000-0000-0000-000000000000"

# Built-in relay picker wiring
# The picker is part of the connection: when every relay is exhausted the connection prompts
# the user itself via a loopback web page. No app wiring is required.

_relay_picker_factory: Callable[["VestaConnection", Any], Any] | None = None
_relay_picker_enabled: bool = True


def set_relay_picker_factory(factory: Callable[["VestaConnection", Any], Any] | None) -> None:
    """Override the built-in picker (mainly for tests)."""
    global _relay_picker_factory
    _relay_picker_factory = factory


def set_relay_picker_enabled(enabled: bool) -> None:
    """Enable or disable the built-in relay picker globally (on by default). Mainly for tests."""
    global _relay_picker_enabled
    _relay_picker_enabled = enabled


def remap_channel(channel_id: str, from_ns: str | None, to_ns: str | None) -> str:
    """Rewrite a channel id's namespace segment, e.g. ``myapp/x`` -> ``theirs/x``."""
    if not from_ns or not to_ns or from_ns == to_ns:
        return channel_id
    if channel_id.startswith("vesta/"):
        return channel_id
    if channel_id == from_ns:
        return to_ns
    prefix = f"{from_ns}/"
    if channel_id.startswith(prefix):
        return to_ns + channel_id[len(from_ns):]
    return channel_id


class VestaConnection:
    """
    Async WebSocket connection to a Vesta server.

    Handles the HELLO/WELCOME handshake, message dispatch, and
    automatic reconnection with exponential backoff.

    Typical use passes only ``app_config``, ``identity`` and ``channels``: relays are resolved
    from a default file-backed :class:`RelayDirectory` and ``client_id`` comes from the identity.
    """

    def __init__(
        self,
        server_url: str | None = None,
        client_id: str | None = None,
        channels: list[str] | None = None,
        *,
        app_config: VestaAppConfig | None = None,
        relays: list[str] | None = None,
        auto_reconnect: bool = True,
        initial_reconnect_delay: float = 1.0,
        max_reconnect_delay: float = 30.0,
        last_sequences: dict[str, int] | None = None,
        public_key: str | None = None,
        local_store: ClientEventStore | None = None,
        identity: VestaIdentity | None = None,
        relay_directory: RelayDirectory | None = None,
        relay_exhaustion_passes: int = 3,
    ):
        if relay_directory is None and app_config is not None:
            relay_directory = RelayDirectory.create_default(app_config)
        if relays:
            candidates = list(relays)
        elif server_url:
            candidates = [server_url]
        elif relay_directory is not None:
            candidates = relay_directory.resolve_candidates()
        else:
            candidates = []
        if not candidates:
            raise ValueError(
                "VestaConnection requires an app_config (or relay_directory) with default relays, "
                "a server_url, or a non-empty relays list."
            )
        resolved_client_id = client_id or (identity.client_id if identity else None)
        if not resolved_client_id:
            raise ValueError("VestaConnection requires a client_id or an identity.")
        channels = channels or []

        self.server_url = server_url or candidates[0]
        self._relay_candidates = candidates
        self._active_relay_index = 0
        self._notified_relay_index = -1
        self.client_id = resolved_client_id
        self._channels = list(channels)
        self.auto_reconnect = auto_reconnect
        self.initial_reconnect_delay = initial_reconnect_delay
        self.max_reconnect_delay = max_reconnect_delay
        self._last_sequences: dict[str, int] = {ch: 0 for ch in channels}
        if last_sequences:
            self._last_sequences.update(last_sequences)
        self._identity = identity
        self.public_key = public_key or (identity.public_key_b64 if identity else None)
        self._local_store = local_store
        self._relay_directory = relay_directory
        self._pending_publishes: dict[str, VestaEvent] = {}
        self._sequences = SequenceTranslator()
        self._timelines_loaded = False
        self._timeline_lock = asyncio.Lock()
        self._copy_task: asyncio.Task | None = None
        self._held_channels: set[str] = set()
        self._copy_in_flight: tuple[VestaEvent, asyncio.Future[ErrorMessage | None]] | None = None

        self._ws: ClientConnection | None = None
        self._receive_task: asyncio.Task | None = None
        self._reconnect_attempt = 0
        self._disposed = False
        self._is_connected = False
        self._server_id: str | None = None
        self._features: list[str] = []
        self._has_reached_welcome_once = False
        self._closing = False
        self._reconnect_task: asyncio.Task | None = None
        self._background_tasks: set[asyncio.Task] = set()
        self._federation: FederationClient | None = None

        # Relay exhaustion tracking: fires once per outage after N full failed passes.
        self.relay_exhaustion_passes = max(1, relay_exhaustion_passes)
        self._consecutive_failures = 0
        self._exhaustion_raised = False
        self._last_attempts: dict[str, str] = {}
        self._listeners: dict[str, list[Callable[..., None]]] = {}

        # Callbacks
        self._on_event: Callable[[EventMessage], None] | None = None
        self._on_events_batch: Callable[[EventsBatchMessage], None] | None = None
        self._on_ack: Callable[[AckMessage], None] | None = None
        self._on_error: Callable[[ErrorMessage], None] | None = None
        self._on_limited: Callable[[VestaLimitNotice], None] | None = None
        self._on_connected: Callable[[WelcomeMessage], None] | None = None
        self._on_reconnected: Callable[[WelcomeMessage], None] | None = None
        self._on_disconnected: Callable[[str], None] | None = None
        self._on_relay_switched: Callable[[str], None] | None = None
        self._on_manifest_applied: Callable[[RelayManifest], None] | None = None
        self._on_relays_exhausted: Callable[[RelaysExhaustedInfo], None] | None = None

        # Relay namespace remapping (active relay override with a different app namespace).
        self._remote_app_id: str | None = None
        self._register_on_connect: bool = False
        self._namespace_confirmed: bool = False
        self._registration: asyncio.Future[None] | None = None
        self._probation_fail: Callable[[str], None] | None = None

        # Built-in relay picker.
        self._picker: Any | None = None
        self._picker_shown: bool = False

    @property
    def is_connected(self) -> bool:
        return self._is_connected

    @property
    def server_id(self) -> str | None:
        return self._server_id

    @property
    def features(self) -> list[str]:
        """Optional relay capabilities advertised in WELCOME (see ``RelayFeatures``)."""
        return list(self._features)

    def supports_feature(self, feature: str) -> bool:
        """True when the connected relay advertised ``feature`` in WELCOME."""
        return feature in self._features

    @property
    def channels(self) -> list[str]:
        return list(self._channels)

    @property
    def active_relay(self) -> str:
        """The relay the connection is currently using (or last attempted)."""
        return self._relay_candidates[self._active_relay_index]

    @property
    def relays(self) -> list[str]:
        """The ordered relay candidate list tried on connect/failover."""
        return list(self._relay_candidates)

    @property
    def relay_directory(self) -> RelayDirectory | None:
        return self._relay_directory

    def add_listener(self, event: str, listener: Callable[..., None]) -> Callable[[], None]:
        """
        Add a listener for ``"disconnected"`` (reason), ``"reconnected"`` (welcome),
        ``"relays_exhausted"`` (:class:`RelaysExhaustedInfo`), or the raw protocol traffic
        ``"event"``, ``"events_batch"``, ``"ack"`` and ``"error"`` (the same messages the single
        ``on_*`` callbacks receive). Unlike those callbacks, any number of listeners coexist.
        Returns an unsubscribe function.
        """
        self._listeners.setdefault(event, []).append(listener)

        def unsubscribe() -> None:
            if listener in self._listeners.get(event, []):
                self._listeners[event].remove(listener)

        return unsubscribe

    def _emit(self, event: str, *args: Any) -> None:
        for listener in list(self._listeners.get(event, [])):
            try:
                listener(*args)
            except Exception:
                logger.exception("Listener for %s raised", event)

    # Event registration

    def on_event(self, callback: Callable[[EventMessage], None]) -> None:
        self._on_event = callback

    def on_events_batch(self, callback: Callable[[EventsBatchMessage], None]) -> None:
        self._on_events_batch = callback

    def on_ack(self, callback: Callable[[AckMessage], None]) -> None:
        self._on_ack = callback

    def on_error(self, callback: Callable[[ErrorMessage], None]) -> None:
        self._on_error = callback

    def on_limited(self, callback: Callable[[VestaLimitNotice], None]) -> None:
        """Register a callback for the semantic "your app is being limited" signal;
        see :func:`vesta_client.limits.classify_error_code`."""
        self._on_limited = callback

    def on_connected(self, callback: Callable[[WelcomeMessage], None]) -> None:
        self._on_connected = callback

    def on_reconnected(self, callback: Callable[[WelcomeMessage], None]) -> None:
        """Register a callback fired after WELCOME when this is a subsequent connect
        (i.e. the connection had already reached WELCOME once before)."""
        self._on_reconnected = callback

    def on_disconnected(self, callback: Callable[[str], None]) -> None:
        self._on_disconnected = callback

    def on_relay_switched(self, callback: Callable[[str], None]) -> None:
        self._on_relay_switched = callback

    def on_manifest_applied(self, callback: Callable[[RelayManifest], None]) -> None:
        self._on_manifest_applied = callback

    def on_relays_exhausted(self, callback: Callable[[RelaysExhaustedInfo], None]) -> None:
        """Register a callback fired once per outage when every relay candidate has failed
        ``relay_exhaustion_passes`` full passes while ``auto_reconnect`` is on."""
        self._on_relays_exhausted = callback

    # Relay directory / failover

    def attach_relay_directory(self, directory: RelayDirectory) -> None:
        """
        Attach a relay directory so the connection discovers, verifies, and adopts
        owner-signed manifests. Call BEFORE :meth:`connect`. Accepted manifests refresh the
        candidate list and fire ``on_manifest_applied``.
        """
        self._relay_directory = directory

    def update_relay_candidates(self, relays: list[str]) -> None:
        """
        Replace the relay candidate list (e.g. after a newer manifest). Keeps the active
        relay if still present, else resets to the top. Does not reconnect.
        """
        if not relays:
            raise ValueError("At least one relay URL is required.")
        active = self.active_relay
        self._relay_candidates = list(relays)
        if active in self._relay_candidates:
            self._active_relay_index = self._relay_candidates.index(active)
        else:
            self._active_relay_index = 0
            self._notified_relay_index = -1

    async def switch_relay(self, url: str) -> None:
        """Switch to a specific relay (must be in the candidate list) and reconnect now."""
        if url not in self._relay_candidates:
            raise ValueError(f"Relay '{url}' is not in the current candidate list.")
        self._active_relay_index = self._relay_candidates.index(url)
        await self.disconnect()
        await self.connect()

    async def reconnect(self) -> bool:
        """
        Connect again right now, walking the candidate list once. Returns True once connected,
        False if every candidate failed (auto-reconnect keeps retrying in the background).
        """
        if self._disposed:
            return False
        if self._is_connected:
            return True
        self._cancel_reconnect()
        connected: bool = await self._try_connect_candidates()
        if not connected:
            self._schedule_reconnect()
        return connected

    async def adopt_relay(self, override: RelayOverride) -> RelayAdoptResult:
        """
        Move to the relay (and app namespace) the user chose. The override is applied
        provisionally: it is only persisted once the relay is reachable and stays free of
        namespace errors for a short probation; otherwise the previous state is restored and
        the reason is returned. Requires an attached :class:`RelayDirectory`.
        """
        directory: RelayDirectory | None = self._relay_directory
        if directory is None:
            raise RuntimeError("No relay_directory attached; cannot set a relay override.")

        probation_reason: str | None = None
        failure_event: asyncio.Event = asyncio.Event()

        def _fail(reason: str) -> None:
            nonlocal probation_reason
            if probation_reason is not None:
                return
            probation_reason = reason
            failure_event.set()

        self._probation_fail = _fail
        self._namespace_confirmed = False

        try:
            directory.set_user_override(override, False)
            self.update_relay_candidates(directory.resolve_candidates())
            self._active_relay_index = (
                self._relay_candidates.index(override.relay)
                if override.relay in self._relay_candidates
                else 0
            )
            self._cancel_reconnect()
            await self.disconnect()
            connected: bool = await self._try_connect_candidates(limit=1)
            on_target: bool = connected and self.active_relay == override.relay

            reason: str | None
            if on_target:
                if probation_reason is None and not self._namespace_confirmed:
                    try:
                        await asyncio.wait_for(failure_event.wait(), timeout=RELAY_ADOPT_PROBATION)
                    except asyncio.TimeoutError:
                        pass
                if probation_reason is None:
                    directory.commit_pending_override()
                    return RelayAdoptResult(True, None)
                reason = probation_reason
            else:
                reason = self._last_attempts.get(override.relay) or "Could not connect"

            directory.discard_pending_override()
            self.update_relay_candidates(directory.resolve_candidates())
            if on_target and not self._disposed:
                self._active_relay_index = 0
                await self.disconnect()
                restored: bool = await self._try_connect_candidates()
                if not restored:
                    self._schedule_reconnect()
            return RelayAdoptResult(False, reason)
        finally:
            self._probation_fail = None

    async def clear_relay_override(self) -> bool:
        """Clear the user relay override and reconnect using the freshly resolved candidates."""
        if self._relay_directory is None:
            raise RuntimeError("No relay_directory attached; cannot clear a relay override.")
        self._relay_directory.clear_user_override()
        self.update_relay_candidates(self._relay_directory.resolve_candidates())
        return await self.reconnect()

    async def discover_relays(self, include_all: bool = False) -> list[DiscoveredRelay]:
        """
        Ask a reachable relay which relays host this app (federation gossip), or, with
        ``include_all``, which relays it knows about at all. Show-only: descriptors are
        signature-checked and owner-matched, but never adopted automatically.
        """
        directory = self._relay_directory
        if directory is None:
            raise RuntimeError("No relay_directory attached; pass app_config or relay_directory.")
        base: str | None = FederationClient.to_federation_base_url(self.active_relay)
        if base is None:
            raise RuntimeError("The active relay URL cannot be used for federation discovery.")
        if self._federation is None:
            self._federation = FederationClient(directory.config)
        if include_all:
            return await self._federation.list_all_relays(base)
        return await self._federation.discover_relays_for_app(base)

    async def publish_relay_manifest(self, relays: list[str]) -> RelayManifest:
        """
        Sign and publish a new owner relay manifest steering every client of this app to
        ``relays`` (in preference order). Requires the connection's ``identity`` to be the app
        owner (the key matching ``app_config.owner_public_key``).
        """
        directory = self._relay_directory
        if directory is None:
            raise RuntimeError("No relay_directory attached; pass app_config or relay_directory.")
        identity = self._identity
        if identity is None or identity.public_key_b64 != directory.config.owner_public_key:
            raise RuntimeError("Only the app owner's identity can publish a relay manifest.")
        if not relays:
            raise ValueError("At least one relay URL is required.")

        current = directory.current_manifest
        manifest = sign_manifest(
            RelayManifest(
                app_id=directory.config.app_id,
                version=(current.version if current else 0) + 1,
                issued_at=datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
                relays=[RelayEndpoint(url=url, priority=i) for i, url in enumerate(relays)],
                owner_public_key="",
            ),
            identity,
        )
        event = create_event(
            manifest_channel_for(directory.config.app_id),
            identity.client_id,
            RELAY_MANIFEST_EVENT_TYPE,
            manifest.to_dict(),
            identity=identity,
        )
        await self.publish(event)
        # The relay does not send an event back to its publisher, and the next manifest needs a higher version.
        self._maybe_apply_manifest_event(event.channel_id, event)
        return manifest

    # Connection lifecycle

    async def connect(self) -> None:
        """Connect to the first reachable relay candidate and perform the HELLO handshake."""
        if self._disposed:
            raise RuntimeError("Connection has been disposed")

        if not await self._try_connect_candidates():
            raise RelaysExhaustedError(
                RelaysExhaustedInfo(
                    attempts=[
                        RelayAttempt(relay=url, reason=self._last_attempts[url])
                        for url in self._relay_candidates
                        if url in self._last_attempts
                    ],
                    passes=1,
                )
            )

    async def _try_connect_candidates(self, limit: int | None = None) -> bool:
        count = len(self._relay_candidates)
        for offset in range(count if limit is None else min(limit, count)):
            index = (self._active_relay_index + offset) % count
            relay = self._relay_candidates[index]
            try:
                await self._connect_to(relay)
            except Exception as error:
                self._record_attempt_failure(relay, str(error) or type(error).__name__)
                continue

            self._active_relay_index = index
            if self._notified_relay_index != index:
                self._notified_relay_index = index
                if self._on_relay_switched:
                    self._on_relay_switched(relay)
            return True
        return False

    async def _connect_to(self, relay: str) -> None:
        """Open the WebSocket connection to a specific relay and perform the HELLO handshake."""
        self._resolve_active_namespace(relay)
        register_first: bool = self._register_on_connect
        self._held_channels.clear()
        await self._load_timelines()

        ws = await websockets.connect(relay)
        self._ws = ws
        try:
            # Registering first: greet with no channels so nothing is requested before the
            # namespace exists.
            self._sequences.observe(self._last_sequences)
            relay_sequences, positions = self._sequences.for_hello(self._last_sequences)
            hello: dict[str, Any] = {
                "type": "HELLO",
                "protocolVersion": PROTOCOL_VERSION,
                "client": f"vesta-py/{__version__}",
                "clientId": self.client_id,
                "channels": [] if register_first else list(self._channels),
                "lastSequences": {} if register_first else relay_sequences,
            }
            if positions and not register_first:
                hello["positions"] = positions
            if self.public_key:
                hello["publicKey"] = self.public_key
                if self._identity is not None:
                    hello["proofSupported"] = True
            app = None if register_first else self._app_claim()
            if app is not None:
                hello["app"] = app
            await ws.send(json.dumps(self._map_outbound(hello)))

            # Wait for WELCOME; a relay that verifies key possession answers HELLO with a CHALLENGE first.
            msg = await self._receive_known(ws)
            if isinstance(msg, ChallengeMessage) and self._identity is not None:
                proof: str = sign_hello_proof(self._identity, msg.nonce)
                await ws.send(json.dumps({"type": "PROVE", "signature": proof}))
                msg = await self._receive_known(ws)
            if isinstance(msg, ErrorMessage):
                raise RuntimeError(f"{msg.code}: {msg.message}")
            if not isinstance(msg, WelcomeMessage):
                raise RuntimeError(f"Expected WELCOME, got {type(msg).__name__}")
            if msg.protocol_version < PROTOCOL_VERSION:
                reason: str = describe_version_mismatch(msg.protocol_version, PROTOCOL_VERSION)
                raise RuntimeError(f"{PROTOCOL_VERSION_MISMATCH}: {reason}")
            msg = self._map_inbound(msg)
            self._sequences.enter(
                msg.epoch, self._channels, msg.latest_sequences, msg.private_channels
            )
            await self._save_timelines()
        except BaseException:
            self._ws = None
            try:
                await ws.close()
            except Exception:
                pass
            raise

        requested: list[str] = list(self._channels)
        self._namespace_confirmed = (
            not register_first and bool(msg.channels) and any(c in requested for c in msg.channels)
        )
        self._is_connected = True
        self._consecutive_failures = 0
        self._exhaustion_raised = False
        self._last_attempts.clear()
        self._server_id = msg.server_id
        self._features = list(msg.features)
        if not register_first:
            self._channels = list(msg.channels)
        self._picker_shown = False
        self._reconnect_attempt = 0
        was_reconnect = self._has_reached_welcome_once
        self._has_reached_welcome_once = True

        if self._on_connected:
            self._on_connected(msg)
        if was_reconnect and self._on_reconnected:
            self._on_reconnected(msg)
        if was_reconnect:
            self._emit("reconnected", msg)

        # Start receive loop
        self._receive_task = asyncio.create_task(self._receive_loop())

        if register_first:
            task: asyncio.Task = asyncio.create_task(self._register_then_subscribe())
            self._background_tasks.add(task)
            task.add_done_callback(self._background_tasks.discard)
            if self._relay_directory is not None and self._relay_directory.peer_cache is not None:
                peer_task: asyncio.Task = asyncio.create_task(self._refresh_peer_cache(relay))
                self._background_tasks.add(peer_task)
                peer_task.add_done_callback(self._background_tasks.discard)
            return

        if self._relay_directory is not None and self._relay_directory.peer_cache is not None:
            task = asyncio.create_task(self._refresh_peer_cache(relay))
            self._background_tasks.add(task)
            task.add_done_callback(self._background_tasks.discard)

        # Ensure we are subscribed to the manifest channel when a directory is attached.
        if (
            self._relay_directory is not None
            and self._relay_directory.manifest_channel not in self._channels
        ):
            await self.subscribe(self._relay_directory.manifest_channel, 0)

        # Flush any pending outbox events
        if self._local_store is not None:
            await self._flush_outbox()
        self._start_history_copy()

    def _app_claim(self) -> dict[str, str] | None:
        if self._relay_directory is None:
            return None
        config = self._relay_directory.config
        return {"id": self._remote_app_id or config.app_id, "fingerprint": config.resolve_fingerprint()}

    async def _register_then_subscribe(self) -> None:
        """After a register-first handshake: claim the namespace, then subscribe and flush as usual."""
        app_id: str | None = self._remote_app_id or (
            self._relay_directory.config.app_id if self._relay_directory else None
        )
        try:
            if not app_id:
                raise RuntimeError("No app id to register")
            loop: asyncio.AbstractEventLoop = asyncio.get_running_loop()
            future: asyncio.Future[None] = loop.create_future()
            self._registration = future
            await self.register_app(app_id)
            await future
        except Exception as error:
            reason: str = str(error) or type(error).__name__
            self._registration = None
            if self._probation_fail is not None:
                self._probation_fail(reason)
            elif self._on_error:
                self._on_error(ErrorMessage(code="REGISTER_APP_FAILED", message=reason))
            return
        self._registration = None
        try:
            for channel_id in self._channels:
                last: int = self._last_sequences.get(channel_id, 0)
                await self._send_mapped(
                    {"type": "SUBSCRIBE", "channelId": channel_id, "fromSequence": last + 1}
                )
            if (
                self._relay_directory is not None
                and self._relay_directory.manifest_channel not in self._channels
            ):
                await self._send_mapped(
                    {
                        "type": "SUBSCRIBE",
                        "channelId": self._relay_directory.manifest_channel,
                        "fromSequence": 0,
                    }
                )
            self._namespace_confirmed = True
            if self._local_store is not None:
                await self._flush_outbox()
            self._start_history_copy()
        except Exception:
            # Socket dropped mid-setup; the next connect repeats the handshake.
            pass

    @staticmethod
    async def _receive_known(ws: ClientConnection) -> ServerMessage:
        """The next message of a type this SDK knows."""
        while True:
            msg = parse_server_message(json.loads(await ws.recv()))
            if msg is not None:
                return msg

    async def _load_timelines(self) -> None:
        if self._timelines_loaded or self._local_store is None:
            return
        self._sequences.load(await self._local_store.get_timelines())
        self._sequences.observe(await self._local_store.get_channel_positions())
        self._timelines_loaded = True

    async def _save_timelines(self) -> None:
        async with self._timeline_lock:
            for channel_id, segments in self._sequences.take_changes():
                if self._local_store is not None:
                    await self._local_store.save_timeline(channel_id, segments)

    def _start_history_copy(self) -> None:
        config: VestaAppConfig | None = self._relay_directory.config if self._relay_directory else None
        if (
            config is not None
            and config.history_copy == "own_events"
            and self._local_store is not None
            and self._is_connected
            and RelayFeatures.HISTORY_COPY in self._features
        ):
            self._copy_task = asyncio.create_task(self._copy_history(self._local_store, config))

    async def _copy_history(self, store: ClientEventStore, config: VestaAppConfig) -> None:
        """
        Re-publish this device's own events that came from other relays (``VestaAppConfig.history_copy``).
        Progress is saved per event, and appends are idempotent on event id, so an interrupted copy
        continues on the next connect.
        """
        epoch: str = self._sequences.epoch
        try:
            for channel_id in list(self._channels):
                await self._copy_channel(channel_id, epoch, store, config)
        except Exception:
            # Connection or store went away: the next connect resumes from the saved position.
            logger.debug("History copy stopped", exc_info=True)

    async def _copy_channel(
        self, channel_id: str, epoch: str, store: ClientEventStore, config: VestaAppConfig
    ) -> None:
        refused = 0
        for after, through in self._sequences.copy_ranges(channel_id, epoch):
            cursor = after
            while page := await store.get_own_events(channel_id, cursor, through):
                for own in page:
                    cursor = own.sequence
                    if own.event.client_id == self.client_id and (
                        config.history_copy_filter is None or config.history_copy_filter(own.event)
                    ):
                        refusal = await self._copy_event(own.event)
                        if refusal is not None:
                            # QUOTA_EXCEEDED can mean this one event is too big, or that nothing fits any
                            # more. Anything else is about the channel or the app: further events are pointless.
                            refused += 1
                            if refusal.code != "QUOTA_EXCEEDED" or refused >= _MAX_REFUSED_COPIES:
                                return
                            continue
                        refused = 0
                    if refused == 0:
                        self._sequences.mark_copied(channel_id, epoch, own.sequence)
                        await self._save_timelines()
            if refused > 0:
                return
            self._sequences.mark_copied(channel_id, epoch, through)
            await self._save_timelines()

    async def _copy_event(self, event: VestaEvent) -> ErrorMessage | None:
        """Return None once the relay has the event, or the error if it will never take it."""
        # Sent without ``replace``: it would remove a newer event of this type published here already.
        plain = replace(event, replace=False, metadata=None, volatile=None)
        retry_delay = _COPY_RETRY_DELAY
        while True:
            reply: asyncio.Future[ErrorMessage | None] = asyncio.get_running_loop().create_future()
            self._copy_in_flight = (event, reply)
            try:
                await self._send_mapped(self._to_publish(plain))
                error = await asyncio.wait_for(reply, _COPY_REPLY_TIMEOUT)
            finally:
                self._copy_in_flight = None
            if error is None:
                await asyncio.sleep(_HISTORY_COPY_INTERVAL)
                return None
            if (
                error.code == VestaErrorCodes.CHANNEL_NOT_PRIVATE
                or not classify_error_code(error.code).is_transient
            ):
                return error
            await asyncio.sleep(retry_delay)
            retry_delay = min(retry_delay * 2, _COPY_MAX_RETRY_DELAY)

    async def _handle_copy_reply(self, msg: ServerMessage) -> bool:
        """Replies to copied events are the SDK's own business: the app never published them now."""
        if self._copy_in_flight is None or not isinstance(msg, (AckMessage, ErrorMessage)):
            return False
        event, reply = self._copy_in_flight
        if msg.event_id != event.id:
            return False
        if isinstance(msg, AckMessage):
            # Already stored under its original sequence; this records the position on the new relay.
            self._advance_sequence(msg.channel_id, msg.sequence)
            if self._local_store is not None:
                received_at = datetime.now(timezone.utc).isoformat()
                await self._local_store.store_event(SequencedEvent(event, msg.sequence, received_at))
        if not reply.done():
            reply.set_result(msg if isinstance(msg, ErrorMessage) else None)
        return True

    def _to_relay_sequences(self, msg: dict[str, Any]) -> dict[str, Any]:
        msg_type: Any = msg.get("type")
        if msg_type not in ("SUBSCRIBE", "FETCH"):
            return msg
        channel_id: str = msg["channelId"]
        translated: dict[str, Any] = dict(msg)
        if msg.get("fromSequence") is not None:
            translated["fromSequence"] = self._sequences.to_relay_from(channel_id, msg["fromSequence"])
        if msg.get("toSequence") is not None:
            translated["toSequence"] = self._sequences.to_relay_through(channel_id, msg["toSequence"])
        return translated

    def _to_local_sequences(self, msg: ServerMessage) -> ServerMessage:
        if isinstance(msg, (EventMessage, AckMessage)):
            return replace(msg, sequence=self._sequences.to_local(msg.channel_id, msg.sequence))
        if isinstance(msg, EventsBatchMessage):
            return replace(
                msg,
                events=[
                    replace(se, sequence=self._sequences.to_local(msg.channel_id, se.sequence))
                    for se in msg.events
                ],
            )
        return msg

    def _resolve_active_namespace(self, candidate: str) -> None:
        """Decide which app namespace (if any) applies to ``candidate``, from the active override."""
        local_app_id: str | None = self._relay_directory.config.app_id if self._relay_directory else None
        active: RelayOverride | None = (
            self._relay_directory.active_override if self._relay_directory else None
        )
        applies: bool = active is not None and active.relay == candidate
        ns: str | None = active.app_id if applies and active is not None else None
        self._remote_app_id = None if not ns or ns == local_app_id else ns
        self._register_on_connect = applies and bool(active is not None and active.register_app)

    def _map_outbound(self, msg: dict[str, Any]) -> dict[str, Any]:
        remote: str | None = self._remote_app_id
        local: str | None = self._relay_directory.config.app_id if self._relay_directory else None
        if not remote or not local:
            return msg

        def map_id(channel_id: str) -> str:
            return remap_channel(channel_id, local, remote)

        msg_type: Any = msg.get("type")
        if msg_type == "HELLO":
            mapped: dict[str, Any] = {
                **msg,
                "channels": [map_id(c) for c in msg.get("channels", [])],
                "lastSequences": {map_id(k): v for k, v in msg.get("lastSequences", {}).items()},
            }
            if "positions" in msg:
                mapped["positions"] = {
                    epoch: {map_id(k): v for k, v in seen.items()}
                    for epoch, seen in msg["positions"].items()
                }
            return mapped
        if msg_type == "PUBLISH":
            channel_id: str = map_id(msg["channelId"])
            event: dict[str, Any] = msg["event"]
            if channel_id == event.get("channelId"):
                return {**msg, "channelId": channel_id}
            new_event: dict[str, Any] = {**event, "channelId": channel_id}
            new_event.pop("signature", None)
            if self._identity is not None:
                signed: VestaEvent = sign_event(VestaEvent.from_dict(new_event), self._identity)
                new_event = signed.to_dict()
            return {**msg, "channelId": channel_id, "event": new_event}
        if msg_type in ("SUBSCRIBE", "UNSUBSCRIBE", "FETCH", "CREATE_CHANNEL", "GRANT_ACCESS", "REVOKE_ACCESS", "DELETE_CHANNEL"):
            return {**msg, "channelId": map_id(msg["channelId"])}
        return msg

    def _map_inbound(self, msg: ServerMessage) -> ServerMessage:
        remote: str | None = self._remote_app_id
        local: str | None = self._relay_directory.config.app_id if self._relay_directory else None
        if not remote or not local:
            return msg

        def map_id(channel_id: str) -> str:
            return remap_channel(channel_id, remote, local)

        if isinstance(msg, WelcomeMessage):
            return replace(
                msg,
                channels=[map_id(c) for c in msg.channels],
                latest_sequences={map_id(k): v for k, v in msg.latest_sequences.items()},
                private_channels=[map_id(c) for c in msg.private_channels],
            )
        if isinstance(msg, EventMessage):
            return replace(
                msg,
                channel_id=map_id(msg.channel_id),
                event=replace(msg.event, channel_id=map_id(msg.event.channel_id)),
            )
        if isinstance(msg, EventsBatchMessage):
            return replace(
                msg,
                channel_id=map_id(msg.channel_id),
                events=[
                    replace(se, event=replace(se.event, channel_id=map_id(se.event.channel_id)))
                    for se in msg.events
                ],
            )
        if isinstance(msg, AckMessage):
            return replace(msg, channel_id=map_id(msg.channel_id))
        if isinstance(msg, ErrorMessage) and msg.channel_id:
            return replace(msg, channel_id=map_id(msg.channel_id))
        return msg

    async def _send_mapped(self, msg: dict[str, Any]) -> None:
        if not self._ws:
            raise RuntimeError("Not connected")
        await self._ws.send(json.dumps(self._map_outbound(self._to_relay_sequences(msg))))

    async def disconnect(self) -> None:
        """Gracefully close the connection."""
        self._is_connected = False
        if self._receive_task:
            self._closing = True
            self._receive_task.cancel()
            try:
                await self._receive_task
            except asyncio.CancelledError:
                pass
            finally:
                self._closing = False
            self._receive_task = None
        if self._ws:
            await self._ws.close()
            self._ws = None

    async def dispose(self) -> None:
        """Permanently dispose the connection."""
        self._disposed = True
        self.auto_reconnect = False
        self._cancel_reconnect()
        await self.disconnect()
        if self._picker is not None:
            self._picker.dispose()
            self._picker = None

    # Publishing

    async def publish(self, event: VestaEvent) -> None:
        """
        Publish a VestaEvent to its channel.

        If connected, sends immediately. If disconnected and a ``local_store``
        is configured, the event is enqueued in the outbox and flushed on the
        next successful connect. If disconnected and no store is configured,
        raises :class:`RuntimeError`.
        """
        if self._ws and self._is_connected:
            if self._local_store is not None:
                self._pending_publishes[event.id] = event
            await self._send_mapped(self._to_publish(event))
            return

        if self._local_store is not None:
            await self._local_store.enqueue_outbox(event)
            return

        raise RuntimeError(
            "Not connected and no local_store configured for offline publishing"
        )

    async def allow_public_channel(self, channel_id: str) -> None:
        """
        Accept that a channel this device knows as private is public from now on. Without this, events for it
        are held back from every relay where the channel is not private. Sends what was held.
        """
        self._sequences.forget_private(channel_id)
        await self._save_timelines()
        self._held_channels.discard(channel_id)
        if self._is_connected:
            await self._flush_outbox()

    def _to_publish(self, event: VestaEvent) -> dict[str, Any]:
        msg: dict[str, Any] = {"type": "PUBLISH", "channelId": event.channel_id, "event": event.to_dict()}
        if self._sequences.is_private(event.channel_id):
            # The relay must refuse rather than create the channel as public.
            msg["private"] = True
        return msg

    def _raise_error(self, error: ErrorMessage) -> None:
        if self._on_error:
            self._on_error(error)
        self._emit("error", error)

    async def _flush_held(self) -> None:
        try:
            await self._flush_outbox()
        except Exception:
            # Connection went away: the next connect flushes the outbox again.
            logger.debug("Flushing held events failed", exc_info=True)

    # Subscriptions

    async def subscribe(self, channel_id: str, from_sequence: int | None = None) -> None:
        """Subscribe to a new channel."""
        if channel_id not in self._channels:
            self._channels.append(channel_id)
        msg: dict[str, Any] = {"type": "SUBSCRIBE", "channelId": channel_id}
        if from_sequence is not None:
            msg["fromSequence"] = from_sequence
        await self._send(msg)

    async def unsubscribe(self, channel_id: str) -> None:
        """Unsubscribe from a channel."""
        self._channels = [ch for ch in self._channels if ch != channel_id]
        await self._send({"type": "UNSUBSCRIBE", "channelId": channel_id})

    async def fetch(
        self,
        channel_id: str,
        from_sequence: int,
        to_sequence: int | None = None,
        limit: int | None = None,
    ) -> None:
        """Fetch historical events from a channel."""
        msg: dict[str, Any] = {
            "type": "FETCH",
            "channelId": channel_id,
            "fromSequence": from_sequence,
        }
        if to_sequence is not None:
            msg["toSequence"] = to_sequence
        if limit is not None:
            msg["limit"] = limit
        await self._send(msg)

    async def fetch_all(
        self,
        channel_id: str,
        from_sequence: int = 0,
        to_sequence: int | None = None,
        page_size: int = 1000,
        page_timeout: float = 10.0,
    ) -> list[SequencedEvent]:
        """
        Fetch every event of a channel from ``from_sequence`` (through ``to_sequence`` when set), one
        FETCH page at a time, and return them in sequence order.

        The relay caps a page at its ``Protocol:MaxFetchLimit`` (default 1000), which the client cannot
        know, so paging continues until the relay answers with an empty page. Batches are matched by
        channel id: do not run this on a channel while another fetch or a catch-up ``subscribe`` for it
        is in flight. Raises ``RuntimeError`` with the relay's error (for example ``ACCESS_DENIED``) or
        ``TimeoutError`` when a page does not arrive within ``page_timeout`` seconds.
        """
        if page_size < 1:
            raise ValueError("page_size must be at least 1")

        all_events: list[SequencedEvent] = []
        next_sequence = from_sequence
        while to_sequence is None or next_sequence <= to_sequence:
            page: asyncio.Future[list[SequencedEvent]] = asyncio.get_running_loop().create_future()
            orig_batch = self._on_events_batch
            orig_error = self._on_error

            def _on_batch(msg: EventsBatchMessage) -> None:
                if msg.channel_id == channel_id and not page.done():
                    page.set_result(list(msg.events))
                if orig_batch:
                    orig_batch(msg)

            def _on_error(msg: ErrorMessage) -> None:
                if msg.channel_id == channel_id and not page.done():
                    page.set_exception(RuntimeError(f"{msg.code}: {msg.message}"))
                if orig_error:
                    orig_error(msg)

            self._on_events_batch = _on_batch
            self._on_error = _on_error
            try:
                await self.fetch(channel_id, next_sequence, to_sequence=to_sequence, limit=page_size)
                try:
                    events = await asyncio.wait_for(page, timeout=page_timeout)
                except asyncio.TimeoutError:
                    raise TimeoutError(
                        f"No FETCH page for '{channel_id}' from sequence {next_sequence} within {page_timeout}s."
                    ) from None
            finally:
                self._on_events_batch = orig_batch
                self._on_error = orig_error

            if not events:
                break
            all_events.extend(events)
            next_sequence = events[-1].sequence + 1
        return all_events

    async def restore_identity(self, backup: Any, page_timeout: float = 10.0) -> VestaIdentity | None:
        """
        Fetch the channel of ``backup`` (a :class:`~vesta_client.RelayBackup`, every page) and return the
        identity from the first blob that decrypts under its keys, or ``None`` if the relay holds no backup
        for that (app, username, password). This connection's own identity is irrelevant: a throwaway one
        is fine. See :meth:`fetch_all` for the paging rules and errors.
        """
        events = await self.fetch_all(backup.channel_id, page_timeout=page_timeout)
        return backup.restore([e.event for e in events])

    @staticmethod
    async def recover_identity(
        app_config: VestaAppConfig,
        username: str,
        password: str,
        *,
        options: Any = None,
        relays: list[str] | None = None,
        page_timeout: float = 10.0,
    ) -> VestaIdentity | None:
        """
        One call for "I lost every device": derive the backup keys from (app, ``username``, ``password``),
        connect to a relay with a throwaway identity, fetch the backup and return the player's real
        identity, or ``None`` if there is no matching backup (a wrong password is indistinguishable from an
        unknown username). The derivation takes about a second of CPU, so it runs in a worker thread.
        Raises :class:`RelaysExhaustedError` if no relay can be reached. ``relays`` defaults to the ones
        resolved from ``app_config``.
        """
        from vesta_client.backup import RelayBackup

        backup = await asyncio.to_thread(RelayBackup.derive, app_config.app_id, username, password, options)
        connection = VestaConnection(
            app_config=app_config,
            relays=relays,
            identity=VestaIdentity.generate(),
            channels=[],
            auto_reconnect=False,
        )
        await connection.connect()
        try:
            return await connection.restore_identity(backup, page_timeout=page_timeout)
        finally:
            await connection.disconnect()

    # Channel management (ACL)

    async def create_channel(
        self,
        channel_id: str,
        *,
        visibility: str = "private",
        members: list[str] | None = None,
        encrypted: bool = False,
    ) -> None:
        """
        Create a channel with explicit visibility and initial members.

        ``visibility`` is ``"public"``, ``"private"`` (only the caller and the listed
        members may read or publish) or ``"broadcast"`` (anyone may subscribe/fetch, only
        the caller and the listed members may publish). The caller is auto-subscribed.

        ``encrypted`` marks the channel end-to-end encrypted (requires ``"private"``): the
        relay then refuses any app payload that is not an encrypted envelope
        (``ENCRYPTION_REQUIRED``). Raises ``NotSupportedError`` when the connected relay does
        not advertise ``RelayFeatures.ENCRYPTED_CHANNELS``, because such a relay would
        silently ignore the flag and store plaintext.
        """
        if encrypted and not self.supports_feature(RelayFeatures.ENCRYPTED_CHANNELS):
            raise NotSupportedError(
                "The connected relay does not support encrypted channels "
                f"(missing '{RelayFeatures.ENCRYPTED_CHANNELS}' in WELCOME)."
            )
        message: dict[str, Any] = {
            "type": "CREATE_CHANNEL",
            "channelId": channel_id,
            "visibility": visibility,
            "initialMembers": list(members) if members else [],
        }
        if encrypted:
            message["encrypted"] = True
        await self._send(message)

    async def grant_access(
        self,
        channel_id: str,
        client_id: str,
        *,
        role: str = "member",
    ) -> None:
        """Grant access to a private or broadcast channel (caller must be admin).

        ``role`` is ``"member"``, ``"admin"`` or ``"reader"`` (reads a private channel, never publishes).
        """
        await self._send({
            "type": "GRANT_ACCESS",
            "channelId": channel_id,
            "clientId": client_id,
            "role": role,
        })

    async def revoke_access(self, channel_id: str, client_id: str) -> None:
        """Remove a client's access to a private or broadcast channel (caller must be admin).

        Idempotent; an admin cannot revoke itself. On an encrypted channel, rotate the channel
        key afterwards. Needs a relay that advertises ``RelayFeatures.ENCRYPTED_CHANNELS``.
        """
        await self._send({
            "type": "REVOKE_ACCESS",
            "channelId": channel_id,
            "clientId": client_id,
        })

    # Encrypted channels

    async def create_encrypted_channel(
        self,
        channel_id: str,
        *,
        members: list[str] | None = None,
        options: EncryptedChannelOptions | None = None,
    ) -> EncryptedChannel:
        """
        Create an end-to-end encrypted (private) channel with this identity as admin, wait for the
        relay to confirm it, generate the first epoch key and return the channel ready to publish.
        Add members with :meth:`grant_access`; they receive keys when they open the channel. Requires
        an identity and a relay that advertises ``RelayFeatures.ENCRYPTED_CHANNELS``.
        """
        identity = self._require_identity("create_encrypted_channel")
        base = options or EncryptedChannelOptions()
        admin_options = replace(base, is_admin=True)
        await self._await_control_ack(
            channel_id,
            lambda: self.create_channel(channel_id, visibility="private", members=members, encrypted=True),
            admin_options.create_timeout,
        )
        channel = EncryptedChannel(self, identity, channel_id, admin_options)
        try:
            await channel._create_initial_key()
            await channel._initialize()
        except Exception:
            channel.close()
            raise
        return channel

    async def open_encrypted_channel(self, channel_id: str, options: EncryptedChannelOptions) -> EncryptedChannel:
        """
        Open an existing encrypted channel. A member passes the admin public keys it trusts; it
        subscribes, publishes a key request if it holds no key yet, and starts decrypting once an admin
        answers (``await channel.wait_for_key()``). An admin re-opening its channel sets ``is_admin``
        and brings the same key store.
        """
        identity = self._require_identity("open_encrypted_channel")
        channel = EncryptedChannel(self, identity, channel_id, options)
        try:
            await channel._initialize()
        except Exception:
            channel.close()
            raise
        return channel

    async def _await_control_ack(self, channel_id: str, send: Callable[[], Awaitable[None]], timeout: float) -> None:
        """Send a control request and wait for the relay's nil-event-id ACK for ``channel_id``, or raise on
        an error that names it (or no channel)."""
        loop = asyncio.get_running_loop()
        done: asyncio.Future[None] = loop.create_future()

        def on_ack(ack: AckMessage) -> None:
            if ack.event_id == NIL_EVENT_ID and ack.channel_id == channel_id and not done.done():
                done.set_result(None)

        def on_error(error: ErrorMessage) -> None:
            if (error.channel_id is None or error.channel_id == channel_id) and not done.done():
                done.set_exception(RuntimeError(f"{error.code}: {error.message}"))

        unsubscribe = [self.add_listener("ack", on_ack), self.add_listener("error", on_error)]
        try:
            await send()
            await asyncio.wait_for(done, timeout)
        finally:
            for u in unsubscribe:
                u()

    async def register_app(self, app_id: str) -> None:
        """
        Register an app namespace. The first slug segment of every channel ID
        belongs to an app. When the server is configured with
        `Protocol:RequireAppRegistration=true`, the app must be registered
        before publishing or subscribing on any channel in its namespace.
        The connecting client becomes the owner.
        """
        msg: dict[str, Any] = {"type": "REGISTER_APP", "appId": app_id}
        own = self._app_claim()
        if own is not None and own["id"] == app_id:
            msg["fingerprint"] = own["fingerprint"]
        await self._send(msg)

    async def delete_channel(self, channel_id: str) -> None:
        """
        Soft-delete a channel. Requires the connection's public key to be in
        the server's ``Admin:BootstrapPublicKeys`` allow-list. Existing events
        are retained for a future hard-delete sweep; further PUBLISH /
        SUBSCRIBE / FETCH / CREATE_CHANNEL for that channel are rejected with
        ``CHANNEL_DELETED``. Idempotent: deleting an already-deleted channel
        succeeds.
        """
        await self._send({
            "type": "DELETE_CHANNEL",
            "channelId": channel_id,
        })

    # Device group convenience methods

    async def create_device_group(
        self,
        device_name: str | None = None,
    ) -> str:
        """
        Create a new device group with this connection's identity as the founder.
        Publishes a ``vesta.identity.announce`` event and returns the new ``group_id``.
        Requires ``identity`` to be set in the constructor.
        """
        from vesta_client.device_groups import build_announce, generate_group_id
        identity = self._require_identity("create_device_group")
        group_id = generate_group_id()
        await self.publish(build_announce(identity, group_id, device_name))
        return group_id

    async def link_device(
        self,
        group_id: str,
        target_public_key: bytes,
        reason: str | None = None,
    ) -> None:
        """
        Vouch for another device as a member of the group.
        Publishes a ``vesta.identity.link`` event signed by this connection's identity.
        Requires ``identity`` to be set in the constructor.
        """
        from vesta_client.device_groups import build_link
        identity = self._require_identity("link_device")
        await self.publish(build_link(identity, group_id, target_public_key, reason))

    async def join_device_group(
        self,
        group_id: str,
        device_name: str | None = None,
    ) -> None:
        """
        Announce this connection's identity as joining an existing group.
        Publishes a ``vesta.identity.announce`` event.
        Requires ``identity`` to be set in the constructor.
        """
        from vesta_client.device_groups import build_announce
        identity = self._require_identity("join_device_group")
        await self.publish(build_announce(identity, group_id, device_name))

    async def unlink_device(
        self,
        group_id: str,
        target_public_key: bytes,
        reason: str | None = None,
    ) -> None:
        """
        Remove a device from the group.
        Publishes a ``vesta.identity.unlink`` event signed by this connection's identity.
        Requires ``identity`` to be set in the constructor.
        """
        from vesta_client.device_groups import build_unlink
        identity = self._require_identity("unlink_device")
        await self.publish(build_unlink(identity, group_id, target_public_key, reason))

    async def get_device_group_members(
        self,
        group_id: str,
        timeout: float = 10.0,
    ):
        """
        Fetch the full history of the group's identity channel (every page, see :meth:`fetch_all`),
        replay it into a ``DeviceGroupProjection``, and return the current membership as a
        ``DeviceGroup``. ``timeout`` is the wait per page; a relay that does not answer raises ``TimeoutError``.

        This is a one-shot convenience method for occasional inspection and does not subscribe, so the
        result is a snapshot. For continuous tracking, subscribe to the channel directly and feed
        events into your own ``DeviceGroupProjection``.
        """
        from vesta_client.device_groups import DeviceGroupProjection, device_group_channel
        projection = DeviceGroupProjection(group_id)
        events = await self.fetch_all(device_group_channel(group_id), page_timeout=timeout)
        projection.apply_batch(events)
        return projection.state
    def _require_identity(self, method_name: str) -> VestaIdentity:
        if self._identity is None:
            raise RuntimeError(
                f"{method_name}() requires the VestaConnection to be constructed "
                "with an 'identity' argument."
            )
        return self._identity

    # Sequence tracking

    def update_sequence(self, channel_id: str, sequence: int) -> None:
        """Update the last known sequence for a channel."""
        self._last_sequences[channel_id] = sequence

    def _advance_sequence(self, channel_id: str, sequence: int) -> None:
        # Never backwards: volatile events have no sequence, and FETCH re-reads old ones.
        self._last_sequences[channel_id] = max(self._last_sequences.get(channel_id, 0), sequence)

    # Internals

    async def _send(self, msg: dict[str, Any]) -> None:
        if not self._ws or not self._is_connected:
            raise RuntimeError("Not connected")
        await self._send_mapped(msg)

    async def _receive_loop(self) -> None:
        try:
            async for raw in self._ws:  # type: ignore[union-attr]
                parsed = parse_server_message(json.loads(raw))
                if parsed is None:
                    continue
                msg = self._to_local_sequences(self._map_inbound(parsed))
                if isinstance(msg, AckMessage) and msg.private is not None:
                    self._sequences.note_visibility(msg.channel_id, msg.private)
                    if msg.private and msg.channel_id in self._held_channels:
                        self._held_channels.discard(msg.channel_id)
                        task: asyncio.Task = asyncio.create_task(self._flush_held())
                        self._background_tasks.add(task)
                        task.add_done_callback(self._background_tasks.discard)
                await self._save_timelines()
                if not await self._handle_copy_reply(msg):
                    self._dispatch(msg)
        except websockets.ConnectionClosed:
            pass
        except asyncio.CancelledError:
            return
        finally:
            if self._copy_task is not None:
                self._copy_task.cancel()
                self._copy_task = None
            self._is_connected = False
            if self._on_disconnected:
                self._on_disconnected("Connection closed")
            self._emit("disconnected", "Connection closed")
            if self.auto_reconnect and not self._disposed and not self._closing:
                self._schedule_reconnect()

    def _schedule_reconnect(self) -> None:
        if not self.auto_reconnect or self._disposed:
            return
        self._cancel_reconnect()
        self._reconnect_task = asyncio.create_task(self._reconnect())

    def _cancel_reconnect(self) -> None:
        task: asyncio.Task | None = self._reconnect_task
        self._reconnect_task = None
        if task is not None and not task.done() and task is not asyncio.current_task():
            task.cancel()

    async def _reconnect(self) -> None:
        self._reconnect_attempt += 1
        delay = min(
            self.initial_reconnect_delay * (2 ** (self._reconnect_attempt - 1)),
            self.max_reconnect_delay,
        )
        logger.info("Reconnecting in %.1fs (attempt %d)", delay, self._reconnect_attempt)
        await asyncio.sleep(delay)
        try:
            await self.connect()
        except Exception:
            self._schedule_reconnect()

    def _record_attempt_failure(self, relay: str, reason: str) -> None:
        self._last_attempts[relay] = reason
        self._consecutive_failures += 1
        count: int = len(self._relay_candidates)
        threshold: int = self.relay_exhaustion_passes * count
        if (
            self.auto_reconnect
            and not self._exhaustion_raised
            and self._consecutive_failures >= threshold
        ):
            self._exhaustion_raised = True
            info = RelaysExhaustedInfo(
                attempts=[
                    RelayAttempt(relay=url, reason=self._last_attempts[url])
                    for url in self._relay_candidates
                    if url in self._last_attempts
                ],
                passes=self._consecutive_failures // count,
            )
            if self._on_relays_exhausted:
                self._on_relays_exhausted(info)
            self._emit("relays_exhausted", info)
            task: asyncio.Task = asyncio.create_task(self._maybe_show_picker(info))
            self._background_tasks.add(task)
            task.add_done_callback(self._background_tasks.discard)

    async def _maybe_show_picker(self, info: RelaysExhaustedInfo) -> None:
        """Prompt the user (once per outage) to pick another relay, via the built-in picker."""
        if not _relay_picker_enabled or self._disposed or self._picker_shown:
            return
        directory: RelayDirectory | None = self._relay_directory
        if directory is None:
            return
        self._picker_shown = True
        try:
            factory = _relay_picker_factory
            if factory is None:
                from vesta_client.relay_picker import WebRelayPicker

                factory = lambda host, config: WebRelayPicker(host, config)  # noqa: E731
            if self._picker is None:
                self._picker = factory(self, directory.config)
            await self._picker.show(info)
        except Exception:
            # A picker failure must never disturb reconnecting.
            logger.debug("Relay picker failed", exc_info=True)

    async def _refresh_peer_cache(self, relay: str) -> None:
        # Best-effort: remember verified federation peers so recovery has hints if every relay dies.
        directory: RelayDirectory | None = self._relay_directory
        cache = directory.peer_cache if directory else None
        if directory is None or cache is None:
            return
        base: str | None = FederationClient.to_federation_base_url(relay)
        if base is None:
            return
        try:
            if self._federation is None:
                self._federation = FederationClient(directory.config)
            peers = await self._federation.list_all_relays(base)
            if peers:
                cache.save(peers)
        except Exception:
            logger.debug("Peer cache refresh failed", exc_info=True)

    def _dispatch(self, msg: ServerMessage) -> None:
        match msg:
            case EventMessage() as m:
                self._advance_sequence(m.channel_id, m.sequence)
                if self._local_store is not None:
                    asyncio.create_task(
                        self._local_store.store_event(
                            SequencedEvent(
                                event=m.event,
                                sequence=m.sequence,
                                received_at=m.received_at,
                            )
                        )
                    )
                self._maybe_apply_manifest_event(m.channel_id, m.event)
                if self._on_event:
                    self._on_event(m)
                self._emit("event", m)
            case EventsBatchMessage() as m:
                if m.events:
                    self._advance_sequence(m.channel_id, m.events[-1].sequence)
                    if self._local_store is not None:
                        asyncio.create_task(self._local_store.store_events(m.events))
                if (
                    self._relay_directory is not None
                    and m.channel_id == self._relay_directory.manifest_channel
                ):
                    for se in m.events:
                        self._maybe_apply_manifest_event(m.channel_id, se.event)
                if self._on_events_batch:
                    self._on_events_batch(m)
                self._emit("events_batch", m)
            case AckMessage() as m:
                if m.event_id == NIL_EVENT_ID:
                    # Control ACK (REGISTER_APP, CREATE_CHANNEL, GRANT_ACCESS, DELETE_CHANNEL): no event, no
                    # sequence. The internal register-first handshake consumes its own; the rest is the app's.
                    if self._registration is not None and not self._registration.done():
                        self._registration.set_result(None)
                    elif self._on_ack:
                        self._on_ack(m)
                    self._emit("ack", m)
                    return
                self._advance_sequence(m.channel_id, m.sequence)
                if self._local_store is not None:
                    asyncio.create_task(self._cache_event_on_ack(m))
                if self._on_ack:
                    self._on_ack(m)
                self._emit("ack", m)
            case ErrorMessage() as m:
                if self._registration is not None and not self._registration.done():
                    if m.code == "DUPLICATE_APP":
                        self._registration.set_result(None)
                    else:
                        self._registration.set_exception(RuntimeError(f"{m.code}: {m.message}"))
                    return
                if self._probation_fail is not None and m.code in NAMESPACE_ERROR_CODES:
                    self._probation_fail(f"{m.code}: {m.message}")
                if self._on_error:
                    self._on_error(m)
                self._emit("error", m)
                self._handle_possible_limit(m)

    def _handle_possible_limit(self, msg: ErrorMessage) -> None:
        classification = classify_error_code(msg.code)
        if classification.is_limit and self._on_limited:
            self._on_limited(
                VestaLimitNotice(
                    code=msg.code,
                    message=msg.message,
                    channel_id=msg.channel_id,
                    event_id=msg.event_id,
                    is_transient=classification.is_transient,
                )
            )
        if classification.is_held and self._local_store is not None:
            # Not lost: wait in the outbox until the channel is private here, or for a relay that hosts the app.
            for held in self._take_refused(msg):
                if held.volatile:
                    continue
                asyncio.create_task(self._local_store.enqueue_outbox(held))
                if msg.code == VestaErrorCodes.CHANNEL_NOT_PRIVATE:
                    self._held_channels.add(held.channel_id)
        if classification.is_event_fatal and msg.event_id and self._local_store is not None:
            self._pending_publishes.pop(msg.event_id, None)
            asyncio.create_task(self._local_store.mark_outbox_rejected(msg.event_id, msg.code))

    def _take_refused(self, msg: ErrorMessage) -> list[VestaEvent]:
        """
        The unconfirmed events an error is about. A relay that refuses the whole app names only the channel, or
        nothing. Taking one too many is harmless: relays ignore an event id they already have.
        """
        refused = [
            event
            for event in self._pending_publishes.values()
            if (event.id == msg.event_id if msg.event_id else msg.channel_id in (None, event.channel_id))
        ]
        for event in refused:
            del self._pending_publishes[event.id]
        return refused

    def _maybe_apply_manifest_event(self, channel_id: str, event: VestaEvent) -> None:
        directory = self._relay_directory
        if directory is None or channel_id != directory.manifest_channel:
            return
        if event.event_type != RELAY_MANIFEST_EVENT_TYPE:
            return

        try:
            manifest = RelayManifest.from_dict(event.payload)
        except (KeyError, TypeError):
            return

        if not directory.try_apply_manifest(manifest):
            return

        self.update_relay_candidates(directory.resolve_candidates())
        if self._on_manifest_applied:
            self._on_manifest_applied(manifest)

    async def _cache_event_on_ack(self, ack: AckMessage) -> None:
        if self._local_store is None:
            return
        evt = self._pending_publishes.pop(ack.event_id, None)
        if evt is not None:
            sequenced = SequencedEvent(
                event=evt,
                sequence=ack.sequence,
                received_at=datetime.now(timezone.utc).isoformat(),
            )
            await self._local_store.store_own_event(sequenced)
        await self._local_store.mark_outbox_confirmed(ack.event_id)

    async def _flush_outbox(self) -> None:
        if self._local_store is None or self._ws is None:
            return
        pending = await self._local_store.get_pending_outbox()
        for entry in pending:
            channel_id: str = entry.event.channel_id
            if self._sequences.is_private(channel_id) and not self._sequences.may_be_private_here(channel_id):
                # One notice per channel and connection, so the app learns that the channel must be re-created.
                if channel_id not in self._held_channels:
                    self._held_channels.add(channel_id)
                    self._raise_error(_not_private(channel_id))
                continue

            self._pending_publishes[entry.event.id] = entry.event
            try:
                await self._send_mapped(self._to_publish(entry.event))
                if entry.event.volatile:
                    # Relayed, never stored, never ACKed: there is nothing to wait for.
                    self._pending_publishes.pop(entry.event.id, None)
                    await self._local_store.mark_outbox_confirmed(entry.event.id)
                else:
                    await self._local_store.mark_outbox_sent(entry.event.id)
            except Exception:
                # Socket dropped mid-flush. Remaining entries stay in outbox
                # and will be retried on the next successful connect.
                self._pending_publishes.pop(entry.event.id, None)
                return
