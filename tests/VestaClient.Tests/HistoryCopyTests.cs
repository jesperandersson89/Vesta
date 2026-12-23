using System.Collections.Concurrent;
using System.Text.Json;
using Microsoft.Data.Sqlite;
using Vesta;

namespace VestaClient.Tests;

/// <summary>Clients bringing their own events along to another real relay (<see cref="HistoryCopy.OwnEvents"/>).</summary>
public sealed class HistoryCopyTests : IDisposable
{
    private const string Channel = "move/log";

    private readonly string _directory = Directory.CreateTempSubdirectory("vesta-copy-").FullName;

    static HistoryCopyTests() => VestaConnection.HistoryCopyInterval = TimeSpan.FromMilliseconds(1);

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        Directory.Delete(_directory, recursive: true);
    }

    [Fact]
    public async Task OwnEvents_EachClientCopiesWhatItPublished_SoANewcomerGetsTheHistory()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using Client a = CreateClient("a");
        await using Client b = CreateClient("b");
        await a.ConnectAsync(first);
        await b.ConnectAsync(first);
        await a.PublishAsync("a1", "a2");
        await b.PublishAsync("b1");
        await a.WaitForStoredAsync("a1", "a2", "b1");
        a.Acks.Clear();

        await a.ConnectAsync(second);
        await WaitForAsync(second, "a1", "a2");
        await b.ConnectAsync(second);
        await WaitForAsync(second, "a1", "a2", "b1");

        Assert.Empty(a.Acks);
        Assert.Equal(["a1", "a2", "b1"], await a.StoredAsync());
        Assert.Equal(["a1", "a2", "b1"], await b.StoredAsync());

        // Everything is on both relays now, so coming back brings nothing in either direction.
        a.Received.Clear();
        await a.ConnectAsync(first);
        await a.ConnectAsync(second);
        await a.PublishAsync("a3");
        await WaitForAsync(second, "a1", "a2", "b1", "a3");
        Assert.Empty(a.Received);
    }

    [Theory]
    [InlineData(HistoryCopy.Off, true)]
    [InlineData(HistoryCopy.OwnEvents, false)]
    public async Task HistoryCopy_WhenTheAppOrTheRelayDeclines_CopiesNothing(HistoryCopy mode, bool relayAllows)
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start(settings: ("Protocol:AllowHistoryCopy", relayAllows.ToString()));
        await using Client a = CreateClient("a", mode);
        await a.ConnectAsync(first);
        await a.PublishAsync("old");

        await a.ConnectAsync(second);
        await a.PublishAsync("new");
        await Task.Delay(200);

        await WaitForAsync(second, "new");
    }

    [Fact]
    public async Task OwnEvents_ExpiringReplacedAndFilteredEvents_StayBehind()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using Client a = CreateClient("a", filter: evt => evt.EventType != "secret");
        await a.ConnectAsync(first);
        await a.PublishAsync("kept", "secret");
        await a.PublishAsync(a.Event("status", "1") with { Replace = true });
        await a.PublishAsync(a.Event("status", "2") with { Replace = true });
        await a.PublishAsync(a.Event("typing", "x") with { Metadata = JsonSerializer.SerializeToElement(new { ttlSeconds = 3600 }) });
        await a.PublishAsync("last");

        await a.ConnectAsync(second);

        IReadOnlyList<SequencedEvent> copied = await WaitForAsync(second, "kept", "status", "last");
        Assert.Equal("2", copied[1].Event.Payload.GetString());
    }

    [Fact]
    public async Task OwnEvents_ExpiringEventQueuedOffline_KeepsItsExpiryAndStaysBehind()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using Client a = CreateClient("a");
        await a.Connection.PublishAsync(
            a.Event("typing", "x") with { Metadata = JsonSerializer.SerializeToElement(new { ttlSeconds = 1 }) });
        await a.ConnectAsync(first);
        await a.WaitForStoredAsync("typing");
        await a.PublishAsync("kept");

        await Task.Delay(1100);
        await WaitForAsync(first, "kept");
        await a.ConnectAsync(second);
        await WaitForAsync(second, "kept");
    }

    [Fact]
    public async Task OwnEvents_PrivateChannel_IsCopiedOnlyOnceItIsPrivateOnTheNewRelay()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using Client admin = CreateClient("admin");
        await admin.CreatePrivateAsync(first);
        await admin.ConnectAsync(first);
        await admin.PublishAsync("confidential");

        await admin.ConnectAsync(second);
        await Task.Delay(200);
        Assert.Empty(await second.EventsAsync(Channel));

        await admin.CreatePrivateAsync(second);
        await admin.ConnectAsync(second);
        await WaitForAsync(second, "confidential");
    }

    [Fact]
    public async Task OwnEvents_InterruptedAndRestarted_ContinuesWhereItStopped()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start(settings: ("Protocol:Defaults:PublishRatePerMinute", "3"));
        await using (Client before = CreateClient("a"))
        {
            await before.ConnectAsync(first);
            await before.PublishAsync("1", "2", "3", "4", "5");
            await before.ConnectAsync(second);
            await WaitForAsync(second, "1", "2", "3");
            Assert.Empty(before.Errors);
        }

        await using LoopbackRelay third = LoopbackRelay.Start();
        await using Client after = CreateClient("a");
        await after.ConnectAsync(third);
        await WaitForAsync(third, "1", "2", "3", "4", "5");
        IReadOnlyDictionary<string, IReadOnlyList<TimelineSegment>> timelines = await after.Store.GetTimelinesAsync();
        Assert.Contains(timelines[Channel], s => s.CopiedThrough == 3);
    }

    [Fact]
    public async Task GetLatestSequence_AfterEventsItAlreadyHad_CountsThemSoTheyAreNotDeliveredAgain()
    {
        using SqliteClientEventStore store = SqliteClientEventStore.CreateInMemory();
        VestaEvent evt = new(Guid.NewGuid(), Channel, DateTimeOffset.UtcNow, "c", "t", JsonSerializer.SerializeToElement("x"));
        await store.StoreEventAsync(new SequencedEvent(evt, 1, DateTimeOffset.UtcNow));

        await store.StoreEventsAsync([new SequencedEvent(evt, 7, DateTimeOffset.UtcNow)]);

        Assert.Equal(1, Assert.Single(await store.GetEventsAsync(Channel, 0)).Sequence);
        Assert.Equal(7, await store.GetLatestSequenceAsync(Channel));
        Assert.Equal(7, (await store.GetChannelPositionsAsync())[Channel]);
    }

    [Fact]
    public async Task Open_DatabaseFromBeforeHistoryCopy_KeepsItsPositionAndTreatsOldEventsAsNotCopyable()
    {
        string connectionString = $"Data Source={Path.Combine(_directory, "old.db")}";
        VestaEvent Event(string type) => new(
            Guid.NewGuid(), Channel, DateTimeOffset.UtcNow, "c", type, JsonSerializer.SerializeToElement("x"));
        using (SqliteClientEventStore old = new(connectionString))
        {
            await old.StoreEventAsync(new SequencedEvent(Event("old"), 4, DateTimeOffset.UtcNow));
            await old.EnqueueOutboxAsync(Event("queued"));
        }
        using (SqliteConnection raw = new(connectionString))
        {
            raw.Open();
            using SqliteCommand downgrade = raw.CreateCommand();
            downgrade.CommandText = """
                DROP INDEX idx_events_own; ALTER TABLE events DROP COLUMN own; ALTER TABLE outbox DROP COLUMN hints;
                DROP TABLE positions; DROP TABLE timelines;
                """;
            downgrade.ExecuteNonQuery();
        }

        using SqliteClientEventStore store = new(connectionString);
        await store.StoreOwnEventAsync(new SequencedEvent(Event("new"), 5, DateTimeOffset.UtcNow));

        Assert.Equal("queued", Assert.Single(await store.GetPendingOutboxAsync()).Event.EventType);
        Assert.Equal("new", Assert.Single(await store.GetOwnEventsAsync(Channel, 0, 100)).Event.EventType);
        Assert.Equal(5, await store.GetLatestSequenceAsync(Channel));
        Assert.Equal(2, (await store.GetEventsAsync(Channel, 0)).Count);
    }

    private Client CreateClient(string name, HistoryCopy mode = HistoryCopy.OwnEvents, Func<VestaEvent, bool>? filter = null)
        => new(Path.Combine(_directory, name), mode, filter);

    private static async Task<IReadOnlyList<SequencedEvent>> WaitForAsync(LoopbackRelay relay, params string[] types)
    {
        IReadOnlyList<SequencedEvent> events = [];
        DateTime deadline = DateTime.UtcNow.AddSeconds(5);
        while (DateTime.UtcNow < deadline)
        {
            events = await relay.EventsAsync(Channel);
            if (events.Count >= types.Length) break;
            await Task.Delay(20);
        }
        Assert.Equal(types, events.Select(e => e.Event.EventType));
        return events;
    }

    private sealed class Client : IAsyncDisposable
    {
        private readonly VestaIdentity _identity;

        public SqliteClientEventStore Store { get; }
        public VestaConnection Connection { get; }
        public ConcurrentQueue<string> Received { get; } = new();
        public ConcurrentQueue<Guid> Acks { get; } = new();
        public ConcurrentQueue<string> Errors { get; } = new();

        public Client(string path, HistoryCopy mode, Func<VestaEvent, bool>? filter)
        {
            string key = path + ".key";
            if (File.Exists(key))
            {
                _identity = VestaIdentity.FromPrivateKey(File.ReadAllBytes(key));
            }
            else
            {
                byte[] seed = System.Security.Cryptography.RandomNumberGenerator.GetBytes(32);
                File.WriteAllBytes(key, seed);
                _identity = VestaIdentity.FromPrivateKey(seed);
            }

            Store = new SqliteClientEventStore($"Data Source={path}.db");
            VestaAppConfig config = new("move", _identity.PublicKey, []) { HistoryCopy = mode, HistoryCopyFilter = filter };
            Connection = new VestaConnection(_identity, config, Store, new RelayDirectory(config));
            Connection.OnAck += ack => Acks.Enqueue(ack.EventId);
            Connection.OnError += error => Errors.Enqueue(error.Code);
            Connection.OnEvent += message => Received.Enqueue(message.Event.EventType);
            Connection.OnEventsBatch += batch =>
            {
                foreach (SequencedEvent sequenced in batch.Events) Received.Enqueue(sequenced.Event.EventType);
            };
        }

        public async Task ConnectAsync(LoopbackRelay relay)
        {
            await Connection.DisconnectAsync();
            await Connection.ConnectAsync(relay.Url, [Channel]);
        }

        public async Task CreatePrivateAsync(LoopbackRelay relay)
        {
            await Connection.DisconnectAsync();
            await Connection.ConnectAsync(relay.Url, []);
            await Connection.CreateChannelAsync(Channel, "private");
            await WaitForAckAsync(Guid.Empty);
        }

        public VestaEvent Event(string type, string payload = "") => new(
            Guid.NewGuid(), Channel, DateTimeOffset.UtcNow, _identity.ClientId, type, JsonSerializer.SerializeToElement(payload));

        public async Task PublishAsync(params string[] types)
        {
            foreach (string type in types) await PublishAsync(Event(type));
        }

        public async Task PublishAsync(VestaEvent evt)
        {
            await Connection.PublishAsync(evt);
            await WaitForAckAsync(evt.Id);
        }

        private async Task WaitForAckAsync(Guid id)
        {
            DateTime deadline = DateTime.UtcNow.AddSeconds(5);
            while (!Acks.Contains(id) && DateTime.UtcNow < deadline) await Task.Delay(5);
            Assert.True(Acks.Contains(id), $"No ACK; errors: {string.Join(',', Errors)}");
        }

        public async Task<List<string>> StoredAsync() =>
            (await Store.GetEventsAsync(Channel, 0, int.MaxValue)).Select(e => e.Event.EventType).ToList();

        public async Task WaitForStoredAsync(params string[] types)
        {
            DateTime deadline = DateTime.UtcNow.AddSeconds(5);
            while ((await StoredAsync()).Count < types.Length && DateTime.UtcNow < deadline) await Task.Delay(10);
            Assert.Equal(types, await StoredAsync());
        }

        public async ValueTask DisposeAsync()
        {
            await Connection.DisposeAsync();
            Store.Dispose();
        }
    }
}
