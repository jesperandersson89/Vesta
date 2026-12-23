package io.github.jesperandersson89.vesta

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

const val CHANNEL: String = "move/log"

fun event(name: String): VestaEvent = VestaEvent(name, CHANNEL, "2026-01-01T00:00:00Z", "app", "test.evt", JsonPrimitive(name))

/** Numbers and catches up like the real relay (`ProtocolHandler.CompleteHelloAsync`). */
class NumberingRelay(private val epoch: String, private val executor: ExecutorService) {
    val log: MutableList<SequencedEvent> = CopyOnWriteArrayList()

    @Volatile var features: List<String> = listOf(RelayFeatures.HISTORY_COPY)

    @Volatile var private: Boolean = false

    @Volatile var refuse: (VestaEvent) -> String? = { null }

    val ids: List<String> get() = log.map { it.event.id }

    fun append(event: VestaEvent): Long {
        log += SequencedEvent(event, log.size + 1L, "2026-01-01T00:00:00Z")
        return log.size.toLong()
    }

    fun appendMany(prefix: String, count: Int) = (1..count).forEach { append(event("$prefix$it")) }

    fun open(listener: VestaSocketListener): VestaSocket {
        executor.execute {
            Thread.sleep(20)
            listener.onOpen()
        }
        return object : VestaSocket {
            override fun send(text: String): Boolean {
                executor.execute { handle(Json.parseToJsonElement(text).jsonObject, listener) }
                return true
            }

            override fun close(code: Int, reason: String) = Unit
        }
    }

    private fun handle(message: JsonObject, listener: VestaSocketListener) {
        fun reply(type: String, vararg fields: Pair<String, JsonElement>) =
            listener.onMessage(JsonObject(mapOf("type" to JsonPrimitive(type)) + fields).toString())

        when (message.getValue("type").jsonPrimitive.content) {
            "HELLO" -> {
                reply(
                    "WELCOME",
                    "protocolVersion" to JsonPrimitive(ProtocolVersion.CURRENT),
                    "serverId" to JsonPrimitive("fake"),
                    "channels" to message.getValue("channels"),
                    "epoch" to JsonPrimitive(epoch),
                    "features" to JsonArray(features.map { JsonPrimitive(it) }),
                    "privateChannels" to JsonArray(if (private) listOf(JsonPrimitive(CHANNEL)) else emptyList()),
                    "latestSequences" to JsonObject(mapOf(CHANNEL to JsonPrimitive(log.size))),
                )
                val known: JsonObject? = message["positions"]?.jsonObject?.get(epoch)?.jsonObject
                val seen: Long = (known ?: message.getValue("lastSequences").jsonObject).getValue(CHANNEL).jsonPrimitive.long
                val missed: List<SequencedEvent> = log.drop(if (seen > log.size) 0 else seen.toInt())
                if (missed.isNotEmpty()) {
                    reply("EVENTS_BATCH", "channelId" to JsonPrimitive(CHANNEL), "events" to JsonArray(missed.map { Protocol.sequencedToJson(it) }))
                }
            }
            "CREATE_CHANNEL" -> {
                private = true
                reply(
                    "ACK", "channelId" to JsonPrimitive(CHANNEL), "eventId" to JsonPrimitive(AckMessage.NIL_EVENT_ID),
                    "sequence" to JsonPrimitive(0), "private" to JsonPrimitive(true),
                )
            }
            "PUBLISH" -> {
                val published: VestaEvent = Protocol.eventFromJson(message.getValue("event").jsonObject)
                val unsafe: Boolean = message.containsKey("private") && !private
                val code: String? = if (unsafe) VestaErrorCodes.CHANNEL_NOT_PRIVATE else refuse(published)
                if (code != null) {
                    reply("ERROR", "code" to JsonPrimitive(code), "message" to JsonPrimitive(code), "eventId" to JsonPrimitive(published.id), "channelId" to JsonPrimitive(CHANNEL))
                    return
                }
                reply("ACK", "channelId" to JsonPrimitive(CHANNEL), "eventId" to JsonPrimitive(published.id), "sequence" to JsonPrimitive(append(published)), "private" to JsonPrimitive(private))
            }
        }
    }
}
