package app.dotshermes.data.gateway

import android.app.Application
import android.graphics.Bitmap
import androidx.room.Room
import app.dotshermes.data.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    @Test fun bareDomainsAndOldLinksOnlyLoadOverHttpsAndPreserveTapDestinations() {
        val old = "http://example.com/page#part"
        val links = previewLinks("www.example.org, [Story]($old) https://example.com/page")
        assertEquals(listOf("https://www.example.org", old), links.map { it.url })
        assertEquals("https://example.com/page", links.last().lookup)
        assertNull(eligible(old, ""))
        assertTrue(previewLinks("me@www.example.org sub.www.example.org").isEmpty())
    }

    @Test fun rejectLocalCredentialedAndUnsupportedDestinationsBeforeQueueing() {
        val bad = listOf("https://10.0.0.1", "https://localhost/", "https://127.1", "https://[::1]/",
            "http://127.0.0.1", "http://host.local", "https://host.local", "https://@host.com", "https://user:pw@host.com",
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

    private val prefs get() = app.getSharedPreferences("previews", 0)
    private suspend fun CoroutineScope.awaitRequests() = coroutineContext.job.children.toList().joinAll()

    @Test fun draftSendAndVisibleCardsShareOneLocalFetchWithoutFragments() = runBlocking {
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val metadata = LinkMetadata("Story", image = image)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val store = LinkPreviews(prefs, this) {
            assertEquals(link.lookup, it.url)
            calls.incrementAndGet()
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            metadata
        }
        store.request(link)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        store.request(link.copy(url = link.lookup + "#other"))
        release.countDown()
        awaitRequests()
        store.request(link)
        store.request(previewLinks("https://app.t3.codes/thread/private").single())
        awaitRequests()
        assertEquals(1, calls.get())
        assertSame(metadata, store.entries.value.getValue(link.lookup))
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun resetDiscardsLateResultsEvenIfTheSameLinkIsRequestedAgain() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val store = LinkPreviews(prefs, this) {
            if (calls.incrementAndGet() == 1) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                LinkMetadata("old")
            } else LinkMetadata("new")
        }
        store.request(link)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        store.reset()
        store.request(link)
        withTimeout(5_000) { store.entries.first { it[link.lookup]?.title == "new" } }
        release.countDown()
        awaitRequests()
        assertEquals("new", store.entries.value.getValue(link.lookup).title)
        assertEquals(2, calls.get())
        store.reset()
        assertTrue(store.entries.value.isEmpty())
    }

    @Test fun failedLookupsRecoverOnNextDemandAndBitmapCacheStaysBounded() = runBlocking {
        val calls = AtomicInteger()
        val pin = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val maps = previewLinks("https://maps.google.com/?q=28.65,77.24").single()
        val store = LinkPreviews(prefs, this) {
            if (calls.incrementAndGet() == 1) error("offline")
            LinkMetadata(mapImage = pin)
        }
        store.request(maps)
        awaitRequests()
        assertTrue(store.entries.value.isEmpty())
        store.request(maps)
        awaitRequests()
        assertSame(pin, store.entries.value.getValue(maps.lookup).mapImage)
        repeat(20) { store.request(previewLinks("https://example.com/$it").single()) }
        awaitRequests()
        assertEquals(22, calls.get())
        assertEquals(16, store.entries.value.size)
        assertFalse(maps.lookup in store.entries.value)
    }

    @Test fun dismissalAppliesToOneSendAndSurvivesAckAndReplay() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, ChatDatabase::class.java).allowMainThreadQueries().build()
        try {
            val store = LinkPreviews(prefs, this) { error("no lookup while replaying") }
            val queue = LocalChat(db, "main", GatewayConfig("wss://localhost", "fixture"))
            val message = ChatMessage("local", Sender.User, MessageContent.Text(link.url), Instant.EPOCH)
            store.dismiss(message.id)
            queue.enqueue(MAIN_CHAT, message, emptyList())
            queue.record(JSONObject().put("type", "ack").put("id", "remote").put("client_id", message.id)
                .put("seq", 1).put("ts", 1))
            val restored = GatewayProtocol.toMessages(queue.page(MAIN_CHAT).rows("events")).single()
            val reopened = LinkPreviews(prefs, this) { error("no lookup while replaying") }
            assertEquals(message.content, restored.content)
            assertTrue(reopened.dismissed(requireNotNull(restored.clientId)))
            assertFalse(reopened.dismissed("next"))
            reopened.forget()
            assertFalse(reopened.dismissed(message.id))
        } finally {
            db.close()
        }
    }
}
