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
    private val pages = LinkedBlockingQueue<JSONObject>()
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
    private fun ticket() = agent().put("id","pass").put("seq",2).put("kind","file").put("final",true)
        .put("ticket",true).put("reminder",true).put("ticket_until", System.currentTimeMillis() + 60_000)
        .put("name","Ticket.pdf").put("mime","application/pdf").put("size",5)
    private fun original() = JSONObject().put("type","file_data").put("id","pass")
        .put("name","Ticket.pdf").put("mime","application/pdf").put("data","JVBERi0=")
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
                    if (frame.getString("type") in listOf("hello","file","voice","message","reaction","file_get","forget"))
                        incoming.add(webSocket to frame)
                    if (frame.getString("type") == "history_page") pages.add(frame)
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

    @Test fun forgetPreviewsThenRemovesExactlyTheConfirmedMessagesEverywhere() {
        assertFalse(repo.canForget)
        send(welcome().put("seq",3).put("forgotten",JSONArray()).put("history",JSONArray()
            .put(agent().put("id","q").put("role","user").put("seq",2))
            .put(agent().put("id","r").put("turn","q").put("seq",3))))
        eventually { repo.canForget && repo.messages.value.size == 3 }
        // Already hidden here, with its marks and download still around.
        repo.receipts.deleteForMe(MAIN_CHAT, 2)
        repo.receipts.saveMarks(MAIN_CHAT, "pins", setOf("r", "a"))
        val long = "0123456789abcdef".repeat(2)
        val download = app.cacheDir.resolve("$long-photo.jpg").apply { writeText("x") }
        send(JSONObject().put("type","tool").put("id","t").put("turn","q").put("name","terminal")
            .put("state","done").put("seq",4).put("ts",4).put("chat",MAIN_CHAT))
        eventually { repo.tools.value.size == 1 }

        val preview = scope.async { repo.forget(listOf("r")) }
        val asked = next("forget")
        assertEquals("r", asked.getJSONArray("ids").getString(0))
        assertFalse(asked.has("confirm"))
        val seqs = JSONArray(listOf(2, 3, 4))
        fun result(frame: JSONObject, value: String) = JSONObject().put("type","forget_result")
            .put("ref",frame.getString("ref")).put("result",value).put("seqs",seqs).put("count",2)
        send(result(asked, "preview"))
        val shown = runBlocking { preview.await() }
        assertEquals(ForgetReply("preview", listOf(2, 3, 4), 2), shown)
        assertEquals(listOf("a", "r"), repo.messages.value.map { it.remoteId })

        val delete = scope.async { repo.forget(listOf("r"), shown.seqs) }
        val confirmed = next("forget")
        assertEquals(seqs.toString(), confirmed.getJSONArray("confirm").toString())
        send(JSONObject().put("type","forgotten").put("seqs",seqs).put("ids",JSONArray(listOf("q","r","t",long))).put("seq",9))
        send(result(confirmed, "ok"))
        assertEquals("ok", runBlocking { delete.await() }.result)
        eventually { repo.messages.value.map { it.remoteId } == listOf("a") && repo.tools.value.isEmpty() }
        assertEquals(setOf("a"), repo.receipts.marks(MAIN_CHAT, "pins"))
        eventually { !download.exists() }

        repo.disconnect()
        assertEquals("offline", runBlocking { repo.forget(listOf("a")) }.result)
        start()
        eventually { repo.messages.value.map { it.remoteId } == listOf("a") }
        pages.clear()
        // Another phone forgot this one while we were away.
        send(welcome().put("forgotten",JSONArray(listOf(1))))
        // That was the whole saved page, so ask for older messages rather than showing an empty chat.
        assertEquals(MAIN_CHAT, requireNotNull(pages.poll(5, TimeUnit.SECONDS)).getString("chat"))
        send(JSONObject().put("type","history_page").put("chat",MAIN_CHAT).put("has_more",false)
            .put("events",JSONArray().put(agent().put("id","older").put("seq",5))))
        eventually { repo.messages.value.map { it.remoteId } == listOf("older") }
    }

    @Test fun expressionsFollowOnlyNewMainRepliesAndTheirFinalEdits() {
        val expressions = LinkedBlockingQueue<String>()
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repo.replyExpressions.collect { expressions.add(it) }
        }
        fun reply(seq: Int) = agent().put("id", "reply-$seq").put("seq", seq).put("expression", "curious")
        fun edit(seq: Int) = JSONObject().put("type", "edit").put("id", "reply-$seq")
            .put("text", "Updated").put("final", true).put("expression", "warm")
        fun expect(value: String) = assertEquals(value, expressions.poll(5, TimeUnit.SECONDS))

        send(welcome().put("agent", "Menaka").put("agent_id", "owner").put("seq", 2)
            .put("history", JSONArray().put(reply(2))))
        send(edit(2))
        send(reply(3).put("chat", "other"))
        send(reply(4).put("speaker", "guest"))
        send(reply(5).put("role", "user"))
        send(reply(6).put("reminder", true))
        send(reply(7).put("final", false))
        send(edit(7).put("final", false))
        send(edit(7).put("expression", "playful"))
        expect("playful")

        send(reply(8))
        expect("curious")
        send(reply(8))
        send(edit(8).put("expression", JSONObject.NULL))
        expect("neutral")
        send(reply(9).apply { remove("expression") })
        expect("neutral")
        send(reply(10).put("reminder", true).put("work_result", true))
        expect("curious")
        send(reply(11).put("reminder", true).put("personal_check", true).put("expression", "concerned"))
        expect("concerned")
        assertTrue(repo.replyExpressions.replayCache.isEmpty())
    }

    @Test fun onlyExplicitPrivateTicketsAreEligible() {
        fun expiry(event: JSONObject) = (GatewayProtocol.toMessage(event)!!.content as MessageContent.File).ticketUntil
        for ((name, mime) in listOf("Ticket.pdf" to "application/pdf", "Ticket.png" to "image/png", "Ticket.jpg" to "image/jpeg")) {
            assertNotNull(expiry(ticket().put("name", name).put("mime", mime).put("size",8 * 1024 * 1024)))
        }
        for ((key, value) in listOf("ticket" to false, "ticket" to "true", "reminder" to false,
            "final" to false, "role" to "user", "chat" to "other", "room" to JSONArray(), "speaker" to "guest",
            "turn" to "group", "id" to "../pass", "mime" to "text/html", "name" to "Document.pdf", "size" to 0,
            "size" to 8 * 1024 * 1024 + 1, "ticket_until" to "later")) {
            assertNull(key, expiry(ticket().put(key, value)))
        }
    }

    @Test fun ticketPrefetchSurvivesOfflineRestoreAndDoesNotRingOrRefetch() {
        val event = ticket()
        send(event)
        assertEquals("pass", next("file_get").getString("id"))
        send(event)
        send(original())
        eventually { app.cacheDir.resolve("voice/tickets/main").listFiles()?.any { it.name.endsWith("Ticket.pdf") } == true }
        val file = requireNotNull(runBlocking { repo.attachmentFile("pass") })
        assertEquals("%PDF-", file.readText())
        assertTrue(repo.receipts.counts.value.isEmpty())
        assertNull(incoming.poll(200, TimeUnit.MILLISECONDS))
        repo.disconnect()
        start()
        eventually { repo.messages.value.any { it.remoteId == "pass" } }
        assertEquals(file, runBlocking { repo.attachmentFile("pass") })
        send(welcome().put("seq",2))
        eventually { repo.connection.value is ConnectionState.Connected }
        assertNull(incoming.poll(200, TimeUnit.MILLISECONDS))
        send(JSONObject().put("type","main_cleared").put("result","ok").put("seq",3))
        eventually { !file.exists() }
    }

    @Test fun truncatedTicketIsRetriedOnReconnectAndExpiredTicketsStayManual() {
        val event = ticket()
        send(welcome().put("seq",2).put("history",JSONArray().put(event)))
        assertEquals("pass", next("file_get").getString("id"))
        send(original().put("data","JVBERg==")) // Same encoded length, one byte missing.
        send(agent().put("id","after").put("seq",3))
        eventually { repo.messages.value.last().remoteId == "after" }
        repo.disconnect()
        start()
        send(welcome().put("seq",3))
        assertEquals("pass", next("file_get").getString("id"))
        send(original())
        assertEquals("%PDF-", runBlocking { repo.attachmentFile("pass") }?.readText())
        send(ticket().put("id","expired").put("seq",4).put("ticket_until", System.currentTimeMillis() - 1))
        eventually { repo.messages.value.last().remoteId == "expired" }
        assertNull(incoming.poll(200, TimeUnit.MILLISECONDS))
        runBlocking {
            val manual = async(Dispatchers.IO) { repo.attachmentFile("expired") }
            assertEquals("expired", next("file_get").getString("id"))
            send(original().put("id","expired"))
            assertEquals("%PDF-", manual.await()?.readText())
        }
    }

    @Test fun historyClearDropsAnInFlightTicket() {
        send(ticket())
        assertEquals("pass", next("file_get").getString("id"))
        send(JSONObject().put("type","main_cleared").put("result","ok").put("seq",3))
        send(original())
        send(agent().put("id","after").put("seq",4))
        eventually { repo.messages.value.singleOrNull()?.remoteId == "after" }
        assertNull(runBlocking { repo.attachmentFile("pass") })
        assertTrue(app.cacheDir.resolve("voice/tickets/main").listFiles().isNullOrEmpty())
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
