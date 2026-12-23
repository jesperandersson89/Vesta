using System.Collections.Concurrent;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Vesta;

namespace VestaClient.Tests;

/// <summary>The SDK's side of protocol versions, against a relay that sends exactly the given frames.</summary>
public class VersionHandshakeTests
{
    private const string Welcome =
        """{"type":"WELCOME","serverId":"s","channels":["app/x"],"protocolVersion":1,"features":[],"epoch":"e","latestSequences":{},"privateChannels":[]}""";

    private const string Unknown = """{"type":"FROM_THE_FUTURE","x":1}""";

    [Fact]
    public async Task Connect_ToANewerRelay_Works()
    {
        await using ScriptedRelay relay = await ScriptedRelay.StartAsync(
            Welcome.Replace("\"protocolVersion\":1", "\"protocolVersion\":99"));
        await using VestaConnection connection = CreateConnection(relay.Url);

        await connection.ConnectAsync(relay.Url, ["app/x"]);

        Assert.True(connection.IsConnected);
    }

    [Fact]
    public async Task Connect_ToAnOlderRelay_FailsWithTheReason()
    {
        await using ScriptedRelay relay = await ScriptedRelay.StartAsync("""{"type":"WELCOME","serverId":"s","channels":[]}""");
        await using VestaConnection connection = CreateConnection(relay.Url);

        RelaysExhaustedException exception = await Assert.ThrowsAsync<RelaysExhaustedException>(
            () => connection.ConnectAsync(relay.Url, ["app/x"]));

        string reason = Assert.Single(exception.Info.Attempts).Reason;
        Assert.StartsWith("PROTOCOL_VERSION_MISMATCH: ", reason);
        Assert.EndsWith("Upgrade the relay.", reason);
    }

    [Fact]
    public async Task Connect_AnnouncesItsVersionsAndSkipsMessagesItDoesNotKnow()
    {
        await using ScriptedRelay relay = await ScriptedRelay.StartAsync(
            Unknown, Welcome, Unknown, """{"type":"ERROR","code":"LAST","message":"m"}""");
        await using VestaConnection connection = CreateConnection(relay.Url);
        TaskCompletionSource<string> last = new(TaskCreationOptions.RunContinuationsAsynchronously);
        connection.OnError += error => last.TrySetResult(error.Code);

        await connection.ConnectAsync(relay.Url, ["app/x"]);

        Assert.Equal("LAST", await last.Task.WaitAsync(TimeSpan.FromSeconds(5)));
        Assert.True(connection.IsConnected);
        JsonElement hello = JsonDocument.Parse(relay.Received.First()).RootElement;
        Assert.Equal(1, hello.GetProperty("protocolVersion").GetInt32());
        Assert.Matches(@"^vesta-dotnet/\d+\.\d+\.\d+$", hello.GetProperty("client").GetString());
    }

    private static VestaConnection CreateConnection(Uri relay)
    {
        VestaAppConfig config = new("app", new byte[32], [relay]);
        return new VestaConnection("client", config, relayDirectory: new RelayDirectory(config));
    }

    /// <summary>Answers the first message with the given frames, then stays silent.</summary>
    private sealed class ScriptedRelay(WebApplication app, ConcurrentQueue<string> received, Uri url) : IAsyncDisposable
    {
        public Uri Url => url;
        public ConcurrentQueue<string> Received => received;

        public static async Task<ScriptedRelay> StartAsync(params string[] frames)
        {
            WebApplicationBuilder builder = WebApplication.CreateSlimBuilder();
            builder.WebHost.UseUrls("http://127.0.0.1:0");
            WebApplication app = builder.Build();
            app.UseWebSockets();
            ConcurrentQueue<string> received = new();
            app.Map("/ws", async (HttpContext context) =>
            {
                using WebSocket socket = await context.WebSockets.AcceptWebSocketAsync();
                byte[] buffer = new byte[16384];
                WebSocketReceiveResult result = await socket.ReceiveAsync(new ArraySegment<byte>(buffer), default);
                received.Enqueue(Encoding.UTF8.GetString(buffer, 0, result.Count));
                foreach (string frame in frames)
                    await socket.SendAsync(Encoding.UTF8.GetBytes(frame), WebSocketMessageType.Text, true, default);

                while (result.MessageType != WebSocketMessageType.Close)
                    result = await socket.ReceiveAsync(new ArraySegment<byte>(buffer), default);
                await socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, null, default);
            });

            await app.StartAsync();
            Uri http = new(app.Urls.First());
            return new ScriptedRelay(app, received, new Uri($"ws://{http.Host}:{http.Port}/ws"));
        }

        public async ValueTask DisposeAsync()
        {
            using CancellationTokenSource impatient = new(TimeSpan.FromSeconds(1));
            await app.StopAsync(impatient.Token);
            await app.DisposeAsync();
        }
    }
}
