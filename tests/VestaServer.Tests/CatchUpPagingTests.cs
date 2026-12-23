using System.Net.WebSockets;
using System.Text.Json;
using Microsoft.AspNetCore.Mvc.Testing;
using Vesta;

namespace VestaServer.Tests;

public class CatchUpPagingTests : IClassFixture<WebApplicationFactory<Program>>
{
    private const int PageSize = 3;
    private static readonly JsonSerializerOptions JsonOptions = VestaJsonOptions.Default;
    private readonly WebApplicationFactory<Program> _factory;

    public CatchUpPagingTests(WebApplicationFactory<Program> factory)
    {
        _factory = factory.WithWebHostBuilder(builder =>
        {
            builder.UseSetting("UseInMemoryStore", "true");
            builder.UseSetting("Protocol:MaxFetchLimit", PageSize.ToString());
        });
    }

    [Fact]
    public async Task Hello_CatchUp_WithBacklogLargerThanPage_DeliversAllEventsInPages()
    {
        const string channel = "chat/paged-hello";
        using WebSocket publisher = await ConnectAsync();
        await PublishManyAsync(publisher, channel, count: 7);

        using WebSocket latecomer = await ConnectAsync();
        await SendAsync(latecomer, new HelloMessage(
            "latecomer-001", [channel], new Dictionary<string, long> { [channel] = 0 }, ProtocolVersion.Current));
        Assert.IsType<WelcomeMessage>(await ReceiveAsync(latecomer));

        List<long> sequences = await ReadBatchesAsync(latecomer, expectedEvents: 7);

        Assert.Equal(Enumerable.Range(1, 7).Select(i => (long)i), sequences);
    }

    [Theory]
    [InlineData(5, new long[] { })]
    [InlineData(3, new long[] { 4, 5 })]
    [InlineData(100, new long[] { 1, 2, 3, 4, 5 })]
    public async Task Hello_WithoutEpochPositions_CatchesUpFromLastSequence_OrFromTheStartWhenAhead(long last, long[] expected)
    {
        string channel = $"chat/ahead-{last}";
        using WebSocket publisher = await ConnectAsync();
        await PublishManyAsync(publisher, channel, count: 5);

        using WebSocket reader = await ConnectAsync();
        await SendAsync(reader, new HelloMessage(
            "reader-001", [channel], new Dictionary<string, long> { [channel] = last }, ProtocolVersion.Current));

        WelcomeMessage welcome = Assert.IsType<WelcomeMessage>(await ReceiveAsync(reader));
        Assert.Equal(5, welcome.LatestSequences![channel]);
        Assert.Equal(expected, await ReadBatchesAsync(reader, expected.Length));
        await AssertNothingPendingAsync(reader);
    }

    [Fact]
    public async Task Hello_WithEpochPositions_UsesOnlyTheEntryForThisRelay()
    {
        const string channel = "chat/epochs";
        using WebSocket publisher = await ConnectAsync();
        WelcomeMessage welcome = await PublishManyAsync(publisher, channel, count: 5);

        using WebSocket returning = await ConnectAsync();
        await SendAsync(returning, HelloWithPositions(channel, (welcome.Epoch!, 4), ("other", 2)));
        Assert.IsType<WelcomeMessage>(await ReceiveAsync(returning));
        Assert.Equal([5L], await ReadBatchesAsync(returning, 1));
        await AssertNothingPendingAsync(returning);

        using WebSocket newcomer = await ConnectAsync();
        await SendAsync(newcomer, HelloWithPositions(channel, ("other", 2)));
        Assert.IsType<WelcomeMessage>(await ReceiveAsync(newcomer));
        Assert.Equal([1L, 2L, 3L, 4L, 5L], await ReadBatchesAsync(newcomer, 5));
    }

    private static HelloMessage HelloWithPositions(string channel, params (string Epoch, long Sequence)[] positions) => new(
        "reader-001",
        [channel],
        new Dictionary<string, long> { [channel] = 0 },
        ProtocolVersion.Current,
        Positions: positions.ToDictionary(
            p => p.Epoch,
            p => (IReadOnlyDictionary<string, long>)new Dictionary<string, long> { [channel] = p.Sequence }));

    // Replies come in order, so an empty FETCH page right away means nothing was queued before it.
    private static async Task AssertNothingPendingAsync(WebSocket ws)
    {
        await SendAsync(ws, new FetchMessage("chat/never-used", FromSequence: 1));
        EventsBatchMessage batch = Assert.IsType<EventsBatchMessage>(await ReceiveAsync(ws));
        Assert.Equal("chat/never-used", batch.ChannelId);
    }

    [Fact]
    public async Task Subscribe_FromSequence_WithBacklogLargerThanPage_DeliversAllEventsInPages()
    {
        const string channel = "chat/paged-subscribe";
        using WebSocket publisher = await ConnectAsync();
        await PublishManyAsync(publisher, channel, count: 7);

        using WebSocket reader = await ConnectAsync();
        await SendAsync(reader, new HelloMessage("reader-001", [], new Dictionary<string, long>(), ProtocolVersion.Current));
        Assert.IsType<WelcomeMessage>(await ReceiveAsync(reader));
        await SendAsync(reader, new SubscribeMessage(channel, FromSequence: 1));

        List<long> sequences = await ReadBatchesAsync(reader, expectedEvents: 7);

        Assert.Equal(Enumerable.Range(1, 7).Select(i => (long)i), sequences);
    }

    [Fact]
    public async Task Fetch_LimitAboveMax_IsClampedToMaxFetchLimit()
    {
        const string channel = "chat/paged-fetch";
        using WebSocket ws = await ConnectAsync();
        await PublishManyAsync(ws, channel, count: 7);

        await SendAsync(ws, new FetchMessage(channel, FromSequence: 1, Limit: 1000));
        EventsBatchMessage batch = Assert.IsType<EventsBatchMessage>(await ReceiveAsync(ws));

        Assert.Equal(PageSize, batch.Events.Count);
        Assert.Equal(1L, batch.Events[0].Sequence);
    }

    private async Task<WelcomeMessage> PublishManyAsync(WebSocket ws, string channel, int count)
    {
        await SendAsync(ws, new HelloMessage("publisher-001", [channel], new Dictionary<string, long>(), ProtocolVersion.Current));
        WelcomeMessage welcome = Assert.IsType<WelcomeMessage>(await ReceiveAsync(ws));

        for (int i = 0; i < count; i++)
        {
            await SendAsync(ws, new PublishMessage(channel, CreateEvent(channel, "publisher-001")));
            Assert.IsType<AckMessage>(await ReceiveAsync(ws));
        }

        return welcome;
    }

    private static async Task<List<long>> ReadBatchesAsync(WebSocket ws, int expectedEvents)
    {
        List<long> sequences = [];
        while (sequences.Count < expectedEvents)
        {
            EventsBatchMessage batch = Assert.IsType<EventsBatchMessage>(await ReceiveAsync(ws));
            Assert.InRange(batch.Events.Count, 1, PageSize);
            sequences.AddRange(batch.Events.Select(e => e.Sequence));
        }

        return sequences;
    }

    private async Task<WebSocket> ConnectAsync()
    {
        Microsoft.AspNetCore.TestHost.WebSocketClient wsClient = _factory.Server.CreateWebSocketClient();
        return await wsClient.ConnectAsync(new Uri(_factory.Server.BaseAddress, "/ws"), CancellationToken.None);
    }

    private static async Task SendAsync(WebSocket ws, ProtocolMessage message)
    {
        byte[] bytes = JsonSerializer.SerializeToUtf8Bytes<ProtocolMessage>(message, JsonOptions);
        await ws.SendAsync(bytes.AsMemory(), WebSocketMessageType.Text, true, CancellationToken.None);
    }

    private static async Task<ProtocolMessage?> ReceiveAsync(WebSocket ws)
    {
        using CancellationTokenSource timeout = new(TimeSpan.FromSeconds(10));
        byte[] buffer = new byte[16384];
        using MemoryStream stream = new();

        ValueWebSocketReceiveResult result;
        do
        {
            result = await ws.ReceiveAsync(buffer.AsMemory(), timeout.Token);
            if (result.MessageType == WebSocketMessageType.Close)
                return null;

            stream.Write(buffer, 0, result.Count);
        }
        while (!result.EndOfMessage);

        stream.Position = 0;
        return await JsonSerializer.DeserializeAsync<ProtocolMessage>(stream, JsonOptions, timeout.Token);
    }

    private static VestaEvent CreateEvent(string channelId, string clientId) => new(
        Id: Guid.NewGuid(),
        ChannelId: channelId,
        Timestamp: DateTimeOffset.UtcNow,
        ClientId: clientId,
        EventType: "test.message",
        Payload: JsonDocument.Parse("""{"text":"hello"}""").RootElement);
}
