package app.dotshermes.data.gateway

import android.app.Application
import app.dotshermes.AppContainer
import app.dotshermes.data.model.GatewayConfig
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.data.model.MessageContent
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
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class PreviewLinksTest {
    @Test fun extractMarkdownAutolinksAndPunctuationWithoutDuplicates() {
        val text = "[Study](https://example.com/a_(b)#page1), https://example.com/a_(b)#page2. " +
            "<https://b.org/> (HTTPS://C.NET/notes), https://d.org/"
        val links = previewLinks(text)
        assertEquals(listOf("https://example.com/a_(b)#page1", "https://b.org/", "HTTPS://C.NET/notes"), links.map { it.url })
        assertEquals("Study", links.first().label)
        assertEquals("https://example.com/a_(b)", links.first().lookup)
        assertEquals("c.net", links.last().domain)
        assertEquals(links.take(1), previewLinks(text, 1))
    }

    @Test fun useTheDestinationEvenIfTheLabelLooksLikeAnotherUrl() {
        val links = previewLinks("""![Cover](<https://img.org/>) [https://label.org](<https://target.org/> "Title")""")
        assertEquals("target.org", links.single().domain)
        assertEquals("https://label.org", links.single().label)
    }

    @Test fun ignoreExamplesEmbeddedMediaAndIncompleteLinks() {
        val hidden = "https://hidden.test"
        val text = listOf("```html", "<a href=\"$hidden\">$hidden</a>", "```",
            "~~~python", hidden, "~~~", "    $hidden", "`$hidden`", "``$hidden``",
            "<html>", hidden, "</html>", "![image]($hidden)", "[stream]($hidden",
            "https://actual.test/", "```", hidden).joinToString("\n")
        assertEquals(listOf("https://actual.test/"), previewLinks(text).map { it.url })
    }

    @Test fun skipQuotesAndRawHtmlButKeepLabeledThreadAndMapDestinations() {
        val hidden = "https://hidden.test"
        val text = listOf("  > [Reply]($hidden)", ">> $hidden", "<!-- $hidden -->",
            "<a href=\"$hidden\">$hidden</a>", "<script>", "fetch('$hidden')", "</script>",
            "<details>", "<summary>Secret</summary>", hidden, "</details>",
            "[Review](https://APP.T3.CODES/any/path) [Park](https://maps.app.goo.gl/abc123)").joinToString("\n")
        val links = previewLinks(text)
        assertEquals(listOf("Review", "Park"), links.map { it.label })
        assertTrue(links.first().isThreadLink)
        assertFalse(links.last().isThreadLink)
    }

    @Test fun rejectLocalCredentialedAndUnsupportedDestinationsBeforeQueueing() {
        val bad = listOf("https://10.0.0.1", "https://localhost/", "https://127.1", "https://[::1]/",
            "http://example.com", "https://host.local", "https://@host.com", "https://user:pw@host.com",
            "https://foo.com:9000/", "https://foo.com/?access_token=secret", "https://test.com/?%6bey=s",
            "https://host.lan/", "https://test.com/?sessionId=abc", "https://test.com/?accessToken=abc",
            "javascript:https://x.com", "https://test.com/" + "a".repeat(2048))
        assertEquals("ok.com", previewLinks(bad.joinToString(" ") + " https://ok.com", 1).single().domain)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LinkPreviewsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val link = previewLinks("https://example.com/path#fragment").single()

    @Test fun optOutWrongResponsesFailureCacheAndManualRetry() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val frames = mutableListOf<JSONObject>()
            val prefs = app.getSharedPreferences("previews", 0)
            val store = LinkPreviews(prefs, scope) { frames.add(JSONObject(it)) }
            repeat(2) { store.request(link) }
            val request = frames.single()
            assertEquals(4, request.length())
            assertTrue(request.getBoolean("large_image"))
            assertEquals("link_preview", request.getString("type"))
            assertEquals(link.lookup, request.getString("url"))
            val ref = request.getString("ref")
            store.receive(JSONObject().put("url", link.lookup).put("ref", "old"))
            store.receive(JSONObject().put("url", "https://other.com").put("ref", ref))
            assertTrue(store.entries.value.getValue(link.lookup).loading)
            store.receive(request.put("error", "unavailable"))
            store.request(link)
            assertEquals(1, frames.size)
            store.request(link, retry = true)
            assertEquals(2, frames.size)
            assertTrue(frames.last().getBoolean("retry"))
            val reply = frames.last().put("title", "Story").put("image", "data:image/svg+xml;base64,abcd")
                .put("resolved_url", "https://example.com/destination#private")
                .put("map_image", "data:image/jpeg;base64," + "a".repeat(66_000))
            store.receive(reply)
            store.request(link)
            assertEquals(2, frames.size)
            assertEquals("Story", store.entries.value.getValue(link.lookup).title)
            assertEquals("", store.entries.value.getValue(link.lookup).image)
            assertEquals("", store.entries.value.getValue(link.lookup).mapImage)
            assertEquals("https://example.com/destination", store.entries.value.getValue(link.lookup).resolvedUrl)
            store.enable(false)
            store.receive(reply)
            store.request(link)
            assertTrue(store.entries.value.isEmpty())
            assertEquals(2, frames.size)
            assertFalse(LinkPreviews(prefs, scope) { false }.enabled.value)
            store.enable(true)
            for (i in 1..40) {
                store.request(previewLinks("https://example.com/$i").single())
                store.receive(frames.last().put("title", "Article $i"))
            }
            assertEquals(32, store.entries.value.size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun onlyStillVisibleCardsResumeWhenARequestSlotOpens() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val frames = mutableListOf<JSONObject>()
            val store = LinkPreviews(app.getSharedPreferences("visible", 0), scope) { frames.add(JSONObject(it)) }
            val stale = previewLinks("https://example.com/stale").single()
            val thread = previewLinks("https://app.t3.codes/thread/private").single()
            store.request(thread, retry = true)
            store.onSend(thread)
            store.requestVisible("visible", link)
            assertTrue(frames.isEmpty())
            store.setActiveIds(setOf("visible", "stale"))
            store.requestVisible("visible", thread)
            repeat(4) { store.requestVisible("visible", previewLinks("https://example.com/$it").single()) }
            val left = launch(start = CoroutineStart.UNDISPATCHED) { store.requestVisible("stale", stale) }
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { store.requestVisible("visible", link) }
            assertEquals(4, frames.size)
            store.setActiveIds(setOf("visible"))
            store.receive(frames.first().put("error", "unavailable"))
            withTimeout(1_000) { joinAll(left, waiting) }
            assertEquals(5, frames.size)
            assertEquals(link.lookup, frames.last().getString("url"))
            assertFalse(frames.last().has("retry"))
            assertFalse(frames.last().has("include_map"))
            store.receive(frames.last().put("error", "unavailable"))
            store.requestVisible("visible", link)
            assertEquals(5, frames.size)
            store.enable(false)
            assertTrue(store.activeIds.value.isEmpty())
            store.setActiveIds(setOf("visible"))
            store.requestVisible("visible", link)
            assertTrue(store.activeIds.value.isEmpty())
            assertEquals(5, frames.size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun mapImagesRequireAVisibleMessageAndNeverLoadFromTheComposer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val frames = mutableListOf<JSONObject>()
            val store = LinkPreviews(app.getSharedPreferences("maps", 0), scope) { frames.add(JSONObject(it)) }
            val maps = previewLinks("https://maps.google.com/?q=28.65,77.24#local").single()
            store.setActiveIds(setOf("pin"))
            store.request(maps)
            store.onSend(maps)
            store.requestVisible("other", maps)
            assertTrue(frames.isEmpty())
            store.requestVisible("pin", maps)
            val request = frames.single()
            assertEquals(maps.lookup, request.getString("url"))
            assertTrue(request.getBoolean("include_map"))
            val thumbnail = "data:image/jpeg;base64,abcd"
            store.receive(request.put("map_image", thumbnail).put("resolved_url", "https://example.com/" + "a".repeat(2048)))
            val metadata = store.entries.value.getValue(maps.lookup)
            assertEquals("", metadata.resolvedUrl)
            assertEquals(thumbnail, metadata.mapImage)
            assertFalse(metadata.empty)
            store.requestVisible("pin", maps)
            assertEquals(1, frames.size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun historyAndStreamingNeverFetchAndDismissalSurvivesAckAndReplay() {
        AppContainer.init(app)
        val frames = LinkedBlockingQueue<Pair<WebSocket, JSONObject>>()
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = JSONObject(text)
                if (frame.optString("type") in listOf("hello", "link_preview", "message")) frames.add(webSocket to frame)
            }
        }))
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val repo = GatewayChatRepository(app, scope, File(app.cacheDir, "voice"), localAgent = "preview")
        val config = GatewayConfig(server.url("/dots").toString().replace("http:", "ws:"), "fixture")
        fun next() = requireNotNull(frames.poll(5, TimeUnit.SECONDS)) { "Missing frame" }
        fun eventually(test: () -> Boolean) = runBlocking {
            withTimeout(5000) { while (!test()) delay(15) }
        }
        try {
            repo.startSaved(config)
            val (ws, hello) = next()
            assertEquals("hello", hello.getString("type"))
            val past = JSONObject().put("type","message").put("role","agent").put("id","a").put("text", link.url)
                .put("seq", 1).put("ts", 1)
            ws.send(JSONObject().put("type","welcome").put("seq",1).put("reset",true)
                .put("history", JSONArray().put(past)).put("dots", JSONArray()).toString())
            eventually { repo.messages.value.size == 1 }
            val edit = JSONObject().put("type", "edit").put("id", "a").put("text", "Edited " + link.url)
            ws.send(edit.put("final", false).toString())
            eventually { !repo.messages.value.single().isFinal }
            ws.send(edit.put("final", true).toString())
            eventually { repo.messages.value.single().isFinal }
            assertTrue(frames.isEmpty())
            repo.previews.request(link)
            val request = next().second
            assertEquals("link_preview", request.getString("type"))
            // The outbox does not wait for the preview and carries no extra fields.
            repo.sendTyped(MAIN_CHAT, link.url, null, dismissPreview = true) {}
            val sent = next().second
            assertEquals("message", sent.getString("type"))
            assertEquals(link.url, sent.getString("text"))
            assertEquals(setOf("type", "client_id", "text", "chat", "room"), sent.keys().asSequence().toSet())
            val client = sent.getString("client_id")
            assertTrue(repo.previews.dismissed(client))
            ws.send(JSONObject().put("type", "ack").put("id","b").put("client_id",client)
                .put("seq",2).put("ts",2).toString())
            ws.send(request.put("title", "A title").put("description","Excerpt").put("image","").toString())
            eventually { repo.messages.value.last().remoteId == "b" && repo.previews.entries.value[link.lookup]?.title == "A title" }
            assertEquals(2, repo.messages.value.size)
            assertEquals(MessageContent.Text(link.url), repo.messages.value.last().content)
            val restored = runBlocking(Dispatchers.IO) {
                val disk = LocalChat.open(app, "preview", config)
                val events = disk.page(MAIN_CHAT).getJSONArray("events")
                GatewayProtocol.toMessages(List(events.length()) { events.getJSONObject(it) })
            }
            assertEquals(2, restored.size)
            assertTrue(restored.first().isFinal)
            assertEquals(client, restored.last().clientId)
            assertTrue(repo.previews.dismissed(restored.last().clientId!!))
            repo.sendTyped(MAIN_CHAT, link.url, null, dismissPreview = false) {}
            assertFalse(repo.previews.dismissed(next().second.getString("client_id")))
        } finally {
            repo.disconnect()
            scope.cancel()
            server.shutdown()
        }
    }
}
