package io.github.jesperandersson89.vesta

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A scripted socket: the test decides when it opens and what the "relay" says. */
class FakeSocket(val url: String, private val listener: VestaSocketListener) : VestaSocket {
    val sent: CopyOnWriteArrayList<JsonObject> = CopyOnWriteArrayList()

    @Volatile
    var closedWith: Int? = null

    override fun send(text: String): Boolean {
        if (closedWith != null) return false
        sent += Json.parseToJsonElement(text).jsonObject
        return true
    }

    override fun close(code: Int, reason: String) {
        closedWith = code
    }

    fun open() = listener.onOpen()

    fun receive(json: String) = listener.onMessage(json)

    fun fail(message: String) = listener.onFailure(message)

    fun sentOfType(type: String): List<JsonObject> = sent.filter { it.getValue("type").jsonPrimitive.content == type }
}

class FakeSocketFactory : VestaSocketFactory {
    val sockets: CopyOnWriteArrayList<FakeSocket> = CopyOnWriteArrayList()

    override fun create(url: String, listener: VestaSocketListener): VestaSocket = FakeSocket(url, listener).also { sockets += it }
}

suspend fun waitUntil(timeoutMs: Long = 5_000, what: String = "condition", condition: () -> Boolean) {
    try {
        withTimeout(timeoutMs) {
            while (!condition()) delay(5)
        }
    } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("Timed out waiting for $what")
    }
}

suspend fun FakeSocketFactory.socket(index: Int = 0): FakeSocket {
    waitUntil(what = "socket #$index") { sockets.size > index }
    return sockets[index]
}

fun welcome(vararg channels: String, features: List<String> = emptyList()): String =
    """{"type":"WELCOME","protocolVersion":1,"epoch":"scripted","latestSequences":{},"privateChannels":[],"serverId":"relay-1","channels":[${channels.joinToString(",") { "\"$it\"" }}],"features":[${features.joinToString(",") { "\"$it\"" }}]}"""
