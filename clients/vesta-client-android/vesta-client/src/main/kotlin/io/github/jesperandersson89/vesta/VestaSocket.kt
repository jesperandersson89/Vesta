package io.github.jesperandersson89.vesta

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** A text WebSocket as the connection needs it; implement it (with [VestaSocketFactory]) to plug in another transport or a test double. */
public interface VestaSocket {
    /** Queues [text]; false when the socket is closed or its queue is full. */
    public fun send(text: String): Boolean

    public fun close(code: Int, reason: String)
}

/** Callbacks a [VestaSocket] raises. They may arrive on any thread. */
public interface VestaSocketListener {
    public fun onOpen()

    public fun onMessage(text: String)

    /** The socket closed (by either side). Not called after [onFailure]. */
    public fun onClosed(code: Int, reason: String)

    /** The socket failed or could not be opened. Not called after [onClosed]. */
    public fun onFailure(message: String)
}

public fun interface VestaSocketFactory {
    public fun create(url: String, listener: VestaSocketListener): VestaSocket
}

/** The default transport: an OkHttp WebSocket. Pass your own [OkHttpClient] to share its connection pool, proxy or certificate settings. */
public class OkHttpSocketFactory(
    private val client: OkHttpClient = OkHttpClient.Builder()
        // WebSocket pings keep mobile NAT mappings alive and surface dead sockets so auto-reconnect can kick in.
        .pingInterval(java.time.Duration.ofSeconds(30))
        .build(),
) : VestaSocketFactory {
    override fun create(url: String, listener: VestaSocketListener): VestaSocket {
        val request: Request = Request.Builder().url(url).build()
        val webSocket: WebSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen()

                override fun onMessage(webSocket: WebSocket, text: String) = listener.onMessage(text)

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(code, reason)

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    listener.onFailure(t.message ?: t.javaClass.simpleName)
                }
            },
        )
        return object : VestaSocket {
            override fun send(text: String): Boolean = webSocket.send(text)

            override fun close(code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }
    }
}
