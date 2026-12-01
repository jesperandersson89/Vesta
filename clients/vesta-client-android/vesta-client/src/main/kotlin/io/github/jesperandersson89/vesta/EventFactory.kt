package io.github.jesperandersson89.vesta

import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

private val uuidRandom = SecureRandom()

/** A time-ordered UUID v7 (RFC 9562), lower-case, as the C# SDK generates for event ids. */
public fun newEventId(): String {
    val bytes = ByteArray(16).also { uuidRandom.nextBytes(it) }
    val millis: Long = System.currentTimeMillis()
    for (i: Int in 0..5) bytes[i] = (millis shr (8 * (5 - i))).toByte()
    bytes[6] = (bytes[6].toInt() and 0x0f or 0x70).toByte()
    bytes[8] = (bytes[8].toInt() and 0x3f or 0x80).toByte()
    var msb = 0L
    var lsb = 0L
    for (i: Int in 0..7) msb = (msb shl 8) or (bytes[i].toLong() and 0xff)
    for (i: Int in 8..15) lsb = (lsb shl 8) or (bytes[i].toLong() and 0xff)
    return UUID(msb, lsb).toString()
}

/** The current instant as an ISO-8601 string with millisecond precision. */
public fun nowTimestamp(): String = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()

/**
 * Creates and signs a new event authored by [identity] (its client id always matches the signing key).
 */
public fun createEvent(
    channelId: String,
    identity: VestaIdentity,
    eventType: String,
    payload: JsonElement = JsonNull,
    replace: Boolean = false,
    parentId: String? = null,
    metadata: JsonObject? = null,
    volatile: Boolean? = null,
): VestaEvent = Signing.signEvent(
    VestaEvent(
        id = newEventId(),
        channelId = channelId,
        timestamp = nowTimestamp(),
        clientId = identity.clientId,
        eventType = eventType,
        payload = payload,
        parentId = parentId,
        volatile = volatile,
        replace = replace,
        metadata = metadata,
    ),
    identity.privateKey,
)

/** Creates an unsigned event for [clientId]; only useful against relays that do not require signatures. */
public fun createUnsignedEvent(
    channelId: String,
    clientId: String,
    eventType: String,
    payload: JsonElement = JsonNull,
    replace: Boolean = false,
    parentId: String? = null,
    metadata: JsonObject? = null,
    volatile: Boolean? = null,
): VestaEvent = VestaEvent(
    id = newEventId(),
    channelId = channelId,
    timestamp = nowTimestamp(),
    clientId = clientId,
    eventType = eventType,
    payload = payload,
    parentId = parentId,
    volatile = volatile,
    replace = replace,
    metadata = metadata,
)
