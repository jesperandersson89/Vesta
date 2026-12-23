using System.Text.Json;
using Microsoft.Data.Sqlite;

namespace Vesta;

/// <summary>
/// SQLite implementation of <see cref="IClientEventStore"/>.
/// Stores received events locally for offline access and manages the outbox
/// for events created while disconnected.
/// </summary>
public sealed class SqliteClientEventStore : IClientEventStore, IDisposable
{
    // The receive loop, the app and the history copy all use this one connection, which is not thread-safe.
    private readonly Lock _gate = new();
    private readonly SqliteConnection _connection;

    /// <summary>
    /// Create a new SQLite client event store.
    /// </summary>
    /// <param name="connectionString">SQLite connection string (e.g. "Data Source=vesta.db")</param>
    public SqliteClientEventStore(string connectionString)
    {
        _connection = new SqliteConnection(connectionString);
        _connection.Open();
        InitializeSchema();
    }

    /// <summary>
    /// Create an in-memory SQLite client event store (for testing).
    /// </summary>
    public static SqliteClientEventStore CreateInMemory()
    {
        return new SqliteClientEventStore("Data Source=:memory:");
    }

    public Task StoreEventAsync(SequencedEvent sequencedEvent, CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = """
            INSERT OR IGNORE INTO events (id, channel_id, sequence, timestamp, client_id, event_type, payload, parent_id, signature, received_at)
            VALUES ($id, $channel_id, $sequence, $timestamp, $client_id, $event_type, $payload, $parent_id, $signature, $received_at)
            """;

        AddEventParameters(cmd, sequencedEvent);
        cmd.ExecuteNonQuery();
        RecordPosition(sequencedEvent.Event.ChannelId, sequencedEvent.Sequence, transaction: null);
        return Task.CompletedTask;
    }

    public Task StoreOwnEventAsync(SequencedEvent sequencedEvent, CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        VestaEvent evt = sequencedEvent.Event;
        StoreEventAsync(sequencedEvent, cancellationToken);

        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = """
            UPDATE events SET own = 0
            WHERE $replace AND channel_id = $channel_id AND client_id = $client_id AND event_type = $event_type;
            UPDATE events SET own = 1 WHERE id = $id AND NOT $expires;
            """;
        cmd.Parameters.AddWithValue("$replace", evt.Replace);
        cmd.Parameters.AddWithValue("$channel_id", evt.ChannelId);
        cmd.Parameters.AddWithValue("$client_id", evt.ClientId);
        cmd.Parameters.AddWithValue("$event_type", evt.EventType);
        cmd.Parameters.AddWithValue("$id", evt.Id.ToString());
        cmd.Parameters.AddWithValue("$expires", VestaEventMetadata.TryGetTtlSeconds(evt, out _));
        cmd.ExecuteNonQuery();
        return Task.CompletedTask;
    }

    public Task<IReadOnlyList<SequencedEvent>> GetOwnEventsAsync(
        string channelId,
        long afterSequence,
        long throughSequence,
        int limit = 100,
        CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = """
            SELECT id, channel_id, sequence, timestamp, client_id, event_type, payload, parent_id, signature, received_at
            FROM events
            WHERE channel_id = $channel_id AND own = 1 AND sequence > $after AND sequence <= $through
            ORDER BY sequence ASC
            LIMIT $limit
            """;
        cmd.Parameters.AddWithValue("$channel_id", channelId);
        cmd.Parameters.AddWithValue("$after", afterSequence);
        cmd.Parameters.AddWithValue("$through", throughSequence);
        cmd.Parameters.AddWithValue("$limit", limit);

        List<SequencedEvent> results = [];
        using SqliteDataReader reader = cmd.ExecuteReader();
        while (reader.Read())
        {
            results.Add(ReadSequencedEvent(reader));
        }

        return Task.FromResult<IReadOnlyList<SequencedEvent>>(results);
    }

    private void RecordPosition(string channelId, long sequence, SqliteTransaction? transaction)
    {
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.Transaction = transaction;
        cmd.CommandText = """
            INSERT INTO positions (channel_id, sequence) VALUES ($channel_id, $sequence)
            ON CONFLICT (channel_id) DO UPDATE SET sequence = MAX(sequence, excluded.sequence)
            """;
        cmd.Parameters.AddWithValue("$channel_id", channelId);
        cmd.Parameters.AddWithValue("$sequence", sequence);
        cmd.ExecuteNonQuery();
    }

    public Task StoreEventsAsync(IEnumerable<SequencedEvent> events, CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteTransaction transaction = _connection.BeginTransaction();

        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.Transaction = transaction;
        cmd.CommandText = """
            INSERT OR IGNORE INTO events (id, channel_id, sequence, timestamp, client_id, event_type, payload, parent_id, signature, received_at)
            VALUES ($id, $channel_id, $sequence, $timestamp, $client_id, $event_type, $payload, $parent_id, $signature, $received_at)
            """;

        // Create parameters once
        SqliteParameter pId = cmd.Parameters.Add("$id", SqliteType.Text);
        SqliteParameter pChannelId = cmd.Parameters.Add("$channel_id", SqliteType.Text);
        SqliteParameter pSequence = cmd.Parameters.Add("$sequence", SqliteType.Integer);
        SqliteParameter pTimestamp = cmd.Parameters.Add("$timestamp", SqliteType.Text);
        SqliteParameter pClientId = cmd.Parameters.Add("$client_id", SqliteType.Text);
        SqliteParameter pEventType = cmd.Parameters.Add("$event_type", SqliteType.Text);
        SqliteParameter pPayload = cmd.Parameters.Add("$payload", SqliteType.Text);
        SqliteParameter pParentId = cmd.Parameters.Add("$parent_id", SqliteType.Text);
        SqliteParameter pSignature = cmd.Parameters.Add("$signature", SqliteType.Text);
        SqliteParameter pReceivedAt = cmd.Parameters.Add("$received_at", SqliteType.Text);

        cmd.Prepare();

        Dictionary<string, long> latest = [];
        foreach (SequencedEvent sequencedEvent in events)
        {
            VestaEvent evt = sequencedEvent.Event;
            latest[evt.ChannelId] = Math.Max(latest.GetValueOrDefault(evt.ChannelId), sequencedEvent.Sequence);
            pId.Value = evt.Id.ToString();
            pChannelId.Value = evt.ChannelId;
            pSequence.Value = sequencedEvent.Sequence;
            pTimestamp.Value = evt.Timestamp.ToString("O");
            pClientId.Value = evt.ClientId;
            pEventType.Value = evt.EventType;
            pPayload.Value = evt.Payload.GetRawText();
            pParentId.Value = evt.ParentId.HasValue ? evt.ParentId.Value.ToString() : (object)DBNull.Value;
            pSignature.Value = (object?)evt.Signature ?? DBNull.Value;
            pReceivedAt.Value = sequencedEvent.ReceivedAt.ToString("O");

            cmd.ExecuteNonQuery();
        }

        foreach ((string channelId, long sequence) in latest)
        {
            RecordPosition(channelId, sequence, transaction);
        }

        transaction.Commit();
        return Task.CompletedTask;
    }

    public Task<IReadOnlyList<SequencedEvent>> GetEventsAsync(
        string channelId,
        long fromSequence,
        int limit = 100,
        CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = """
            SELECT id, channel_id, sequence, timestamp, client_id, event_type, payload, parent_id, signature, received_at
            FROM events
            WHERE channel_id = $channel_id AND sequence >= $from_sequence
            ORDER BY sequence ASC
            LIMIT $limit
            """;
        cmd.Parameters.AddWithValue("$channel_id", channelId);
        cmd.Parameters.AddWithValue("$from_sequence", fromSequence);
        cmd.Parameters.AddWithValue("$limit", limit);

        List<SequencedEvent> results = [];
        using SqliteDataReader reader = cmd.ExecuteReader();
        while (reader.Read())
        {
            results.Add(ReadSequencedEvent(reader));
        }

        return Task.FromResult<IReadOnlyList<SequencedEvent>>(results);
    }

    public Task<long> GetLatestSequenceAsync(string channelId, CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = "SELECT COALESCE(MAX(sequence), 0) FROM positions WHERE channel_id = $channel_id";
        cmd.Parameters.AddWithValue("$channel_id", channelId);

        object? result = cmd.ExecuteScalar();
        long sequence = result is long seq ? seq : 0L;
        return Task.FromResult(sequence);
    }

    public Task EnqueueOutboxAsync(VestaEvent evt, CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = """
            INSERT OR IGNORE INTO outbox (id, channel_id, timestamp, client_id, event_type, payload, parent_id, signature, created_at, status, hints)
            VALUES ($id, $channel_id, $timestamp, $client_id, $event_type, $payload, $parent_id, $signature, $created_at, 'pending', $hints)
            """;
        cmd.Parameters.AddWithValue("$id", evt.Id.ToString());
        cmd.Parameters.AddWithValue("$channel_id", evt.ChannelId);
        cmd.Parameters.AddWithValue("$timestamp", evt.Timestamp.ToString("O"));
        cmd.Parameters.AddWithValue("$client_id", evt.ClientId);
        cmd.Parameters.AddWithValue("$event_type", evt.EventType);
        cmd.Parameters.AddWithValue("$payload", evt.Payload.GetRawText());
        cmd.Parameters.AddWithValue("$parent_id", evt.ParentId.HasValue ? evt.ParentId.Value.ToString() : (object)DBNull.Value);
        cmd.Parameters.AddWithValue("$signature", (object?)evt.Signature ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$created_at", DateTimeOffset.UtcNow.ToString("O"));
        cmd.Parameters.AddWithValue("$hints", JsonSerializer.Serialize(new TransportHints(evt.Volatile, evt.Replace, evt.Metadata)));

        cmd.ExecuteNonQuery();
        return Task.CompletedTask;
    }

    public Task<IReadOnlyList<OutboxEntry>> GetPendingOutboxAsync(CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        // Returns both 'pending' (never sent) AND 'sent' (sent but not yet confirmed
        // — e.g. crash or disconnect between SEND and ACK). The server-side AppendAsync
        // is idempotent on event id, so re-flushing a 'sent' entry on reconnect is safe.
        cmd.CommandText = """
            SELECT id, channel_id, timestamp, client_id, event_type, payload, parent_id, signature, created_at, status, hints
            FROM outbox
            WHERE status IN ('pending', 'sent')
            ORDER BY created_at ASC
            """;

        List<OutboxEntry> results = [];
        using SqliteDataReader reader = cmd.ExecuteReader();
        while (reader.Read())
        {
            results.Add(ReadOutboxEntry(reader));
        }

        return Task.FromResult<IReadOnlyList<OutboxEntry>>(results);
    }

    public Task MarkOutboxSentAsync(Guid eventId, CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = "UPDATE outbox SET status = 'sent' WHERE id = $id";
        cmd.Parameters.AddWithValue("$id", eventId.ToString());
        cmd.ExecuteNonQuery();
        return Task.CompletedTask;
    }

    public Task MarkOutboxConfirmedAsync(Guid eventId, CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = "DELETE FROM outbox WHERE id = $id";
        cmd.Parameters.AddWithValue("$id", eventId.ToString());
        cmd.ExecuteNonQuery();
        return Task.CompletedTask;
    }

    public Task MarkOutboxRejectedAsync(Guid eventId, string code, CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        // Keep the row (dead-letter) but flip it out of the retry set. 'rejected' is excluded
        // from GetPendingOutboxAsync, so a doomed event is never re-sent on reconnect.
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = "UPDATE outbox SET status = 'rejected' WHERE id = $id";
        cmd.Parameters.AddWithValue("$id", eventId.ToString());
        cmd.ExecuteNonQuery();
        return Task.CompletedTask;
    }

    public Task<IReadOnlyDictionary<string, long>> GetChannelPositionsAsync(CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = "SELECT channel_id, sequence FROM positions";

        Dictionary<string, long> positions = [];
        using SqliteDataReader reader = cmd.ExecuteReader();
        while (reader.Read())
        {
            string channelId = reader.GetString(0);
            long sequence = reader.GetInt64(1);
            positions[channelId] = sequence;
        }

        return Task.FromResult<IReadOnlyDictionary<string, long>>(positions);
    }

    public Task<IReadOnlyDictionary<string, IReadOnlyList<TimelineSegment>>> GetTimelinesAsync(CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = "SELECT channel_id, segments FROM timelines";

        Dictionary<string, IReadOnlyList<TimelineSegment>> timelines = [];
        using SqliteDataReader reader = cmd.ExecuteReader();
        while (reader.Read())
        {
            timelines[reader.GetString(0)] = JsonSerializer.Deserialize<List<TimelineSegment>>(reader.GetString(1)) ?? [];
        }

        return Task.FromResult<IReadOnlyDictionary<string, IReadOnlyList<TimelineSegment>>>(timelines);
    }

    public Task SaveTimelineAsync(string channelId, IReadOnlyList<TimelineSegment> segments, CancellationToken cancellationToken = default)
    {
        using Lock.Scope scope = _gate.EnterScope();
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = "INSERT OR REPLACE INTO timelines (channel_id, segments) VALUES ($channel_id, $segments)";
        cmd.Parameters.AddWithValue("$channel_id", channelId);
        cmd.Parameters.AddWithValue("$segments", JsonSerializer.Serialize(segments));
        cmd.ExecuteNonQuery();
        return Task.CompletedTask;
    }

    public void Dispose()
    {
        _connection.Dispose();
    }

    private void InitializeSchema()
    {
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = """
            CREATE TABLE IF NOT EXISTS events (
                id              TEXT PRIMARY KEY,
                channel_id      TEXT NOT NULL,
                sequence        INTEGER NOT NULL,
                timestamp       TEXT NOT NULL,
                client_id       TEXT NOT NULL,
                event_type      TEXT NOT NULL,
                payload         TEXT NOT NULL,
                parent_id       TEXT,
                signature       TEXT,
                received_at     TEXT NOT NULL,
                UNIQUE(channel_id, sequence)
            );

            CREATE INDEX IF NOT EXISTS idx_events_channel_seq ON events(channel_id, sequence);

            CREATE TABLE IF NOT EXISTS outbox (
                id              TEXT PRIMARY KEY,
                channel_id      TEXT NOT NULL,
                timestamp       TEXT NOT NULL,
                client_id       TEXT NOT NULL,
                event_type      TEXT NOT NULL,
                payload         TEXT NOT NULL,
                parent_id       TEXT,
                signature       TEXT,
                created_at      TEXT NOT NULL,
                status          TEXT NOT NULL DEFAULT 'pending'
            );

            CREATE INDEX IF NOT EXISTS idx_outbox_status ON outbox(status, created_at);

            CREATE TABLE IF NOT EXISTS timelines (
                channel_id      TEXT PRIMARY KEY,
                segments        TEXT NOT NULL
            );
            """;
        cmd.ExecuteNonQuery();

        AddColumnIfMissing("events", "own", "INTEGER NOT NULL DEFAULT 0");
        AddColumnIfMissing("outbox", "hints", "TEXT");

        cmd.CommandText = """
            CREATE INDEX IF NOT EXISTS idx_events_own ON events(channel_id, sequence) WHERE own = 1;

            CREATE TABLE IF NOT EXISTS positions (
                channel_id      TEXT PRIMARY KEY,
                sequence        INTEGER NOT NULL
            );

            INSERT OR IGNORE INTO positions (channel_id, sequence)
            SELECT channel_id, MAX(sequence) FROM events GROUP BY channel_id;
            """;
        cmd.ExecuteNonQuery();
    }

    private void AddColumnIfMissing(string table, string column, string definition)
    {
        using SqliteCommand cmd = _connection.CreateCommand();
        cmd.CommandText = $"SELECT COUNT(*) FROM pragma_table_info('{table}') WHERE name = '{column}'";
        if ((long)cmd.ExecuteScalar()! > 0) return;

        cmd.CommandText = $"ALTER TABLE {table} ADD COLUMN {column} {definition}";
        cmd.ExecuteNonQuery();
    }

    private static void AddEventParameters(SqliteCommand cmd, SequencedEvent sequencedEvent)
    {
        VestaEvent evt = sequencedEvent.Event;
        cmd.Parameters.AddWithValue("$id", evt.Id.ToString());
        cmd.Parameters.AddWithValue("$channel_id", evt.ChannelId);
        cmd.Parameters.AddWithValue("$sequence", sequencedEvent.Sequence);
        cmd.Parameters.AddWithValue("$timestamp", evt.Timestamp.ToString("O"));
        cmd.Parameters.AddWithValue("$client_id", evt.ClientId);
        cmd.Parameters.AddWithValue("$event_type", evt.EventType);
        cmd.Parameters.AddWithValue("$payload", evt.Payload.GetRawText());
        cmd.Parameters.AddWithValue("$parent_id", evt.ParentId.HasValue ? evt.ParentId.Value.ToString() : (object)DBNull.Value);
        cmd.Parameters.AddWithValue("$signature", (object?)evt.Signature ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$received_at", sequencedEvent.ReceivedAt.ToString("O"));
    }

    private static SequencedEvent ReadSequencedEvent(SqliteDataReader reader)
    {
        Guid id = Guid.Parse(reader.GetString(0));
        string channelId = reader.GetString(1);
        long sequence = reader.GetInt64(2);
        DateTimeOffset timestamp = DateTimeOffset.Parse(reader.GetString(3));
        string clientId = reader.GetString(4);
        string eventType = reader.GetString(5);
        JsonElement payload = JsonDocument.Parse(reader.GetString(6)).RootElement.Clone();
        Guid? parentId = reader.IsDBNull(7) ? null : Guid.Parse(reader.GetString(7));
        string? signature = reader.IsDBNull(8) ? null : reader.GetString(8);
        DateTimeOffset receivedAt = DateTimeOffset.Parse(reader.GetString(9));

        VestaEvent evt = new(id, channelId, timestamp, clientId, eventType, payload, parentId, signature);
        return new SequencedEvent(evt, sequence, receivedAt);
    }

    private static OutboxEntry ReadOutboxEntry(SqliteDataReader reader)
    {
        Guid id = Guid.Parse(reader.GetString(0));
        string channelId = reader.GetString(1);
        DateTimeOffset timestamp = DateTimeOffset.Parse(reader.GetString(2));
        string clientId = reader.GetString(3);
        string eventType = reader.GetString(4);
        JsonElement payload = JsonDocument.Parse(reader.GetString(5)).RootElement.Clone();
        Guid? parentId = reader.IsDBNull(6) ? null : Guid.Parse(reader.GetString(6));
        string? signature = reader.IsDBNull(7) ? null : reader.GetString(7);
        DateTimeOffset createdAt = DateTimeOffset.Parse(reader.GetString(8));
        string statusStr = reader.GetString(9);

        OutboxStatus status = statusStr switch
        {
            "sent" => OutboxStatus.Sent,
            "confirmed" => OutboxStatus.Confirmed,
            "rejected" => OutboxStatus.Rejected,
            _ => OutboxStatus.Pending
        };

        TransportHints hints = reader.IsDBNull(10)
            ? new TransportHints(null, false, null)
            : JsonSerializer.Deserialize<TransportHints>(reader.GetString(10))!;

        VestaEvent evt = new(
            id, channelId, timestamp, clientId, eventType, payload, parentId, signature,
            hints.Volatile, hints.Replace, hints.Metadata);
        return new OutboxEntry(evt, createdAt, status);
    }

    // What the relay must be told on PUBLISH but never stores with the event.
    private sealed record TransportHints(bool? Volatile, bool Replace, JsonElement? Metadata);
}
