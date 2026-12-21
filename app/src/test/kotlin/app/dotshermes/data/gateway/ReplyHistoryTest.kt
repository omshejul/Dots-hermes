package app.dotshermes.data.gateway

import android.app.Application
import app.dotshermes.AppContainer
import app.dotshermes.data.model.*
import app.dotshermes.ui.chat.buildChatRows
import app.dotshermes.ui.chat.navigableMessages
import kotlinx.coroutines.*
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReplyHistoryTest {
    private fun event(seq: Int, kind: String = "message") = JSONObject().put("chat", MAIN_CHAT)
        .put("id", "id-$seq").put("type", kind).put("seq", seq).put("ts", seq)
        .put("role", "agent").put("text", "Note $seq")

    @Test fun replyMetadataAndPagingAdvanceThroughAnEntirelyHiddenPage() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val wire = LinkedBlockingQueue<JSONObject>()
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = JSONObject(text)
                when (frame.getString("type")) {
                    "hello" -> webSocket.send(JSONObject().put("type","welcome").put("reset",true)
                        .put("seq",5).put("has_more",true).put("dots", JSONArray())
                        .put("history",JSONArray().put(event(5))).toString())
                    "history_page" -> {
                        val first = frame.getLong("before_seq") == 5L
                        val events = if (first) listOf(event(3,"tool"), event(4))
                            else listOf(event(1).put("speaker","team"), event(2).put("role","user")
                                .put("reply_to","id-1").put("text","> Note 1\n\nUnderstood"))
                        webSocket.send(JSONObject().put("type","history_page").put("chat",MAIN_CHAT)
                            .put("events",JSONArray(events)).put("has_more",first).toString())
                    }
                    "message" -> wire.add(frame)
                }
            }
        }))
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val repo = GatewayChatRepository(app, scope, app.cacheDir.resolve("reply-test"))
        fun await(check: () -> Boolean) = runBlocking { withTimeout(5000) { while (!check()) delay(20) } }
        try {
            repo.receipts.deleteForMe(MAIN_CHAT, 4)
            repo.startSaved(GatewayConfig(server.url("/dots").toString().replace("http:", "ws:"), "test"))
            await { repo.hasOlder.value && repo.oldestSeq.value == 5L && repo.messages.value.size == 1 }
            repo.loadOlder()
            await { repo.oldestSeq.value == 3L }
            assertEquals(listOf("id-5"), repo.messages.value.map { it.id })
            repo.loadOlder()
            await { !repo.hasOlder.value && repo.messages.value.size == 3 }
            val visible = buildChatRows(repo.messages.value, AgentActivity.Idle).navigableMessages()
            assertEquals(listOf("id-5", "id-2", "id-1"), visible.map { it.id })
            assertEquals("id-1", visible[1].replyTo)
            assertEquals("team", visible[2].speaker)
            assertEquals(MessageContent.Text("Understood"), visible[1].content)
            repo.sendTyped(MAIN_CHAT, "> Note 1\n\nYes", "review-test", "id-1") {}
            val reply = requireNotNull(wire.poll(5, TimeUnit.SECONDS))
            assertEquals("id-1", reply.getString("reply_to"))
            assertFalse(reply.has("review_id"))
            assertEquals("> Note 1\n\nYes", reply.getString("text"))
        } finally {
            repo.disconnect()
            scope.cancel()
            server.shutdown()
        }
    }
}
