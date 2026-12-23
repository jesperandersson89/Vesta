using System.Net.WebSockets;
using System.Text.Json;
using Microsoft.AspNetCore.Mvc.Testing;
using Vesta;

namespace VestaServer.Tests;

public class WebSocketIntegrationTests : IClassFixture<WebApplicationFactory<Program>>
{
    private readonly WebApplicationFactory<Program> _factory;
    private static readonly JsonSerializerOptions JsonOptions = VestaJsonOptions.Default;

    public WebSocketIntegrationTests(WebApplicationFactory<Program> factory)
    {
        // Use in-memory store for integration tests
        _factory = factory.WithWebHostBuilder(builder =>
        {
            builder.UseSetting("UseInMemoryStore", "true");
        });
    }

    [Fact]
    public async Task HealthEndpoint_ReturnsOk()
    {
        HttpClient client = _factory.CreateClient();

        HttpResponseMessage response = await client.GetAsync("/health");

        response.EnsureSuccessStatusCode();
        string content = await response.Content.ReadAsStringAsync();
        Assert.Contains("healthy", content);
    }

    [Fact]
    public async Task WebSocket_Hello_ReturnsWelcome()
    {
        using WebSocket ws = await ConnectAsync();

        await SendAsync(ws, new HelloMessage(
            ClientId: "test-client-001",
            Channels: ["chat/general"],
            LastSequences: new Dictionary<string, long>(),
            ProtocolVersion.Current));

        ProtocolMessage? response = await ReceiveAsync(ws);

        WelcomeMessage welcome = Assert.IsType<WelcomeMessage>(response);
        Assert.Contains("chat/general", welcome.Channels);

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task WebSocket_Publish_ReturnsAck()
    {
        using WebSocket ws = await ConnectAsync();

        await SendAsync(ws, new HelloMessage(
            ClientId: "test-client-001",
            Channels: ["chat/pub"],
            LastSequences: new Dictionary<string, long>(),
            ProtocolVersion.Current));
        await ReceiveAsync(ws); // WELCOME

        VestaEvent evt = CreateEvent("chat/pub", clientId: "test-client-001");
        await SendAsync(ws, new PublishMessage("chat/pub", evt));

        ProtocolMessage? response = await ReceiveAsync(ws);

        AckMessage ack = Assert.IsType<AckMessage>(response);
        Assert.Equal("chat/pub", ack.ChannelId);
        Assert.Equal(evt.Id, ack.EventId);
        Assert.Equal(1L, ack.Sequence);

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task WebSocket_Publish_BroadcastsToSubscribers()
    {
        using WebSocket publisher = await ConnectAsync();
        using WebSocket subscriber = await ConnectAsync();

        await SendAsync(publisher, new HelloMessage(
            ClientId: "publisher-001",
            Channels: ["chat/broadcast"],
            LastSequences: new Dictionary<string, long>(),
            ProtocolVersion.Current));
        await ReceiveAsync(publisher); // WELCOME

        await SendAsync(subscriber, new HelloMessage(
            ClientId: "subscriber-001",
            Channels: ["chat/broadcast"],
            LastSequences: new Dictionary<string, long>(),
            ProtocolVersion.Current));
        await ReceiveAsync(subscriber); // WELCOME

        // Publisher sends an event
        VestaEvent evt = CreateEvent("chat/broadcast", clientId: "publisher-001");
        await SendAsync(publisher, new PublishMessage("chat/broadcast", evt));

        // Publisher gets ACK
        ProtocolMessage? pubResponse = await ReceiveAsync(publisher);
        Assert.IsType<AckMessage>(pubResponse);

        // Subscriber gets the EVENT broadcast
        ProtocolMessage? subResponse = await ReceiveAsync(subscriber);
        EventMessage eventMsg = Assert.IsType<EventMessage>(subResponse);
        Assert.Equal("chat/broadcast", eventMsg.ChannelId);
        Assert.Equal(evt.Id, eventMsg.Event.Id);
        Assert.Equal(1L, eventMsg.Sequence);

        await publisher.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
        await subscriber.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task WebSocket_Subscribe_WithCatchUp_ReceivesMissedEvents()
    {
        using WebSocket publisher = await ConnectAsync();

        await SendAsync(publisher, new HelloMessage(
            ClientId: "publisher-001",
            Channels: ["chat/catchup"],
            LastSequences: new Dictionary<string, long>(),
            ProtocolVersion.Current));
        await ReceiveAsync(publisher); // WELCOME

        await SendAsync(publisher, new PublishMessage("chat/catchup", CreateEvent("chat/catchup", "msg.first", clientId: "publisher-001")));
        await ReceiveAsync(publisher); // ACK
        await SendAsync(publisher, new PublishMessage("chat/catchup", CreateEvent("chat/catchup", "msg.second", clientId: "publisher-001")));
        await ReceiveAsync(publisher); // ACK

        // New subscriber connects with lastSequences indicating they've seen nothing (0)
        using WebSocket latecomer = await ConnectAsync();
        await SendAsync(latecomer, new HelloMessage(
            ClientId: "latecomer-001",
            Channels: ["chat/catchup"],
            LastSequences: new Dictionary<string, long> { ["chat/catchup"] = 0 },
            ProtocolVersion.Current));

        // WELCOME
        ProtocolMessage? welcome = await ReceiveAsync(latecomer);
        Assert.IsType<WelcomeMessage>(welcome);

        // Catch-up batch
        ProtocolMessage? batch = await ReceiveAsync(latecomer);
        EventsBatchMessage batchMsg = Assert.IsType<EventsBatchMessage>(batch);
        Assert.Equal(2, batchMsg.Events.Count);
        Assert.Equal(1L, batchMsg.Events[0].Sequence);
        Assert.Equal(2L, batchMsg.Events[1].Sequence);

        await publisher.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
        await latecomer.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task WebSocket_Fetch_ReturnsEventsBatch()
    {
        using WebSocket ws = await ConnectAsync();

        await SendAsync(ws, new HelloMessage("client-001", ["chat/fetch"], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(ws); // WELCOME

        for (int i = 0; i < 3; i++)
        {
            await SendAsync(ws, new PublishMessage("chat/fetch", CreateEvent("chat/fetch", clientId: "client-001")));
            await ReceiveAsync(ws); // ACK
        }

        await SendAsync(ws, new FetchMessage("chat/fetch", FromSequence: 2));
        ProtocolMessage? response = await ReceiveAsync(ws);

        EventsBatchMessage batch = Assert.IsType<EventsBatchMessage>(response);
        Assert.Equal(2, batch.Events.Count);
        Assert.Equal(2L, batch.Events[0].Sequence);
        Assert.Equal(3L, batch.Events[1].Sequence);

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task WebSocket_Unsubscribe_StopsReceivingEvents()
    {
        using WebSocket ws1 = await ConnectAsync();
        using WebSocket ws2 = await ConnectAsync();

        await SendAsync(ws1, new HelloMessage("client-1", ["chat/unsub"], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(ws1); // WELCOME

        await SendAsync(ws2, new HelloMessage("client-2", ["chat/unsub"], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(ws2); // WELCOME

        // ws2 unsubscribes
        await SendAsync(ws2, new UnsubscribeMessage("chat/unsub"));

        // Small delay to allow the server to process the unsubscribe
        await Task.Delay(50);

        // ws1 publishes
        await SendAsync(ws1, new PublishMessage("chat/unsub", CreateEvent("chat/unsub", clientId: "client-1")));
        await ReceiveAsync(ws1); // ACK

        // ws2 should NOT receive the event (timeout-based check)
        using CancellationTokenSource cts = new(TimeSpan.FromMilliseconds(300));
        try
        {
            await ReceiveAsync(ws2, cts.Token);
            Assert.Fail("Should not have received a message after unsubscribe");
        }
        catch (OperationCanceledException)
        {
            // Expected: no message received within timeout
        }

        await ws1.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
        await ws2.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task WebSocket_InvalidChannel_ReturnsError()
    {
        using WebSocket ws = await ConnectAsync();

        await SendAsync(ws, new HelloMessage("client-1", ["INVALID!"], new Dictionary<string, long>(), ProtocolVersion.Current));

        // First message: ERROR for the invalid channel
        ProtocolMessage? first = await ReceiveAsync(ws);
        ErrorMessage error = Assert.IsType<ErrorMessage>(first);
        Assert.Equal("INVALID_CHANNEL", error.Code);

        // Second message: WELCOME with empty channels list
        ProtocolMessage? second = await ReceiveAsync(ws);
        WelcomeMessage welcome = Assert.IsType<WelcomeMessage>(second);
        Assert.DoesNotContain("INVALID!", welcome.Channels);

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task WebSocket_MultipleChannels_IsolatedSequences()
    {
        using WebSocket ws = await ConnectAsync();

        await SendAsync(ws, new HelloMessage("client-1", ["iso-a", "iso-b"], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(ws); // WELCOME

        await SendAsync(ws, new PublishMessage("iso-a", CreateEvent("iso-a", clientId: "client-1")));
        AckMessage ack1 = Assert.IsType<AckMessage>(await ReceiveAsync(ws));
        Assert.Equal(1L, ack1.Sequence);

        await SendAsync(ws, new PublishMessage("iso-b", CreateEvent("iso-b", clientId: "client-1")));
        AckMessage ack2 = Assert.IsType<AckMessage>(await ReceiveAsync(ws));
        Assert.Equal(1L, ack2.Sequence); // iso-b also starts at 1

        await SendAsync(ws, new PublishMessage("iso-a", CreateEvent("iso-a", clientId: "client-1")));
        AckMessage ack3 = Assert.IsType<AckMessage>(await ReceiveAsync(ws));
        Assert.Equal(2L, ack3.Sequence); // iso-a is now at 2

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task CreateChannel_Private_RejectsUninvitedSubscribe()
    {
        // Admin creates a private channel without inviting "intruder"
        using WebSocket admin = await ConnectAsync();
        await SendAsync(admin, new HelloMessage("admin-1", [], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(admin); // WELCOME

        await SendAsync(admin, new CreateChannelMessage("priv/room1", "private", []));
        AckMessage createAck = Assert.IsType<AckMessage>(await ReceiveAsync(admin));
        Assert.Equal("priv/room1", createAck.ChannelId);

        // Intruder connects and tries to HELLO with the private channel
        using WebSocket intruder = await ConnectAsync();
        await SendAsync(intruder, new HelloMessage("intruder-1", ["priv/room1"], new Dictionary<string, long>(), ProtocolVersion.Current));

        ProtocolMessage? first = await ReceiveAsync(intruder);
        ErrorMessage error = Assert.IsType<ErrorMessage>(first);
        Assert.Equal("ACCESS_DENIED", error.Code);

        // WELCOME should still arrive, but without the rejected channel
        WelcomeMessage welcome = Assert.IsType<WelcomeMessage>(await ReceiveAsync(intruder));
        Assert.DoesNotContain("priv/room1", welcome.Channels);

        // Explicit SUBSCRIBE should also be rejected
        await SendAsync(intruder, new SubscribeMessage("priv/room1", null));
        ErrorMessage subError = Assert.IsType<ErrorMessage>(await ReceiveAsync(intruder));
        Assert.Equal("ACCESS_DENIED", subError.Code);

        await admin.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
        await intruder.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task CreateChannel_Private_RejectsUninvitedPublish()
    {
        using WebSocket admin = await ConnectAsync();
        await SendAsync(admin, new HelloMessage("admin-2", [], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(admin);
        await SendAsync(admin, new CreateChannelMessage("priv/room2", "private", []));
        await ReceiveAsync(admin); // ACK

        using WebSocket intruder = await ConnectAsync();
        await SendAsync(intruder, new HelloMessage("intruder-2", [], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(intruder); // WELCOME

        await SendAsync(intruder, new PublishMessage("priv/room2", CreateEvent("priv/room2", clientId: "intruder-2")));
        ErrorMessage error = Assert.IsType<ErrorMessage>(await ReceiveAsync(intruder));
        Assert.Equal("ACCESS_DENIED", error.Code);

        await admin.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
        await intruder.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task CreateChannel_Private_AllowsInvitedMember()
    {
        using WebSocket admin = await ConnectAsync();
        await SendAsync(admin, new HelloMessage("admin-3", [], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(admin);
        await SendAsync(admin, new CreateChannelMessage("priv/room3", "private", ["member-3"]));
        await ReceiveAsync(admin); // ACK

        using WebSocket member = await ConnectAsync();
        await SendAsync(member, new HelloMessage("member-3", ["priv/room3"], new Dictionary<string, long>(), ProtocolVersion.Current));
        WelcomeMessage welcome = Assert.IsType<WelcomeMessage>(await ReceiveAsync(member));
        Assert.Contains("priv/room3", welcome.Channels);

        await SendAsync(member, new PublishMessage("priv/room3", CreateEvent("priv/room3", clientId: "member-3")));
        AckMessage ack = Assert.IsType<AckMessage>(await ReceiveAsync(member));
        Assert.Equal("priv/room3", ack.ChannelId);

        // Admin was auto-subscribed on CreateChannel; drain the broadcast event before closing
        EventMessage broadcast = Assert.IsType<EventMessage>(await ReceiveAsync(admin));
        Assert.Equal("priv/room3", broadcast.ChannelId);

        await admin.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
        await member.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task GrantAccess_NonAdmin_ReturnsAccessDenied()
    {
        using WebSocket admin = await ConnectAsync();
        await SendAsync(admin, new HelloMessage("admin-4", [], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(admin);
        await SendAsync(admin, new CreateChannelMessage("priv/room4", "private", ["member-4"]));
        await ReceiveAsync(admin); // ACK

        // member is invited (can access) but is not admin, so can't grant access to others
        using WebSocket member = await ConnectAsync();
        await SendAsync(member, new HelloMessage("member-4", [], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(member); // WELCOME

        await SendAsync(member, new GrantAccessMessage("priv/room4", "outsider-4", "member"));
        ErrorMessage error = Assert.IsType<ErrorMessage>(await ReceiveAsync(member));
        Assert.Equal("ACCESS_DENIED", error.Code);

        // Admin can grant
        await SendAsync(admin, new GrantAccessMessage("priv/room4", "outsider-4", "member"));
        Assert.IsType<AckMessage>(await ReceiveAsync(admin));

        // Now outsider can access
        using WebSocket outsider = await ConnectAsync();
        await SendAsync(outsider, new HelloMessage("outsider-4", ["priv/room4"], new Dictionary<string, long>(), ProtocolVersion.Current));
        WelcomeMessage welcome = Assert.IsType<WelcomeMessage>(await ReceiveAsync(outsider));
        Assert.Contains("priv/room4", welcome.Channels);

        await admin.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
        await member.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
        await outsider.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task CreateChannel_Duplicate_ReturnsChannelExists()
    {
        using WebSocket admin = await ConnectAsync();
        await SendAsync(admin, new HelloMessage("admin-5", [], new Dictionary<string, long>(), ProtocolVersion.Current));
        await ReceiveAsync(admin);

        await SendAsync(admin, new CreateChannelMessage("priv/room5", "private", []));
        Assert.IsType<AckMessage>(await ReceiveAsync(admin));

        await SendAsync(admin, new CreateChannelMessage("priv/room5", "private", []));
        ErrorMessage error = Assert.IsType<ErrorMessage>(await ReceiveAsync(admin));
        Assert.Equal("CHANNEL_EXISTS", error.Code);

        await admin.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task Publish_RejectsEventWithMismatchedClientId()
    {
        using WebSocket ws = await ConnectAsync();

        await SendAsync(ws, new HelloMessage(
            ClientId: "alice",
            Channels: ["sig/mismatch"],
            LastSequences: new Dictionary<string, long>(),
            ProtocolVersion.Current));
        await ReceiveAsync(ws); // WELCOME

        // Try to publish an event claiming to be from "bob"
        VestaEvent spoofed = CreateEvent("sig/mismatch", clientId: "bob");
        await SendAsync(ws, new PublishMessage("sig/mismatch", spoofed));

        ErrorMessage error = Assert.IsType<ErrorMessage>(await ReceiveAsync(ws));
        Assert.Equal("CLIENT_ID_MISMATCH", error.Code);

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    // --- Helpers ---

    private async Task<WebSocket> ConnectAsync()
    {
        Microsoft.AspNetCore.TestHost.WebSocketClient wsClient = _factory.Server.CreateWebSocketClient();
        return await wsClient.ConnectAsync(
            new Uri(_factory.Server.BaseAddress, "/ws"),
            CancellationToken.None);
    }

    private static async Task SendAsync(WebSocket ws, ProtocolMessage message)
    {
        byte[] bytes = JsonSerializer.SerializeToUtf8Bytes<ProtocolMessage>(message, JsonOptions);
        await ws.SendAsync(bytes.AsMemory(), WebSocketMessageType.Text, true, CancellationToken.None);
    }

    private static async Task<ProtocolMessage?> ReceiveAsync(WebSocket ws, CancellationToken cancellationToken = default)
    {
        byte[] buffer = new byte[16384];
        using MemoryStream stream = new();

        ValueWebSocketReceiveResult result;
        do
        {
            result = await ws.ReceiveAsync(buffer.AsMemory(), cancellationToken);

            if (result.MessageType == WebSocketMessageType.Close)
                return null;

            stream.Write(buffer, 0, result.Count);
        }
        while (!result.EndOfMessage);

        stream.Position = 0;
        return await JsonSerializer.DeserializeAsync<ProtocolMessage>(stream, JsonOptions, cancellationToken);
    }

    private static VestaEvent CreateEvent(
        string channelId,
        string eventType = "test.message",
        string clientId = "test-client-id-123456")
    {
        JsonElement payload = JsonDocument.Parse("""{"text":"hello"}""").RootElement;
        return new VestaEvent(
            Id: Guid.NewGuid(),
            ChannelId: channelId,
            Timestamp: DateTimeOffset.UtcNow,
            ClientId: clientId,
            EventType: eventType,
            Payload: payload
        );
    }

    // Protocol-namespace enforcement (vesta/*)

    [Fact]
    public async Task Publish_ToProtocolChannel_WithNonProtocolEventType_IsRejected()
    {
        using WebSocket ws = await ConnectAsync();
        await SendAsync(ws, new HelloMessage(
            ClientId: "test-client-001",
            Channels: [],
            LastSequences: new Dictionary<string, long>(),
            ProtocolVersion.Current));
        await ReceiveAsync(ws); // WELCOME

        // App-typed event into a vesta/* channel: must be rejected.
        VestaEvent evt = CreateEvent("vesta/identity/abc123def", eventType: "app.todo.add", clientId: "test-client-001");
        await SendAsync(ws, new PublishMessage("vesta/identity/abc123def", evt));

        ProtocolMessage? response = await ReceiveAsync(ws);
        ErrorMessage err = Assert.IsType<ErrorMessage>(response);
        Assert.Equal("PROTOCOL_NAMESPACE_RESERVED", err.Code);

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task Publish_ToProtocolChannel_WithProtocolEventType_IsAccepted()
    {
        using WebSocket ws = await ConnectAsync();
        await SendAsync(ws, new HelloMessage(
            ClientId: "test-client-001",
            Channels: [],
            LastSequences: new Dictionary<string, long>(),
            ProtocolVersion.Current));
        await ReceiveAsync(ws); // WELCOME

        VestaEvent evt = CreateEvent("vesta/identity/abc123def", eventType: "vesta.identity.announce", clientId: "test-client-001");
        await SendAsync(ws, new PublishMessage("vesta/identity/abc123def", evt));

        ProtocolMessage? response = await ReceiveAsync(ws);
        Assert.IsType<AckMessage>(response);

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }

    [Fact]
    public async Task CreateChannel_InProtocolNamespace_IsRejected()
    {
        using WebSocket ws = await ConnectAsync();
        await SendAsync(ws, new HelloMessage(
            ClientId: "test-client-001",
            Channels: [],
            LastSequences: new Dictionary<string, long>(),
            ProtocolVersion.Current));
        await ReceiveAsync(ws); // WELCOME

        await SendAsync(ws, new CreateChannelMessage("vesta/identity/abc123def", Visibility: "private", InitialMembers: []));

        ProtocolMessage? response = await ReceiveAsync(ws);
        ErrorMessage err = Assert.IsType<ErrorMessage>(response);
        Assert.Equal("PROTOCOL_NAMESPACE_RESERVED", err.Code);

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", CancellationToken.None);
    }
}
