namespace VestaServer.Storage;

/// <summary>
/// Optional per-app quotas and rate limits. <c>null</c> on any field means "no limit".
/// The server does not enforce these until they are set; <see cref="InMemoryAppStore"/>
/// and <see cref="NpgsqlAppStore"/> persist the columns and return them inside <see cref="AppInfo"/>.
/// </summary>
/// <param name="MaxPayloadBytes">Maximum size of <c>event.payload</c> + <c>event.metadata</c> at PUBLISH-time, in bytes.</param>
/// <param name="PublishRatePerMinute">Maximum events any single client may PUBLISH to channels in this app per rolling minute.</param>
/// <param name="MaxChannels">Maximum number of channels (rows in <c>channels</c>) the app may own. Checked at CREATE_CHANNEL.</param>
/// <param name="MaxEventsPerChannel">Maximum events to retain per channel under the app, enforced by <see cref="AppQuotaPrunerService"/>.</param>
/// <param name="RetentionDays">Events older than this (by <c>received_at</c>) are deleted by <see cref="AppQuotaPrunerService"/>.</param>
/// <param name="TotalStorageBytes">Hard ceiling on summed <c>pg_column_size(payload)</c> across the app namespace. Checked at PUBLISH against an in-process cached rollup maintained by <see cref="IAppStorageAccountant"/>.</param>
/// <param name="MaxMessagesPerMonth">Hard ceiling on events PUBLISHed to the app namespace within the current calendar-month usage period. Checked at PUBLISH against the durable rollup maintained by <see cref="IAppUsageAccountant"/>.</param>
/// <param name="MaxConnections">Maximum concurrent connections that have joined the app (first SUBSCRIBE / CREATE_CHANNEL / PUBLISH in its namespace until disconnect). Checked at join; over the cap answers <c>CONNECTION_LIMITED</c>.</param>
/// <param name="VolatileRatePerMinute">Maximum <c>volatile</c> events any single client may PUBLISH per minute, in a bucket of its own. When null, volatile events share <paramref name="PublishRatePerMinute"/> (and the relay default) with persisted ones.</param>
/// <param name="MaxEncryptedChannels">Maximum end-to-end encrypted channels (<c>channels.encrypted</c>) the app may own. Checked at CREATE_CHANNEL with <c>encrypted: true</c>; over the cap answers <c>QUOTA_EXCEEDED</c>. Lets an operator price confidentiality separately.</param>
public sealed record AppQuotas(
    int? MaxPayloadBytes = null,
    int? PublishRatePerMinute = null,
    int? MaxChannels = null,
    int? MaxEventsPerChannel = null,
    int? RetentionDays = null,
    long? TotalStorageBytes = null,
    long? MaxMessagesPerMonth = null,
    int? MaxConnections = null,
    int? VolatileRatePerMinute = null,
    int? MaxEncryptedChannels = null)
{
  public static AppQuotas None { get; } = new();
}

/// <summary>
/// A registered app namespace and its owner.
/// </summary>
/// <param name="Id">The app namespace, also the first slug segment of any channel ID owned by the app.</param>
/// <param name="OwnerClientId">The client that registered the app.</param>
/// <param name="CreatedAt">When the app was registered.</param>
/// <param name="Quotas">Per-app limits (see <see cref="AppQuotas"/>).</param>
/// <param name="Discoverable">Whether the app owner has opted this app into server-to-server discovery (federation). When true and the host relay has discovery enabled, the relay advertises this app in its signed <c>ServerDescriptor</c>.</param>
/// <param name="DeletedAt">Soft-delete tombstone stamped by the admin API; <c>null</c> for active apps. Deleted apps are hidden from <see cref="IAppStore.ExistsAsync"/> and <see cref="IAppStore.ListAsync"/>.</param>
/// <param name="PausedAt">Set by an operator to reject every PUBLISH and CREATE_CHANNEL for the app with <c>APP_PAUSED</c>; reads keep working. <c>null</c> when running normally.</param>
/// <param name="ThrottlePerMinute">Operator-imposed cap on the app's total publishes per minute (all clients combined), enforced as <c>RATE_LIMITED</c>. Independent of <see cref="AppQuotas.PublishRatePerMinute"/>; <c>null</c> means unthrottled.</param>
/// <param name="OwnerOnlyChannelCreation">When true only <paramref name="OwnerClientId"/> may create channels in the namespace (CREATE_CHANNEL, or a PUBLISH that would implicitly create one); everyone else gets <c>ACCESS_DENIED</c>. Existing channels are unaffected.</param>
/// <param name="Fingerprint">Which app this is (see <see cref="Vesta.AppFingerprint"/>). Set at registration, never changed.</param>
public sealed record AppInfo(
    string Id,
    string OwnerClientId,
    string Fingerprint,
    DateTimeOffset CreatedAt,
    AppQuotas Quotas,
    bool Discoverable = false,
    DateTimeOffset? DeletedAt = null,
    DateTimeOffset? PausedAt = null,
    int? ThrottlePerMinute = null,
    bool OwnerOnlyChannelCreation = false);

/// <summary>
/// Server-side abstraction for app namespace registration.
/// Apps own the first slug segment of channel IDs; when the server is configured
/// with <c>Protocol:RequireAppRegistration=true</c>, every channel-creating
/// operation must target an app namespace that exists in this store.
/// </summary>
public interface IAppStore
{
  /// <summary>
  /// Returns the app (including soft-deleted ones, so admins can inspect and restore them),
  /// or <c>null</c> if it is not registered.
  /// </summary>
  Task<AppInfo?> GetAsync(string appId, CancellationToken cancellationToken = default);

  /// <summary>
  /// Returns true if the app exists and is not soft-deleted.
  /// </summary>
  Task<bool> ExistsAsync(string appId, CancellationToken cancellationToken = default);

  /// <summary>
  /// Registers a new app namespace owned by <paramref name="ownerClientId"/>.
  /// Throws <see cref="AppAlreadyRegisteredException"/> if the app already exists.
  /// </summary>
  /// <param name="discoverable">Whether the owner opts this app into server-to-server discovery at registration time.</param>
  /// <param name="quotas">Limits that apply from the first event; none when null.</param>
  /// <param name="fingerprint">Which app this is; derived from the id and the owner when null.</param>
  Task RegisterAsync(
      string appId,
      string ownerClientId,
      bool discoverable = false,
      AppQuotas? quotas = null,
      string? fingerprint = null,
      CancellationToken cancellationToken = default);

  /// <summary>
  /// Set the discoverability flag on an existing app (owner opt-in for federation).
  /// Returns false if the app does not exist.
  /// </summary>
  Task<bool> SetDiscoverableAsync(string appId, bool discoverable, CancellationToken cancellationToken = default);

  /// <summary>
  /// Operator-assisted rebind of the app's recognized owner to a new client id (key
  /// rotation, or recovery from a lost identity). This is a deliberate simplification of
  /// full multi-owner-key support: the relay recognizes exactly one owner per app at a
  /// time, and rebinding it is an explicit admin action, not a self-service key exchange.
  /// The fingerprint stays, because every installed copy of the app carries the original one.
  /// Returns false if the app does not exist.
  /// </summary>
  Task<bool> SetOwnerAsync(string appId, string ownerClientId, CancellationToken cancellationToken = default);

  /// <summary>
  /// Update the quotas attached to an existing app. Any <c>null</c> field clears that limit.
  /// Returns false if the app does not exist.
  /// </summary>
  Task<bool> SetQuotasAsync(string appId, AppQuotas quotas, CancellationToken cancellationToken = default);

  /// <summary>
  /// List active (non-deleted) apps. Used by background quota enforcement (pruner,
  /// accounting) and federation. Order is unspecified.
  /// </summary>
  Task<IReadOnlyList<AppInfo>> ListAsync(CancellationToken cancellationToken = default);

  /// <summary>List every app including soft-deleted ones (admin API only).</summary>
  Task<IReadOnlyList<AppInfo>> ListAllAsync(CancellationToken cancellationToken = default);

  /// <summary>
  /// Soft-delete an app. Idempotent: an already-deleted app keeps its original timestamp, which
  /// is returned. Returns <c>null</c> if the app does not exist. The id stays reserved until
  /// the purge job hard-deletes the row.
  /// </summary>
  Task<DateTimeOffset?> DeleteAsync(string appId, CancellationToken cancellationToken = default);

  /// <summary>
  /// Clear the soft-delete tombstone. Returns false if the app does not exist or is not deleted.
  /// </summary>
  Task<bool> RestoreAsync(string appId, CancellationToken cancellationToken = default);

  /// <summary>
  /// Pause (<paramref name="paused"/> = true) or resume the app. Pausing is idempotent and keeps the
  /// original timestamp. Returns false if the app does not exist.
  /// </summary>
  Task<bool> SetPausedAsync(string appId, bool paused, CancellationToken cancellationToken = default);

  /// <summary>
  /// Set (or clear with <c>null</c>) the operator throttle in publishes per minute. Returns false if
  /// the app does not exist.
  /// </summary>
  Task<bool> SetThrottleAsync(string appId, int? perMinute, CancellationToken cancellationToken = default);

  /// <summary>
  /// Restrict channel creation in the app namespace to its owner (<paramref name="ownerOnly"/> = true) or
  /// open it to everyone again. Returns false if the app does not exist.
  /// </summary>
  Task<bool> SetOwnerOnlyChannelCreationAsync(string appId, bool ownerOnly, CancellationToken cancellationToken = default);
}

public sealed class AppAlreadyRegisteredException(string appId)
    : InvalidOperationException($"App '{appId}' is already registered.")
{
  public string AppId { get; } = appId;
}
