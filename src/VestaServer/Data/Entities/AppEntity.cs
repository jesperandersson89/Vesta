namespace VestaServer.Data.Entities;

/// <summary>
/// EF Core entity mapping for the "apps" table.
/// An app owns a namespace: the first slug segment of every channel ID it uses.
/// The nullable quota columns hold per-app limits; null means no limit.
/// </summary>
public sealed class AppEntity
{
  public string Id { get; set; } = string.Empty;
  public string OwnerClientId { get; set; } = string.Empty;
  public DateTimeOffset CreatedAt { get; set; }

  /// <summary>Which app this is, from its original owner key. Stays when the owner changes.</summary>
  public string Fingerprint { get; set; } = string.Empty;

  /// <summary>
  /// Whether the app owner has opted this app into server-to-server discovery (federation).
  /// When true and the host relay has discovery enabled, the relay advertises the app in its
  /// signed server descriptor. Default false (opt-in).
  /// </summary>
  public bool Discoverable { get; set; }

  /// <summary>Soft-delete tombstone set by the admin API; the purge job hard-deletes the app after a grace period.</summary>
  public DateTimeOffset? DeletedAt { get; set; }

  /// <summary>Set while an operator has paused the app: PUBLISH and CREATE_CHANNEL answer <c>APP_PAUSED</c>.</summary>
  public DateTimeOffset? PausedAt { get; set; }

  /// <summary>Operator cap on the app's total publishes per minute (all clients); null = unthrottled.</summary>
  public int? ThrottlePerMinute { get; set; }

  /// <summary>When true only the app owner may create channels in the namespace.</summary>
  public bool OwnerOnlyChannelCreation { get; set; }

  // Per-app quotas and rate limits. Nullable means "no limit".
  public int? MaxChannels { get; set; }
  public int? MaxEventsPerChannel { get; set; }
  public int? MaxPayloadBytes { get; set; }
  public int? PublishRatePerMinute { get; set; }
  public int? RetentionDays { get; set; }
  public long? TotalStorageBytes { get; set; }

  /// <summary>Monthly message-count ceiling. Nullable means "no limit". Enforced against the <c>app_usage</c> rollup.</summary>
  public long? MaxMessagesPerMonth { get; set; }

  /// <summary>Concurrent connections that may have joined the app. Nullable means "no limit".</summary>
  public int? MaxConnections { get; set; }

  /// <summary>Per-client volatile publishes per minute, in a separate bucket. Null = volatile shares <see cref="PublishRatePerMinute"/>.</summary>
  public int? VolatileRatePerMinute { get; set; }

  /// <summary>Maximum end-to-end encrypted channels the app may own. Nullable means "no limit". Checked at CREATE_CHANNEL.</summary>
  public int? MaxEncryptedChannels { get; set; }
}
