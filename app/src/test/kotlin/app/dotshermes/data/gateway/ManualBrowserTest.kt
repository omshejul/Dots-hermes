package app.dotshermes.data.gateway

import android.app.Application
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ManualBrowserTest {
    @Test fun nativeRequestIsScopedToThePairedGateway() {
        val agent = AgentLink("primary", BuildConfig.DEFAULT_GATEWAY_URL, "fixture", "remote")
        val request = browserRequest(agent)
        assertEquals("Bearer fixture", request.header("Authorization"))
        assertEquals("remote", request.header("X-Menaka-Agent"))
        assertEquals("1", request.header("X-Menaka-Browser"))
        assertNull(request.header("X-Menaka-Test-Device"))
        assertThrows(IllegalArgumentException::class.java) { browserRequest(agent.copy(url = "wss://other.example")) }
        assertThrows(IllegalArgumentException::class.java) { browserRequest(agent.copy(remoteId = null)) }
    }

    @Test fun addressIsSentOnlyAfterBrowserAcknowledgment() {
        val events = LinkedBlockingQueue<JSONObject>()
        val sessions = LinkedBlockingQueue<WebSocket>()
        val client = OkHttpClient()
        val url = "https://example.org/path"
        MockWebServer().use { server ->
            server.start()
            val request = Request.Builder().url(server.url("/ws")).header("X-Menaka-Browser", "1").build()
            for (ack in listOf("welcome", "browser_ready")) {
                server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { sessions.add(webSocket) }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    override fun onMessage(webSocket: WebSocket, text: String) { events.add(JSONObject(text)) }
                }))
                val tab = ManualBrowser(url)
                try {
                    tab.open(request, client)
                    val socket = requireNotNull(sessions.poll(5, TimeUnit.SECONDS))
                    socket.send(JSONObject().put("type", ack).toString())
                    if (ack == "welcome") {
                        runBlocking { withTimeout(5000) { tab.failure.first { it != null } } }
                        assertTrue(events.isEmpty())
                    } else {
                        val open = requireNotNull(events.poll(5, TimeUnit.SECONDS))
                        assertEquals("open", open.getString("type"))
                        assertEquals(url, open.getString("url"))
                        assertEquals(2, open.length())
                        assertTrue(events.isEmpty())
                    }
                } finally {
                    tab.close()
                }
            }
        }
        client.dispatcher.executorService.shutdown()
    }
}
