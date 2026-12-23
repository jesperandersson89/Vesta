"""
One continuous local numbering per channel, whichever relays its events came from.

A relay's sequence only means something on that relay. Everything above the wire (event store,
projections, snapshots, ``from_sequence`` arguments) uses local sequences; :class:`SequenceTranslator`
converts at the wire and remembers which local range belongs to which relay epoch.
"""

from __future__ import annotations

import math
from collections.abc import Callable, Iterable, Mapping
from dataclasses import dataclass, field, replace

_RETIRED = ""


@dataclass(frozen=True)
class TimelineSegment:
    """
    One stretch of a channel's local history that was read from a single relay numbering: relay sequence
    ``relay_start + n`` is local sequence ``local_start + n`` (n >= 1), up to where the next segment begins.
    A channel that has only ever lived on one relay has a single segment starting at 0/0, so both numbers
    are equal.

    ``epoch`` is the relay epoch, ``url:<relay>`` for a relay that does not announce one, or ``""`` for a
    numbering that no longer exists. ``private`` says whether the channel was private on that relay (None when
    the relay did not say; once true it stays true). Older history up to local sequence ``copied_through`` has been copied to it.
    """

    epoch: str
    relay_start: int
    local_start: int
    private: bool | None = None
    copied_through: int = 0


@dataclass
class _Channel:
    segments: list[TimelineSegment] = field(default_factory=list)
    high: int = 0
    entered: str | None = None
    # What the connected relay says now; None when it has not said.
    private_here: bool | None = None

    def rename(self, old: str, new: str) -> bool:
        before = self.segments
        self.segments = [replace(s, epoch=new) if s.epoch == old else s for s in before]
        return self.segments != before


class SequenceTranslator:
    """Converts between relay sequences and local sequences for every channel of a connection."""

    def __init__(self) -> None:
        self._channels: dict[str, _Channel] = {}
        self._changed: dict[str, None] = {}
        # Empty between dialling and WELCOME, when no numbering is known: sequences then pass through.
        self._epoch: str = _RETIRED

    @property
    def epoch(self) -> str:
        """The numbering of the connected relay; pass it back so late work cannot touch another relay's."""
        return self._epoch

    def load(self, timelines: Mapping[str, Iterable[TimelineSegment]]) -> None:
        for channel_id, segments in timelines.items():
            self._get(channel_id).segments = list(segments)

    def take_changes(self) -> list[tuple[str, list[TimelineSegment]]]:
        """Segments changed since the last call, to be persisted before any event is stored."""
        changes = [(channel_id, list(self._get(channel_id).segments)) for channel_id in self._changed]
        self._changed.clear()
        return changes

    def observe(self, local_positions: Mapping[str, int]) -> None:
        """Record local positions known from elsewhere (event store, app)."""
        for channel_id, local in local_positions.items():
            channel = self._get(channel_id)
            channel.high = max(channel.high, local)

    def for_hello(
        self, relay: str, local_positions: Mapping[str, int]
    ) -> tuple[dict[str, int], dict[str, dict[str, int]]]:
        """
        Translate local positions for a HELLO to a relay whose epoch is not known yet. Returns the plain
        ``lastSequences`` for relays that do not announce an epoch, and the position per known epoch.
        """
        self._epoch = _RETIRED
        for channel in self._channels.values():
            channel.private_here = None
        last_sequences: dict[str, int] = {}
        positions: dict[str, dict[str, int]] = {}
        for channel_id, local in local_positions.items():
            segments = self._get(channel_id).segments
            last_sequences[channel_id] = (
                _position_in(segments, _url_epoch(relay), local) if segments else local
            )
            for epoch in {s.epoch for s in segments}:
                if epoch == _RETIRED or epoch.startswith("url:"):
                    continue
                position = _position_in(segments, epoch, local)
                if position > 0:
                    positions.setdefault(epoch, {})[channel_id] = position
        return last_sequences, positions

    def enter(
        self,
        relay: str,
        epoch: str | None,
        channels: Iterable[str],
        latest_sequences: Mapping[str, int] | None = None,
        private_channels: Iterable[str] | None = None,
    ) -> None:
        """The relay said WELCOME: from here on, wire sequences are in its numbering."""
        self._epoch = epoch or _url_epoch(relay)

        # The relay behind this URL was upgraded and now names its epoch: same numbering, better name.
        if epoch:
            for channel_id, channel in self._channels.items():
                if any(s.epoch == epoch for s in channel.segments):
                    continue
                if channel.rename(_url_epoch(relay), epoch):
                    self._changed[channel_id] = None

        private = None if private_channels is None else set(private_channels)
        for channel_id in channels:
            latest = (latest_sequences or {}).get(channel_id)
            self._enter_channel(channel_id, self._get(channel_id), latest)
            if latest is not None and private is not None:
                self.note_visibility(channel_id, channel_id in private)

    def note_visibility(self, channel_id: str, is_private: bool) -> None:
        """The connected relay said whether the channel is private there."""
        self._current(channel_id).private_here = is_private
        self._update(channel_id, self._epoch, lambda s: replace(s, private=bool(s.private) or is_private))

    def is_private(self, channel_id: str) -> bool:
        """True when any relay has ever reported the channel as private."""
        return any(s.private for s in self._get(channel_id).segments)

    def may_be_private_here(self, channel_id: str) -> bool:
        """False only when the connected relay said the channel is not private there."""
        return self._get(channel_id).private_here is not False

    def forget_private(self, channel_id: str) -> None:
        channel = self._get(channel_id)
        channel.segments = [replace(s, private=False) for s in channel.segments]
        self._changed[channel_id] = None

    def copy_ranges(self, channel_id: str, epoch: str) -> list[tuple[int, int]]:
        """
        The local ranges ``(after, through]`` that came from other relays and have not been copied to this
        one. Stops at history that may be private when this relay's channel is not: a channel nobody created
        explicitly is public, so copying there would publish it to everyone.
        """
        segments = self._get(channel_id).segments
        if epoch == _RETIRED or not segments or segments[-1].epoch != epoch:
            return []
        copied = max(s.copied_through for s in segments if s.epoch == epoch)
        ranges: list[tuple[int, int]] = []
        for index, segment in enumerate(segments[:-1]):
            if segment.epoch == epoch:
                continue
            after, through = max(copied, segment.local_start), segments[index + 1].local_start
            if through <= after:
                continue
            if self._get(channel_id).private_here is not True and segment.private is not False:
                break
            ranges.append((after, through))
        return ranges

    def mark_copied(self, channel_id: str, epoch: str, through_local: int) -> None:
        self._update(
            channel_id, epoch, lambda s: replace(s, copied_through=max(s.copied_through, through_local))
        )

    def _update(
        self, channel_id: str, epoch: str, change: Callable[[TimelineSegment], TimelineSegment]
    ) -> None:
        channel = self._get(channel_id)
        updated = [change(s) if s.epoch == epoch else s for s in channel.segments]
        if updated != channel.segments:
            channel.segments = updated
            self._changed[channel_id] = None

    def to_local(self, channel_id: str, relay_sequence: int) -> int:
        # 0 = volatile event or control ACK: no position.
        if relay_sequence <= 0:
            return relay_sequence

        channel = self._current(channel_id)
        local = relay_sequence
        for segment in reversed(channel.segments):
            if segment.epoch == self._epoch and relay_sequence > segment.relay_start:
                local = relay_sequence - segment.relay_start + segment.local_start
                break
        channel.high = max(channel.high, local)
        return local

    def to_relay_from(self, channel_id: str, local: int) -> int:
        """The first sequence on the current relay that maps to ``local`` or later."""
        if local <= 0:
            return local
        segments = self._current(channel_id).segments
        for index, segment in enumerate(segments):
            if segment.epoch == self._epoch and local <= _local_end(segments, index):
                return segment.relay_start + max(1, local - segment.local_start)
        return local

    def to_relay_through(self, channel_id: str, local: int) -> int:
        """The last sequence on the current relay that maps to ``local`` or earlier."""
        segments = self._current(channel_id).segments
        return local if self._epoch == _RETIRED else _position_in(segments, self._epoch, local)

    def _current(self, channel_id: str) -> _Channel:
        channel = self._get(channel_id)
        if self._epoch != _RETIRED and channel.entered != self._epoch:
            self._enter_channel(channel_id, channel, None)
        return channel

    def _enter_channel(self, channel_id: str, channel: _Channel, latest: int | None) -> None:
        before = list(channel.segments)
        channel.entered = self._epoch

        was_private = any(s.private for s in channel.segments)

        # A visit that brought nothing leaves no trace, so flapping between relays does not grow the list.
        while (
            channel.segments
            and channel.segments[-1].epoch != self._epoch
            and channel.segments[-1].local_start >= channel.high
        ):
            channel.segments.pop()

        # Except that the channel is private, which a zero-length segment keeps.
        if was_private and not any(s.private for s in channel.segments):
            channel.segments.insert(0, TimelineSegment(_RETIRED, 0, 0, private=True))

        # Positions saved before epochs existed (or by a store that does not keep timelines) are taken to
        # be this relay's own, unless the check below proves otherwise.
        if not channel.segments:
            channel.segments.append(TimelineSegment(self._epoch, 0, 0))

        position = _position_in(channel.segments, self._epoch, channel.high)
        if latest is not None and position > latest:
            # Same name, but the relay has never numbered this far: its database was wiped or rolled back.
            channel.rename(self._epoch, _RETIRED)
            position = 0

        if channel.segments[-1].epoch != self._epoch:
            channel.segments.append(TimelineSegment(self._epoch, position, channel.high))

        if channel.segments != before:
            self._changed[channel_id] = None

    def _get(self, channel_id: str) -> _Channel:
        return self._channels.setdefault(channel_id, _Channel())


def _url_epoch(relay: str) -> str:
    return f"url:{relay}"


def _local_end(segments: list[TimelineSegment], index: int) -> float:
    return segments[index + 1].local_start if index + 1 < len(segments) else math.inf


def _position_in(segments: list[TimelineSegment], epoch: str, local: int) -> int:
    position = 0
    for index, segment in enumerate(segments):
        if segment.epoch == epoch and segment.local_start <= local:
            end = int(min(local, _local_end(segments, index)))
            position = segment.relay_start + end - segment.local_start
    return position
