using System.Collections.Concurrent;
using System.Net.WebSockets;
using System.Text.Json;
using Vesta;

namespace VestaServer.Connections;

/// <summary>
/// Represents a single connected WebSocket client.
/// Handles low-level send/receive of protocol messages over the socket.
/// </summary>
public sealed class ClientConnection : IDisposable
{
    private readonly WebSocket _socket;
    private readonly JsonSerializerOptions _jsonOptions = VestaJsonOptions.Default;
    private readonly SemaphoreSlim _sendLock = new(1, 1);

    public string ConnectionId { get; } = Guid.NewGuid().ToString("N")[..12];
    public string? ClientId { get; set; }

    /// <summary>Name and version of the client software from HELLO, or null when it sent none that is usable.</summary>
    public string? Software { get; set; }

    public byte[]? PublicKey { get; set; }
    public HashSet<string> Subscriptions { get; } = [];

    /// <summary>Channels whose visibility this client has been told, so each publish does not look it up again.</summary>
    public HashSet<string> ReportedVisibility { get; } = [];

    /// <summary>
    /// Apps this connection has joined (first SUBSCRIBE, CREATE_CHANNEL or PUBLISH in the namespace),
    /// for <c>max_connections</c>. Concurrent so other connections can count it; lives until disconnect.
    /// </summary>
    public ConcurrentDictionary<string, byte> JoinedApps { get; } = new();

    /// <summary>The registered app this client named in HELLO or registered itself; null for clients that named none.</summary>
    public string? AppId { get; set; }

    /// <summary>
    /// True when this connection's verified public key matched an entry in
    /// <c>Admin:BootstrapPublicKeys</c>. Gates admin-only protocol messages
    /// such as <c>DELETE_CHANNEL</c>. Set during HELLO; never changes for
    /// the lifetime of the connection.
    /// </summary>
    public bool IsAdmin { get; set; }

    /// <summary>
    /// True once the client answered a CHALLENGE with a valid signature, i.e. it proved it holds the
    /// private key for <see cref="ClientId"/>. Reset by every HELLO.
    /// </summary>
    public bool Authenticated { get; set; }

    /// <summary>A HELLO waiting for its PROVE; the connection has no identity until it completes.</summary>
    public PendingHello? PendingHello { get; set; }

    public ClientConnection(WebSocket socket)
    {
        _socket = socket;
    }

    /// <summary>
    /// Sends a protocol message to this client. Thread-safe via semaphore.
    /// </summary>
    public async Task SendAsync(ProtocolMessage message, CancellationToken cancellationToken = default)
    {
        byte[] bytes = JsonSerializer.SerializeToUtf8Bytes<ProtocolMessage>(message, _jsonOptions);

        await _sendLock.WaitAsync(cancellationToken);
        try
        {
            await _socket.SendAsync(
                new ArraySegment<byte>(bytes),
                WebSocketMessageType.Text,
                endOfMessage: true,
                cancellationToken);
        }
        finally
        {
            _sendLock.Release();
        }
    }

    /// <summary>
    /// Receives the next protocol message from this client.
    /// Returns null if the connection is closed, and an <see cref="UnknownMessage"/> for a type this relay does
    /// not know. Throws <see cref="JsonException"/> when the frame is not a valid message; the connection is
    /// still usable then.
    /// </summary>
    public async Task<ProtocolMessage?> ReceiveAsync(CancellationToken cancellationToken = default)
    {
        byte[] buffer = new byte[8192];
        using MemoryStream stream = new();

        WebSocketReceiveResult result;
        do
        {
            result = await _socket.ReceiveAsync(
                new ArraySegment<byte>(buffer), cancellationToken);

            if (result.MessageType == WebSocketMessageType.Close)
            {
                // Respond to the close handshake
                if (_socket.State == WebSocketState.CloseReceived)
                {
                    await _socket.CloseOutputAsync(
                        WebSocketCloseStatus.NormalClosure, "Closing", CancellationToken.None);
                }
                return null;
            }

            stream.Write(buffer, 0, result.Count);
        }
        while (!result.EndOfMessage);

        return ProtocolMessage.Parse(stream.GetBuffer().AsMemory(0, (int)stream.Length));
    }

    /// <summary>
    /// Discards input until the peer has closed. Call after <see cref="DisconnectAsync"/>, so that the socket is
    /// not torn down before the peer has read the notice.
    /// </summary>
    public async Task DrainAsync(CancellationToken cancellationToken = default)
    {
        byte[] buffer = new byte[1024];
        while (_socket.State == WebSocketState.CloseSent)
        {
            await _socket.ReceiveAsync(new ArraySegment<byte>(buffer), cancellationToken);
        }
    }

    /// <summary>
    /// Gracefully closes the WebSocket connection.
    /// </summary>
    public async Task CloseAsync(string reason = "Server closing connection", CancellationToken cancellationToken = default)
    {
        if (_socket.State == WebSocketState.Open || _socket.State == WebSocketState.CloseReceived)
        {
            await _socket.CloseAsync(WebSocketCloseStatus.NormalClosure, reason, cancellationToken);
        }
    }

    public bool IsOpen => _socket.State == WebSocketState.Open;

    /// <summary>
    /// Operator-initiated disconnect: sends <paramref name="notice"/>, starts the close handshake
    /// without waiting on the peer (the receive loop is still running on this socket), and aborts
    /// the socket if the peer has not finished closing within <paramref name="grace"/>.
    /// </summary>
    public async Task DisconnectAsync(ProtocolMessage notice, string reason, TimeSpan grace)
    {
        try
        {
            using CancellationTokenSource timeout = new(grace);
            await SendAsync(notice, timeout.Token);
            if (_socket.State is WebSocketState.Open or WebSocketState.CloseReceived)
                await _socket.CloseOutputAsync(WebSocketCloseStatus.PolicyViolation, reason, timeout.Token);
        }
        catch (Exception ex) when (ex is WebSocketException or ObjectDisposedException or OperationCanceledException)
        {
            // Peer already gone or too slow; the abort below finishes the job.
        }

        _ = AbortAfterAsync(grace);
    }

    private async Task AbortAfterAsync(TimeSpan grace)
    {
        await Task.Delay(grace);
        try
        {
            if (_socket.State is not (WebSocketState.Closed or WebSocketState.Aborted))
                _socket.Abort();
        }
        catch (ObjectDisposedException)
        {
        }
    }

    public void Dispose()
    {
        _sendLock.Dispose();
        _socket.Dispose();
    }
}

/// <summary>State of a HELLO that is waiting for the client to answer its CHALLENGE.</summary>
public sealed record PendingHello(HelloMessage Hello, byte[] PublicKey, string Nonce, DateTimeOffset ExpiresAt);
