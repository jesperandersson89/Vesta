"""The WELCOME fields every relay sends, for tests that script one."""

from vesta_client.types import PROTOCOL_VERSION

WELCOME = {
    "type": "WELCOME",
    "protocolVersion": PROTOCOL_VERSION,
    "features": [],
    "epoch": "scripted",
    "latestSequences": {},
    "privateChannels": [],
}
