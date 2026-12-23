using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Mvc.Testing;
using Vesta;

namespace VestaServer.Tests;

/// <summary>
/// What the relay does with peers from another version: a HELLO with a different protocol version is refused,
/// and a message it does not understand is answered without dropping the connection.
/// </summary>
public class ProtocolVersionTests : IClassFixture<WebApplicationFactory<Program>>
{
    private readonly WebApplicationFactory<Program> _factory;

    public ProtocolVersionTests(WebApplicationFactory<Program> factory)
    {
        _factory = factory.WithWebHostBuilder(builder => builder.UseSetting("UseInMemoryStore", "true"));
    }

    [Theory]
    [InlineData("", "Upgrade the client.")]
    [InlineData("\"protocolVersion\":0,", "Upgrade the client.")]
    [InlineData("\"protocolVersion\":99,", "Upgrade the relay.")]
    public async Task Hello_WithAnotherProtocolVersion_IsRefusedAndTheConnectionCloses(string field, string advice)
    {
        using WebSocket ws = await ConnectAsync();

        await SendAsync(ws, "{\"type\":\"HELLO\"," + field + "\"clientId\":\"c\",\"channels\":[\"app/x\"],\"lastSequences\":{}}");

        ErrorMessage error = Assert.IsType<ErrorMessage>(await ReceiveAsync(ws));
        Assert.Equal("PROTOCOL_VERSION_MISMATCH", error.Code);
        Assert.EndsWith(advice, error.Message);
        Assert.Null(await ReceiveAsync(ws));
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
