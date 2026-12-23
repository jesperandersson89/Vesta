using Vesta;

namespace VestaClient.Tests;

/// <summary>
/// A channel created as private does not exist on the next relay, where the first publish would create it as
/// public. Its events must wait instead.
/// </summary>
public sealed class PrivateChannelMoveTests : IDisposable
{
    private const string Channel = RelayClient.Channel;

    private readonly string _directory = Directory.CreateTempSubdirectory("vesta-private-").FullName;

    public void Dispose()
    {
        Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
        Directory.Delete(_directory, recursive: true);
    }

    [Fact]
    public async Task Publish_AfterAMove_IsHeldUntilTheChannelIsPrivateThere()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using RelayClient admin = CreateClient("admin");
        await using RelayClient member = CreateClient("member");
        await admin.CreatePrivateAsync(first, member.Id);
        await admin.ConnectAsync(first);
        await member.ConnectAsync(first);

        await admin.ConnectAsync(second);
        await member.ConnectAsync(second);
        await admin.Connection.PublishAsync(admin.Event("from-admin"));
        await member.Connection.PublishAsync(member.Event("from-member"));
        await WaitUntilAsync(() => admin.Errors.Count == 1 && member.Errors.Count == 1);

        Assert.Equal([VestaErrorCodes.ChannelNotPrivate], admin.Errors);
        Assert.Empty(await second.EventsAsync(Channel));

        // The admin re-creates the channel on the connection it already has; its own event follows at once.
        await admin.Connection.CreateChannelAsync(Channel, "private", [member.Id]);
        await WaitForAsync(second, "from-admin");

        // The member notices with its next publish, which also releases what it held.
        await member.PublishAsync("next");
        await WaitForAsync(second, "from-admin", "next", "from-member");
        Assert.Empty(await member.Store.GetPendingOutboxAsync());
    }

    [Fact]
    public async Task Publish_OfflineBeforeAMoveAndRestart_StaysInTheOutboxWithOneNotice()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using (RelayClient before = CreateClient("admin"))
        {
            // Created, never used: there is no event to remember the channel by.
            await before.CreatePrivateAsync(first);
            await before.Connection.DisconnectAsync();
            await before.Connection.PublishAsync(before.Event("offline1"));
            await before.Connection.PublishAsync(before.Event("offline2"));
        }

        await using RelayClient after = CreateClient("admin");
        await after.ConnectAsync(second);
        await WaitUntilAsync(() => !after.Errors.IsEmpty);
        await after.ConnectAsync(first);
        await WaitForAsync(first, "offline1", "offline2");

        Assert.Empty(await second.EventsAsync(Channel));
        Assert.Equal([VestaErrorCodes.ChannelNotPrivate], after.Errors);
    }

    [Fact]
    public async Task Publish_ToARelayThatCannotCheck_IsHeldLocally()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using ScriptedFetchRelay old = await ScriptedFetchRelay.StartAsync(eventCount: 0, maxPage: 10);
        await using RelayClient admin = CreateClient("admin");
        await admin.CreatePrivateAsync(first);

        await admin.Connection.DisconnectAsync();
        await admin.Connection.ConnectAsync(old.Url, [Channel]);
        await admin.Connection.PublishAsync(admin.Event("confidential"));
        await admin.Connection.PublishAsync(admin.Event("typing") with { Volatile = true });

        Assert.Equal([VestaErrorCodes.ChannelNotPrivate, VestaErrorCodes.ChannelNotPrivate], admin.Errors);
        OutboxEntry held = Assert.Single(await admin.Store.GetPendingOutboxAsync());
        Assert.Equal(("confidential", OutboxStatus.Pending), (held.Event.EventType, held.Status));
    }

    [Fact]
    public async Task AllowPublicChannel_SendsWhatWasHeldAndStopsHolding()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using RelayClient admin = CreateClient("admin");
        await admin.CreatePrivateAsync(first);
        await admin.ConnectAsync(second);
        await admin.Connection.PublishAsync(admin.Event("held"));
        await WaitUntilAsync(() => !admin.Errors.IsEmpty);

        await admin.Connection.AllowPublicChannelAsync(Channel);
        await WaitForAsync(second, "held");
        await admin.PublishAsync("open");
        await WaitForAsync(second, "held", "open");
    }

    [Fact]
    public async Task Publish_ToAChannelSubscribedLater_LearnsThatItIsPrivateFromTheAck()
    {
        await using LoopbackRelay first = LoopbackRelay.Start();
        await using LoopbackRelay second = LoopbackRelay.Start();
        await using RelayClient admin = CreateClient("admin");
        await using RelayClient member = CreateClient("member");
        await admin.CreatePrivateAsync(first, member.Id);
        await member.Connection.ConnectAsync(first.Url, []);
        await member.Connection.SubscribeAsync(Channel);
        await member.PublishAsync("before");

        await member.ConnectAsync(second);
        await member.Connection.PublishAsync(member.Event("confidential"));
        await WaitUntilAsync(() => !member.Errors.IsEmpty);

        Assert.Empty(await second.EventsAsync(Channel));
    }

    private RelayClient CreateClient(string name) => new(Path.Combine(_directory, name));

    private static async Task WaitUntilAsync(Func<bool> condition)
    {
        DateTime deadline = DateTime.UtcNow.AddSeconds(5);
        while (!condition() && DateTime.UtcNow < deadline) await Task.Delay(10);
        Assert.True(condition());
    }

    private static async Task WaitForAsync(LoopbackRelay relay, params string[] types)
    {
        IReadOnlyList<SequencedEvent> events = [];
        DateTime deadline = DateTime.UtcNow.AddSeconds(5);
        while (events.Count < types.Length && DateTime.UtcNow < deadline)
        {
            await Task.Delay(20);
            events = await relay.EventsAsync(Channel);
        }
        Assert.Equal(types, events.Select(e => e.Event.EventType));
    }
}
