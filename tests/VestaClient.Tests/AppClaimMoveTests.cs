using System.Text.Json;
using Vesta;

namespace VestaClient.Tests;

/// <summary>A client only joins relays that host its app, and nothing written meanwhile is lost.</summary>
public sealed class AppClaimMoveTests : IDisposable
{
    private const string Channel = "todo/list";

    private readonly string _directory = Directory.CreateTempSubdirectory("vesta-claim-").FullName;
    private readonly VestaIdentity _owner = VestaIdentity.Generate();
    private readonly VestaIdentity _user = VestaIdentity.Generate();

    public void Dispose()
    {
        Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
        Directory.Delete(_directory, recursive: true);
        _owner.Dispose();
        _user.Dispose();
    }

    [Fact]
    public async Task Connect_SkipsARelayWithANamesake_AndDeliversWhatWasWrittenOffline()
    {
        await using LoopbackRelay namesake = await StartAsync("somebody-else");
        await using LoopbackRelay unrelated = LoopbackRelay.Start(settings: ("Protocol:RequireAppRegistration", "true"));
        await using LoopbackRelay right = await StartAsync(_owner.ClientId);
        using SqliteClientEventStore store = new($"Data Source={Path.Combine(_directory, "app.db")}");
        VestaAppConfig config = new("todo", _owner.PublicKey, []);
        await using VestaConnection connection = new(_user, config, store, new RelayDirectory(config));
        await connection.PublishAsync(Event("offline"));

        await connection.ConnectAsync([namesake.Url, unrelated.Url, right.Url], [Channel]);
        await WaitUntilAsync(async () => (await right.EventsAsync(Channel)).Count == 1);

        Assert.Equal(right.Url, connection.ActiveRelay);
        Assert.Empty(await namesake.EventsAsync(Channel));
    }

    [Fact]
    public async Task Connect_AfterTheOwnerKeyWasReplaced_NeedsTheOriginalFingerprint()
    {
        await using LoopbackRelay relay = await StartAsync(_owner.ClientId);
        using VestaIdentity newOwner = VestaIdentity.Generate();
        VestaAppConfig config = new("todo", newOwner.PublicKey, []);
        string original = AppFingerprint.Compute("todo", _owner.ClientId);

        RelaysExhaustedException refused = await Assert.ThrowsAsync<RelaysExhaustedException>(() => ConnectAsync(config));
        Assert.StartsWith("APP_MISMATCH", Assert.Single(refused.Info.Attempts).Reason);
        await ConnectAsync(config with { Fingerprint = original });

        async Task ConnectAsync(VestaAppConfig appConfig)
        {
            await using VestaConnection connection = new(_user, appConfig, null, new RelayDirectory(appConfig));
            await connection.ConnectAsync(relay.Url, [Channel]);
        }
    }

    [Fact]
    public async Task Publish_AfterTheAppWasRemoved_StaysInTheOutbox()
    {
        await using LoopbackRelay relay = await StartAsync(_owner.ClientId);
        using SqliteClientEventStore store = new($"Data Source={Path.Combine(_directory, "removed.db")}");
        VestaAppConfig config = new("todo", _owner.PublicKey, []);
        await using VestaConnection connection = new(_user, config, store, new RelayDirectory(config));
        TaskCompletionSource<string> refused = new();
        connection.OnError += error => refused.TrySetResult(error.Code);
        await connection.ConnectAsync(relay.Url, [Channel]);
        await relay.Apps.DeleteAsync("todo");

        VestaEvent evt = Event("late");
        await connection.PublishAsync(evt);

        Assert.Equal("UNKNOWN_APP", await refused.Task.WaitAsync(TimeSpan.FromSeconds(5)));
        await WaitUntilAsync(async () => (await store.GetPendingOutboxAsync()).Any(e => e.Event.Id == evt.Id));
    }

    private static async Task<LoopbackRelay> StartAsync(string ownerClientId)
    {
        LoopbackRelay relay = LoopbackRelay.Start(settings: ("Protocol:RequireAppRegistration", "true"));
        await relay.Apps.RegisterAsync("todo", ownerClientId);
        return relay;
    }

    private VestaEvent Event(string type) => new(
        Guid.NewGuid(), Channel, DateTimeOffset.UtcNow, _user.ClientId, type, JsonSerializer.SerializeToElement(type));

    private static async Task WaitUntilAsync(Func<Task<bool>> condition)
    {
        DateTime deadline = DateTime.UtcNow.AddSeconds(5);
        while (!await condition() && DateTime.UtcNow < deadline) await Task.Delay(20);
        Assert.True(await condition());
    }
}
