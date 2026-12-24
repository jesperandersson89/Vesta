/**
 * Client-side classification of server `ErrorMessage` codes, the TypeScript mirror of the C#
 * `VestaClient.VestaLimitNotice` / `VestaErrorCodes`. Centralizes "is this a limit the app should
 * hear about?" and "can the offending event ever succeed on retry, or should it be dead-lettered?"
 * so `VestaConnection` stays declarative.
 */

/** A structured "your app is being limited" signal raised via the connection's `limited` event. */
export interface VestaLimitNotice {
    /** The raw server error code (e.g. `RATE_LIMITED`, `QUOTA_EXCEEDED`). */
    code: string;
    /** Human-readable detail from the relay. */
    message: string;
    /** The channel the limited request targeted, when the relay stamped it. */
    channelId?: string;
    /** The event the limit applied to, when the relay stamped it. */
    eventId?: string;
    /** True when retrying later may succeed (e.g. `RATE_LIMITED`, the token bucket refills). */
    isTransient: boolean;
}

export const VestaErrorCodes = {
    RateLimited: "RATE_LIMITED",
    QuotaExceeded: "QUOTA_EXCEEDED",
    MessageQuotaExceeded: "MESSAGE_QUOTA_EXCEEDED",
    UnknownApp: "UNKNOWN_APP",
    AccessDenied: "ACCESS_DENIED",
    AppNotAllowed: "APP_NOT_ALLOWED",
    /** The relay hosts a different app under this id. */
    AppMismatch: "APP_MISMATCH",
    /** The operator paused the app: publishes are refused until it is resumed. */
    AppPaused: "APP_PAUSED",
    /** The connection hit a relay per-connection cap (e.g. subscriptions); not tied to any outbox event. */
    ConnectionLimited: "CONNECTION_LIMITED",
    /** The channel is end-to-end encrypted and the payload was not an encrypted envelope; the event can never succeed as sent. */
    EncryptionRequired: "ENCRYPTION_REQUIRED",
    /**
     * The client knows the channel as private but it is not private on this relay (typically after a move). The
     * event is kept in the outbox and sent once the channel exists here as private.
     */
    ChannelNotPrivate: "CHANNEL_NOT_PRIVATE",
} as const;

/** The outcome of classifying a server error code. */
export interface ErrorClassification {
    /** True when the error represents the relay limiting/refusing the app (quota, rate, registration, access). */
    isLimit: boolean;
    /** True when retrying the same event later may succeed. */
    isTransient: boolean;
    /** True when retrying the same event can never succeed, so a matching outbox entry should be dead-lettered. */
    isEventFatal: boolean;
    /**
     * True when the event itself is fine but does not belong on this relay as it is now. It goes back to the outbox and
     * is sent again after the next connect.
     */
    isHeld?: boolean;
}

/** Classify a server error code into limit / retry semantics. */
export function classifyErrorCode(code: string): ErrorClassification {
    switch (code) {
        case VestaErrorCodes.RateLimited:
        case VestaErrorCodes.AppPaused:
            return { isLimit: true, isTransient: true, isEventFatal: false };
        case VestaErrorCodes.ConnectionLimited:
            return { isLimit: true, isTransient: false, isEventFatal: false };
        case VestaErrorCodes.QuotaExceeded:
        case VestaErrorCodes.MessageQuotaExceeded:
        case VestaErrorCodes.AccessDenied:
            return { isLimit: true, isTransient: false, isEventFatal: true };

        // This relay does not host the app; another one may, so nothing the user wrote is thrown away.
        case VestaErrorCodes.UnknownApp:
        case VestaErrorCodes.AppNotAllowed:
        case VestaErrorCodes.AppMismatch:
            return { isLimit: true, isTransient: false, isEventFatal: false, isHeld: true };

        // Succeeds as soon as an admin has re-created the channel here.
        case VestaErrorCodes.ChannelNotPrivate:
            return { isLimit: false, isTransient: true, isEventFatal: false, isHeld: true };

        // Doomed events that are client/protocol errors, not "limits": still dead-letter so the
        // offline outbox doesn't re-send them on every reconnect.
        case "INVALID_CHANNEL":
        case "INVALID_SIGNATURE":
        case "SIGNATURE_REQUIRED":
        case "CLIENT_ID_MISMATCH":
        case "PROTOCOL_NAMESPACE_RESERVED":
        case "CHANNEL_DELETED":
        case VestaErrorCodes.EncryptionRequired:
            return { isLimit: false, isTransient: false, isEventFatal: true };

        // Unknown codes: be conservative: don't dead-letter, don't claim it's a limit.
        default:
            return { isLimit: false, isTransient: true, isEventFatal: false };
    }
}
