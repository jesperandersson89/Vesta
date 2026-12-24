
namespace Vesta;

/// <summary>
/// A structured "your app is being limited" signal raised by <see cref="VestaConnection.OnLimited"/>.
/// Unlike the raw <see cref="ErrorMessage"/> surfaced through <c>OnError</c>, this is the client's
/// semantic interpretation of a relay limit (quota, publish-rate, or app-registration refusal), so
/// app code can react (back off, surface UI, prompt an upgrade) without string-matching error codes.
/// </summary>
/// <param name="Code">The raw server error code (e.g. <c>RATE_LIMITED</c>, <c>QUOTA_EXCEEDED</c>).</param>
/// <param name="Message">Human-readable detail from the relay.</param>
/// <param name="ChannelId">The channel the limited request targeted, when the relay stamped it.</param>
/// <param name="EventId">The event the limit applied to, when the relay stamped it.</param>
/// <param name="IsTransient">
/// True when retrying later may succeed (e.g. <c>RATE_LIMITED</c>, as the token bucket refills).
/// False when a retry of the same event cannot succeed without an operator/owner change
/// (e.g. <c>QUOTA_EXCEEDED</c>, <c>UNKNOWN_APP</c>, <c>ACCESS_DENIED</c>).
/// </param>
public sealed record VestaLimitNotice(
    string Code,
    string Message,
    string? ChannelId,
    Guid? EventId,
    bool IsTransient);

/// <summary>
/// Client-side classification of server <see cref="ErrorMessage"/> codes. Centralizes the policy
/// for "is this a limit the app should hear about?" and "can the offending event ever succeed on
/// retry, or should it be dead-lettered?" so <see cref="VestaConnection"/> stays declarative.
/// </summary>
public static class VestaErrorCodes
{
    public const string RateLimited = "RATE_LIMITED";
    public const string QuotaExceeded = "QUOTA_EXCEEDED";
    public const string MessageQuotaExceeded = "MESSAGE_QUOTA_EXCEEDED";
    public const string UnknownApp = "UNKNOWN_APP";
    public const string AccessDenied = "ACCESS_DENIED";
    public const string AppNotAllowed = "APP_NOT_ALLOWED";

    /// <summary>The relay hosts a different app under this id.</summary>
    public const string AppMismatch = "APP_MISMATCH";

    /// <summary>The operator paused the app: publishes are refused until it is resumed.</summary>
    public const string AppPaused = "APP_PAUSED";

    /// <summary>The connection hit a relay per-connection cap (e.g. subscriptions); not tied to any outbox event.</summary>
    public const string ConnectionLimited = "CONNECTION_LIMITED";

    /// <summary>The channel is end-to-end encrypted and the payload was not an encrypted envelope; the event can never succeed as sent.</summary>
    public const string EncryptionRequired = "ENCRYPTION_REQUIRED";

    /// <summary>
    /// The client knows the channel as private but it is not private on this relay (typically after a move). The
    /// event is kept in the outbox and sent once the channel exists here as private.
    /// </summary>
    public const string ChannelNotPrivate = "CHANNEL_NOT_PRIVATE";

    /// <summary>
    /// The outcome of classifying a server error code.
    /// </summary>
    /// <param name="IsLimit">True when the error represents the relay limiting/refusing the app
    /// (quota, rate, registration, access) and should surface via <c>OnLimited</c>.</param>
    /// <param name="IsTransient">True when retrying the same event later may succeed.</param>
    /// <param name="IsEventFatal">True when retrying the same event can never succeed, so a
    /// matching outbox entry should be dead-lettered rather than re-sent forever.</param>
    /// <param name="IsHeld">True when the event itself is fine but does not belong on this relay as it is now. It
    /// goes back to the outbox and is sent again after the next connect.</param>
    public readonly record struct Classification(bool IsLimit, bool IsTransient, bool IsEventFatal, bool IsHeld = false);

    /// <summary>
    /// Classify a server error code into limit / retry semantics.
    /// </summary>
    public static Classification Classify(string code) => code switch
    {
        // Limits the app should hear about.
        RateLimited => new Classification(IsLimit: true, IsTransient: true, IsEventFatal: false),
        AppPaused => new Classification(IsLimit: true, IsTransient: true, IsEventFatal: false),
        QuotaExceeded => new Classification(IsLimit: true, IsTransient: false, IsEventFatal: true),
        MessageQuotaExceeded => new Classification(IsLimit: true, IsTransient: false, IsEventFatal: true),
        AccessDenied => new Classification(IsLimit: true, IsTransient: false, IsEventFatal: true),
        ConnectionLimited => new Classification(IsLimit: true, IsTransient: false, IsEventFatal: false),

        // This relay does not host the app; another one may, so nothing the user wrote is thrown away.
        UnknownApp or AppNotAllowed or AppMismatch
            => new Classification(IsLimit: true, IsTransient: false, IsEventFatal: false, IsHeld: true),

        // Doomed events that are client/protocol errors, not "limits": still dead-letter so the
        // offline outbox doesn't re-send them on every reconnect.
        "INVALID_CHANNEL" or "INVALID_SIGNATURE" or "SIGNATURE_REQUIRED" or
        "CLIENT_ID_MISMATCH" or "PROTOCOL_NAMESPACE_RESERVED" or "CHANNEL_DELETED" or EncryptionRequired
            => new Classification(IsLimit: false, IsTransient: false, IsEventFatal: true),

        // Succeeds as soon as an admin has re-created the channel here.
        ChannelNotPrivate => new Classification(IsLimit: false, IsTransient: true, IsEventFatal: false, IsHeld: true),

        // Unknown codes: be conservative: don't dead-letter, don't claim it's a limit.
        _ => new Classification(IsLimit: false, IsTransient: true, IsEventFatal: false),
    };
}
