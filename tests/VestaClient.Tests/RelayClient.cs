using System.Collections.Concurrent;
using System.Text.Json;
using Vesta;

namespace VestaClient.Tests;

/// <summary>A client on disk (its key and store survive disposal) that records what its app would see.</summary>
internal sealed class RelayClient : IAsyncDisposable
{
    private readonly VestaIdentity _identity;

    public const string Channel = "move/log";

    public string Id => _identity.ClientId;
    public SqliteClientEventStore Store { get; }
    public VestaConnection Connection { get; }
    public ConcurrentQueue<string> Received { get; } = new();
    public ConcurrentQueue<Guid> Acks { get; } = new();
    public ConcurrentQueue<string> Errors { get; } = new();

    public RelayClient(string path, HistoryCopy mode = HistoryCopy.Off, Func<VestaEvent, bool>? filter = null)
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
        Connection = new VestaConnection(_identity, config, Store, new RelayDirectory(config, new FileRelayOverrideStore(path + ".relay")));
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

    public async Task CreatePrivateAsync(LoopbackRelay relay, params string[] members)
    {
        await Connection.DisconnectAsync();
        await Connection.ConnectAsync(relay.Url, []);
        await Connection.CreateChannelAsync(Channel, "private", members);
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

    public async Task WaitForReceivedAsync(params string[] types)
    {
        DateTime deadline = DateTime.UtcNow.AddSeconds(5);
        while (Received.Count < types.Length && DateTime.UtcNow < deadline) await Task.Delay(10);
        Assert.Equal(types, Received);
    }

    public async ValueTask DisposeAsync()
    {
        await Connection.DisposeAsync();
        Store.Dispose();
    }
}
