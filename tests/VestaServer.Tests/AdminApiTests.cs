using System.Net;
using System.Net.Http.Json;
using System.Net.WebSockets;
using System.Text.Json;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.DependencyInjection;
using Vesta;

namespace VestaServer.Tests;

/// <summary>
/// Integration tests for the <c>/admin/*</c> HTTP API: challenge, then bearer
/// auth flow plus the read endpoints. Uses the same bootstrap admin pattern
/// as <see cref="DeleteChannelTests"/>.
/// </summary>
public class AdminApiTests : IClassFixture<AdminApiTests.Fixture>
{
  private readonly Fixture _fixture;

  public AdminApiTests(Fixture fixture) => _fixture = fixture;

  public sealed class Fixture : IDisposable
  {
    public VestaIdentity AdminIdentity { get; } = VestaIdentity.Generate();
    public WebApplicationFactory<Program> Factory { get; }

    public Fixture()
    {
      VestaIdentity admin = AdminIdentity;
      Factory = new WebApplicationFactory<Program>().WithWebHostBuilder(builder =>
      {
        builder.UseSetting("UseInMemoryStore", "true");
        builder.UseSetting("Admin:BootstrapPublicKeys:0", Base64Url.Encode(admin.PublicKey));
        builder.UseSetting("AdminApi:AuthRateLimitPerMinute", "0");
      });
    }

    public void Dispose()
    {
      Factory.Dispose();
      AdminIdentity.Dispose();
    }
  }

  // Auth

  [Fact]
  public async Task Challenge_ReturnsNonceAndExpiry()
  {
    HttpClient client = _fixture.Factory.CreateClient();
    HttpResponseMessage resp = await client.PostAsync("/admin/auth/challenge", content: null);
    Assert.Equal(HttpStatusCode.OK, resp.StatusCode);

    JsonElement body = await resp.Content.ReadFromJsonAsync<JsonElement>();
    Assert.False(string.IsNullOrEmpty(body.GetProperty("nonce").GetString()));
    Assert.True(body.GetProperty("expiresAt").GetDateTimeOffset() > DateTimeOffset.UtcNow);
  }

  [Fact]
  public async Task Challenge_ExceedingRateLimit_Returns429()
  {
    using WebApplicationFactory<Program> limited = new WebApplicationFactory<Program>().WithWebHostBuilder(builder =>
    {
      builder.UseSetting("UseInMemoryStore", "true");
      builder.UseSetting("AdminApi:AuthRateLimitPerMinute", "3");
    });
    HttpClient client = limited.CreateClient();

    for (int i = 0; i < 3; i++)
      Assert.Equal(HttpStatusCode.OK, (await client.PostAsync("/admin/auth/challenge", content: null)).StatusCode);

    HttpResponseMessage blocked = await client.PostAsync("/admin/auth/challenge", content: null);
    Assert.Equal(HttpStatusCode.TooManyRequests, blocked.StatusCode);
  }

  [Fact]
  public async Task Verify_WithAdminKey_IssuesToken()
  {
    string token = await GetTokenAsync();
    Assert.False(string.IsNullOrEmpty(token));
  }

  [Fact]
  public async Task Verify_WithNonAdminKey_Returns401()
  {
    using VestaIdentity outsider = VestaIdentity.Generate();
    HttpClient client = _fixture.Factory.CreateClient();

    HttpResponseMessage chResp = await client.PostAsync("/admin/auth/challenge", null);
    JsonElement challenge = await chResp.Content.ReadFromJsonAsync<JsonElement>();
    string nonce = challenge.GetProperty("nonce").GetString()!;
    byte[] nonceBytes = Base64Url.Decode(nonce);
    byte[] signature = outsider.Sign(nonceBytes);

    HttpResponseMessage verify = await client.PostAsJsonAsync("/admin/auth/verify", new
    {
      publicKey = Base64Url.Encode(outsider.PublicKey),
      nonce,
      signature = Base64Url.Encode(signature),
    });
    Assert.Equal(HttpStatusCode.Unauthorized, verify.StatusCode);
  }

  [Fact]
  public async Task Verify_WithWrongSignature_Returns401()
  {
    HttpClient client = _fixture.Factory.CreateClient();
    HttpResponseMessage chResp = await client.PostAsync("/admin/auth/challenge", null);
    JsonElement challenge = await chResp.Content.ReadFromJsonAsync<JsonElement>();
    string nonce = challenge.GetProperty("nonce").GetString()!;

    HttpResponseMessage verify = await client.PostAsJsonAsync("/admin/auth/verify", new
    {
      publicKey = Base64Url.Encode(_fixture.AdminIdentity.PublicKey),
      nonce,
      signature = Base64Url.Encode(new byte[64]),
    });
    Assert.Equal(HttpStatusCode.Unauthorized, verify.StatusCode);
  }

  [Fact]
  public async Task ProtectedEndpoint_WithoutToken_Returns401()
  {
    HttpClient client = _fixture.Factory.CreateClient();
    HttpResponseMessage resp = await client.GetAsync("/admin/channels");
    Assert.Equal(HttpStatusCode.Unauthorized, resp.StatusCode);
  }

  [Fact]
  public async Task ProtectedEndpoint_WithBadToken_Returns401()
  {
    HttpClient client = _fixture.Factory.CreateClient();
    client.DefaultRequestHeaders.Authorization =
        new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", "not-a-real-token");
    HttpResponseMessage resp = await client.GetAsync("/admin/channels");
    Assert.Equal(HttpStatusCode.Unauthorized, resp.StatusCode);
  }

  // Channels / Apps / Metrics

  [Fact]
  public async Task ListChannels_WithToken_Returns200()
  {
    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.GetAsync("/admin/channels");
    Assert.Equal(HttpStatusCode.OK, resp.StatusCode);
    JsonElement body = await resp.Content.ReadFromJsonAsync<JsonElement>();
    Assert.Equal(JsonValueKind.Array, body.ValueKind);
  }

  [Fact]
  public async Task Metrics_Returns200WithCounters()
  {
    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.GetAsync("/admin/metrics");
    Assert.Equal(HttpStatusCode.OK, resp.StatusCode);
    JsonElement body = await resp.Content.ReadFromJsonAsync<JsonElement>();
    Assert.True(body.TryGetProperty("activeConnections", out _));
    Assert.True(body.TryGetProperty("totalApps", out _));
    Assert.True(body.TryGetProperty("totalChannels", out _));
  }

  [Theory]
  [InlineData("vesta-ts/1.2.3", "vesta-ts/1.2.3")]
  [InlineData("evil\nname", "unknown")]
  [InlineData(null, "unknown")]
  public async Task Metrics_CountsConnectionsPerClientSoftware(string? announced, string listedAs)
  {
    using WebSocket ws = await _fixture.Factory.Server.CreateWebSocketClient()
        .ConnectAsync(new Uri(_fixture.Factory.Server.BaseAddress, "/ws"), CancellationToken.None);
    HelloMessage hello = new("c", [], new Dictionary<string, long>(), ProtocolVersion.Current, Client: announced);
    await ws.SendAsync(
        JsonSerializer.SerializeToUtf8Bytes<ProtocolMessage>(hello, VestaJsonOptions.Default),
        WebSocketMessageType.Text, true, CancellationToken.None);
    await ws.ReceiveAsync(new ArraySegment<byte>(new byte[4096]), CancellationToken.None);

    HttpClient client = await GetAuthenticatedClientAsync();
    JsonElement metrics = await client.GetFromJsonAsync<JsonElement>("/admin/metrics");

    Assert.True(metrics.GetProperty("clients").GetProperty(listedAs).GetInt32() >= 1);
    Assert.False(metrics.GetProperty("clients").TryGetProperty("evil\nname", out _));
  }

  [Fact]
  public async Task DeleteChannel_NotFound_Returns404()
  {
    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.DeleteAsync("/admin/channels/never/existed");
    Assert.Equal(HttpStatusCode.NotFound, resp.StatusCode);
  }

  [Fact]
  public async Task ListApps_ReturnsArray()
  {
    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.GetAsync("/admin/apps");
    Assert.Equal(HttpStatusCode.OK, resp.StatusCode);
    JsonElement body = await resp.Content.ReadFromJsonAsync<JsonElement>();
    Assert.Equal(JsonValueKind.Array, body.ValueKind);
  }

  [Fact]
  public async Task GetUsage_UnknownApp_Returns404()
  {
    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.GetAsync("/admin/apps/never-registered/usage");
    Assert.Equal(HttpStatusCode.NotFound, resp.StatusCode);
  }

  [Fact]
  public async Task GetUsage_RegisteredApp_ReturnsRollup()
  {
    VestaServer.Storage.IAppStore appStore = _fixture.Factory.Services.GetRequiredService<VestaServer.Storage.IAppStore>();
    await appStore.RegisterAsync("usageapp", "owner-usage");
    await appStore.SetQuotasAsync("usageapp", new VestaServer.Storage.AppQuotas(MaxMessagesPerMonth: 100));

    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.GetAsync("/admin/apps/usageapp/usage");
    Assert.Equal(HttpStatusCode.OK, resp.StatusCode);

    JsonElement body = await resp.Content.ReadFromJsonAsync<JsonElement>();
    Assert.Equal("usageapp", body.GetProperty("id").GetString());
    Assert.True(body.TryGetProperty("periodStart", out _));
    Assert.True(body.TryGetProperty("messages", out _));
    Assert.True(body.TryGetProperty("storageBytes", out _));
    Assert.Equal(0, body.GetProperty("channelCount").GetInt32());
    Assert.Equal(100, body.GetProperty("quotas").GetProperty("maxMessagesPerMonth").GetInt64());
  }

  [Fact]
  public async Task CreateApp_NewId_CreatesItWithItsQuotas()
  {
    HttpClient client = await GetAuthenticatedClientAsync();

    HttpResponseMessage resp = await client.PostAsJsonAsync("/admin/apps", new
    {
      id = "createdapp",
      ownerClientId = "owner-created",
      quotas = new { maxMessagesPerMonth = 100, retentionDays = 30 },
    });

    Assert.Equal(HttpStatusCode.Created, resp.StatusCode);
    VestaServer.Storage.AppInfo app = (await _fixture.Factory.Services
        .GetRequiredService<VestaServer.Storage.IAppStore>().GetAsync("createdapp"))!;
    Assert.Equal("owner-created", app.OwnerClientId);
    Assert.Equal(AppFingerprint.Compute("createdapp", "owner-created"), app.Fingerprint);
    Assert.Equal(new VestaServer.Storage.AppQuotas(MaxMessagesPerMonth: 100, RetentionDays: 30), app.Quotas);
  }

  [Fact]
  public async Task CreateApp_ExistingId_Returns409AndKeepsTheApp()
  {
    VestaServer.Storage.IAppStore appStore = _fixture.Factory.Services.GetRequiredService<VestaServer.Storage.IAppStore>();
    await appStore.RegisterAsync("takenapp", "first-owner");
    HttpClient client = await GetAuthenticatedClientAsync();

    HttpResponseMessage resp = await client.PostAsJsonAsync("/admin/apps", new { id = "takenapp", ownerClientId = "second-owner" });

    Assert.Equal(HttpStatusCode.Conflict, resp.StatusCode);
    Assert.Equal("first-owner", (await appStore.GetAsync("takenapp"))!.OwnerClientId);
  }

  [Theory]
  [InlineData("vesta", "owner")]
  [InlineData("Bad/Id", "owner")]
  [InlineData("goodapp", "")]
  public async Task CreateApp_InvalidRequest_Returns400(string id, string ownerClientId)
  {
    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.PostAsJsonAsync("/admin/apps", new { id, ownerClientId });
    Assert.Equal(HttpStatusCode.BadRequest, resp.StatusCode);
  }

  [Fact]
  public async Task CreateApp_WithoutToken_Returns401()
  {
    HttpResponseMessage resp = await _fixture.Factory.CreateClient()
        .PostAsJsonAsync("/admin/apps", new { id = "sneaky", ownerClientId = "owner" });
    Assert.Equal(HttpStatusCode.Unauthorized, resp.StatusCode);
  }

  [Fact]
  public async Task SetOwner_RegisteredApp_RebindsOwner()
  {
    VestaServer.Storage.IAppStore appStore = _fixture.Factory.Services.GetRequiredService<VestaServer.Storage.IAppStore>();
    await appStore.RegisterAsync("ownerapp", "owner-original");

    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.PatchAsJsonAsync("/admin/apps/ownerapp/owner", new { ownerClientId = "owner-rotated" });
    Assert.Equal(HttpStatusCode.OK, resp.StatusCode);

    VestaServer.Storage.AppInfo? app = await appStore.GetAsync("ownerapp");
    Assert.Equal("owner-rotated", app?.OwnerClientId);
  }

  [Fact]
  public async Task SetOwner_UnknownApp_Returns404()
  {
    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.PatchAsJsonAsync("/admin/apps/never-registered/owner", new { ownerClientId = "someone" });
    Assert.Equal(HttpStatusCode.NotFound, resp.StatusCode);
  }

  [Fact]
  public async Task SetOwner_EmptyClientId_Returns400()
  {
    VestaServer.Storage.IAppStore appStore = _fixture.Factory.Services.GetRequiredService<VestaServer.Storage.IAppStore>();
    await appStore.RegisterAsync("emptyownerapp", "owner-original");

    HttpClient client = await GetAuthenticatedClientAsync();
    HttpResponseMessage resp = await client.PatchAsJsonAsync("/admin/apps/emptyownerapp/owner", new { ownerClientId = "" });
    Assert.Equal(HttpStatusCode.BadRequest, resp.StatusCode);
  }

  // Helpers

  private async Task<string> GetTokenAsync()
  {
    HttpClient client = _fixture.Factory.CreateClient();
    HttpResponseMessage chResp = await client.PostAsync("/admin/auth/challenge", null);
    JsonElement challenge = await chResp.Content.ReadFromJsonAsync<JsonElement>();
    string nonce = challenge.GetProperty("nonce").GetString()!;
    byte[] nonceBytes = Base64Url.Decode(nonce);
    byte[] signature = _fixture.AdminIdentity.Sign(nonceBytes);

    HttpResponseMessage vfResp = await client.PostAsJsonAsync("/admin/auth/verify", new
    {
      publicKey = Base64Url.Encode(_fixture.AdminIdentity.PublicKey),
      nonce,
      signature = Base64Url.Encode(signature),
    });
    Assert.Equal(HttpStatusCode.OK, vfResp.StatusCode);
    JsonElement tokenBody = await vfResp.Content.ReadFromJsonAsync<JsonElement>();
    return tokenBody.GetProperty("token").GetString()!;
  }

  private async Task<HttpClient> GetAuthenticatedClientAsync()
  {
    string token = await GetTokenAsync();
    HttpClient client = _fixture.Factory.CreateClient();
    client.DefaultRequestHeaders.Authorization =
        new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", token);
    return client;
  }
}
