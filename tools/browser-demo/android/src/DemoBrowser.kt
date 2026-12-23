package app.dotshermes

import android.content.Context
import app.dotshermes.data.gateway.LiveBrowserClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.UUID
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

// A new socket and client for every tap. Only the test browser receives the installation ID.
internal class DemoBrowser(private val site: String) : WebSocketListener() {
    @Volatile private var socket: WebSocket? = null
    @Volatile private var closed = false
    val browser = LiveBrowserClient { socket?.send(it) == true }
    val failure = MutableStateFlow<String?>(null)

    suspend fun open(context: Context, sockets: WebSocket.Factory = transport) {
        val id = withContext(Dispatchers.IO) {
            val prefs = context.getSharedPreferences("test-browser", Context.MODE_PRIVATE)
            prefs.getString("device", null) ?: UUID.randomUUID().toString().takeIf {
                prefs.edit().putString("device", it).commit()
            }
        }
        if (closed) return
        if (id == null) {
            failure.value = "Couldn’t save this installation. Check free space and try again."
            return
        }
        val request = Request.Builder().url("wss://menaka.theom.app/dots/test-browser")
            .header("Authorization", "Bearer " + BuildConfig.BROWSER_TEST_TOKEN)
            .header("X-Menaka-Test-Device", id).build()
        socket = sockets.newWebSocket(request, this)
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (closed) return webSocket.cancel()
        val command = JSONObject().put("type", "open").put("url", site)
        if (!webSocket.send(command.toString())) failure.value = UNAVAILABLE
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (closed) return
        try {
            val frame = JSONObject(text)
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
            401, 404, 410 -> "This test is no longer available on this phone."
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
