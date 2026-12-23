"""
Clients moving between relays that each number their channels from 1. Mirrors
tests/VestaClient.Tests/RelayMoveTests.cs and SequenceTranslatorTests.cs.
"""

from __future__ import annotations

import asyncio
import json
import os
import tempfile
import unittest
from collections.abc import Callable
from typing import Any
from unittest import mock

import websockets

from vesta_client import SqliteClientEventStore, TimelineSegment, VestaConnection, VestaEvent
from vesta_client.sequence_translator import SequenceTranslator

CHANNEL = "move/log"
ONE = "ws://one"
TWO = "ws://two"


def make_event(name: str) -> VestaEvent:
    return VestaEvent(
        id=name,
        channel_id=CHANNEL,
        timestamp="2026-01-01T00:00:00Z",
        client_id="app",
        event_type="test.evt",
        payload={},
    )


class FakeRelay:
    """Numbers and catches up like the real relay (ProtocolHandler.CompleteHelloAsync)."""

    def __init__(self, epoch: str) -> None:
        self.epoch = epoch
        self.log: list[dict[str, Any]] = []
        self.features: list[str] = ["history-copy", "private-publish"]
        self.private_channels: list[str] = []
        self.refuse: Callable[[dict[str, Any]], str | None] = lambda _event: None

    @property
    def ids(self) -> list[str]:
        return [e["event"]["id"] for e in self.log]

    def append(self, event: dict[str, Any]) -> int:
        self.log.append({"event": event, "sequence": len(self.log) + 1, "receivedAt": "2026-01-01T00:00:00Z"})
        return len(self.log)

    def append_many(self, prefix: str, count: int) -> None:
        for i in range(1, count + 1):
            self.append(make_event(f"{prefix}{i}").to_dict())


class FakeSocket:
    def __init__(self, relay: FakeRelay) -> None:
        self._relay = relay
        self._inbox: asyncio.Queue[str | None] = asyncio.Queue()

    async def send(self, data: str) -> None:
        msg = json.loads(data)
        log = self._relay.log
        if msg["type"] == "HELLO":
            self._reply(
                type="WELCOME",
                serverId="fake",
                channels=msg["channels"],
                epoch=self._relay.epoch,
                features=self._relay.features,
                privateChannels=self._relay.private_channels,
                latestSequences={CHANNEL: len(log)},
            )
            known = msg.get("positions", {}).get(self._relay.epoch, {})
            seen = known.get(CHANNEL, msg["lastSequences"][CHANNEL])
            missed = log[0 if seen > len(log) else seen :]
            if missed:
                self._reply(type="EVENTS_BATCH", channelId=CHANNEL, events=missed)
        elif msg["type"] == "CREATE_CHANNEL":
            self._relay.private_channels = [CHANNEL]
            nil = "00000000-0000-0000-0000-000000000000"
            self._reply(type="ACK", channelId=CHANNEL, eventId=nil, sequence=0, private=True)
        elif msg["type"] == "PUBLISH":
            private = CHANNEL in self._relay.private_channels
            unsafe = msg.get("private") and not private and "private-publish" in self._relay.features
            code = "CHANNEL_NOT_PRIVATE" if unsafe else self._relay.refuse(msg["event"])
            if code:
                self._reply(
                    type="ERROR", code=code, message=code, eventId=msg["event"]["id"], channelId=CHANNEL
                )
                return
            sequence = self._relay.append(msg["event"])
            self._reply(
                type="ACK", channelId=CHANNEL, eventId=msg["event"]["id"], sequence=sequence, private=private
            )

    def _reply(self, **msg: Any) -> None:
        self._inbox.put_nowait(json.dumps(msg))

    async def recv(self) -> str:
        item = await self._inbox.get()
        if item is None:
            raise websockets.ConnectionClosedOK(None, None)
        return item

    def __aiter__(self) -> "FakeSocket":
        return self

    __anext__ = recv

    async def close(self, code: int = 1000, reason: str = "") -> None:
        await self._inbox.put(None)


class RelayMoveTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self) -> None:
        self.relays = {ONE: FakeRelay("e1"), TWO: FakeRelay("e2")}

        async def connect(url: str, **_kwargs: Any) -> FakeSocket:
            return FakeSocket(self.relays[url])

        patcher = mock.patch("vesta_client.connection.websockets.connect", connect)
        patcher.start()
        self.addCleanup(patcher.stop)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database = os.path.join(directory.name, "client.db")

    def open(self, relay: str) -> tuple[VestaConnection, SqliteClientEventStore, list[str]]:
        store = SqliteClientEventStore(self.database)
        self.addCleanup(store.close)
        connection = VestaConnection(
            relay, "app", [CHANNEL], relays=[relay], local_store=store, auto_reconnect=False
        )
        received: list[str] = []
        connection.on_event(lambda m: received.append(m.event.id))
        connection.on_events_batch(lambda m: received.extend(e.event.id for e in m.events))
        return connection, store, received

    async def wait_stored(self, store: SqliteClientEventStore, count: int) -> list[str]:
        for _ in range(200):
            ids = [e.event.id for e in await store.get_events(CHANNEL, 0, 1000)]
            if len(ids) >= count:
                break
            await asyncio.sleep(0.01)
        self.assertEqual(len(ids), count)
        return ids

    async def move(self, connection: VestaConnection, relay: str) -> None:
        await connection.disconnect()
        connection.update_relay_candidates([relay])
        await connection.connect()

    async def test_moving_to_an_empty_relay_and_back_delivers_and_stores_every_event_once(self) -> None:
        self.relays[ONE].append_many("old", 100)
        connection, store, received = self.open(ONE)
        await connection.connect()
        await self.wait_stored(store, 100)

        self.relays[TWO].append_many("new", 5)
        received.clear()
        await self.move(connection, TWO)
        await self.wait_stored(store, 105)
        self.assertEqual(received, ["new1", "new2", "new3", "new4", "new5"])
        await connection.publish(make_event("mine"))
        await self.wait_stored(store, 106)

        self.relays[ONE].append_many("missed", 2)
        received.clear()
        await self.move(connection, ONE)
        ids = await self.wait_stored(store, 108)
        self.assertEqual(received, ["missed1", "missed2"])
        self.assertEqual(ids[-4:], ["new5", "mine", "missed1", "missed2"])
        await connection.disconnect()

    async def test_an_app_restart_keeps_the_position_of_each_relay(self) -> None:
        self.relays[ONE].append_many("old", 10)
        self.relays[TWO].append_many("new", 5)
        connection, store, _ = self.open(TWO)
        await connection.connect()
        await self.wait_stored(store, 5)
        await self.move(connection, ONE)
        await self.wait_stored(store, 15)
        await connection.disconnect()

        self.relays[TWO].append_many("missed", 8)
        connection, store, received = self.open(TWO)
        connection.update_sequence(CHANNEL, await store.get_latest_sequence(CHANNEL))
        await connection.connect()
        await self.wait_stored(store, 23)
        self.assertEqual(received, [f"missed{i}" for i in range(1, 9)])
        await connection.disconnect()


HOME = "wss://home.example/ws"
AWAY = "wss://away.example/ws"


class SequenceTranslatorTests(unittest.TestCase):
    def seen(self, relay: str, epoch: str | None, sequence: int) -> SequenceTranslator:
        translator = SequenceTranslator()
        translator.enter(relay, epoch, [CHANNEL])
        translator.to_local(CHANNEL, sequence)
        return translator

    def test_a_rolled_back_relay_with_the_same_epoch_is_numbered_after_the_old_events(self) -> None:
        translator = self.seen(HOME, "e1", 100)
        translator.enter(HOME, "e1", [CHANNEL], {CHANNEL: 80})

        self.assertEqual(translator.to_local(CHANNEL, 1), 101)
        self.assertEqual(translator.to_local(CHANNEL, 81), 181)
        self.assertEqual(translator.for_hello(HOME, {CHANNEL: 181})[1], {"e1": {CHANNEL: 81}})

    def test_relays_without_an_epoch_are_told_apart_by_url_and_keep_the_position_once_upgraded(self) -> None:
        translator = self.seen(HOME, None, 100)
        translator.enter(AWAY, None, [CHANNEL])
        self.assertEqual(translator.to_local(CHANNEL, 1), 101)
        self.assertEqual(translator.for_hello(AWAY, {CHANNEL: 101}), ({CHANNEL: 1}, {}))
        self.assertEqual(translator.for_hello(HOME, {CHANNEL: 101}), ({CHANNEL: 100}, {}))

        translator.enter(HOME, "e1", [CHANNEL], {CHANNEL: 103})
        self.assertEqual(translator.to_relay_from(CHANNEL, 102), 101)
        self.assertEqual(translator.for_hello(AWAY, {CHANNEL: 101})[1], {"e1": {CHANNEL: 100}})

    def test_flapping_between_relays_without_new_events_does_not_grow_the_timeline(self) -> None:
        translator = self.seen(HOME, "e1", 100)
        for _ in range(5):
            translator.enter(AWAY, "e2", [CHANNEL], {CHANNEL: 0})
            translator.enter(HOME, "e1", [CHANNEL], {CHANNEL: 100})
        self.assertEqual(translator.take_changes(), [(CHANNEL, [TimelineSegment("e1", 0, 0)])])

    def test_a_range_spanning_several_visits_covers_every_visit_to_the_current_relay(self) -> None:
        translator = self.seen(HOME, "e1", 10)
        translator.enter(AWAY, "e2", [CHANNEL], {CHANNEL: 0})
        translator.to_local(CHANNEL, 5)
        translator.enter(HOME, "e1", [CHANNEL], {CHANNEL: 12})

        self.assertEqual(translator.to_local(CHANNEL, 11), 16)
        self.assertEqual(translator.to_local(CHANNEL, 4), 4)
        self.assertEqual(translator.to_relay_from(CHANNEL, 4), 4)
        self.assertEqual(translator.to_relay_from(CHANNEL, 12), 11)
        self.assertEqual(translator.to_relay_from(CHANNEL, 17), 12)
        self.assertEqual(translator.to_relay_through(CHANNEL, 13), 10)


if __name__ == "__main__":
    unittest.main()
