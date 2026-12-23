namespace Vesta;

/// <summary>
/// Gives every channel one continuous local numbering, whichever relays its events came from.
/// <para>
/// A relay's sequence only means something on that relay. Everything above the wire (the event store,
/// projections, snapshots, <c>fromSequence</c> arguments) uses local sequences; this class converts at
/// the wire and remembers which local range belongs to which relay epoch.
/// </para>
/// </summary>
internal sealed class SequenceTranslator
{
    private const string UrlPrefix = "url:";
    private const string Retired = "";

    private readonly object _gate = new();
    private readonly Dictionary<string, Channel> _channels = new(StringComparer.Ordinal);
    private readonly HashSet<string> _changed = new(StringComparer.Ordinal);

    // Empty between dialling and WELCOME, when no numbering is known: sequences then pass through as they are.
    private string _epoch = Retired;

    /// <summary>The numbering of the connected relay; pass it back so late work cannot touch another relay's.</summary>
    public string Epoch
    {
        get { lock (_gate) return _epoch; }
    }

    public void Load(IReadOnlyDictionary<string, IReadOnlyList<TimelineSegment>> timelines)
    {
        lock (_gate)
        {
            foreach ((string channelId, IReadOnlyList<TimelineSegment> segments) in timelines)
            {
                List<TimelineSegment> target = Get(channelId).Segments;
                target.Clear();
                target.AddRange(segments);
            }
        }
    }

    /// <summary>Segments changed since the last call, to be persisted before any event is stored.</summary>
    public IReadOnlyList<KeyValuePair<string, IReadOnlyList<TimelineSegment>>> TakeChanges()
    {
        lock (_gate)
        {
            if (_changed.Count == 0) return [];

            List<KeyValuePair<string, IReadOnlyList<TimelineSegment>>> changes = [];
            foreach (string channelId in _changed)
                changes.Add(new(channelId, _channels[channelId].Segments.ToArray()));
            _changed.Clear();
            return changes;
        }
    }

    /// <summary>Record local positions known from elsewhere (event store, app).</summary>
    public void Observe(IReadOnlyDictionary<string, long> localPositions)
    {
        lock (_gate)
        {
            foreach ((string channelId, long local) in localPositions)
            {
                Channel channel = Get(channelId);
                channel.High = Math.Max(channel.High, local);
            }
        }
    }

    /// <summary>
    /// Translate local positions for a HELLO to a relay whose epoch is not known yet: the position per known
    /// epoch, plus the plain <c>lastSequences</c> for relays that do not announce one.
    /// </summary>
    public (Dictionary<string, long> LastSequences, Dictionary<string, IReadOnlyDictionary<string, long>>? Positions)
        ForHello(Uri relay, IReadOnlyDictionary<string, long> localPositions)
    {
        lock (_gate)
        {
            _epoch = Retired;
            foreach (Channel channel in _channels.Values) channel.PrivateHere = null;
            Dictionary<string, long> lastSequences = [];
            Dictionary<string, Dictionary<string, long>> positions = [];
            foreach ((string channelId, long local) in localPositions)
            {
                List<TimelineSegment> segments = Get(channelId).Segments;
                lastSequences[channelId] = segments.Count == 0 ? local : PositionIn(segments, UrlEpoch(relay), local);

                foreach (string epoch in segments.Select(s => s.Epoch).Distinct())
                {
                    if (epoch == Retired || epoch.StartsWith(UrlPrefix, StringComparison.Ordinal)) continue;

                    long position = PositionIn(segments, epoch, local);
                    if (position == 0) continue;

                    if (!positions.TryGetValue(epoch, out Dictionary<string, long>? perChannel))
                        positions[epoch] = perChannel = [];
                    perChannel[channelId] = position;
                }
            }

            return (lastSequences, positions.Count == 0
                ? null
                : positions.ToDictionary(p => p.Key, p => (IReadOnlyDictionary<string, long>)p.Value));
        }
    }

    /// <summary>The relay said WELCOME: from here on, wire sequences are in its numbering.</summary>
    public void Enter(
        Uri relay,
        string? epoch,
        IEnumerable<string> channels,
        IReadOnlyDictionary<string, long>? latestSequences,
        IReadOnlyCollection<string>? privateChannels = null)
    {
        lock (_gate)
        {
            string urlEpoch = UrlEpoch(relay);
            _epoch = string.IsNullOrEmpty(epoch) ? urlEpoch : epoch;

            // The relay behind this URL was upgraded and now names its epoch: same numbering, better name.
            if (_epoch != urlEpoch)
            {
                foreach ((string channelId, Channel channel) in _channels)
                {
                    if (!channel.Segments.Any(s => s.Epoch == _epoch) && Rename(channel, urlEpoch, _epoch))
                        _changed.Add(channelId);
                }
            }

            foreach (string channelId in channels)
            {
                long? latest = latestSequences is not null && latestSequences.TryGetValue(channelId, out long value)
                    ? value
                    : null;
                Channel channel = Get(channelId);
                EnterChannel(channelId, channel, latest);

                if (latest is not null && privateChannels is not null)
                    NoteVisibility(channelId, privateChannels.Contains(channelId));
            }
        }
    }

    /// <summary>The connected relay said whether the channel is private there.</summary>
    /// <returns>True when the channel just became known as private on this relay.</returns>
    public bool NoteVisibility(string channelId, bool isPrivate)
    {
        lock (_gate)
        {
            Channel channel = Current(channelId);
            bool becamePrivate = isPrivate && channel.PrivateHere != true;
            channel.PrivateHere = isPrivate;
            UpdateSegments(channelId, channel, _epoch, s => s with { Private = s.Private == true || isPrivate });
            return becamePrivate;
        }
    }

    /// <summary>True when any relay has ever reported the channel as private.</summary>
    public bool IsPrivate(string channelId)
    {
        lock (_gate)
        {
            return _channels.TryGetValue(channelId, out Channel? channel) && channel.Segments.Any(s => s.Private == true);
        }
    }

    /// <summary>False only when the connected relay said the channel is not private there.</summary>
    public bool MayBePrivateHere(string channelId)
    {
        lock (_gate)
        {
            return !_channels.TryGetValue(channelId, out Channel? channel) || channel.PrivateHere != false;
        }
    }

    public void ForgetPrivate(string channelId)
    {
        lock (_gate)
        {
            Channel channel = Get(channelId);
            for (int i = 0; i < channel.Segments.Count; i++)
                channel.Segments[i] = channel.Segments[i] with { Private = false };
            _changed.Add(channelId);
        }
    }

    /// <summary>
    /// The local ranges (after, through] that came from other relays and have not been copied to this one.
    /// Stops at history that may be private when this relay's channel is not: a channel nobody created
    /// explicitly is public, so copying there would publish it to everyone.
    /// </summary>
    public IReadOnlyList<(long After, long Through)> CopyRanges(string channelId, string epoch)
    {
        lock (_gate)
        {
            Channel channel = Get(channelId);
            List<TimelineSegment> segments = channel.Segments;
            if (epoch == Retired || segments.Count == 0 || segments[^1].Epoch != epoch) return [];

            long copied = segments.Where(s => s.Epoch == epoch).Max(s => s.CopiedThrough);
            List<(long After, long Through)> ranges = [];
            for (int i = 0; i < segments.Count - 1; i++)
            {
                if (segments[i].Epoch == epoch) continue;

                (long After, long Through) range = (Math.Max(copied, segments[i].LocalStart), LocalEnd(segments, i));
                if (range.Through <= range.After) continue;
                if (channel.PrivateHere != true && segments[i].Private != false) break;
                ranges.Add(range);
            }
            return ranges;
        }
    }

    public void MarkCopied(string channelId, string epoch, long throughLocal)
    {
        lock (_gate)
        {
            UpdateSegments(channelId, Get(channelId), epoch, s => s with { CopiedThrough = Math.Max(s.CopiedThrough, throughLocal) });
        }
    }

    public long ToLocal(string channelId, long relaySequence)
    {
        // 0 = volatile event or control ACK: no position.
        if (relaySequence <= 0) return relaySequence;

        lock (_gate)
        {
            Channel channel = Current(channelId);
            long local = relaySequence;
            for (int i = channel.Segments.Count - 1; i >= 0; i--)
            {
                TimelineSegment segment = channel.Segments[i];
                if (segment.Epoch != _epoch || relaySequence <= segment.RelayStart) continue;
                local = relaySequence - segment.RelayStart + segment.LocalStart;
                break;
            }

            channel.High = Math.Max(channel.High, local);
            return local;
        }
    }

    /// <summary>The first sequence on the current relay that maps to <paramref name="local"/> or later.</summary>
    public long ToRelayFrom(string channelId, long local)
    {
        if (local <= 0) return local;

        lock (_gate)
        {
            List<TimelineSegment> segments = Current(channelId).Segments;
            for (int i = 0; i < segments.Count; i++)
            {
                TimelineSegment segment = segments[i];
                if (segment.Epoch == _epoch && local <= LocalEnd(segments, i))
                    return segment.RelayStart + Math.Max(1, local - segment.LocalStart);
            }
            return local;
        }
    }

    /// <summary>The last sequence on the current relay that maps to <paramref name="local"/> or earlier.</summary>
    public long ToRelayThrough(string channelId, long local)
    {
        lock (_gate)
        {
            List<TimelineSegment> segments = Current(channelId).Segments;
            return _epoch == Retired ? local : PositionIn(segments, _epoch, local);
        }
    }

    private Channel Current(string channelId)
    {
        Channel channel = Get(channelId);
        if (_epoch != Retired && channel.Entered != _epoch) EnterChannel(channelId, channel, latest: null);
        return channel;
    }

    private void EnterChannel(string channelId, Channel channel, long? latest)
    {
        List<TimelineSegment> segments = channel.Segments;
        TimelineSegment[] before = segments.ToArray();
        channel.Entered = _epoch;

        // A visit that brought nothing leaves no trace, so flapping between relays does not grow the list.
        bool wasPrivate = segments.Any(s => s.Private == true);
        while (segments.Count > 0 && segments[^1].Epoch != _epoch && segments[^1].LocalStart >= channel.High)
            segments.RemoveAt(segments.Count - 1);

        // Except that the channel is private, which a zero-length segment keeps.
        if (wasPrivate && !segments.Any(s => s.Private == true))
            segments.Insert(0, new TimelineSegment(Retired, 0, 0, Private: true));

        // Positions saved before epochs existed (or by a store that does not keep timelines) are taken to be
        // this relay's own, unless the check below proves otherwise.
        if (segments.Count == 0) segments.Add(new TimelineSegment(_epoch, 0, 0));

        long position = PositionIn(segments, _epoch, channel.High);
        if (position > latest)
        {
            // Same name, but the relay has never numbered this far: its database was wiped or rolled back.
            Rename(channel, _epoch, Retired);
            position = 0;
        }

        if (segments[^1].Epoch != _epoch)
            segments.Add(new TimelineSegment(_epoch, position, channel.High));

        if (!segments.SequenceEqual(before)) _changed.Add(channelId);
    }

    private static long PositionIn(List<TimelineSegment> segments, string epoch, long local)
    {
        long position = 0;
        for (int i = 0; i < segments.Count && segments[i].LocalStart <= local; i++)
        {
            TimelineSegment segment = segments[i];
            if (segment.Epoch == epoch)
                position = segment.RelayStart + Math.Min(local, LocalEnd(segments, i)) - segment.LocalStart;
        }
        return position;
    }

    private static long LocalEnd(List<TimelineSegment> segments, int index)
        => index + 1 < segments.Count ? segments[index + 1].LocalStart : long.MaxValue;

    private void UpdateSegments(string channelId, Channel channel, string epoch, Func<TimelineSegment, TimelineSegment> update)
    {
        for (int i = 0; i < channel.Segments.Count; i++)
        {
            if (channel.Segments[i].Epoch != epoch) continue;

            TimelineSegment updated = update(channel.Segments[i]);
            if (updated == channel.Segments[i]) continue;
            channel.Segments[i] = updated;
            _changed.Add(channelId);
        }
    }

    private static bool Rename(Channel channel, string from, string to)
    {
        bool changed = false;
        for (int i = 0; i < channel.Segments.Count; i++)
        {
            if (channel.Segments[i].Epoch != from) continue;
            channel.Segments[i] = channel.Segments[i] with { Epoch = to };
            changed = true;
        }
        return changed;
    }

    private Channel Get(string channelId)
    {
        if (!_channels.TryGetValue(channelId, out Channel? channel))
            _channels[channelId] = channel = new Channel();
        return channel;
    }

    private static string UrlEpoch(Uri relay) => UrlPrefix + relay.AbsoluteUri;

    private sealed class Channel
    {
        public List<TimelineSegment> Segments { get; } = [];
        public long High { get; set; }
        public string? Entered { get; set; }

        /// <summary>What the connected relay says now; null when it has not said.</summary>
        public bool? PrivateHere { get; set; }
    }
}
