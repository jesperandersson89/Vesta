"""
A client only joins relays that host its app, and nothing written meanwhile is lost. Mirrors
tests/VestaClient.Tests/AppClaimMoveTests.cs.
"""

from __future__ import annotations

import asyncio
import json
import unittest
from typing import Any
from unittest import mock

from test_relay_move import CHANNEL, ONE, TWO, FakeRelay, FakeSocket, make_event

from vesta_client import InMemoryClientEventStore, RelayDirectory, VestaAppConfig, VestaConnection, VestaIdentity

OWNER = VestaIdentity.from_private_key(bytes(32))
FINGERPRINT = "ocY-ai3Vs0FkgrL_yxRv8q"  # the vector every SDK checks


class RecordingSocket(FakeSocket):
    def __init__(self, relay: FakeRelay, sent: list[dict[str, Any]], refusal: str | None) -> None:
        super().__init__(relay)
        self._sent = sent
        self._refusal = refusal

    async def send(self, data: str) -> None:
        msg = json.loads(data)
        self._sent.append(msg)
        if msg["type"] == "HELLO" and self._refusal:
            self._reply(type="ERROR", code=self._refusal, message="not here")
            await self.close()
        elif msg["type"] != "PUBLISH" or msg["event"]["id"] != "unanswered":
            await super().send(data)


class AppClaimTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self) -> None:
        self.relays = {ONE: FakeRelay("e1"), TWO: FakeRelay("e2")}
        self.refusals: dict[str, str] = {}
        self.sent: list[dict[str, Any]] = []
        self.store = InMemoryClientEventStore()

        async def connect(url: str, **_kwargs: Any) -> FakeSocket:
            return RecordingSocket(self.relays[url], self.sent, self.refusals.get(url))

        patcher = mock.patch("vesta_client.connection.websockets.connect", connect)
        patcher.start()
        self.addCleanup(patcher.stop)

    async def open(self, relays: list[str], **config: Any) -> VestaConnection:
        connection = VestaConnection(
            relays[0],
            "app",
            [CHANNEL],
            relays=relays,
            local_store=self.store,
            auto_reconnect=False,
            relay_directory=RelayDirectory(VestaAppConfig("todo", OWNER.public_key_b64, relays, **config)),
        )
        await connection.connect()
        self.addAsyncCleanup(connection.disconnect)
        return connection

    async def test_hello_and_register_app_name_the_app_by_its_fingerprint(self) -> None:
        for config, fingerprint in (({}, FINGERPRINT), ({"fingerprint": "of-the-old-key"}, "of-the-old-key")):
            self.sent.clear()
            connection = await self.open([ONE], **config)
            await connection.register_app("todo")
            await connection.register_app("another-app")

            self.assertEqual(self.sent[0]["app"], {"id": "todo", "fingerprint": fingerprint})
            registrations = [m for m in self.sent if m["type"] == "REGISTER_APP"]
            self.assertEqual(
                [(m["appId"], m.get("fingerprint")) for m in registrations],
                [("todo", fingerprint), ("another-app", None)],
            )

    async def test_a_relay_with_a_namesake_is_skipped_and_offline_events_reach_the_right_one(self) -> None:
        self.refusals[ONE] = "APP_MISMATCH"
        await self.store.enqueue_outbox(make_event("offline"))
        await self.open([ONE, TWO])
        await asyncio.sleep(0.05)
        self.assertEqual((self.relays[ONE].ids, self.relays[TWO].ids), ([], ["offline"]))

    async def test_a_refusal_that_names_only_the_channel_puts_its_unconfirmed_events_back(self) -> None:
        connection = await self.open([ONE])
        await connection.publish(make_event("confirmed"))
        await asyncio.sleep(0.05)
        await connection.publish(make_event("unanswered"))
        connection._ws._reply(type="ERROR", code="UNKNOWN_APP", message="gone", channelId=CHANNEL)
        await asyncio.sleep(0.05)

        self.assertEqual([entry.event.id for entry in await self.store.get_pending_outbox()], ["unanswered"])


if __name__ == "__main__":
    unittest.main()
