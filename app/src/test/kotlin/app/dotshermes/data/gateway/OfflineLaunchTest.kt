package app.dotshermes.data.gateway

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.dotshermes.AppContainer
import app.dotshermes.MainActivity
import app.dotshermes.data.AgentLink
import app.dotshermes.data.AgentStore
import app.dotshermes.data.model.*
import kotlinx.coroutines.*
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private fun welcome(seq: Long, vararg rows: JSONObject) = JSONObject().put("type","welcome").put("seq",seq)
    .put("history",JSONArray(rows.toList())).put("dots", JSONArray()).put("revision",7)

private fun previous() = JSONObject().put("type","message").put("role","agent").put("id","msg1")
    .put("seq",1).put("ts",1).put("text","Previous conversation").put("chat",MAIN_CHAT)

class OfflineFixture : Application() {
    override fun onCreate() {
        super.onCreate()
        AppContainer.init(this)
        val link = AgentLink("main", "wss://127.0.0.1:1", "fixture")
        AppContainer.agents.store.upsert(link)
        AppContainer.agents.select(link.id)
        runBlocking(Dispatchers.IO) {
            LocalChat.open(this@OfflineFixture,link.id,link.config).record(welcome(1,previous()).put("reset",true))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
// Cold launch needs its own Robolectric sandbox. Other activities initialize the process-wide
// agent registry before this fixture can seed its saved account.
@Config(sdk=[35], application=OfflineFixture::class, qualifiers="w390dp-h820dp-mdpi",
    instrumentedPackages = ["app.dotshermes.data.gateway.OfflineFixture"])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineLaunchTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun savedAccountCanReadAndComposeWithoutGateway() {
        try {
            ui.waitUntil(5000) { ui.onAllNodesWithText("Previous conversation").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("Previous conversation").assertIsDisplayed()
            ui.onNodeWithText("Connection settings").assertDoesNotExist()
            ui.onNode(hasSetTextAction()).performTextInput("Offline draft")
            ui.onNodeWithContentDescription("Send").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("Offline draft").fetchSemanticsNodes().size == 1 &&
                AppContainer.chatRepository.messages.value.size == 2 }
            ui.onNode(hasSetTextAction()).assertTextEquals("")
            val repo = AppContainer.agents.repo("main")
            Assert.assertEquals(Delivery.Sending,repo.messages.value.last().delivery)
        } finally { AppContainer.agents.repo("main").disconnect() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
class OfflineDeliveryTest {
    @Test fun reloadOnlyExposesMenakaAndNeverReusesAnArchivedIdentity() {
        val context = RuntimeEnvironment.getApplication()
        AppContainer.init(context)
        val store = AgentStore(context)
        val retired = AgentLink("main", "wss://retired.invalid", "old")
        val current = AgentLink("phone", app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL, "new")
        store.upsert(retired)
        store.upsert(current)
        val restored = AgentStore(context)
        Assert.assertEquals(listOf(current), restored.agents.value)
        Assert.assertNull(restored.get(retired.id))
        restored.remove(current.id)
        val unpaired = AgentStore(context)
        Assert.assertTrue(unpaired.agents.value.isEmpty())
        Assert.assertNotEquals(retired.id, unpaired.newId())
    }

    @Test fun initialOutageAutomaticallyResumesQueuedText() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val received = LinkedBlockingQueue<JSONObject>()
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = JSONObject(text)
                when (frame.getString("type")) {
                    "hello" -> webSocket.send(welcome(1,previous()).put("reset",true).toString())
                    "message" -> {
                        received.add(frame)
                        webSocket.send(JSONObject().put("type","ack").put("id","sent").put("seq",2)
                            .put("ts",2).put("client_id",frame.getString("client_id")).toString())
                    }
                }
            }
        }))
        server.start()
        val link = GatewayConfig(server.url("/dots").toString().replace("http:","ws:"),"fixture")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val repo = GatewayChatRepository(app,scope,File(app.cacheDir,"voice"))
        try {
            repo.startSaved(link)
            repo.send("offline")
            Assert.assertEquals("offline",received.poll(8,TimeUnit.SECONDS)?.getString("text"))
            runBlocking { withTimeout(5000) { while (repo.messages.value.lastOrNull()?.remoteId != "sent") delay(20) } }
            Assert.assertEquals(2,server.requestCount)
            Assert.assertEquals(listOf("msg1","sent"),repo.messages.value.map { it.remoteId })
            Assert.assertTrue(received.isEmpty())
        } finally { repo.disconnect(); scope.cancel(); server.shutdown() }
    }

    @Test fun lostAckAndRestartResumeFromDiskWithoutDoubleSending() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val received = LinkedBlockingQueue<Pair<WebSocket,JSONObject>>()
        val server = MockWebServer()
        repeat(2) {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = JSONObject(text)
                    if (frame.getString("type") in listOf("hello","message","album")) received.add(webSocket to frame)
                }
            }))
        }
        server.start()
        val link = GatewayConfig(server.url("/dots").toString().replace("http:","ws:"),"fixture")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        fun fresh() = GatewayChatRepository(app,scope,File(app.cacheDir,"voice"))
        fun next() = requireNotNull(received.poll(5,TimeUnit.SECONDS)) { "Missing WebSocket frame" }
        fun eventually(test: () -> Boolean) = runBlocking {
            withTimeout(5000) { while (!test()) delay(20) }
        }
        val a = fresh()
        val b = fresh()
        try {
            a.startSaved(link)
            val (first,hello) = next()
            Assert.assertEquals(0,hello.getLong("last_seq"))
            first.send(welcome(1,previous()).put("reset",true).toString())
            eventually { a.messages.value.size == 1 }
            a.send("repeat")
            a.send("repeat")
            val sent = next().second
            eventually { a.messages.value.size == 3 }
            Assert.assertTrue(received.isEmpty())
            a.disconnect()
            b.startSaved(link)
            val (second,resume) = next()
            Assert.assertEquals(1,resume.getLong("last_seq"))
            Assert.assertEquals(7,resume.getLong("revision"))
            eventually { b.messages.value.size == 3 }
            val echo = previous().put("role","user").put("text","repeat").put("id","msg2").put("seq",2)
                .put("client_id",sent.getString("client_id"))
            second.send(welcome(2,echo).toString())
            val pending = next().second
            Assert.assertNotEquals(sent.getString("client_id"),pending.getString("client_id"))
            Assert.assertEquals("repeat",pending.getString("text"))
            repeat(2) {
                second.send(JSONObject().put("type","ack").put("id","msg3").put("seq",3).put("ts",3)
                    .put("client_id",pending.getString("client_id")).toString())
            }
            eventually { b.messages.value.map { it.remoteId } == listOf("msg1","msg2","msg3") }
            Assert.assertNull(received.poll(250,TimeUnit.MILLISECONDS))
            val files = listOf("one", "two").map { File(app.filesDir,it).apply { writeText(it) } }
            b.sendAlbum(files,"test album") {}
            val album = next().second
            Assert.assertEquals("album", album.getString("type"))
            Assert.assertEquals("test album", album.getString("caption"))
            Assert.assertEquals(2,album.getJSONArray("photos").length())
            second.send(JSONObject().put("type","ack").put("id","msg4").put("seq",4).put("ts",4)
                .put("client_id",album.getString("client_id")).toString())
            eventually { b.messages.value.last().remoteId == "msg4" }
            runBlocking(Dispatchers.IO) {
                val disk = LocalChat.open(app,"main",link)
                Assert.assertNull(disk.first())
                Assert.assertEquals(files[0].path, disk.mediaPath(4))
                Assert.assertEquals(files[1].path, disk.mediaPath(5))
            }
        } finally { a.disconnect(); b.disconnect(); scope.cancel(); server.shutdown() }
    }
}
