using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Mvc.Testing;
using Vesta;

namespace VestaServer.Tests;

/// <summary>
/// What the relay does with peers from another version: older clients are served, only a newer one is refused, and
/// a message it does not understand is answered without dropping the connection.
/// </summary>
public class ProtocolVersionTests : IClassFixture<WebApplicationFactory<Program>>
{
    private readonly WebApplicationFactory<Program> _factory;

    public ProtocolVersionTests(WebApplicationFactory<Program> factory)
    {
        _factory = factory.WithWebHostBuilder(builder => builder.UseSetting("UseInMemoryStore", "true"));
    }

    [Fact]
    public async Task Hello_FromANewerClient_IsRefusedAndTheConnectionCloses()
    {
        using WebSocket ws = await ConnectAsync();

        await SendAsync(ws, """{"type":"HELLO","protocolVersion":99,"clientId":"c","channels":["app/x"],"lastSequences":{}}""");

        ErrorMessage error = Assert.IsType<ErrorMessage>(await ReceiveAsync(ws));
        Assert.Equal("PROTOCOL_VERSION_MISMATCH", error.Code);
        Assert.EndsWith("Upgrade the relay.", error.Message);
        Assert.Null(await ReceiveAsync(ws));
    }

    /// <summary>
    /// Frames exactly as SDK 0.5.0 sent them, before protocol versions existed (identity: a private key of 32 zero
    /// bytes). Do not update them along with the protocol: if this test fails, the relay has locked out clients in use.
    /// </summary>
    [Fact]
    public async Task Session_RecordedFromSdk050_IsStillServed()
    {
        const string hello =
            """{"type":"HELLO","clientId":"E545QOZLVJFyIIjZoNdBYo","channels":["app/x"],"lastSequences":{"app/x":0},"publicKey":"O2onvM62pC1io6jQKm8Nc2UyFXcd4kOmOsBIoYtZ2ik","proofSupported":true}""";
        const string publish =
            """{"type":"PUBLISH","channelId":"app/x","event":{"id":"2e94f82b-1ab5-4b5a-9900-fba3b5da9ef2","channelId":"app/x","timestamp":"2026-12-23T04:15:49.465Z","clientId":"E545QOZLVJFyIIjZoNdBYo","eventType":"t","payload":{"n":1},"signature":"BCvEMzNtSRLT9lUwp2aHimuG6fzL3_eKvAtD4Y2kfJ3TrRGzDnb2WEgjW4ORjxYjUxMkCy_hQAULBbvbA38CBQ"}}""";

        using (WebSocket ws = await ConnectAsync())
        {
            JsonElement welcome = await HandshakeAsync(ws, hello);
            Assert.Equal("app/x", welcome.GetProperty("channels")[0].GetString());

            await SendAsync(ws, publish);
            JsonElement ack = await ReceiveJsonAsync(ws, "ACK");
            Assert.Equal("2e94f82b-1ab5-4b5a-9900-fba3b5da9ef2", ack.GetProperty("eventId").GetString());
            Assert.Equal(1, ack.GetProperty("sequence").GetInt64());
        }

        using WebSocket returning = await ConnectAsync();
        await HandshakeAsync(returning, hello);
        JsonElement missed = (await ReceiveJsonAsync(returning, "EVENTS_BATCH")).GetProperty("events")[0];
        Assert.Equal(1, missed.GetProperty("sequence").GetInt64());
        Assert.Equal("2e94f82b-1ab5-4b5a-9900-fba3b5da9ef2", missed.GetProperty("event").GetProperty("id").GetString());

        static async Task<JsonElement> HandshakeAsync(WebSocket ws, string hello)
        {
            await SendAsync(ws, hello);
            string nonce = (await ReceiveJsonAsync(ws, "CHALLENGE")).GetProperty("nonce").GetString()!;
            string proof = HelloProof.Sign(VestaIdentity.FromPrivateKey(new byte[32]), nonce);
            await SendAsync(ws, "{\"type\":\"PROVE\",\"signature\":\"" + proof + "\"}");
            return await ReceiveJsonAsync(ws, "WELCOME");
        }
    }

    [Theory]
    [InlineData("{\"type\":\"FROM_THE_FUTURE\",\"x\":1}", "UNKNOWN_MESSAGE")]
    [InlineData("{\"type\":\"SUBSCRIBE\",\"channelId\":7}", "INVALID_MESSAGE")]
    [InlineData("{\"channelId\":\"app/x\"}", "INVALID_MESSAGE")]
    [InlineData("[]", "INVALID_MESSAGE")]
    [InlineData("not json", "INVALID_MESSAGE")]
    public async Task Message_TheRelayCannotUse_IsAnsweredAndTheConnectionStaysUsable(string message, string code)
    {
        using WebSocket ws = await ConnectAsync();

        await SendAsync(ws, message);
        Assert.Equal(code, Assert.IsType<ErrorMessage>(await ReceiveAsync(ws)).Code);

        await SendAsync(ws, "{\"type\":\"HELLO\",\"protocolVersion\":1,\"clientId\":\"c\",\"channels\":[],\"lastSequences\":{}}");
        WelcomeMessage welcome = Assert.IsType<WelcomeMessage>(await ReceiveAsync(ws));
        Assert.Equal(1, welcome.ProtocolVersion);
    }

    private async Task<WebSocket> ConnectAsync()
        => await _factory.Server.CreateWebSocketClient()
            .ConnectAsync(new Uri(_factory.Server.BaseAddress, "/ws"), CancellationToken.None);

    private static Task SendAsync(WebSocket ws, string json)
        => ws.SendAsync(Encoding.UTF8.GetBytes(json), WebSocketMessageType.Text, true, CancellationToken.None);

    /// <summary>The next frame of <paramref name="type"/> as raw JSON, skipping others.</summary>
    private static async Task<JsonElement> ReceiveJsonAsync(WebSocket ws, string type)
    {
        using CancellationTokenSource timeout = new(TimeSpan.FromSeconds(10));
        byte[] buffer = new byte[16384];
        while (true)
        {
            WebSocketReceiveResult result = await ws.ReceiveAsync(new ArraySegment<byte>(buffer), timeout.Token);
            JsonElement message = JsonDocument.Parse(Encoding.UTF8.GetString(buffer, 0, result.Count)).RootElement;
            if (message.GetProperty("type").GetString() == type)
                return message;
        }
    }

    private static async Task<ProtocolMessage?> ReceiveAsync(WebSocket ws)
    {
        using CancellationTokenSource timeout = new(TimeSpan.FromSeconds(10));
        byte[] buffer = new byte[16384];
        WebSocketReceiveResult result = await ws.ReceiveAsync(new ArraySegment<byte>(buffer), timeout.Token);
        return result.MessageType == WebSocketMessageType.Close
            ? null
            : JsonSerializer.Deserialize<ProtocolMessage>(buffer.AsSpan(0, result.Count), VestaJsonOptions.Default);
    }
}
