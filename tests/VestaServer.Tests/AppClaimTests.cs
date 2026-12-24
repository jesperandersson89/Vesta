using System.Net.WebSockets;
using System.Text.Json;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.DependencyInjection;
using Vesta;
using VestaServer.Storage;

namespace VestaServer.Tests;

/// <summary>HELLO names the client's app, and the relay turns away clients of an app it does not host.</summary>
public class AppClaimTests(WebApplicationFactory<Program> baseFactory) : IClassFixture<WebApplicationFactory<Program>>
{
    private static readonly JsonSerializerOptions JsonOptions = VestaJsonOptions.Default;
    private static readonly string TodoFingerprint = AppFingerprint.Compute("todo", "owner");

    [Theory]
    [InlineData("true")]
    [InlineData("false")]
    public async Task Hello_ForANamesakeOfAHostedApp_IsRefusedAndClosed(string requireRegistration)
    {
        await using WebApplicationFactory<Program> factory = CreateFactory(("Protocol:RequireAppRegistration", requireRegistration));
        await AppsOf(factory).RegisterAsync("todo", "owner");
        using WebSocket ws = await ConnectAsync(factory);

        await SendAsync(ws, Hello(new AppClaim("todo", AppFingerprint.Compute("todo", "someone-else")), "todo/list"));

        Assert.Equal("APP_MISMATCH", Assert.IsType<ErrorMessage>(await ReceiveAsync(ws)).Code);
        Assert.Null(await ReceiveAsync(ws));
    }

    [Fact]
    public async Task Hello_ForTheHostedApp_IsWelcomed_AlsoAfterTheOwnerKeyWasReplaced()
    {
        await using WebApplicationFactory<Program> factory = CreateFactory(("Protocol:RequireAppRegistration", "true"));
        await AppsOf(factory).RegisterAsync("todo", "owner");
        await AppsOf(factory).SetOwnerAsync("todo", "new-owner");
        using WebSocket ws = await ConnectAsync(factory);

        await SendAsync(ws, Hello(new AppClaim("todo", TodoFingerprint), "todo/list"));

        Assert.Equal(["todo/list"], Assert.IsType<WelcomeMessage>(await ReceiveAsync(ws)).Channels);
    }

    [Theory]
    [InlineData("Protocol:RequireAppRegistration", "true", "UNKNOWN_APP")]
    [InlineData("Protocol:AllowedApps:0", "other", "APP_NOT_ALLOWED")]
    public async Task Hello_ForAnAppTheRelayDoesNotHost_IsRefusedAndClosed(string key, string value, string expected)
    {
        await using WebApplicationFactory<Program> factory = CreateFactory((key, value));
        using WebSocket ws = await ConnectAsync(factory);

        await SendAsync(ws, Hello(new AppClaim("todo", TodoFingerprint), "todo/list"));

        Assert.Equal(expected, Assert.IsType<ErrorMessage>(await ReceiveAsync(ws)).Code);
        Assert.Null(await ReceiveAsync(ws));
    }

    [Fact]
    public async Task Hello_WithoutChannels_MayComeToHostSomeoneElsesApp()
    {
        await using WebApplicationFactory<Program> factory = CreateFactory(("Protocol:RequireAppRegistration", "true"));
        using WebSocket ws = await ConnectAsync(factory);

        await SendAsync(ws, Hello(new AppClaim("todo-home", TodoFingerprint)));
        Assert.IsType<WelcomeMessage>(await ReceiveAsync(ws));
        await SendAsync(ws, new RegisterAppMessage("todo-home", Fingerprint: TodoFingerprint));
        Assert.IsType<AckMessage>(await ReceiveAsync(ws));

        AppInfo hosted = (await AppsOf(factory).GetAsync("todo-home"))!;
        Assert.Equal(("client", TodoFingerprint), (hosted.OwnerClientId, hosted.Fingerprint));
    }

    [Fact]
    public async Task RegisterApp_ExistingId_TellsTheSameAppFromANamesake()
    {
        await using WebApplicationFactory<Program> factory = CreateFactory();
        await AppsOf(factory).RegisterAsync("todo", "owner");
        using WebSocket ws = await ConnectAsync(factory);
        await SendAsync(ws, Hello(null));
        await ReceiveAsync(ws);

        (string? Fingerprint, string Expected)[] attempts =
        [
            (TodoFingerprint, "DUPLICATE_APP"),
            (null, "DUPLICATE_APP"),
            (AppFingerprint.Compute("todo", "someone-else"), "APP_MISMATCH"),
            ("too-short", "INVALID_APP"),
        ];
        foreach ((string? fingerprint, string expected) in attempts)
        {
            await SendAsync(ws, new RegisterAppMessage("todo", Fingerprint: fingerprint));
            Assert.Equal(expected, Assert.IsType<ErrorMessage>(await ReceiveAsync(ws)).Code);
        }
    }

    [Fact]
    public async Task ProtocolChannels_TakeAConnectionThatBelongsToARegisteredApp()
    {
        await using WebApplicationFactory<Program> factory = CreateFactory(("Protocol:RequireAppRegistration", "true"));
        await AppsOf(factory).RegisterAsync("todo", "owner");

        // No app, a named app, and an older client that only shows its app by its channels.
        (AppClaim? App, string[] Channels, string? Expected)[] clients =
        [
            (null, [], "UNKNOWN_APP"),
            (new AppClaim("todo", TodoFingerprint), [], null),
            (null, ["todo/list"], null),
        ];
        foreach ((AppClaim? app, string[] channels, string? expected) in clients)
        {
            using WebSocket ws = await ConnectAsync(factory);
            await SendAsync(ws, Hello(app, channels));
            Assert.IsType<WelcomeMessage>(await ReceiveAsync(ws));
            await SendAsync(ws, Announce());
            Assert.Equal(expected, (await ReceiveAsync(ws) as ErrorMessage)?.Code);
        }
    }

    [Fact]
    public async Task ProtocolChannels_AllClientsOfAnAppShareOneRate()
    {
        await using WebApplicationFactory<Program> factory = CreateFactory(
            ("Protocol:RequireAppRegistration", "true"), ("Protocol:Defaults:ProtocolPublishRatePerMinutePerApp", "1"));
        await AppsOf(factory).RegisterAsync("todo", "owner");
        await AppsOf(factory).RegisterAsync("other", "owner");

        (string App, string Client, string? Expected)[] publishes =
            [("todo", "first", null), ("todo", "second", "RATE_LIMITED"), ("other", "third", null)];
        foreach ((string app, string client, string? expected) in publishes)
        {
            using WebSocket ws = await ConnectAsync(factory);
            await SendAsync(ws, Hello(new AppClaim(app, AppFingerprint.Compute(app, "owner"))) with { ClientId = client });
            await ReceiveAsync(ws);
            await SendAsync(ws, Announce(client));
            Assert.Equal(expected, (await ReceiveAsync(ws) as ErrorMessage)?.Code);
        }
    }

    private static HelloMessage Hello(AppClaim? app, params string[] channels) =>
        new("client", channels, new Dictionary<string, long>(), ProtocolVersion.Current, App: app);

    private static PublishMessage Announce(string clientId = "client") => new("vesta/identity/abc", new VestaEvent(
        Guid.NewGuid(), "vesta/identity/abc", DateTimeOffset.UtcNow, clientId, IdentityLinkBuilder.AnnounceEventType,
        JsonSerializer.SerializeToElement(new { groupId = "abc" })));

    private static IAppStore AppsOf(WebApplicationFactory<Program> factory) => factory.Services.GetRequiredService<IAppStore>();

    private WebApplicationFactory<Program> CreateFactory(params (string Key, string Value)[] settings) =>
        baseFactory.WithWebHostBuilder(builder =>
        {
            builder.UseSetting("UseInMemoryStore", "true");
            foreach ((string key, string value) in settings) builder.UseSetting(key, value);
        });

    private static Task<WebSocket> ConnectAsync(WebApplicationFactory<Program> factory) =>
        factory.Server.CreateWebSocketClient().ConnectAsync(new Uri(factory.Server.BaseAddress, "/ws"), CancellationToken.None);

    private static Task SendAsync(WebSocket ws, ProtocolMessage message) =>
        ws.SendAsync(JsonSerializer.SerializeToUtf8Bytes(message, JsonOptions), WebSocketMessageType.Text, true, CancellationToken.None);

    private static async Task<ProtocolMessage?> ReceiveAsync(WebSocket ws)
    {
        using CancellationTokenSource timeout = new(TimeSpan.FromSeconds(5));
        byte[] buffer = new byte[16384];
        WebSocketReceiveResult result = await ws.ReceiveAsync(buffer, timeout.Token);
        return result.MessageType == WebSocketMessageType.Close
            ? null
            : JsonSerializer.Deserialize<ProtocolMessage>(buffer.AsSpan(0, result.Count), JsonOptions);
    }
}
