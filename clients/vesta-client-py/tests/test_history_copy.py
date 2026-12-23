"""
Clients bringing their own events along to another relay (``VestaAppConfig.history_copy``). Mirrors
tests/VestaClient.Tests/HistoryCopyTests.cs.
"""

from __future__ import annotations

import asyncio
import os
import sqlite3
import tempfile
import unittest
from collections.abc import Callable
from dataclasses import replace
from typing import Any
from unittest import mock

from test_relay_move import CHANNEL, ONE, TWO, FakeRelay, FakeSocket, make_event

from vesta_client import (
    InMemoryClientEventStore,
    InMemoryRelayOverrideStore,
    RelayDirectory,
    SequencedEvent,
    SqliteClientEventStore,
    VestaAppConfig,
    VestaConnection,
)


class HistoryCopyTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self) -> None:
        self.relays = {ONE: FakeRelay("e1"), TWO: FakeRelay("e2")}

        async def connect(url: str, **_kwargs: Any) -> FakeSocket:
            return FakeSocket(self.relays[url])

        for target, value in {
            "websockets.connect": connect,
            "_HISTORY_COPY_INTERVAL": 0,
            "_COPY_RETRY_DELAY": 0.001,
        }.items():
            patcher = mock.patch(f"vesta_client.connection.{target}", value)
            patcher.start()
            self.addCleanup(patcher.stop)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database = os.path.join(directory.name, "client.db")

    def open(self, **config: Any) -> VestaConnection:
        self.store = SqliteClientEventStore(self.database)
        self.addCleanup(self.store.close)
        app = VestaAppConfig("move", "unused", [], **{"history_copy": "own_events", **config})
        connection = VestaConnection(
            ONE,
            "app",
            [CHANNEL],
            relays=[ONE, TWO],
            local_store=self.store,
            auto_reconnect=False,
            relay_directory=RelayDirectory(app, InMemoryRelayOverrideStore()),
        )
        self.seen: list[str] = []
        connection.on_ack(lambda m: self.seen.append(m.event_id))
        connection.on_error(lambda m: self.seen.append(m.code))
        connection.on_event(lambda m: self.seen.append(m.event.id))
        connection.on_events_batch(lambda m: self.seen.extend(e.event.id for e in m.events))
        return connection

    async def until(self, condition: Callable[[], bool]) -> None:
        for _ in range(300):
            if condition():
                return
            await asyncio.sleep(0.01)
        self.fail("condition not met in time")

    async def publish(self, connection: VestaConnection, *events: Any) -> None:
        for event in events:
            await connection.publish(event)
            await self.until(lambda: event.id in self.seen)
        await asyncio.sleep(0.05)

    async def move(self, connection: VestaConnection, relay: str) -> None:
        await connection.disconnect()
        connection.update_relay_candidates([relay])
        await connection.connect()
        await asyncio.sleep(0.15)

    async def test_own_events_are_copied_once_and_silently(self) -> None:
        self.relays[ONE].append(make_event("theirs").to_dict() | {"clientId": "someone-else"})
        connection = self.open()
        await connection.connect()
        await self.publish(connection, make_event("mine1"), make_event("mine2"))
        self.seen.clear()

        await self.move(connection, TWO)
        self.assertEqual(self.relays[TWO].ids, ["mine1", "mine2"])
        await self.move(connection, ONE)
        await self.move(connection, TWO)

        self.assertEqual(self.relays[TWO].ids, ["mine1", "mine2"])
        self.assertEqual(self.relays[ONE].ids, ["theirs", "mine1", "mine2"])
        self.assertEqual(self.seen, [])
        stored = [e.event.id for e in await self.store.get_events(CHANNEL, 0)]
        self.assertEqual(stored, ["theirs", "mine1", "mine2"])
        await connection.disconnect()

    async def test_nothing_is_copied_unless_both_the_app_and_the_relay_allow_it(self) -> None:
        for mode, features in (("off", ["history-copy"]), ("own_events", [])):
            with self.subTest(mode=mode):
                self.relays = {ONE: FakeRelay("e1"), TWO: FakeRelay("e2")}
                self.relays[TWO].features = features
                self.database += mode
                connection = self.open(history_copy=mode)
                await connection.connect()
                await self.publish(connection, make_event("mine"))
                await self.move(connection, TWO)
                self.assertEqual(self.relays[TWO].ids, [])
                await connection.disconnect()

    async def test_expiring_replaced_and_filtered_events_stay_behind(self) -> None:
        connection = self.open(history_copy_filter=lambda e: e.id != "secret")
        await connection.connect()
        await self.publish(
            connection,
            replace(make_event("status1"), event_type="status", replace=True),
            make_event("secret"),
            replace(make_event("status2"), event_type="status", replace=True),
            replace(make_event("typing"), metadata={"ttlSeconds": 60}),
            make_event("kept"),
        )
        await self.move(connection, TWO)
        self.assertEqual(self.relays[TWO].ids, ["status2", "kept"])
        self.assertNotIn("replace", self.relays[TWO].log[0]["event"])
        await connection.disconnect()

    async def test_private_history_waits_until_the_channel_is_private_there_too(self) -> None:
        self.relays[ONE].private_channels = [CHANNEL]
        connection = self.open()
        await connection.connect()
        await self.publish(connection, make_event("confidential"))
        await self.move(connection, TWO)
        self.assertEqual(self.relays[TWO].ids, [])

        self.relays[TWO].private_channels = [CHANNEL]
        await self.move(connection, TWO)
        self.assertEqual(self.relays[TWO].ids, ["confidential"])
        await connection.disconnect()

    async def test_retries_a_rate_limit_skips_an_oversized_event_and_resumes_after_a_full_stop(self) -> None:
        limited = iter(["RATE_LIMITED", "RATE_LIMITED"])

        def refuse(event: dict[str, Any]) -> str | None:
            if event["id"] == "big":
                return "QUOTA_EXCEEDED"
            return next(limited, None) if event["id"] == "b" else None

        self.relays[TWO].refuse = refuse
        connection = self.open()
        await connection.connect()
        await self.publish(connection, *(make_event(i) for i in ("a", "big", "b", "c", "d")))
        self.seen.clear()
        await self.move(connection, TWO)
        self.assertEqual(self.relays[TWO].ids, ["a", "b", "c", "d"])

        self.relays[ONE] = full = FakeRelay("e3")
        full.refuse = lambda e: None if e["id"] == "a" else "QUOTA_EXCEEDED"
        await self.move(connection, ONE)
        self.assertEqual(full.ids, ["a"])
        self.assertEqual(self.seen, [])
        await connection.disconnect()

        full.refuse = lambda _event: None
        restarted = self.open()
        await restarted.connect()
        await self.until(lambda: len(full.ids) == 5)
        self.assertEqual(full.ids, ["a", "big", "b", "c", "d"])
        await restarted.disconnect()


class StoreTests(unittest.IsolatedAsyncioTestCase):
    async def test_an_event_it_already_had_still_moves_the_position(self) -> None:
        for store in (InMemoryClientEventStore(), SqliteClientEventStore()):
            with self.subTest(store=type(store).__name__):
                await store.store_event(SequencedEvent(make_event("a"), 1, "t"))
                await store.store_events([SequencedEvent(make_event("a"), 7, "t")])
                self.assertEqual([e.sequence for e in await store.get_events(CHANNEL, 0)], [1])
                self.assertEqual(await store.get_latest_sequence(CHANNEL), 7)
                self.assertEqual(await store.get_channel_positions(), {CHANNEL: 7})

    async def test_a_database_from_before_these_columns_keeps_its_events_and_position(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "old.db")
            old = SqliteClientEventStore(path)
            await old.store_event(SequencedEvent(make_event("a"), 4, "t"))
            old.close()
            raw = sqlite3.connect(path)
            raw.executescript(
                "DROP INDEX idx_events_own; ALTER TABLE events DROP COLUMN own; DROP TABLE positions;"
                "ALTER TABLE outbox DROP COLUMN volatile_flag; DROP TABLE timelines;"
            )
            raw.close()

            store = SqliteClientEventStore(path)
            self.assertEqual(await store.get_latest_sequence(CHANNEL), 4)
            self.assertEqual(await store.get_own_events(CHANNEL, 0, 100), [])
            await store.store_own_event(SequencedEvent(make_event("b"), 5, "t"))
            self.assertEqual([e.event.id for e in await store.get_own_events(CHANNEL, 0, 100)], ["b"])
            store.close()


if __name__ == "__main__":
    unittest.main()
