package io.github.jesperandersson89.vesta

/** Names of optional relay capabilities advertised in `WELCOME.features`. */
public object RelayFeatures {
    /** The relay enforces the encrypted envelope on encrypted channels and understands `REVOKE_ACCESS`. */
    public const val ENCRYPTED_CHANNELS: String = "encrypted-channels"

    /** The operator accepts clients re-publishing their own older events after a move from another relay. */
    public const val HISTORY_COPY: String = "history-copy"
}

/** Codes the relay puts in `ERROR` messages that the SDK treats specially. */
public object VestaErrorCodes {
    public const val RATE_LIMITED: String = "RATE_LIMITED"
    public const val QUOTA_EXCEEDED: String = "QUOTA_EXCEEDED"
    public const val MESSAGE_QUOTA_EXCEEDED: String = "MESSAGE_QUOTA_EXCEEDED"
    public const val UNKNOWN_APP: String = "UNKNOWN_APP"
    public const val ACCESS_DENIED: String = "ACCESS_DENIED"
    public const val APP_NOT_ALLOWED: String = "APP_NOT_ALLOWED"

    /** The relay hosts a different app under this id. */
    public const val APP_MISMATCH: String = "APP_MISMATCH"
    public const val APP_PAUSED: String = "APP_PAUSED"
    public const val CONNECTION_LIMITED: String = "CONNECTION_LIMITED"
    public const val ENCRYPTION_REQUIRED: String = "ENCRYPTION_REQUIRED"

    /**
     * The client knows the channel as private but it is not private on this relay (typically after a move). The
     * event is kept in the outbox and sent once the channel exists here as private.
     */
    public const val CHANNEL_NOT_PRIVATE: String = "CHANNEL_NOT_PRIVATE"
}

/** A structured "your app is being limited" signal, raised through the connection's limit listener. */
public data class VestaLimitNotice(
    /** The raw relay error code, e.g. `RATE_LIMITED`. */
    val code: String,
    val message: String,
    val channelId: String? = null,
    val eventId: String? = null,
    /** True when retrying later may succeed (the token bucket refills, the app is resumed). */
    val isTransient: Boolean,
)

/** The outcome of [classifyErrorCode]. */
public data class ErrorClassification(
    /** The relay is limiting or refusing the app (quota, rate, registration, access). */
    val isLimit: Boolean,
    /** Retrying the same event later may succeed. */
    val isTransient: Boolean,
    /** Retrying the same event can never succeed, so its outbox entry should be dead-lettered. */
    val isEventFatal: Boolean,
    /**
     * The event itself is fine but does not belong on this relay as it is now. It goes back to the outbox and is sent
     * again after the next connect.
     */
    val isHeld: Boolean = false,
)

/** Classifies a relay error code; identical in every Vesta SDK so managed and self-hosted relays behave alike. */
public fun classifyErrorCode(code: String): ErrorClassification = when (code) {
    VestaErrorCodes.RATE_LIMITED, VestaErrorCodes.APP_PAUSED ->
        ErrorClassification(isLimit = true, isTransient = true, isEventFatal = false)
    VestaErrorCodes.CONNECTION_LIMITED ->
        ErrorClassification(isLimit = true, isTransient = false, isEventFatal = false)
    VestaErrorCodes.QUOTA_EXCEEDED,
    VestaErrorCodes.MESSAGE_QUOTA_EXCEEDED,
    VestaErrorCodes.ACCESS_DENIED,
    -> ErrorClassification(isLimit = true, isTransient = false, isEventFatal = true)
    // This relay does not host the app; another one may, so nothing the user wrote is thrown away.
    VestaErrorCodes.UNKNOWN_APP,
    VestaErrorCodes.APP_NOT_ALLOWED,
    VestaErrorCodes.APP_MISMATCH,
    -> ErrorClassification(isLimit = true, isTransient = false, isEventFatal = false, isHeld = true)
    // Succeeds as soon as an admin has re-created the channel here.
    VestaErrorCodes.CHANNEL_NOT_PRIVATE ->
        ErrorClassification(isLimit = false, isTransient = true, isEventFatal = false, isHeld = true)
    "INVALID_CHANNEL",
    "INVALID_SIGNATURE",
    "SIGNATURE_REQUIRED",
    "CLIENT_ID_MISMATCH",
    "PROTOCOL_NAMESPACE_RESERVED",
    "CHANNEL_DELETED",
    VestaErrorCodes.ENCRYPTION_REQUIRED,
    -> ErrorClassification(isLimit = false, isTransient = false, isEventFatal = true)
    else -> ErrorClassification(isLimit = false, isTransient = true, isEventFatal = false)
}
