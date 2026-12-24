using System.Net;
using System.Net.Sockets;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.Extensions.DependencyInjection;
using Vesta;
using VestaServer.Storage;

namespace VestaClient.Tests;

/// <summary>The real relay on a loopback port, with an in-memory database that dies with it.</summary>
internal sealed class LoopbackRelay : IAsyncDisposable
{
    private readonly WebApplicationFactory<Program> _factory;

    public Uri Url { get; }

    private LoopbackRelay(WebApplicationFactory<Program> factory, int port)
    {
        _factory = factory;
        Url = new Uri($"ws://127.0.0.1:{port}/ws");
    }

    public static LoopbackRelay Start(int? port = null, params (string Key, string Value)[] settings)
    {
        int chosen = port ?? FreePort();
        WebApplicationFactory<Program> factory = new WebApplicationFactory<Program>().WithWebHostBuilder(builder =>
        {
            builder.UseSetting("UseInMemoryStore", "true");
            foreach ((string key, string value) in settings) builder.UseSetting(key, value);
        });
        factory.UseKestrel(options => options.Listen(IPAddress.Loopback, chosen));
        factory.StartServer();
        return new LoopbackRelay(factory, chosen);
    }

    public IAppStore Apps => _factory.Services.GetRequiredService<IAppStore>();

    /// <summary>What a client joining now would get.</summary>
    public Task<IReadOnlyList<SequencedEvent>> EventsAsync(string channelId)
        => _factory.Services.GetRequiredService<IEventStore>().GetEventsAsync(channelId, 0, 1000);

    public ValueTask DisposeAsync() => _factory.DisposeAsync();

    private static int FreePort()
    {
        using TcpListener listener = new(IPAddress.Loopback, 0);
        listener.Start();
        return ((IPEndPoint)listener.LocalEndpoint).Port;
    }
}
