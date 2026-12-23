using System.Collections.Concurrent;
using System.Text.Json;
using Vesta;

namespace VestaClient.Tests;

/// <summary>
/// Clients moving between real relays that each number their channels from 1.
/// </summary>
public sealed class RelayMoveTests : IDisposable
{
    private const string Channel = "move/log";

    private readonly string _directory = Directory.CreateTempSubdirectory("vesta-move-").FullName;

    public void Dispose()
    {
        Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
        Directory.Delete(_directory, recursive: true);
    }

    [Fact]
    public async Task Connect_ToAnEmptyRelay_DeliversAndStoresItsEvents()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using Client a = CreateClient("a");
        await using Client b = CreateClient("b");

        await a.Connection.ConnectAsync(first.Url, [Channel]);
        await b.Connection.ConnectAsync(first.Url, [Channel]);
        await a.PublishAsync("old", 100);
        await b.WaitForStoredAsync(100);
        await b.Connection.DisconnectAsync();
        await first.DisposeAsync();

        await a.Connection.ConnectAsync(second.Url, [Channel]);
        await a.PublishAsync("new", 5);
        b.Received.Clear();
        await b.Connection.ConnectAsync(second.Url, [Channel]);

        await b.WaitForStoredAsync(105);
        await a.WaitForStoredAsync(105);
        await b.WaitForReceivedAsync(5);
        Assert.Equal(["new1", "new2", "new3", "new4", "new5"], b.Received);
        Assert.Equal(await a.StoredAsync(), await b.StoredAsync());
        Assert.Equal("new5", (await b.StoredAsync())[^1]);
    }

    [Fact]
    public async Task Connect_BackToTheFirstRelay_DeliversOnlyWhatWasMissedThere()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using Client mover = CreateClient("mover");
        await using Client stayer = CreateClient("stayer");

        await mover.Connection.ConnectAsync(first.Url, [Channel]);
        await stayer.Connection.ConnectAsync(first.Url, [Channel]);
        await mover.PublishAsync("first", 10);
        await mover.Connection.DisconnectAsync();
        await mover.Connection.ConnectAsync(second.Url, [Channel]);
        await mover.PublishAsync("second", 20);
        await stayer.PublishAsync("missed", 3);
        await mover.Connection.DisconnectAsync();

        mover.Received.Clear();
        await mover.Connection.ConnectAsync(first.Url, [Channel]);

        await mover.WaitForStoredAsync(33);
        await mover.WaitForReceivedAsync(3);
        Assert.Equal(["missed1", "missed2", "missed3"], mover.Received);
        Assert.Equal("missed3", (await mover.StoredAsync())[^1]);
    }

    [Fact]
    public async Task Connect_AfterAppRestart_KeepsThePositionOfEachRelay()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using Client other = CreateClient("other");
        await using (Client before = CreateClient("app"))
        {
            await before.Connection.ConnectAsync(first.Url, [Channel]);
            await before.PublishAsync("first", 10);
            await before.Connection.ConnectAsync(second.Url, [Channel]);
            await before.PublishAsync("second", 5);
        }

        await other.Connection.ConnectAsync(second.Url, [Channel]);
        await other.PublishAsync("missed", 8);
        await using Client after = CreateClient("app");
        await after.Connection.ConnectAsync(second.Url, [Channel]);

        await after.WaitForStoredAsync(23);
        await after.WaitForReceivedAsync(8);
        Assert.Equal(Enumerable.Range(1, 8).Select(i => $"missed{i}"), after.Received);
    }

    [Fact]
    public async Task Connect_ToTheSameUrlWithAWipedDatabase_DeliversAndStoresItsEvents()
    {
        await using Client app = CreateClient("app");
        await using Client other = CreateClient("other");
        int port;
        await using (LoopbackRelay original = LoopbackRelay.Start())
        {
            port = original.Url.Port;
            await app.Connection.ConnectAsync(original.Url, [Channel]);
            await app.PublishAsync("old", 3);
        }

        // More events than before the wipe, so the numbers alone cannot give the wipe away.
        await using LoopbackRelay wiped = LoopbackRelay.Start(port);
        await other.Connection.ConnectAsync(wiped.Url, [Channel]);
        await other.PublishAsync("new", 6);
        app.Received.Clear();
        await app.Connection.ConnectAsync(wiped.Url, [Channel]);

        await app.WaitForStoredAsync(9);
        await app.WaitForReceivedAsync(6);
        Assert.Equal(Enumerable.Range(1, 6).Select(i => $"new{i}"), app.Received);
    }

    [Fact]
    public async Task FetchAll_AfterAMove_ReturnsTheNewRelaysEventsUnderTheirStoredSequences()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using Client app = CreateClient("app");
        await app.Connection.ConnectAsync(first.Url, [Channel]);
        await app.PublishAsync("first", 4);
        await app.Connection.ConnectAsync(second.Url, [Channel]);
        await app.PublishAsync("second", 3);

        IReadOnlyList<SequencedEvent> all = await app.Connection.FetchAllAsync(Channel, pageSize: 2);
        IReadOnlyList<SequencedEvent> newest = await app.Connection.FetchAllAsync(Channel, fromSequence: 7);

        Assert.Equal([5L, 6L, 7L], all.Select(e => e.Sequence));
        Assert.Equal("second3", Assert.Single(newest).Event.EventType);
    }

    private Client CreateClient(string name) => new(Path.Combine(_directory, name + ".db"));

    private sealed class Client : IAsyncDisposable
    {
        private readonly VestaIdentity _identity = VestaIdentity.Generate();
        private readonly SqliteClientEventStore _store;

        public VestaConnection Connection { get; }
        public ConcurrentQueue<string> Received { get; } = new();

        public Client(string database)
        {
            _store = new SqliteClientEventStore($"Data Source={database}");
            VestaAppConfig config = new("move", _identity.PublicKey, []);
            Connection = new VestaConnection(_identity, config, _store, new RelayDirectory(config));
            Connection.OnEvent += message => Received.Enqueue(message.Event.EventType);
            Connection.OnEventsBatch += batch =>
            {
                foreach (SequencedEvent sequenced in batch.Events) Received.Enqueue(sequenced.Event.EventType);
            };
        }

        public async Task PublishAsync(string name, int count)
        {
            using SemaphoreSlim acked = new(0);
            void OnAck(AckMessage ack) => acked.Release();
            Connection.OnAck += OnAck;
            for (int i = 1; i <= count; i++)
            {
                JsonElement payload = JsonSerializer.SerializeToElement(new { i });
                await Connection.PublishAsync(new VestaEvent(
                    Guid.NewGuid(), Channel, DateTimeOffset.UtcNow, _identity.ClientId, name + i, payload));
                Assert.True(await acked.WaitAsync(TimeSpan.FromSeconds(5)), $"No ACK for {name}{i}");
            }
            Connection.OnAck -= OnAck;
        }

        public async Task<List<string>> StoredAsync() =>
            (await _store.GetEventsAsync(Channel, 0, int.MaxValue)).Select(e => e.Event.EventType).ToList();

        public async Task WaitForStoredAsync(int count)
        {
            DateTime deadline = DateTime.UtcNow.AddSeconds(5);
            while ((await StoredAsync()).Count < count && DateTime.UtcNow < deadline) await Task.Delay(20);
            Assert.Equal(count, (await StoredAsync()).Count);
        }

        /// <summary>Callbacks run after the store is written, so waiting for the store is not enough.</summary>
        public async Task WaitForReceivedAsync(int count)
        {
            DateTime deadline = DateTime.UtcNow.AddSeconds(5);
            while (Received.Count < count && DateTime.UtcNow < deadline) await Task.Delay(20);
        }

        public async ValueTask DisposeAsync()
        {
            await Connection.DisposeAsync();
            _store.Dispose();
        }
    }
}
