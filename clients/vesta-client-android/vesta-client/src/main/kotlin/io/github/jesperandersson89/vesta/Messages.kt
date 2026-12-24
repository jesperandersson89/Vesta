package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Visibility of a channel created with [CreateChannelMessage]. */
public enum class ChannelVisibility(public val wire: String) {
    PUBLIC("public"),
    PRIVATE("private"),
    BROADCAST("broadcast"),
}

/** Role granted with [GrantAccessMessage]. */
public enum class ChannelRole(public val wire: String) {
    MEMBER("member"),
    ADMIN("admin"),
    READER("reader"),
}

/** Client to relay messages. The wire discriminator is the top-level `type` field. */
public sealed interface ClientMessage {
    public val type: String

    /** The JSON object sent over the socket. */
    public fun toJson(): JsonObject
}

/** Server to client messages. */
public sealed interface ServerMessage

private fun obj(type: String, vararg fields: Pair<String, JsonElement?>): JsonObject {
    val map = LinkedHashMap<String, JsonElement>()
    map["type"] = JsonPrimitive(type)
    for ((key: String, value: JsonElement?) in fields) if (value != null) map[key] = value
    return JsonObject(map)
}

private fun strings(values: List<String>): JsonArray = JsonArray(values.map { JsonPrimitive(it) })

private fun longs(values: Map<String, Long>): JsonObject = JsonObject(values.mapValues { JsonPrimitive(it.value) })

public data class HelloMessage(
    val clientId: String,
    val channels: List<String>,
    val lastSequences: Map<String, Long>,
    val publicKey: String? = null,
    /** Advertises that this client can answer a `CHALLENGE`; relays only challenge clients that set it. */
    val proofSupported: Boolean = false,
    /**
     * Last-seen sequence per channel, per relay epoch. The client does not know which numbering it will meet
     * before `WELCOME`, so it offers what it has; the relay picks its own epoch or falls back to [lastSequences].
     */
    val positions: Map<String, Map<String, Long>> = emptyMap(),
    val protocolVersion: Int = ProtocolVersion.CURRENT,
    /** The software behind the connection, such as `vesta-android/1.2.3`; for the relay's logs and statistics. */
    val client: String? = null,
    /**
     * The app this client is. A relay that hosts a different app under that id, or requires registration and does not
     * know it, answers with an error and closes the connection before `WELCOME`.
     */
    val app: AppClaim? = null,
) : ClientMessage {
    override val type: String get() = "HELLO"
    override fun toJson(): JsonObject = obj(
        type,
        "protocolVersion" to JsonPrimitive(protocolVersion),
        "client" to client?.let { JsonPrimitive(it) },
        "clientId" to JsonPrimitive(clientId),
        "channels" to strings(channels),
        "lastSequences" to longs(lastSequences),
        "positions" to if (positions.isEmpty()) null else JsonObject(positions.mapValues { longs(it.value) }),
        "publicKey" to (publicKey?.let { JsonPrimitive(it) } ?: JsonNull),
        "proofSupported" to if (proofSupported) JsonPrimitive(true) else null,
        "app" to app?.let { JsonObject(mapOf("id" to JsonPrimitive(it.id), "fingerprint" to JsonPrimitive(it.fingerprint))) },
    )
}

/** Which app a client says it is: the namespace it uses on this relay, and its [computeAppFingerprint]. */
public data class AppClaim(val id: String, val fingerprint: String)

public data class ProveMessage(val signature: String) : ClientMessage {
    override val type: String get() = "PROVE"
    override fun toJson(): JsonObject = obj(type, "signature" to JsonPrimitive(signature))
}

public data class PublishMessage(
    val channelId: String,
    val event: VestaEvent,
    /**
     * Set when the client knows the channel as private: the relay must then refuse the event with
     * `CHANNEL_NOT_PRIVATE` unless the channel is private here, instead of creating it as public.
     */
    val private: Boolean = false,
) : ClientMessage {
    override val type: String get() = "PUBLISH"
    override fun toJson(): JsonObject = obj(
        type,
        "channelId" to JsonPrimitive(channelId),
        "event" to Protocol.eventToJson(event),
        "private" to if (private) JsonPrimitive(true) else null,
    )
}

public data class SubscribeMessage(val channelId: String, val fromSequence: Long? = null) : ClientMessage {
    override val type: String get() = "SUBSCRIBE"
    override fun toJson(): JsonObject = obj(
        type,
        "channelId" to JsonPrimitive(channelId),
        "fromSequence" to (fromSequence?.let { JsonPrimitive(it) } ?: JsonNull),
    )
}

public data class UnsubscribeMessage(val channelId: String) : ClientMessage {
    override val type: String get() = "UNSUBSCRIBE"
    override fun toJson(): JsonObject = obj(type, "channelId" to JsonPrimitive(channelId))
}

public data class FetchMessage(
    val channelId: String,
    val fromSequence: Long,
    val toSequence: Long? = null,
    val limit: Int? = null,
) : ClientMessage {
    override val type: String get() = "FETCH"
    override fun toJson(): JsonObject = obj(
        type,
        "channelId" to JsonPrimitive(channelId),
        "fromSequence" to JsonPrimitive(fromSequence),
        "toSequence" to (toSequence?.let { JsonPrimitive(it) } ?: JsonNull),
        "limit" to (limit?.let { JsonPrimitive(it) } ?: JsonNull),
    )
}

/**
 * Creates a channel with explicit visibility. [encrypted] (private only) makes the relay require the
 * encrypted envelope on every app event; only send it to a relay that advertises
 * [RelayFeatures.ENCRYPTED_CHANNELS].
 */
public data class CreateChannelMessage(
    val channelId: String,
    val visibility: ChannelVisibility = ChannelVisibility.PRIVATE,
    val initialMembers: List<String> = emptyList(),
    val encrypted: Boolean = false,
) : ClientMessage {
    override val type: String get() = "CREATE_CHANNEL"
    override fun toJson(): JsonObject = obj(
        type,
        "channelId" to JsonPrimitive(channelId),
        "visibility" to JsonPrimitive(visibility.wire),
        "initialMembers" to strings(initialMembers),
        "encrypted" to if (encrypted) JsonPrimitive(true) else null,
    )
}

public data class GrantAccessMessage(val channelId: String, val clientId: String, val role: ChannelRole = ChannelRole.MEMBER) : ClientMessage {
    override val type: String get() = "GRANT_ACCESS"
    override fun toJson(): JsonObject = obj(
        type,
        "channelId" to JsonPrimitive(channelId),
        "clientId" to JsonPrimitive(clientId),
        "role" to JsonPrimitive(role.wire),
    )
}

public data class RevokeAccessMessage(val channelId: String, val clientId: String) : ClientMessage {
    override val type: String get() = "REVOKE_ACCESS"
    override fun toJson(): JsonObject = obj(type, "channelId" to JsonPrimitive(channelId), "clientId" to JsonPrimitive(clientId))
}

public data class RegisterAppMessage(
    val appId: String,
    /** Which app to host; the relay derives it from [appId] and the connecting client when null. */
    val fingerprint: String? = null,
) : ClientMessage {
    override val type: String get() = "REGISTER_APP"
    override fun toJson(): JsonObject = obj(type, "appId" to JsonPrimitive(appId), "fingerprint" to fingerprint?.let { JsonPrimitive(it) })
}

public data class DeleteChannelMessage(val channelId: String) : ClientMessage {
    override val type: String get() = "DELETE_CHANNEL"
    override fun toJson(): JsonObject = obj(type, "channelId" to JsonPrimitive(channelId))
}

public data class ChallengeMessage(val nonce: String) : ServerMessage

public data class WelcomeMessage(
    val serverId: String,
    val channels: List<String>,
    /** 0 when the relay sent none. No other field is worth reading when it is below [ProtocolVersion.CURRENT]. */
    val protocolVersion: Int,
    /** Optional relay capabilities (see [RelayFeatures]). */
    val features: List<String>,
    /** Identifies the sequence numbering of this relay's database. */
    val epoch: String,
    /** The last sequence assigned in each channel subscribed by the `HELLO`. */
    val latestSequences: Map<String, Long>,
    /** Which of [channels] are private here. */
    val privateChannels: List<String>,
) : ServerMessage

public data class EventMessage(
    val channelId: String,
    val event: VestaEvent,
    val sequence: Long,
    val receivedAt: String,
) : ServerMessage

public data class EventsBatchMessage(val channelId: String, val events: List<SequencedEvent>) : ServerMessage

/** A publish was stored; with [NIL_EVENT_ID] a control request (register, create, grant, delete) succeeded. */
public data class AckMessage(
    val channelId: String,
    val eventId: String,
    val sequence: Long,
    /** Whether the channel is private here; sent for `CREATE_CHANNEL` and the first publish `WELCOME` did not cover. */
    val private: Boolean? = null,
) : ServerMessage {
    public val isControl: Boolean get() = eventId == NIL_EVENT_ID

    public companion object {
        public const val NIL_EVENT_ID: String = "00000000-0000-0000-0000-000000000000"
    }
}

public data class ErrorMessage(
    val code: String,
    val message: String,
    val eventId: String? = null,
    val channelId: String? = null,
) : ServerMessage

/** The JSON wire format: encodes [ClientMessage]s and decodes [ServerMessage]s. */
public object Protocol {
    private val json = Json

    public fun encode(message: ClientMessage): String = message.toJson().toString()

    /** Decodes a frame; returns null for malformed JSON or a message type this SDK does not know. */
    public fun decode(text: String): ServerMessage? {
        val root: JsonObject = try {
            json.parseToJsonElement(text).jsonObject
        } catch (_: Exception) {
            return null
        }
        return try {
            decode(root)
        } catch (_: Exception) {
            null
        }
    }

    internal fun decode(root: JsonObject): ServerMessage? = when (root.str("type")) {
        "CHALLENGE" -> ChallengeMessage(root.req("nonce"))
        "WELCOME" -> WelcomeMessage(
            serverId = root.req("serverId"),
            channels = root.stringList("channels"),
            protocolVersion = (root["protocolVersion"] as? JsonPrimitive)?.intOrNull ?: 0,
            features = root.stringList("features"),
            epoch = root.str("epoch").orEmpty(),
            latestSequences = (root["latestSequences"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.long }.orEmpty(),
            privateChannels = root.stringList("privateChannels"),
        )
        "EVENT" -> EventMessage(
            channelId = root.req("channelId"),
            event = eventFromJson(root.getValue("event").jsonObject),
            sequence = root.getValue("sequence").jsonPrimitive.long,
            receivedAt = root.str("receivedAt").orEmpty(),
        )
        "EVENTS_BATCH" -> EventsBatchMessage(
            channelId = root.req("channelId"),
            events = root.getValue("events").jsonArray.map { sequencedFromJson(it.jsonObject) },
        )
        "ACK" -> AckMessage(
            channelId = root.str("channelId").orEmpty(),
            eventId = root.req("eventId"),
            sequence = root["sequence"]?.jsonPrimitive?.long ?: 0L,
            private = root["private"]?.jsonPrimitive?.booleanOrNull,
        )
        "ERROR" -> ErrorMessage(
            code = root.req("code"),
            message = root.str("message").orEmpty(),
            eventId = root.str("eventId"),
            channelId = root.str("channelId"),
        )
        else -> null
    }

    public fun eventToJson(event: VestaEvent): JsonObject {
        val map = LinkedHashMap<String, JsonElement>()
        map["id"] = JsonPrimitive(event.id)
        map["channelId"] = JsonPrimitive(event.channelId)
        map["timestamp"] = JsonPrimitive(event.timestamp)
        map["clientId"] = JsonPrimitive(event.clientId)
        map["eventType"] = JsonPrimitive(event.eventType)
        map["payload"] = event.payload
        event.parentId?.let { map["parentId"] = JsonPrimitive(it) }
        event.signature?.let { map["signature"] = JsonPrimitive(it) }
        event.volatile?.let { map["volatile"] = JsonPrimitive(it) }
        if (event.replace) map["replace"] = JsonPrimitive(true)
        event.metadata?.let { map["metadata"] = it }
        return JsonObject(map)
    }

    public fun eventFromJson(root: JsonObject): VestaEvent = VestaEvent(
        id = root.req("id"),
        channelId = root.req("channelId"),
        timestamp = root.req("timestamp"),
        clientId = root.req("clientId"),
        eventType = root.req("eventType"),
        payload = root["payload"] ?: JsonNull,
        parentId = root.str("parentId"),
        signature = root.str("signature"),
        volatile = root["volatile"]?.jsonPrimitive?.booleanOrNull,
        replace = root["replace"]?.jsonPrimitive?.booleanOrNull ?: false,
        metadata = (root["metadata"] as? JsonObject),
    )

    public fun sequencedFromJson(root: JsonObject): SequencedEvent = SequencedEvent(
        event = eventFromJson(root.getValue("event").jsonObject),
        sequence = root.getValue("sequence").jsonPrimitive.long,
        receivedAt = root.str("receivedAt").orEmpty(),
    )

    public fun sequencedToJson(event: SequencedEvent): JsonObject = JsonObject(
        mapOf(
            "event" to eventToJson(event.event),
            "sequence" to JsonPrimitive(event.sequence),
            "receivedAt" to JsonPrimitive(event.receivedAt),
        ),
    )

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    private fun JsonObject.req(key: String): String = str(key) ?: throw IllegalArgumentException("Missing '$key'")

    private fun JsonObject.stringList(key: String): List<String> =
        (this[key] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList()
}
