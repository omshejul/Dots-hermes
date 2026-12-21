package app.dotshermes.data.gateway

import android.app.Application
import app.dotshermes.AppContainer
import app.dotshermes.attach.ImportedFile
import app.dotshermes.data.model.*
import kotlinx.coroutines.*
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeliverySocketTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private val incoming = LinkedBlockingQueue<Pair<WebSocket, JSONObject>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var link: GatewayConfig
    private lateinit var repo: GatewayChatRepository
    private lateinit var ws: WebSocket
    private fun start() {
        repo = GatewayChatRepository(app, scope, app.cacheDir)
        repo.startSaved(link)
        val (socket, hello) = requireNotNull(incoming.poll(8, TimeUnit.SECONDS))
        assertEquals("hello", hello.getString("type"))
        assertTrue(hello.getBoolean("reactions"))
        ws = socket
    }

    private fun next(type: String) = requireNotNull(incoming.poll(5, TimeUnit.SECONDS)) {
        "Missing $type"
    }.second.also { assertEquals(type, it.getString("type")) }

    private fun send(frame: JSONObject) = assertTrue(ws.send(frame.toString()))
    private fun welcome() = JSONObject().put("type","welcome").put("seq",1).put("reactions",true)
        .put("dots",JSONArray()).put("revision",1).put("history",JSONArray())
    private fun agent() = JSONObject().put("type","message").put("role","agent").put("id","a")
        .put("seq",1).put("ts",1).put("text","hello").put("chat", MAIN_CHAT)
    private fun ack(frame: JSONObject, seq: Int) = JSONObject().put("type","ack").put("seq",seq)
        .put("id","sent$seq").put("ts", seq).put("client_id",frame.getString("client_id"))
    private fun eventually(condition: () -> Boolean) = runBlocking {
        withTimeout(5000) { while (!condition()) delay(15) }
    }

    @Before fun open() {
        AppContainer.init(app)
        repeat(3) {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = JSONObject(text)
                    if (frame.getString("type") in listOf("hello","file","voice","message","reaction"))
                        incoming.add(webSocket to frame)
                }
            }))
        }
        server.start()
        link = GatewayConfig(server.url("/dots").toString().replace("http:","ws:"),"fixture")
        start()
        send(welcome().put("reset",true).put("history",JSONArray().put(agent())))
        eventually { repo.messages.value.size == 1 }
    }

    @After fun close() {
        if (::repo.isInitialized) repo.disconnect()
        scope.cancel()
        server.shutdown()
    }

    @Test fun rejectedAndMissingMediaDontBlockLaterTextAndRetryReusesId() {
        val file = File(app.filesDir, "document.txt").apply { writeText("original") }
        repo.sendFile(file, file.name, "text/plain", "caption")
        repo.sendFile(File(app.filesDir, "missing"), "missing", "image/jpeg", "missing caption")
        repo.send("next")
        val upload = next("file")
        val id = upload.getString("client_id")
        val error = JSONObject().put("type", "error").put("code", "bad_file").put("client_id", id)
        send(error)
        send(error)
        val next = next("message")
        assertEquals("next", next.getString("text"))
        send(ack(next, 2))
        eventually { repo.messages.value.last().remoteId == "sent2" }
        repo.disconnect()
        start()
        eventually { repo.messages.value.size == 4 }
        val failed = repo.messages.value.filter { it.delivery == Delivery.Failed }
        assertEquals(listOf(SendFailure.Rejected, SendFailure.Unavailable), failed.map { it.failure })
        assertEquals(listOf("caption","missing caption"), failed.map { (it.content as MessageContent.File).caption })
        send(welcome().put("seq",2))
        repo.cancelDelivery(MAIN_CHAT, failed.last().id)
        val copy = File(app.filesDir, "new.txt").apply { writeText("replacement") }
        repeat(2) { repo.retryDelivery(MAIN_CHAT, id, listOf(ImportedFile(copy, copy.name, "text/plain"))) }
        val retry = next("file")
        assertEquals("new.txt", retry.getString("name"))
        assertEquals("caption", retry.getString("caption"))
        assertEquals(id, retry.getString("client_id"))
        repeat(2) { send(ack(retry, 3)) }
        send(error)
        eventually { repo.messages.value.size == 3 && repo.messages.value.last().remoteId == "sent3" }
        assertNull(incoming.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun latePageConfirmsRejectedTextAndRetryNeverSendsItTwice() {
        repo.send("original")
        repo.send("another")
        val id = next("message").getString("client_id")
        send(JSONObject().put("type","error").put("client_id",id).put("code","rejected"))
        val later = next("message")
        assertEquals("another", later.getString("text"))
        send(ack(later, 3))
        eventually { repo.messages.value.any { it.id == id && it.delivery == Delivery.Failed } }
        val echo = agent().put("role","user").put("seq",2).put("id","sent2")
            .put("text","original").put("client_id",id)
        send(JSONObject().put("type","history_page").put("chat",MAIN_CHAT).put("events",JSONArray().put(echo)))
        eventually { repo.messages.value.any { it.remoteId == "sent2" } }
        repo.retryDelivery(MAIN_CHAT, id)
        assertEquals(3, repo.messages.value.size)
        assertFalse(repo.messages.value.any { it.delivery == Delivery.Failed })
        assertNull(incoming.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun reactionSurvivesLostAckOfflineChangeAndSnapshotReplay() {
        repo.toggleReaction("a", "👍")
        val change = next("reaction")
        repo.send("independent")
        send(ack(next("message"), 2))
        eventually { repo.messages.value.last().remoteId == "sent2" }
        repo.disconnect()
        start()
        eventually { repo.messages.value.firstOrNull()?.reactions?.get(Sender.User) == "👍" }
        val patch = agent().put("reactions", JSONObject().put("agent","👀"))
        send(welcome().put("seq",2).put("patches", JSONArray().put(patch)))
        val replay = next("reaction")
        assertEquals(change.getString("client_id"), replay.getString("client_id"))
        assertEquals(MAIN_CHAT, replay.getString("chat"))
        eventually { repo.messages.value.first().reactions.size == 2 }
        repo.disconnect()
        start()
        // The disk page is visible while waiting for welcome. Only the final intent is sent.
        eventually { repo.messages.value.size == 2 }
        repo.toggleReaction("a", "❤️")
        repo.toggleReaction("a", "❤️")
        eventually { repo.messages.value.first().reactions == mapOf(Sender.Agent to "👀") }
        send(welcome().put("seq",2).put("patches", JSONArray().put(patch)))
        val remove = next("reaction")
        assertTrue(remove.isNull("emoji"))
        assertNotEquals(change.getString("client_id"), remove.getString("client_id"))
        send(remove.put("type","reaction_ack").put("ok",true).put("reactions",JSONObject()))
        eventually { repo.messages.value.first().reactions.isEmpty() }
        repo.flush()
        assertNull(incoming.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun oldGatewayIsBestEffortAndPreservesAgentOnlyFrames() {
        repo.disconnect()
        start()
        send(welcome().put("reactions",false))
        eventually { repo.connection.value is ConnectionState.Connected }
        repo.toggleReaction("a", "👍")
        assertEquals("a", next("reaction").getString("message_id"))
        send(JSONObject().put("type","reaction").put("message_id","a").put("emoji","👀"))
        eventually { repo.messages.value.first().reactions.size == 2 }
        runBlocking(Dispatchers.IO) { assertFalse(LocalChat.open(app,"main",link).hasWork()) }
        repo.flush()
        assertNull(incoming.poll(200,TimeUnit.MILLISECONDS))
    }
}
