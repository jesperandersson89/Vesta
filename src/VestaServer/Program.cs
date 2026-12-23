using System.Net.WebSockets;
using System.Threading.RateLimiting;
using Microsoft.AspNetCore.Diagnostics.HealthChecks;
using Microsoft.AspNetCore.HttpOverrides;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Diagnostics.HealthChecks;
using Microsoft.Extensions.Options;
using Npgsql;
using Vesta;
using VestaServer.Admin;
using VestaServer.Connections;
using VestaServer.Data;
using VestaServer.Federation;
using VestaServer.Health;
using VestaServer.Storage;

WebApplicationBuilder builder = WebApplication.CreateBuilder(args);

int shutdownSeconds = builder.Configuration.GetValue<int>("ShutdownTimeoutSeconds", 3);
builder.Host.ConfigureHostOptions(options =>
{
    options.ShutdownTimeout = TimeSpan.FromSeconds(shutdownSeconds);
});

// Register services
string? connectionString = builder.Configuration.GetConnectionString("Vesta");
bool useInMemory = builder.Configuration.GetValue<bool>("UseInMemoryStore", false);

if (useInMemory)
{
    // Explicit in-memory mode (for tests or local development without DB)
    builder.Services.AddSingleton<IEventStore, InMemoryEventStore>();
    builder.Services.AddSingleton<IChannelAccessStore, InMemoryChannelAccessStore>();
    builder.Services.AddSingleton<IAppStore, InMemoryAppStore>();
    builder.Services.AddSingleton<IChannelStatsService, InMemoryChannelStatsService>();
    builder.Services.AddSingleton<IAdminAuditStore, InMemoryAdminAuditStore>();
    builder.Services.AddSingleton<IAppAlertStore, InMemoryAppAlertStore>();
    builder.Services.AddSingleton<IAppUsageHistory, InMemoryAppUsageHistory>();

    builder.Services.AddHealthChecks()
        .AddCheck("in-memory-store", () => HealthCheckResult.Healthy("Using in-memory store"), tags: ["ready"]);
}
else if (!string.IsNullOrEmpty(connectionString))
{
    // PostgreSQL mode: EF Core for migrations, raw Npgsql for event hot path
    builder.Services.AddDbContext<VestaDbContext>(options =>
        options.UseNpgsql(connectionString));

    builder.Services.AddSingleton<NpgsqlDataSource>(_ =>
        NpgsqlDataSource.Create(connectionString));

    builder.Services.AddSingleton<IEventStore, NpgsqlEventStore>();
    builder.Services.AddSingleton<IChannelAccessStore, NpgsqlChannelAccessStore>();
    builder.Services.AddSingleton<IAppStore, NpgsqlAppStore>();
    builder.Services.AddSingleton<IChannelStatsService, NpgsqlChannelStatsService>();
    builder.Services.AddSingleton<IAdminAuditStore, NpgsqlAdminAuditStore>();
    builder.Services.AddSingleton<IAppAlertStore, NpgsqlAppAlertStore>();
    builder.Services.AddSingleton<IAppUsageHistory, NpgsqlAppUsageHistory>();

    builder.Services.AddHealthChecks()
        .AddCheck<PostgresHealthCheck>("postgres", tags: ["ready"]);

    // Background sweep for events past their TTL. Opt-in via EventCleanup:Enabled.
    builder.Services.Configure<ExpiredEventCleanupOptions>(builder.Configuration.GetSection("EventCleanup"));
    builder.Services.AddHostedService<ExpiredEventCleanupService>();

    // Background sweep for per-app quotas (retention_days, max_events_per_channel).
    // Opt-in via AppQuotaPruner:Enabled.
    builder.Services.Configure<AppQuotaPrunerOptions>(builder.Configuration.GetSection("AppQuotaPruner"));
    builder.Services.AddHostedService<AppQuotaPrunerService>();

    // Background sweep that hard-deletes soft-deleted channels (DELETE_CHANNEL)
    // once their grace period elapses. Opt-in via ChannelDeletionPruner:Enabled.
    builder.Services.Configure<ChannelDeletionPrunerOptions>(builder.Configuration.GetSection("ChannelDeletionPruner"));
    builder.Services.AddHostedService<ChannelDeletionPrunerService>();

    // Background sweep that irreversibly purges soft-deleted apps (admin DELETE /admin/apps/{id})
    // once their grace period elapses. Opt-in via AppDeletionPruner:Enabled.
    builder.Services.AddHostedService<AppDeletionPrunerService>();
}
else
{
    throw new InvalidOperationException(
        "No database configured. Set ConnectionStrings:Vesta to a PostgreSQL connection string, " +
        "or set UseInMemoryStore=true for development without a database.");
}

builder.Services.AddSingleton<ConnectionManager>();
builder.Services.AddSingleton<RelayEpoch>();
builder.Services.AddSingleton<AppRateLimiter>();
builder.Services.AddSingleton<RelayBaselineLimiter>();
builder.Services.AddSingleton(TimeProvider.System);
builder.Services.AddSingleton<IAppStorageAccountant, InMemoryAppStorageAccountant>();
builder.Services.AddSingleton<IAppUsageAccountant, InMemoryAppUsageAccountant>();
builder.Services.AddTransient<ProtocolHandler>();

// Bound in every mode so GET /admin/config reports the effective values.
builder.Services.Configure<AppDeletionPrunerOptions>(builder.Configuration.GetSection("AppDeletionPruner"));
builder.Services.Configure<AppAlertOptions>(builder.Configuration.GetSection("AppAlerts"));

// Protocol options (e.g. require all events to be signed).
builder.Services.Configure<ProtocolOptions>(builder.Configuration.GetSection("Protocol"));

// Admin allow-list (Ed25519 public keys promoted to server admin during HELLO).
builder.Services.Configure<AdminOptions>(builder.Configuration.GetSection("Admin"));
builder.Services.AddSingleton<IAdminStore, ConfigAdminStore>();

// Admin HTTP API (challenge → bearer token).
builder.Services.Configure<AdminApiOptions>(builder.Configuration.GetSection("AdminApi"));
builder.Services.AddSingleton<AdminAuthService>();

// Per-IP limit on /admin/auth/* (challenge + verify are unauthenticated).
int adminAuthLimit = builder.Configuration.GetValue<int>("AdminApi:AuthRateLimitPerMinute", 20);
builder.Services.AddRateLimiter(options =>
{
    options.RejectionStatusCode = StatusCodes.Status429TooManyRequests;
    options.AddPolicy(AdminEndpoints.AuthRateLimitPolicy, httpContext =>
        adminAuthLimit <= 0
            ? RateLimitPartition.GetNoLimiter("unlimited")
            : RateLimitPartition.GetFixedWindowLimiter(
                httpContext.Connection.RemoteIpAddress?.ToString() ?? "unknown",
                _ => new FixedWindowRateLimiterOptions
                {
                    PermitLimit = adminAuthLimit,
                    Window = TimeSpan.FromMinutes(1),
                    QueueLimit = 0,
                }));
});

// Opt-in: trust X-Forwarded-For from the TLS-terminating proxy so the limiter sees real client IPs.
bool forwardedHeaders = builder.Configuration.GetValue<bool>("ForwardedHeaders:Enabled", false);
if (forwardedHeaders)
{
    builder.Services.Configure<ForwardedHeadersOptions>(options =>
    {
        options.ForwardedHeaders = ForwardedHeaders.XForwardedFor | ForwardedHeaders.XForwardedProto;
        options.KnownIPNetworks.Clear();
        options.KnownProxies.Clear();
    });
}

// Opt-in server-to-server discovery (federation). Default off: no endpoints, no gossip.
DiscoveryOptions discovery = builder.Configuration.GetSection("Discovery").Get<DiscoveryOptions>() ?? new DiscoveryOptions();
builder.Services.Configure<DiscoveryOptions>(builder.Configuration.GetSection("Discovery"));
if (discovery.Enabled)
{
    builder.Services.AddSingleton<VestaIdentity>(sp =>
    {
        ILogger logger = sp.GetRequiredService<ILoggerFactory>().CreateLogger("VestaServer.Federation");
        DiscoveryOptions opts = sp.GetRequiredService<IOptions<DiscoveryOptions>>().Value;
        return RelayIdentityLoader.LoadOrCreate(opts, builder.Environment.ContentRootPath, logger);
    });
    builder.Services.AddSingleton<IServerDirectory>(sp =>
        new InMemoryServerDirectory(sp.GetRequiredService<TimeProvider>(), discovery.MaxPeers));
    builder.Services.AddSingleton<LocalDescriptorProvider>();
    builder.Services.AddHttpClient();
    builder.Services.AddHostedService<FederationGossipService>();
}

WebApplication app = builder.Build();

// Apply pending migrations on startup (only when using PostgreSQL)
if (!useInMemory && !string.IsNullOrEmpty(connectionString))
{
    using IServiceScope scope = app.Services.CreateScope();
    VestaDbContext dbContext = scope.ServiceProvider.GetRequiredService<VestaDbContext>();
    await dbContext.Database.MigrateAsync();

    // Seed the message-usage cache synchronously so max_messages_per_month is never
    // cold on a fresh boot (the pruner's first sweep runs on its own background timer).
    NpgsqlDataSource dataSource = scope.ServiceProvider.GetRequiredService<NpgsqlDataSource>();
    IAppUsageAccountant usageAccountant = scope.ServiceProvider.GetRequiredService<IAppUsageAccountant>();
    await AppUsageSeeder.SeedAsync(dataSource, usageAccountant);

    await scope.ServiceProvider.GetRequiredService<RelayEpoch>().LoadAsync(dataSource);
}

if (forwardedHeaders)
{
    app.UseForwardedHeaders();
}

app.UseRateLimiter();
app.UseWebSockets();

// Liveness: process is up, no dependency checks. Readiness: storage is actually reachable.
app.MapHealthChecks("/health", new HealthCheckOptions
{
    Predicate = _ => false,
    ResponseWriter = HealthCheckResponseWriter.Write,
});
app.MapHealthChecks("/health/ready", new HealthCheckOptions
{
    Predicate = check => check.Tags.Contains("ready"),
    ResponseWriter = HealthCheckResponseWriter.Write,
});

app.MapAdminApi();

// Federation surface (server-to-server discovery), only when enabled.
if (discovery.Enabled)
{
    app.MapFederationApi();
}

// Serve the static admin GUI from /admin (single-page vanilla HTML).
app.UseDefaultFiles(new Microsoft.AspNetCore.Builder.DefaultFilesOptions
{
    DefaultFileNames = new List<string> { "index.html" },
});
app.UseStaticFiles();

app.Map("/ws", async (HttpContext context, ProtocolHandler handler, RelayBaselineLimiter baseline) =>
{
    if (!context.WebSockets.IsWebSocketRequest)
    {
        context.Response.StatusCode = 400;
        await context.Response.WriteAsync("WebSocket connections only");
        return;
    }

    string remoteIp = context.Connection.RemoteIpAddress?.ToString() ?? "unknown";
    if (!baseline.TryEnterConnection(remoteIp))
    {
        context.Response.StatusCode = StatusCodes.Status429TooManyRequests;
        context.Response.Headers.RetryAfter = "60";
        await context.Response.WriteAsync("Too many connections from this address");
        return;
    }

    try
    {
        WebSocket socket = await context.WebSockets.AcceptWebSocketAsync();
        using ClientConnection connection = new(socket);

        await handler.HandleConnectionAsync(connection, context.RequestAborted);
    }
    finally
    {
        baseline.ExitConnection(remoteIp);
    }
});

app.Lifetime.ApplicationStopping.Register(() =>
{
    app.Logger.LogInformation($"Shutting down ({shutdownSeconds}s timeout)...");
});

app.Run();

// Make the implicit Program class accessible to WebApplicationFactory<Program> in tests
public partial class Program;
