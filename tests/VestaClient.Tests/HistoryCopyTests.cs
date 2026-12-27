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
        await using RelayClient a = CreateClient("a");
        await using RelayClient b = CreateClient("b");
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

        // The second relay stores b1 before it sends it to a, which already has it from the first relay.
        await a.WaitForReceivedAsync("b1", "b1");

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
        await using RelayClient a = CreateClient("a", mode);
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
        await using RelayClient a = CreateClient("a", filter: evt => evt.EventType != "secret");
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
        await using RelayClient a = CreateClient("a");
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
        await using RelayClient admin = CreateClient("admin");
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
        await using (RelayClient before = CreateClient("a"))
        {
            await before.ConnectAsync(first);
            await before.PublishAsync("1", "2", "3", "4", "5");
            await before.ConnectAsync(second);
            await WaitForAsync(second, "1", "2", "3");
            Assert.Empty(before.Errors);

            // The relay has an event before the client has saved that it was copied.
            DateTime deadline = DateTime.UtcNow.AddSeconds(5);
            while (DateTime.UtcNow < deadline && !(await CopiedThroughAsync(before)).Contains(3)) await Task.Delay(10);
        }

        await using LoopbackRelay third = LoopbackRelay.Start();
        await using RelayClient after = CreateClient("a");
        await after.ConnectAsync(third);
        await WaitForAsync(third, "1", "2", "3", "4", "5");
        Assert.Contains(3L, await CopiedThroughAsync(after));

        static async Task<IEnumerable<long>> CopiedThroughAsync(RelayClient client) =>
            (await client.Store.GetTimelinesAsync())[Channel].Select(segment => segment.CopiedThrough);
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

    private RelayClient CreateClient(string name, HistoryCopy mode = HistoryCopy.OwnEvents, Func<VestaEvent, bool>? filter = null)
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
}
