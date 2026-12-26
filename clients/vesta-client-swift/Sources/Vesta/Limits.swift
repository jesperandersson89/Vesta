/// Names of optional relay capabilities advertised in `WELCOME`.
public enum RelayFeatures {
    /// The relay enforces the encrypted envelope on encrypted channels and can revoke access.
    public static let encryptedChannels: String = "encrypted-channels"
    /// The operator accepts clients re-publishing their own older events after a move from another relay.
    public static let historyCopy: String = "history-copy"
}

/// Relay error codes the SDK treats specially.
public enum VestaErrorCode {
    public static let rateLimited: String = "RATE_LIMITED"
    public static let quotaExceeded: String = "QUOTA_EXCEEDED"
    public static let messageQuotaExceeded: String = "MESSAGE_QUOTA_EXCEEDED"
    public static let unknownApp: String = "UNKNOWN_APP"
    public static let accessDenied: String = "ACCESS_DENIED"
    public static let appNotAllowed: String = "APP_NOT_ALLOWED"
    /// The relay hosts a different app under this id.
    public static let appMismatch: String = "APP_MISMATCH"
    public static let appPaused: String = "APP_PAUSED"
    public static let connectionLimited: String = "CONNECTION_LIMITED"
    public static let encryptionRequired: String = "ENCRYPTION_REQUIRED"
    /// The client knows the channel as private but it is not private on this relay, typically after a move. The event
    /// waits in the outbox until the channel exists here as private.
    public static let channelNotPrivate: String = "CHANNEL_NOT_PRIVATE"
}

/// The relay is limiting or refusing the app.
public struct VestaLimitNotice: Sendable, Equatable {
    public var code: String
    public var message: String
    public var channelId: String?
    public var eventId: String?
    /// True when trying again later may succeed.
    public var isTransient: Bool
}

/// The outcome of ``classifyErrorCode(_:)``.
public struct ErrorClassification: Sendable, Equatable {
    /// The relay is limiting or refusing the app (quota, rate, registration, access).
    public var isLimit = false
    /// Sending the same event later may succeed.
    public var isTransient = false
    /// Sending the same event can never succeed.
    public var isEventFatal = false
    /// The event is fine but does not belong on this relay as it is now, so it goes back to the outbox.
    public var isHeld = false
}

/// Classifies a relay error code, identically in every Vesta SDK.
public func classifyErrorCode(_ code: String) -> ErrorClassification {
    switch code {
    case VestaErrorCode.rateLimited, VestaErrorCode.appPaused:
        ErrorClassification(isLimit: true, isTransient: true)
    case VestaErrorCode.connectionLimited:
        ErrorClassification(isLimit: true)
    case VestaErrorCode.quotaExceeded, VestaErrorCode.messageQuotaExceeded, VestaErrorCode.accessDenied:
        ErrorClassification(isLimit: true, isEventFatal: true)
    // This relay does not host the app; another one may, so nothing the user wrote is thrown away.
    case VestaErrorCode.unknownApp, VestaErrorCode.appNotAllowed, VestaErrorCode.appMismatch:
        ErrorClassification(isLimit: true, isHeld: true)
    // Succeeds as soon as an admin has created the channel here again.
    case VestaErrorCode.channelNotPrivate:
        ErrorClassification(isTransient: true, isHeld: true)
    case "INVALID_CHANNEL", "INVALID_SIGNATURE", "SIGNATURE_REQUIRED", "CLIENT_ID_MISMATCH", "PROTOCOL_NAMESPACE_RESERVED",
        "CHANNEL_DELETED", VestaErrorCode.encryptionRequired:
        ErrorClassification(isEventFatal: true)
    default:
        ErrorClassification(isTransient: true)
    }
}
