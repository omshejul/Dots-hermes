package app.dotshermes.data.gateway

import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal fun site(text: String): String? {
    val input = text.trim()
    if (input.length !in 1..4096 || input.any { it.isWhitespace() || it == '\\' }) return null
    val url = (if ("://" in input) input else "https://$input").toHttpUrlOrNull() ?: return null
    return url.toString().takeIf {
        url.isHttps && url.port == 443 && '.' in url.host && url.username.isEmpty() &&
            url.password.isEmpty() && it.length <= 4096
    }
}

private val transport by lazy {
    OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
        .pingInterval(40, TimeUnit.SECONDS).build()
}

private const val UNAVAILABLE = "Couldn’t open this page on the Mac mini. Try again."
private const val ENDED = "The browser session ended. Open the page again to reconnect."

internal fun browserRequest(agent: AgentLink): Request {
    require(agent.url == BuildConfig.DEFAULT_GATEWAY_URL && agent.url.startsWith("wss://"))
    return Request.Builder().url(agent.url)
        .header("Authorization", "Bearer ${agent.token.trim()}")
        .header("X-Menaka-Agent", requireNotNull(agent.remoteId))
        .header("X-Menaka-Browser", "1").build()
}

// The native gateway must confirm the browser-only route before it receives a URL.
// Menaka Test has a dedicated endpoint with its own installation pairing.
internal class ManualBrowser(private val site: String) : WebSocketListener() {
    @Volatile private var socket: WebSocket? = null
    @Volatile private var closed = false
    private var waitingForGateway = false
    val browser = LiveBrowserClient { socket?.send(it) == true }
    val failure = MutableStateFlow<String?>(null)

    fun open(request: Request?, sockets: WebSocket.Factory = transport) {
        if (closed) return
        if (request == null) {
            failure.value = UNAVAILABLE
            return
        }
        waitingForGateway = request.header("X-Menaka-Browser") != null
        socket = sockets.newWebSocket(request, this)
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (closed) return webSocket.cancel()
        if (!waitingForGateway) navigate(webSocket)
    }

    private fun navigate(webSocket: WebSocket) {
        val command = JSONObject().put("type", "open").put("url", site)
        if (!webSocket.send(command.toString())) failure.value = UNAVAILABLE
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (closed) return
        try {
            val frame = JSONObject(text)
            if (waitingForGateway) {
                if (frame.optString("type") != "browser_ready") {
                    failure.value = UNAVAILABLE
                    return webSocket.cancel()
                }
                waitingForGateway = false
                return navigate(webSocket)
            }
            when (frame.optString("type")) {
                "browser_active" -> if (frame.optString("session").isBlank()) failure.value = ENDED
                    else browser.receive(frame)
                "browser_frame" -> browser.receive(frame)
                else -> failure.value = UNAVAILABLE
            }
        } catch (_: org.json.JSONException) {
            failure.value = UNAVAILABLE
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        failure.value = when (code) {
            1008 -> "Use a public HTTPS address."
            1013 -> UNAVAILABLE
            else -> ENDED
        }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        failure.value = when (response?.code) {
            401, 403, 404, 410 -> "Browser access is unavailable on this phone."
            409 -> "Another session is still open. Try again in a moment."
            else -> UNAVAILABLE
        }
    }

    fun close() {
        closed = true
        browser.stop()
        if (browser.page.value == null) socket?.cancel() else socket?.close(1000, null)
        socket = null
        browser.reset()
    }
}
