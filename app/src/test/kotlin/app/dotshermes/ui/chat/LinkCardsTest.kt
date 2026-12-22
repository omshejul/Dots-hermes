package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.AppContainer
import app.dotshermes.R
import app.dotshermes.data.AgentLink
import app.dotshermes.data.gateway.LinkPreviews
import app.dotshermes.data.gateway.previewLinks
import app.dotshermes.data.model.*
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import app.dotshermes.data.gateway.LinkMetadata
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LinkCardsTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val agent = "link-cards"
    private val url = "https://example.com/report"
    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var previews: LinkPreviews

    @Before fun setup() {
        AppContainer.init(app)
        AppContainer.agents.store.upsert(AgentLink(agent, "wss://127.0.0.1:1", "fixture"))
        AppContainer.agents.select(agent)
        previews = LinkPreviews(app.getSharedPreferences("test-links", 0), scope) {
            requests.add(it.url)
            when (it.domain) {
                "www.instagram.com" -> LinkMetadata("Chef on Instagram: \"Weekend lunch #food #friends\"", "20 likes")
                "maps.google.com" -> LinkMetadata("Google Maps", "Find local businesses")
                "example.com" -> LinkMetadata("Report", "A short summary")
                else -> LinkMetadata()
            }
        }
    }

    @After fun teardown() {
        scope.cancel()
        AppContainer.agents.remove(agent)
    }

    @Test fun dismissInComposerKeepsTextAndOnlyAppliesToThatSend() {
        var messages by mutableStateOf(emptyList<ChatMessage>())
        val sent = mutableListOf<Pair<String, Boolean>>()
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                ChatScreen(ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle)),
                    ConnectionState.Connected("fixture", 0, online = false), DotAppearance(),
                    {}, { _, _ -> }, { _, _ -> }, { _, _ -> }, {},
                    VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, { _, _ -> }),
                    canRead = true, onQueue = { text, _, _, hidden, saved ->
                        val client = "client-${sent.size}"
                        if (hidden) AppContainer.agents.repo(agent).previews.dismiss(client)
                        sent.add(text to hidden)
                        messages += ChatMessage(client, Sender.User, MessageContent.Text(text), Instant.now())
                        saved(true)
                    })
            }
        }
        val draft = "$url and https://second.example.org"
        ui.onNode(hasSetTextAction()).performTextInput(draft)
        ui.onNodeWithText("example.com").assertIsDisplayed()
        ui.onNodeWithText("second.example.org").assertDoesNotExist()
        ui.onNodeWithContentDescription("Remove link preview").performClick()
        ui.onNode(hasSetTextAction()).assertTextEquals(draft)
        ui.onNode(hasSetTextAction()).performTextReplacement("$draft.")
        ui.onNodeWithText("example.com").assertDoesNotExist()
        ui.onNodeWithContentDescription("Send").performClick()
        ui.onNodeWithText("example.com").assertDoesNotExist()
        ui.onNode(hasSetTextAction()).performTextInput("$draft.")
        ui.onNodeWithText("example.com").assertIsDisplayed()
        ui.onNodeWithContentDescription("Send").performClick()
        ui.onNodeWithText("example.com").assertIsDisplayed()
        assertEquals(listOf("$draft." to true, "$draft." to false), sent)
    }

    @Test fun visibleCitationsLoadAutomaticallyAndRespectCollapseAndStreaming() {
        val body = "[Source]($url) and [also]($url)"
        var text by mutableStateOf(body)
        var final by mutableStateOf(false)
        ui.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                val message = ChatMessage("msg", Sender.Agent, MessageContent.Text(text, isFinal = final), Instant.EPOCH)
                MessageRow(0, ChatRow.Bubble(message, false, false, false, false), {}, {}, {},
                    replySource = null, agentName = "Menaka", nav = ChatNavigation(null, "owner"), onMenu = {}, onReply = {}, timeReveal = remember { TimestampReveal(scope, 60f) }, previews = previews)
            }
        }
        ui.onNodeWithText("example.com").assertDoesNotExist()
        assertTrue(requests.isEmpty())
        ui.runOnIdle { final = true }
        ui.onNodeWithText("example.com").assertIsDisplayed()
        ui.onNodeWithText("Preview").assertDoesNotExist()
        ui.waitUntil(3000) { previews.entries.value[url] != null }
        ui.onNodeWithText("Report").assertExists()
        ui.runOnIdle { text = "[Other](https://other.org/)" }
        ui.onNodeWithText("other.org").assertIsDisplayed()
        ui.onNodeWithText("Report").assertDoesNotExist()
        ui.runOnIdle { text = "Intro ".repeat(70) + body }
        ui.onNodeWithText("Report").assertDoesNotExist()
        ui.onNodeWithText("Read more").performClick()
        ui.onNodeWithText("Report").assertExists()
        ui.onNodeWithText("A short summary").assertExists()
        ui.onNodeWithText("Show less").performClick()
        ui.onNodeWithText("Report").assertDoesNotExist()
        assertEquals(1, requests.count { it == url })
    }

    @Test fun changingAndDismissingDraftCancelsPendingLookup() {
        var body by mutableStateOf(url)
        var show by mutableStateOf(true)
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                DotsTheme(DotAppearance().palette) {
                    if (show) DraftLinkCard(previews, previewLinks(body).single(), true) { show = false }
                }
            }
            ui.mainClock.advanceTimeBy(100)
            ui.runOnIdle { Snapshot.withMutableSnapshot { body = "https://new.org/post" } }
            ui.mainClock.advanceTimeBy(100)
            ui.onNodeWithText("new.org").assertExists()
            assertTrue(requests.toString(), requests.isEmpty())
            ui.mainClock.advanceTimeBy(600)
            ui.waitUntil(3000) { requests.isNotEmpty() }
            assertEquals("https://new.org/post", requests.single())
            ui.runOnIdle { Snapshot.withMutableSnapshot { body = url } }
            ui.mainClock.advanceTimeBy(100)
            ui.onNodeWithText("example.com").assertExists()
            ui.onNodeWithContentDescription("Remove link preview").performClick()
            ui.runOnIdle { Snapshot.sendApplyNotifications() }
            ui.mainClock.advanceTimeBy(100)
            ui.onNodeWithContentDescription("Remove link preview").assertDoesNotExist()
            ui.mainClock.advanceTimeBy(750)
            assertEquals(1, requests.size)
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun attachmentAndDraftLoadAutomaticallyDespiteAnOldDisabledPreference() {
        val prefs = app.getSharedPreferences("upgraded-links", 0)
        prefs.edit().putBoolean("enabled", false).apply()
        val upgraded = LinkPreviews(prefs, scope) {
            requests.add(it.url)
            LinkMetadata(if (it.url == url) "Report" else "Draft")
        }
        val draft = previewLinks("https://second.org").single()
        val file = MessageContent.File("source.pdf", "application/pdf", 1024, caption = "[Paper]($url)")
        val message = ChatMessage("file", Sender.Agent, file, Instant.EPOCH)
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                Column {
                    MessageRow(0, ChatRow.Bubble(message, false, false, false, false), {}, {}, {},
                        attachments = AttachmentControls({ null }, { _, _ -> }), replySource = null, agentName = "Menaka", nav = ChatNavigation(null, "owner"), onMenu = {}, onReply = {},
                        timeReveal = remember { TimestampReveal(scope, 60f) }, previews = upgraded)
                    DraftLinkCard(upgraded, draft, true) {}
                }
            }
        }
        ui.waitUntil(3000) { upgraded.entries.value.size == 2 }
        assertEquals(setOf(url, draft.url), requests.toSet())
        ui.onNodeWithText("Report").assertIsDisplayed()
        ui.onNodeWithText("Draft").assertIsDisplayed()
    }

    @Test fun bareLinkLoadsOnceAndKeepsOriginalForTapAndCopy() {
        val target = "https://www.instagram.com/share/fixture#local"
        val caption = "Save this for Saturday."
        val text = "$target\n\n$caption"
        val link = previewLinks(text).single()
        val message = ChatMessage("mine", Sender.User, MessageContent.Text(text), Instant.EPOCH)
        var opened: String? = null
        var menu: MessageTarget? = null
        val handler = object : UriHandler { override fun openUri(uri: String) { opened = uri } }
        ui.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                CompositionLocalProvider(LocalUriHandler provides handler) {
                    MessageRow(0, ChatRow.Bubble(message, false, false, true, true), {}, {}, {},
                        replySource = null, agentName = "Menaka", nav = ChatNavigation(null, "owner"),
                        onMenu = { menu = it }, onReply = {}, timeReveal = remember { TimestampReveal(scope, 60f) },
                        previews = previews)
                }
            }
        }
        ui.onNodeWithText(caption).assertIsDisplayed()
        ui.onNodeWithText(target, substring = true).assertDoesNotExist()
        ui.onNodeWithText("instagram.com").performClick()
        assertEquals(target, opened)
        ui.waitUntil(3000) { previews.entries.value[link.lookup] != null }
        assertEquals(target.substringBefore("#"), requests.single())
        ui.onNodeWithText("Weekend lunch").assertIsDisplayed()
        ui.onNodeWithText("20 likes", substring = true).assertDoesNotExist()
        ui.onNodeWithText("instagram.com").performTouchInput { longClick() }
        ui.runOnIdle { assertEquals(text, menu?.text); assertEquals(target, menu?.link) }
    }

    @Test fun replaceOnlyTheExactStandaloneUrlRepresentedByTheCard() {
        assertEquals("Look", "Look\nwww.example.org".previewCaption(previewLinks("www.example.org")))
        val links = previewLinks(url)
        assertEquals("", url.previewCaption(links))
        assertEquals("Look", "Look\n\n$url".previewCaption(links))
        assertEquals("Look", "$url\r\n\r\nLook".previewCaption(links))
        assertEquals(url, url.previewCaption(emptyList()))
        listOf("Look $url", "[$url]($url)", "More\n$url\nHere", "$url!", "> $url", "$url#section").forEach {
            assertEquals(it, it.previewCaption(links))
        }
    }

    @Test fun longSharedUrlStillRendersAboveItsShortCaptionAfterSending() {
        val target = "$url?tracking=" + "x".repeat(440)
        val message = ChatMessage("shared", Sender.User, MessageContent.Text("$target\n\nSee this."), Instant.EPOCH,
            delivery = Delivery.Read)
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                MessageRow(0, ChatRow.Bubble(message, false, false, true, true), {}, {}, {},
                    replySource = null, agentName = "Menaka", nav = ChatNavigation(null, "owner"), onMenu = {}, onReply = {},
                    timeReveal = remember { TimestampReveal(scope, 60f) }, previews = previews)
            }
        }
        ui.waitUntil(3000) { previews.entries.value[target] != null }
        ui.onNodeWithText("Read more").assertDoesNotExist()
        val card = ui.onNodeWithText("Report").fetchSemanticsNode().boundsInRoot
        val caption = ui.onNodeWithText("See this.", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("Preview $card should precede caption $caption", card.bottom <= caption.top)
        val bubble = ui.onNodeWithText("See this.").fetchSemanticsNode().boundsInRoot
        val receipt = ui.onNodeWithText(app.getString(R.string.receipt_read),
            substring = true, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(bubble.right - 14f, receipt.right, 0.5f) // mdpi
        assertTrue(receipt.top >= caption.bottom && receipt.bottom < bubble.bottom)
    }

    @Test fun mapsDraftFetchesPhotoAndDetailsBeforeSendAndSentCardReusesThem() {
        val links = previewLinks("https://maps.google.com/maps?cid=12345678901234")
        val title = "Market Bakery · 24 Market Road, Central District"
        val description = "★★★★☆ · Local bakery"
        val photo = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val local = LinkPreviews(app.getSharedPreferences("places", 0), scope) {
            requests.add(it.url)
            LinkMetadata(title, description, photo, mapImage = photo)
        }
        var sent by mutableStateOf(false)
        ui.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                if (!sent) DraftLinkCard(local, links.single(), true) {}
                else MessageLinkCards(local, links, above = false, fromUser = true) {}
            }
        }
        ui.waitUntil(3000) { local.entries.value.isNotEmpty() }
        ui.onNodeWithContentDescription("Remove link preview").assertIsDisplayed()
        ui.onNodeWithText(description).assertIsDisplayed()
        // The title sits beside the draft thumbnail and below the full-width square photo after send.
        val draft = ui.onNodeWithText(title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(draft.left >= 60f)
        ui.runOnIdle { sent = true }
        ui.onNodeWithContentDescription("Remove link preview").assertDoesNotExist()
        ui.onNodeWithText("© OpenStreetMap contributors").assertDoesNotExist()
        ui.onNodeWithText("maps.google.com").assertIsDisplayed()
        ui.onNodeWithText(description).assertIsDisplayed()
        val card = ui.onNodeWithText(title).fetchSemanticsNode().boundsInRoot
        val heading = ui.onNodeWithText(title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(heading.top - card.top >= card.width)
        assertEquals(links.single().url, requests.single())
    }

    @Test fun landscapePhotoKeepsItsAspectAndSummary() {
        val local = LinkPreviews(app.getSharedPreferences("landscape", 0), scope) {
            LinkMetadata("Report", "A short summary", Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888))
        }
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                MessageLinkCards(local, previewLinks(url)) {}
            }
        }
        ui.waitUntil(3000) { local.entries.value.isNotEmpty() }
        val card = ui.onNodeWithText("Report").fetchSemanticsNode().boundsInRoot
        val heading = ui.onNodeWithText("Report", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(card.width / 2, heading.top - card.top, 16f)
        ui.onNodeWithText("A short summary").assertIsDisplayed()
    }

    @Test fun privateThreadAndPublicMapHaveSpecificNamesAndNeverNeedAPreviewButton() {
        val maps = "https://maps.google.com/?q=18.65,73.76"
        val data = "[Visit Riverside]($maps) and [Layout study](https://app.t3.codes/threads/example/test)"
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                Column { MessageLinkCards(previews, previewLinks(data), onHold = {}) }
            }
        }
        ui.onNodeWithText("Layout study").assertIsDisplayed()
        ui.onNodeWithText("T3 Code").assertIsDisplayed()
        ui.onNodeWithText("Preview").assertDoesNotExist()
        ui.waitUntil(3000) { previews.entries.value[maps] != null }
        assertEquals(maps, requests.single())
        ui.onNodeWithText("Visit Riverside").assertIsDisplayed()
        ui.onNodeWithText("Find local businesses").assertDoesNotExist()
    }

    @Test fun longPressCopiesTheExactSecondInlineLinkWithoutOpeningIt() {
        val destination = "https://two.example.org/p?q=A%2BB#detail"
        val body = "[One]($url)   [Second]($destination)"
        val message = ChatMessage("links", Sender.Agent, MessageContent.Text(body), Instant.EPOCH)
        var menu by mutableStateOf<MessageTarget?>(null)
        var opened: String? = null
        val handler = object : UriHandler { override fun openUri(uri: String) { opened = uri } }
        lateinit var clipboard: androidx.compose.ui.platform.ClipboardManager
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                CompositionLocalProvider(LocalUriHandler provides handler) {
                    val nav = remember { ChatNavigation(null, "owner") }
                    MessageRow(0, ChatRow.Bubble(message, false, false, false, false), {}, {}, {},
                        replySource = null, agentName = "Menaka", nav = nav,
                        onMenu = { menu = it }, onReply = {}, timeReveal = remember { TimestampReveal(scope, 60f) },
                        previews = previews)
                    menu?.let { MessageActions(it, nav, { menu = null }, {}, onReply = {}) }
                }
            }
        }
        val line = ui.onNode(hasText("One", substring = true) and hasText("Second", substring = true),
            useUnmergedTree = true)
        ui.waitUntil(3000) { previews.entries.value[url] != null }
        line.performTouchInput { longClick(centerRight - androidx.compose.ui.geometry.Offset(11f, 0f)) }
        ui.runOnIdle { assertNull(opened); assertEquals(destination, menu?.link) }
        ui.waitUntil(3000) { ui.onAllNodesWithText("Copy link").fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText("Copy link").performClick()
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(destination, clipboard.getText()?.text) }
        line.performTouchInput { click(centerLeft + androidx.compose.ui.geometry.Offset(7f, 0f)) }
        ui.runOnIdle { assertEquals(url, opened) }
    }

    @Test fun trimOnlyLetterboxedVideoThumbnails() {
        val bitmap = Bitmap.createBitmap(144, 256, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLACK)
        assertSame(bitmap, bitmap.withoutLetterbox())
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawRect(0f, 88f, 144f, 168f, android.graphics.Paint().apply { color = Color.BLUE })
        val trimmed = bitmap.withoutLetterbox()
        assertEquals(80, trimmed.height)
        assertEquals(Color.BLUE, trimmed.getPixel(1, 1))
        canvas.drawRect(0f, 0f, 144f, 40f, android.graphics.Paint().apply { color = Color.BLUE })
        assertSame(bitmap, bitmap.withoutLetterbox())
    }
}
