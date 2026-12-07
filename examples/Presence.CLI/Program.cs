using System.Text.Json;
using Presence.CLI;
using Vesta;

const int HeartbeatIntervalSeconds = 5;
const int TtlSeconds = 15; // 3x the heartbeat interval; a user is considered offline after this

string serverUrl = Environment.GetEnvironmentVariable("VESTA_RELAY_URL")
    ?? (args.FirstOrDefault(a => !a.StartsWith("--", StringComparison.Ordinal)) ?? "ws://localhost:5150/ws");
string[] positionalArgs = args.Where(a => !a.StartsWith("--", StringComparison.Ordinal)).ToArray();
string appName = positionalArgs.Length > 1 ? positionalArgs[1] : "vesta-presence";
// --register: register the app namespace once on connect. Opt-in, because REGISTER_APP fails with
// DUPLICATE_APP if already registered, so it must not run unconditionally on every start.
bool registerOnStart = args.Contains("--register", StringComparer.OrdinalIgnoreCase);
// App namespace = the first channel segment. Set VESTA_APP_ID to the app id you
// provisioned in Atrium so the channel is scoped under it. Defaults to "presence".
string appId = Environment.GetEnvironmentVariable("VESTA_APP_ID") ?? "presence";
string channel = $"{appId}/{appName}";

Console.Write("Enter your display name: ");
string? username = Console.ReadLine()?.Trim();
if (string.IsNullOrWhiteSpace(username))
{
    Console.WriteLine("Display name cannot be empty.");
    return;
}

string vestaDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".vesta");
Directory.CreateDirectory(vestaDir);

// VESTA_IDENTITY_FILE lets you point at an identity downloaded from Atrium
// (the app-owner key) instead of a per-user key generated locally.
string identityPath = Environment.GetEnvironmentVariable("VESTA_IDENTITY_FILE")
    ?? Path.Combine(vestaDir, $"presence-{appName}-{username}-identity.json");
string dbPath = Path.Combine(vestaDir, $"presence-{appName}-{username}.db");
string snapshotDbPath = Path.Combine(vestaDir, $"presence-{appName}-{username}-snapshots.db");

VestaIdentity identity = VestaIdentity.LoadOrCreate(identityPath);
string clientId = identity.ClientId;

// The relay-independence trust anchor: VESTA_APP_OWNER_KEY (base64url) if set, otherwise this
// client's own public key. The relay comes from VESTA_RELAY_URL / the positional arg.
string ownerKey = Environment.GetEnvironmentVariable("VESTA_APP_OWNER_KEY") ?? Base64Url.Encode(identity.PublicKey);
VestaAppConfig appConfig = new(appId, ownerKey, serverUrl);

using SqliteClientEventStore localStore = new($"Data Source={dbPath}");
using SqliteProjectionStore snapshotStore = new($"Data Source={snapshotDbPath}");

PresenceState presence = new();

// Restore last-known projection so the UI shows known users instantly on boot
// instead of waiting for a full channel replay.
ProjectionSnapshot? savedSnapshot = await snapshotStore.LoadAsync(channel, "presence");
if (savedSnapshot is not null)
{
    presence.Restore(savedSnapshot);
}

// Display state, declared here so the lambdas below can close over it.
object _displayLock = new();
string? lastLimitNotice = null;

bool isConnected = false;

await using VestaConnection connection = new(identity, appConfig, localStore)
{
    AutoReconnect = true
};

connection.OnEvent += (EventMessage evt) =>
{
    presence.Apply(new SequencedEvent(evt.Event, evt.Sequence, evt.ReceivedAt));
    RedrawDisplay();
};

connection.OnEventsBatch += (EventsBatchMessage batch) =>
{
    foreach (SequencedEvent seq in batch.Events)
    {
        presence.Apply(seq);
    }
    RedrawDisplay();
};

connection.OnDisconnected += (_) =>
{
    isConnected = false;
    RedrawDisplay();
};

connection.OnReconnected += () =>
{
    isConnected = true;
    _ = SendHeartbeatAsync();
    RedrawDisplay();
};

connection.OnLimited += (VestaLimitNotice notice) =>
{
    lastLimitNotice = $"{notice.Code}: {notice.Message}";
    RedrawDisplay();
};

Console.Clear();

try
{
    await connection.ConnectAsync(channels: [channel]);
    isConnected = true;
    if (registerOnStart)
    {
        await connection.RegisterAppAsync(appId);
    }
}
catch (Exception ex)
{
    Console.ForegroundColor = ConsoleColor.Yellow;
    Console.WriteLine($"Could not connect to {serverUrl}: {ex.Message}");
    Console.WriteLine("Retrying automatically...");
    Console.ResetColor();
}

// Announce ourselves
if (isConnected)
{
    await SendHeartbeatAsync();
}

RedrawDisplay();

// Background heartbeat loop
using CancellationTokenSource cts = new();
Console.CancelKeyPress += (_, e) =>
{
    e.Cancel = true;
    cts.Cancel();
};

Task heartbeatLoop = Task.Run(async () =>
{
    while (!cts.Token.IsCancellationRequested)
    {
        try { await Task.Delay(TimeSpan.FromSeconds(HeartbeatIntervalSeconds), cts.Token); }
        catch (OperationCanceledException) { break; }

        if (isConnected)
        {
            await SendHeartbeatAsync();
        }
    }
});

// Background expiry checker
Task expiryLoop = Task.Run(async () =>
{
    while (!cts.Token.IsCancellationRequested)
    {
        try { await Task.Delay(TimeSpan.FromSeconds(1), cts.Token); }
        catch (OperationCanceledException) { break; }

        bool changed = presence.ExpireStaleUsers(DateTimeOffset.UtcNow);
        if (changed)
        {
            RedrawDisplay();
        }
    }
});

// Wait for Ctrl+C
await Task.WhenAll(heartbeatLoop, expiryLoop);

// Graceful shutdown
// Save snapshot so the next launch can resume from this point.
await snapshotStore.SaveAsync(channel, "presence", presence.Snapshot());

if (isConnected)
{
    JsonElement byePayload = JsonDocument.Parse(
        JsonSerializer.Serialize(new { username })).RootElement;

    VestaEvent byeEvt = new(
        Id: Guid.NewGuid(),
        ChannelId: channel,
        Timestamp: DateTimeOffset.UtcNow,
        ClientId: clientId,
        EventType: "app.presence.bye",
        Payload: byePayload);

    await connection.PublishAsync(byeEvt);
    await Task.Delay(100); // Let the message send before closing
    await connection.DisconnectAsync();
}

Console.Clear();
Console.WriteLine($"\nGoodbye, {username}!");


async Task SendHeartbeatAsync()
{
    JsonElement payload = JsonDocument.Parse(
        JsonSerializer.Serialize(new { username, status = "online" })).RootElement;

    JsonElement metadata = JsonDocument.Parse(
        JsonSerializer.Serialize(new { ttlSeconds = TtlSeconds })).RootElement;

    VestaEvent evt = new(
        Id: Guid.NewGuid(),
        ChannelId: channel,
        Timestamp: DateTimeOffset.UtcNow,
        ClientId: clientId,
        EventType: "app.presence.heartbeat",
        Payload: payload,
        Replace: true,
        Metadata: metadata);

    // Apply our own heartbeat locally immediately (server won't echo it to us)
    presence.Apply(evt);

    await connection.PublishAsync(evt);
}

void RedrawDisplay()
{
    lock (_displayLock)
    {
        Console.Clear();

        // Header
        string statusDot = isConnected ? "●" : "○";
        ConsoleColor dotColor = isConnected ? ConsoleColor.Green : ConsoleColor.Yellow;
        Console.Write("  ");
        Console.ForegroundColor = dotColor;
        Console.Write(statusDot);
        Console.ResetColor();
        Console.Write("  Who's Online");
        Console.ForegroundColor = ConsoleColor.DarkGray;
        string statusLabel = isConnected ? "live" : "offline";
        Console.WriteLine($"  [{appName}] [{statusLabel}]");
        Console.ResetColor();

        Console.ForegroundColor = ConsoleColor.DarkGray;
        Console.WriteLine($"  {new string('─', 42)}");
        Console.ResetColor();

        IReadOnlyList<PresenceEntry> users = presence.AllUsers;

        if (users.Count == 0)
        {
            Console.ForegroundColor = ConsoleColor.DarkGray;
            Console.WriteLine("  (no one has been seen yet)");
            Console.ResetColor();
        }
        else
        {
            foreach (PresenceEntry user in users)
            {
                bool isSelf = user.ClientId == clientId;
                TimeSpan ago = DateTimeOffset.UtcNow - user.LastSeen;
                string seenLabel = ago.TotalSeconds < 2 ? "just now"
                    : ago.TotalSeconds < 60 ? $"{(int)ago.TotalSeconds}s ago"
                    : ago.TotalMinutes < 60 ? $"{(int)ago.TotalMinutes}m ago"
                    : $"{(int)ago.TotalHours}h ago";

                Console.Write("  ");

                if (user.Online)
                {
                    Console.ForegroundColor = ConsoleColor.Green;
                    Console.Write("● ");
                    Console.ResetColor();

                    if (isSelf)
                    {
                        Console.ForegroundColor = ConsoleColor.White;
                        Console.Write($"{user.Username} ");
                        Console.ForegroundColor = ConsoleColor.DarkGray;
                        Console.WriteLine("(you)");
                    }
                    else
                    {
                        Console.ForegroundColor = ConsoleColor.Cyan;
                        Console.Write($"{user.Username,-24}");
                        Console.ForegroundColor = ConsoleColor.DarkGray;
                        Console.WriteLine($"  {seenLabel}");
                    }
                }
                else
                {
                    Console.ForegroundColor = ConsoleColor.DarkGray;
                    Console.Write("○ ");
                    Console.Write($"{user.Username,-24}");
                    Console.WriteLine($"  last seen {seenLabel}");
                }

                Console.ResetColor();
            }
        }

        Console.ForegroundColor = ConsoleColor.DarkGray;
        Console.WriteLine($"\n  Heartbeat every {HeartbeatIntervalSeconds}s · TTL {TtlSeconds}s · Press Ctrl+C to quit");
        Console.ResetColor();

        if (lastLimitNotice is not null)
        {
            Console.ForegroundColor = ConsoleColor.Red;
            Console.WriteLine($"  [LIMITED] {lastLimitNotice}");
            Console.ResetColor();
        }
    }
}
