package app.dotshermes

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.dotshermes.data.gateway.ManualBrowser
import app.dotshermes.data.gateway.site
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.data.model.ScreenInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = DemoApplication::class, qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DemoBrowserTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun launchAndLocalChatStayUnpaired() {
        assertEquals("com.omshejul.dots.demo", BuildConfig.APPLICATION_ID)
        assertTrue(BuildConfig.PHONE_INVITE.isEmpty() && !BuildConfig.MAPS_CONFIGURED)
        assertEquals("demo", BuildConfig.DEFAULT_GATEWAY_URL)
        ui.onNodeWithText("https://www.wikipedia.org/").assertIsDisplayed()
        ui.onNodeWithText("Open browser").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).performTextReplacement("http://example.org")
        ui.onNodeWithText("Open browser").performClick()
        ui.onNodeWithText("Enter a public HTTPS address.").assertIsDisplayed()
        ui.onNodeWithText("Demo chat").performClick()
        val repo = AppContainer.chatRepository
        ui.waitUntil(15000) { (repo.connection.value as? ConnectionState.Connected)?.demo == true }
        ui.waitUntil(10000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(hasSetTextAction()).performTextInput("hello")
        ui.onNodeWithContentDescription("Attachments and settings").performClick()
        ui.onNodeWithText("Browser").performScrollTo().performClick()
        ui.onNodeWithText("Website").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNode(hasSetTextAction()).assertTextContains("hello")
        ui.onNodeWithContentDescription("Send").performClick()
        ui.waitUntil(15000) { ui.onAllNodesWithText("Long-press", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(repo.isDemo && AppContainer.agents.store.agents.value.isEmpty())
    }

    @Test fun normalizesSitesAndRejectsCredentials() {
        assertEquals("https://example.org/", site("  example.org "))
        assertEquals("https://example.org/a?q=1", site("https://example.org/a?q=1"))
        for (url in listOf("", "file:///home", "http://example.org", "https://example.org:8080", "user:pass@example.org"))
            assertNull(site(url))
    }

    @Test fun testOnlyWebSocketNeverSendsChatAndReusesInstallationId() {
        val events = LinkedBlockingQueue<Pair<WebSocket, JSONObject>>()
        fun next(kind: String) = requireNotNull(events.poll(5, TimeUnit.SECONDS)).also {
            assertEquals(kind, it.second.getString("type"))
        }
        MockWebServer().use { server ->
            val client = OkHttpClient()
            val sockets = object : WebSocket.Factory {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    assertEquals("https://menaka.theom.app/dots/test-browser", request.url.toString())
                    return client.newWebSocket(request.newBuilder().url(server.url("/test")).build(), listener)
                }
            }
            server.enqueue(MockResponse().setResponseCode(409))
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    events.add(webSocket to JSONObject(text))
                }
            }))
            server.start()
            val target = "https://www.wikipedia.org/"
            val refused = ManualBrowser(target)
            val live = ManualBrowser(target)
            try {
                runBlocking {
                    refused.open(demoRequest(ui.activity), sockets)
                    withTimeout(5000) { refused.failure.first { it != null } }
                    live.open(demoRequest(ui.activity), sockets)
                }
                val (socket, open) = next("open")
                val first = server.takeRequest()
                val second = server.takeRequest()
                val id = first.getHeader("X-Menaka-Test-Device")
                assertEquals(UUID.fromString(id).toString(), id)
                assertEquals(id, second.getHeader("X-Menaka-Test-Device"))
                assertTrue(second.getHeader("Authorization") == "Bearer " + BuildConfig.BROWSER_TEST_TOKEN)
                assertEquals(2, open.length())
                assertEquals(target, open.getString("url"))
                val frame = JSONObject().put("session", "tab").put("host", "www.wikipedia.org")
                    .put("epoch", 1).put("type", "browser_active")
                socket.send(frame.toString())
                runBlocking { withTimeout(5000) { live.browser.page.first { it != null } } }
                live.browser.watch("tab")
                assertTrue(next("browser_watch").second.getBoolean("on"))
                socket.send(frame.put("type", "browser_frame").put("ts", 1).put("data", "AQ==").toString())
                val view = runBlocking { withTimeout(5000) { live.browser.view.first { it?.jpeg != null }!! } }
                assertFalse(live.browser.input(view, ScreenInput.Type("test")))
                live.browser.control(view, true)
                assertTrue(next("browser_watch").second.getBoolean("takeover"))
                socket.send(frame.put("ts", 2).put("control", true).toString())
                val grant = runBlocking { withTimeout(5000) { live.browser.view.first { it?.control == true }!! } }
                assertTrue(live.browser.input(grant, ScreenInput.Type("test")))
                assertEquals("test", next("browser_input").second.getString("text"))
                live.close()
                assertFalse(next("browser_watch").second.getBoolean("on"))
                assertNull(live.browser.page.value)
            } finally {
                live.close()
                refused.close()
                client.dispatcher.executorService.shutdown()
            }
        }
    }
}
