"""
Protocol and SDK versions in the handshake, and messages this SDK does not know. Mirrors
tests/VestaClient.Tests/VersionHandshakeTests.cs.
"""

from __future__ import annotations

import asyncio
import json
import unittest
from typing import Any
from unittest import mock

import websockets
from welcome import WELCOME

import vesta_client
from vesta_client import RelaysExhaustedError, VestaConnection
from vesta_client.types import PROTOCOL_VERSION

READY = {**WELCOME, "serverId": "s", "channels": []}
UNKNOWN = {"type": "FROM_THE_FUTURE", "x": 1}


class ScriptedSocket:
    """Delivers the given messages, then stays silent."""

    def __init__(self, *messages: dict[str, Any]) -> None:
        self.sent: list[dict[str, Any]] = []
        self._inbox: asyncio.Queue[str | None] = asyncio.Queue()
        for message in messages:
            self._inbox.put_nowait(json.dumps(message))

    async def send(self, data: str) -> None:
        self.sent.append(json.loads(data))

    async def recv(self) -> str:
        item = await self._inbox.get()
        if item is None:
            raise websockets.ConnectionClosedOK(None, None)
        return item

    def __aiter__(self) -> "ScriptedSocket":
        return self

    __anext__ = recv

    async def close(self, code: int = 1000, reason: str = "") -> None:
        await self._inbox.put(None)


class VersionTests(unittest.IsolatedAsyncioTestCase):
    async def connect(self, socket: ScriptedSocket) -> tuple[VestaConnection, list[str]]:
        async def dial(_url: str, **_kwargs: Any) -> ScriptedSocket:
            return socket

        patcher = mock.patch("vesta_client.connection.websockets.connect", dial)
        patcher.start()
        self.addCleanup(patcher.stop)
        connection = VestaConnection("ws://test", "c", [], auto_reconnect=False)
        errors: list[str] = []
        connection.on_error(lambda e: errors.append(e.code))
        await connection.connect()
        self.addAsyncCleanup(connection.disconnect)
        return connection, errors

    async def test_hello_announces_the_protocol_version_and_the_client_software(self) -> None:
        socket = ScriptedSocket(READY)
        await self.connect(socket)
        self.assertEqual(socket.sent[0]["protocolVersion"], PROTOCOL_VERSION)
        self.assertEqual(socket.sent[0]["client"], f"vesta-py/{vesta_client.__version__}")

    async def test_a_relay_with_another_protocol_version_is_given_up_on_with_the_reason(self) -> None:
        unversioned = {k: v for k, v in READY.items() if k != "protocolVersion"}
        for welcome, advice in (
            (unversioned, "Upgrade the relay."),
            ({**READY, "protocolVersion": 99}, "Upgrade the client."),
        ):
            with self.subTest(advice=advice), self.assertRaises(RelaysExhaustedError) as caught:
                await self.connect(ScriptedSocket(welcome))
            reason = caught.exception.info.attempts[0].reason
            self.assertRegex(reason, f"^PROTOCOL_VERSION_MISMATCH: .* {advice}$")

    async def test_messages_of_an_unknown_type_are_skipped_before_and_after_welcome(self) -> None:
        last = {"type": "ERROR", "code": "LAST", "message": "m"}
        connection, errors = await self.connect(ScriptedSocket(UNKNOWN, READY, UNKNOWN, last))
        await asyncio.sleep(0.05)
        self.assertEqual(errors, ["LAST"])
        self.assertTrue(connection._is_connected)


if __name__ == "__main__":
    unittest.main()
