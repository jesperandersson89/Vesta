package io.github.jesperandersson89.vesta

import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * A tiny in-memory relay behind [VestaSocketFactory]: answers HELLO with a WELCOME that advertises
 * `encrypted-channels`, sequences PUBLISH into EVENT for every subscriber, replays history on SUBSCRIBE, keeps a
 * member list per created channel and enforces the encrypted envelope. All relay state lives on one thread, like a
 * real relay's message loop, so two real connections can talk through it.
 */
class FakeRelay : VestaSocketFactory {
    private inner class RelaySocket(val listener: VestaSocketListener) : VestaSocket {
        var clientId: String = ""
        var closed: Boolean = false
        val subscriptions: MutableSet<String> = HashSet()

        override fun send(text: String): Boolean {
            if (closed) return false
            executor.execute { handle(this, Json.parseToJsonElement(text).jsonObject) }
            return true
        }

        override fun close(code: Int, reason: String) {
            executor.execute {
                closed = true
                sockets.remove(this)
            }
        }

        fun inject(type: String, vararg fields: Pair<String, JsonElement>) {
            if (closed) return
            listener.onMessage(JsonObject(mapOf("type" to JsonPrimitive(type)) + fields).toString())
        }
    }

    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val sockets: MutableSet<RelaySocket> = LinkedHashSet()
    private val sequences: MutableMap<String, Long> = HashMap()
    private val stored: MutableMap<String, MutableList<SequencedEvent>> = HashMap()
    private val members: MutableMap<String, MutableSet<String>> = HashMap()
    private val encrypted: MutableSet<String> = HashSet()

    override fun create(url: String, listener: VestaSocketListener): VestaSocket {
        val socket = RelaySocket(listener)
        executor.execute { sockets.add(socket) }
        // The connection publishes its socket reference only after create() returns, so open slightly later.
        executor.schedule({ listener.onOpen() }, 20, TimeUnit.MILLISECONDS)
        return socket
    }

    /** Every event the relay stored for [channelId], in sequence order. */
    fun storedEvents(channelId: String): List<SequencedEvent> =
        executor.submit<List<SequencedEvent>> { stored[channelId]?.toList() ?: emptyList() }.get()

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun handle(socket: RelaySocket, message: JsonObject) {
        val channelId: String = message["channelId"]?.jsonPrimitive?.content.orEmpty()
        when (message.getValue("type").jsonPrimitive.content) {
            "HELLO" -> {
                socket.clientId = message.getValue("clientId").jsonPrimitive.content
                socket.inject(
                    "WELCOME",
                    "protocolVersion" to JsonPrimitive(ProtocolVersion.CURRENT),
                    "epoch" to JsonPrimitive("fake"),
                    "serverId" to JsonPrimitive("fake"),
                    "channels" to JsonArray(emptyList()),
                    "features" to JsonArray(listOf(JsonPrimitive(RelayFeatures.ENCRYPTED_CHANNELS))),
                )
            }
            "CREATE_CHANNEL" -> {
                if (members.containsKey(channelId)) {
                    sendError(socket, "CHANNEL_EXISTS", channelId)
                    return
                }
                val initial: List<String> = message.getValue("initialMembers").jsonArray.map { it.jsonPrimitive.content }
                members[channelId] = (setOf(socket.clientId) + initial).toMutableSet()
                if (message["encrypted"]?.jsonPrimitive?.content == "true") encrypted += channelId
                socket.subscriptions += channelId
                controlAck(socket, channelId)
            }
            "GRANT_ACCESS" -> {
                members[channelId]?.add(message.getValue("clientId").jsonPrimitive.content)
                controlAck(socket, channelId)
            }
            "REVOKE_ACCESS" -> {
                members[channelId]?.remove(message.getValue("clientId").jsonPrimitive.content)
                controlAck(socket, channelId)
            }
            "SUBSCRIBE" -> {
                if (members[channelId]?.contains(socket.clientId) == false) {
                    sendError(socket, "ACCESS_DENIED", channelId)
                    return
                }
                socket.subscriptions += channelId
                val from: Long = message["fromSequence"]?.jsonPrimitive?.longOrNull ?: 0L
                val history: List<SequencedEvent> = stored[channelId].orEmpty().filter { it.sequence >= from }
                if (history.isNotEmpty()) {
                    socket.inject(
                        "EVENTS_BATCH",
                        "channelId" to JsonPrimitive(channelId),
                        "events" to JsonArray(history.map { Protocol.sequencedToJson(it) }),
                    )
                }
            }
            "PUBLISH" -> publish(socket, channelId, Protocol.eventFromJson(message.getValue("event").jsonObject))
        }
    }

    private fun publish(socket: RelaySocket, channelId: String, event: VestaEvent) {
        if (members[channelId]?.contains(socket.clientId) == false) {
            sendError(socket, "ACCESS_DENIED", channelId, event.id)
            return
        }
        if (encrypted.contains(channelId) && !event.eventType.startsWith("vesta.") && !ChannelCrypto.isEnvelope(event.payload)) {
            sendError(socket, "ENCRYPTION_REQUIRED", channelId, event.id)
            return
        }
        val sequence: Long = (sequences[channelId] ?: 0L) + 1
        sequences[channelId] = sequence
        val receivedAt: String = Instant.now().toString()
        stored.getOrPut(channelId) { ArrayList() } += SequencedEvent(event, sequence, receivedAt)
        socket.inject(
            "ACK",
            "channelId" to JsonPrimitive(channelId),
            "eventId" to JsonPrimitive(event.id),
            "sequence" to JsonPrimitive(sequence),
        )
        for (subscriber: RelaySocket in sockets.toList()) {
            if (!subscriber.subscriptions.contains(channelId)) continue
            subscriber.inject(
                "EVENT",
                "channelId" to JsonPrimitive(channelId),
                "event" to Protocol.eventToJson(event),
                "sequence" to JsonPrimitive(sequence),
                "receivedAt" to JsonPrimitive(receivedAt),
            )
        }
    }

    private fun controlAck(socket: RelaySocket, channelId: String) {
        socket.inject(
            "ACK",
            "channelId" to JsonPrimitive(channelId),
            "eventId" to JsonPrimitive(AckMessage.NIL_EVENT_ID),
            "sequence" to JsonPrimitive(0),
        )
    }

    private fun sendError(socket: RelaySocket, code: String, channelId: String, eventId: String? = null) {
        val fields: MutableList<Pair<String, JsonElement>> = mutableListOf(
            "code" to JsonPrimitive(code),
            "message" to JsonPrimitive(code),
            "channelId" to JsonPrimitive(channelId),
        )
        if (eventId != null) fields += "eventId" to JsonPrimitive(eventId)
        socket.inject("ERROR", *fields.toTypedArray())
    }
}
