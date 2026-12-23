"""
A private channel does not exist on the next relay, where the first publish would create it as public. Mirrors
tests/VestaClient.Tests/PrivateChannelMoveTests.cs.
"""

from __future__ import annotations

import asyncio
import unittest
from dataclasses import replace
from typing import Any
from unittest import mock

from test_relay_move import CHANNEL, ONE, TWO, FakeRelay, FakeSocket, make_event

from vesta_client import InMemoryClientEventStore, VestaConnection

HELD = "CHANNEL_NOT_PRIVATE"


class PrivateChannelMoveTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self) -> None:
        self.relays = {ONE: FakeRelay("e1"), TWO: FakeRelay("e2")}
        self.relays[ONE].private_channels = [CHANNEL]
        self.store = InMemoryClientEventStore()
        self.errors: list[str] = []

        async def connect(url: str, **_kwargs: Any) -> FakeSocket:
            return FakeSocket(self.relays[url])

        patcher = mock.patch("vesta_client.connection.websockets.connect", connect)
        patcher.start()
        self.addCleanup(patcher.stop)

    async def open(self, relay: str, store: InMemoryClientEventStore | None) -> VestaConnection:
        connection = VestaConnection(
            relay, "app", [CHANNEL], relays=[relay], local_store=store, auto_reconnect=False
        )
        connection.on_error(lambda e: self.errors.append(e.code))
        await connection.connect()
        await asyncio.sleep(0.05)
        self.addAsyncCleanup(connection.disconnect)
        return connection

    async def moved(self, store: InMemoryClientEventStore | None) -> VestaConnection:
        connection = await self.open(ONE, store)
        await connection.disconnect()
        connection.update_relay_candidates([TWO])
        await connection.connect()
        await asyncio.sleep(0.05)
        return connection

    async def test_events_are_held_after_a_move_and_sent_once_the_channel_is_private_there(self) -> None:
        connection = await self.moved(self.store)
        await connection.publish(make_event("held1"))
        await connection.publish(make_event("held2"))
        await asyncio.sleep(0.05)
        self.assertEqual((self.relays[TWO].ids, self.errors), ([], [HELD, HELD]))

        await connection.create_channel(CHANNEL)
        await asyncio.sleep(0.05)
        self.assertEqual(self.relays[TWO].ids, ["held1", "held2"])
        self.assertEqual(await self.store.get_pending_outbox(), [])

    async def test_events_queued_offline_are_held_with_one_notice_also_after_an_app_restart(self) -> None:
        first = await self.open(ONE, self.store)
        await first.disconnect()
        await first.publish(make_event("offline1"))
        await first.publish(make_event("offline2"))

        await self.open(TWO, self.store)
        self.assertEqual((self.relays[TWO].ids, self.errors), ([], [HELD]))
        self.assertEqual(len(await self.store.get_pending_outbox()), 2)

    async def test_a_relay_that_cannot_check_gets_nothing(self) -> None:
        self.relays[TWO].features = []
        connection = await self.moved(self.store)
        await connection.publish(make_event("confidential"))
        await connection.publish(replace(make_event("typing"), volatile=True))
        await asyncio.sleep(0.05)
        self.assertEqual((self.relays[TWO].ids, self.errors), ([], [HELD, HELD]))
        self.assertEqual([e.event.id for e in await self.store.get_pending_outbox()], ["confidential"])

        storeless = await self.moved(None)
        with self.assertRaisesRegex(RuntimeError, HELD):
            await storeless.publish(make_event("confidential"))

    async def test_allow_public_channel_sends_what_was_held_and_stops_holding(self) -> None:
        connection = await self.moved(self.store)
        await connection.publish(make_event("held"))
        await asyncio.sleep(0.05)
        await connection.allow_public_channel(CHANNEL)
        await connection.publish(make_event("open"))
        await asyncio.sleep(0.05)
        self.assertEqual(self.relays[TWO].ids, ["held", "open"])


if __name__ == "__main__":
    unittest.main()
