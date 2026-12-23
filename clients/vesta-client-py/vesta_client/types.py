"""Vesta protocol type definitions."""

from dataclasses import dataclass
from typing import Any


@dataclass
class VestaEvent:
    """A client-authored immutable event."""

    id: str
    channel_id: str
    timestamp: str
    client_id: str
    event_type: str
    payload: Any
    parent_id: str | None = None
    signature: str | None = None
    replace: bool = False
    metadata: dict[str, Any] | None = None
    volatile: bool | None = None

    def to_dict(self) -> dict[str, Any]:
        d: dict[str, Any] = {
            "id": self.id,
            "channelId": self.channel_id,
            "timestamp": self.timestamp,
            "clientId": self.client_id,
            "eventType": self.event_type,
            "payload": self.payload,
        }
        if self.parent_id is not None:
            d["parentId"] = self.parent_id
        if self.signature is not None:
            d["signature"] = self.signature
        if self.replace:
            d["replace"] = True
        if self.metadata is not None:
            d["metadata"] = self.metadata
        if self.volatile is not None:
            d["volatile"] = self.volatile
        return d

    @staticmethod
    def from_dict(data: dict[str, Any]) -> "VestaEvent":
        return VestaEvent(
            id=data["id"],
            channel_id=data["channelId"],
            timestamp=data["timestamp"],
            client_id=data["clientId"],
            event_type=data["eventType"],
            payload=data.get("payload"),
            parent_id=data.get("parentId"),
            signature=data.get("signature"),
            replace=data.get("replace", False),
            metadata=data.get("metadata"),
            volatile=data.get("volatile"),
        )


@dataclass
class SequencedEvent:
    """A VestaEvent with server-assigned sequence metadata."""

    event: VestaEvent
    sequence: int
    received_at: str

    @staticmethod
    def from_dict(data: dict[str, Any]) -> "SequencedEvent":
        return SequencedEvent(
            event=VestaEvent.from_dict(data["event"]),
            sequence=data["sequence"],
            received_at=data["receivedAt"],
        )


# Server messages


# The wire protocol version. A relay and a client only talk to each other when it is equal; it is raised only
# for changes the other side cannot ignore.
PROTOCOL_VERSION = 1

PROTOCOL_VERSION_MISMATCH = "PROTOCOL_VERSION_MISMATCH"


def describe_version_mismatch(relay: int, client: int) -> str:
    """Explain a mismatch and say which side has to be upgraded. Version 0 means none was sent."""
    return (
        f"The relay speaks protocol version {relay} and the client version {client}. "
        f"Upgrade the {'relay' if relay < client else 'client'}."
    )


@dataclass
class ChallengeMessage:
    """Nonce the client must sign (and return as PROVE) before WELCOME."""

    nonce: str


@dataclass
class WelcomeMessage:
    server_id: str
    channels: list[str]
    # 0 when the relay sent none. No other field is worth reading when it is not PROTOCOL_VERSION.
    protocol_version: int
    # Optional relay capabilities (see ``RelayFeatures``).
    features: list[str]
    # Identifies the sequence numbering of this relay's database.
    epoch: str
    # The last sequence assigned in each channel subscribed by the HELLO.
    latest_sequences: dict[str, int]
    # Which of ``channels`` are private here.
    private_channels: list[str]


class RelayFeatures:
    """Names of optional relay capabilities advertised in ``WelcomeMessage.features``."""

    # The relay understands ``encrypted`` on CREATE_CHANNEL, enforces the encrypted envelope on
    # encrypted channels and supports REVOKE_ACCESS. Never create an encrypted channel on a relay
    # that does not advertise this: it would ignore the flag and store plaintext.
    ENCRYPTED_CHANNELS = "encrypted-channels"

    # The operator accepts clients re-publishing their own older events after a move from another relay.
    HISTORY_COPY = "history-copy"


@dataclass
class EventMessage:
    channel_id: str
    event: VestaEvent
    sequence: int
    received_at: str


@dataclass
class EventsBatchMessage:
    channel_id: str
    events: list[SequencedEvent]


@dataclass
class AckMessage:
    channel_id: str
    event_id: str
    sequence: int
    # Whether the channel is private here; sent for CREATE_CHANNEL and the first publish WELCOME did not cover.
    private: bool | None = None


@dataclass
class ErrorMessage:
    code: str
    message: str
    # Set by the relay when the error correlates to a specific event (e.g. publish
    # rejections such as QUOTA_EXCEEDED / RATE_LIMITED) so the client can react precisely.
    event_id: str | None = None
    channel_id: str | None = None


ServerMessage = (
    ChallengeMessage | WelcomeMessage | EventMessage | EventsBatchMessage | AckMessage | ErrorMessage
)


def parse_server_message(data: dict[str, Any]) -> ServerMessage | None:
    """Parse a raw JSON dict into a typed server message, or None for a type this SDK does not know."""
    msg_type = data.get("type")
    match msg_type:
        case "CHALLENGE":
            return ChallengeMessage(nonce=data["nonce"])
        case "WELCOME":
            return WelcomeMessage(
                server_id=data["serverId"],
                channels=data["channels"],
                protocol_version=data.get("protocolVersion", 0),
                features=list(data.get("features", [])),
                epoch=data.get("epoch", ""),
                latest_sequences=dict(data.get("latestSequences", {})),
                private_channels=list(data.get("privateChannels", [])),
            )
        case "EVENT":
            return EventMessage(
                channel_id=data["channelId"],
                event=VestaEvent.from_dict(data["event"]),
                sequence=data["sequence"],
                received_at=data["receivedAt"],
            )
        case "EVENTS_BATCH":
            return EventsBatchMessage(
                channel_id=data["channelId"],
                events=[SequencedEvent.from_dict(se) for se in data.get("events", [])],
            )
        case "ACK":
            return AckMessage(
                channel_id=data["channelId"],
                event_id=data["eventId"],
                sequence=data["sequence"],
                private=data.get("private"),
            )
        case "ERROR":
            return ErrorMessage(
                code=data["code"],
                message=data["message"],
                event_id=data.get("eventId"),
                channel_id=data.get("channelId"),
            )
        case _:
            return None
