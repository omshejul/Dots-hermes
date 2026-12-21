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
import org.json.JSONObject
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
    private val frames = mutableListOf<JSONObject>()
    private lateinit var previews: LinkPreviews

    @Before fun setup() {
        AppContainer.init(app)
        AppContainer.agents.store.upsert(AgentLink(agent, "wss://127.0.0.1:1", "fixture"))
        AppContainer.agents.select(agent)
        previews = LinkPreviews(app.getSharedPreferences("test-links", 0), scope) {
            frames.add(JSONObject(it))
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
        ui.runOnIdle { final = true }
        ui.onNodeWithText("example.com").assertIsDisplayed()
        assertTrue(frames.isEmpty())
        ui.onNodeWithText("Preview").assertDoesNotExist()
        ui.runOnIdle { previews.setActiveIds(setOf("msg")) }
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(url, frames.single().getString("url"))
            previews.setActiveIds(emptySet())
            text = "[Other](https://other.org/)"
            previews.receive(frames.single().put("title", "Report").put("description", "A short summary"))
        }
        ui.onNodeWithText("other.org").assertIsDisplayed()
        ui.onNodeWithText("Report").assertDoesNotExist()
        ui.runOnIdle { text = "Intro ".repeat(70) + body }
        ui.onNodeWithText("Report").assertDoesNotExist()
        ui.onNodeWithText("Read more").performClick()
        ui.onNodeWithText("Report").assertExists()
        ui.onNodeWithText("A short summary").assertExists()
        ui.onNodeWithText("Show less").performClick()
        ui.onNodeWithText("Report").assertDoesNotExist()
        assertEquals(1, frames.size)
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
            assertTrue(frames.toString(), frames.isEmpty())
            ui.mainClock.advanceTimeBy(600)
            assertEquals("https://new.org/post", frames.single().getString("url"))
            ui.runOnIdle { Snapshot.withMutableSnapshot { body = url } }
            ui.mainClock.advanceTimeBy(100)
            ui.onNodeWithText("example.com").assertExists()
            ui.onNodeWithContentDescription("Remove link preview").performClick()
            ui.runOnIdle { Snapshot.sendApplyNotifications() }
            ui.mainClock.advanceTimeBy(100)
            ui.onNodeWithContentDescription("Remove link preview").assertDoesNotExist()
            ui.mainClock.advanceTimeBy(750)
            assertEquals(1, frames.size)
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun attachmentCaptionAndOptOut() {
        val file = MessageContent.File("source.pdf", "application/pdf", 1024, caption = "[Paper]($url)")
        val message = ChatMessage("file", Sender.Agent, file, Instant.EPOCH)
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                Column {
                    LinkPreviewSetting(previews)
                    MessageRow(0, ChatRow.Bubble(message, false, false, false, false), {}, {}, {},
                        attachments = AttachmentControls({ null }, { _, _ -> }), replySource = null, agentName = "Menaka", nav = ChatNavigation(null, "owner"), onMenu = {}, onReply = {},
                        timeReveal = remember { TimestampReveal(scope, 60f) }, previews = previews)
                    DraftLinkCard(previews, previewLinks("https://second.org").single(), false) {}
                }
            }
        }
        ui.onNodeWithText("Paper").assertIsDisplayed()
        ui.onNodeWithText("second.org").assertIsDisplayed()
        ui.onNode(isToggleable()).performClick()
        ui.onNodeWithText("Paper").assertDoesNotExist()
        ui.onNodeWithText("second.org").assertDoesNotExist()
        assertTrue(frames.isEmpty())
    }

    @Test fun bareLinkIsShownOnceAndFailedLookupCanBeRetriedWithoutLosingTheOriginal() {
        val target = "https://www.instagram.com/share/fixture#local"
        val caption = "Save this for Saturday."
        val text = "$target\n\n$caption"
        val link = previewLinks(text).single()
        val message = ChatMessage("mine", Sender.User, MessageContent.Text(text), Instant.EPOCH)
        var opened: String? = null
        var menu: MessageTarget? = null
        val handler = object : UriHandler { override fun openUri(uri: String) { opened = uri } }
        previews.request(link)
        previews.receive(frames.single().put("error", "unavailable"))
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
        ui.onNodeWithContentDescription("Retry preview for instagram.com").performClick()
        assertEquals(2, frames.size)
        assertEquals(target.substringBefore("#"), frames.last().getString("url"))
        ui.runOnIdle {
            previews.receive(frames.last().put("title", "Chef on Instagram: \"Weekend lunch #food #friends\"")
                .put("description", "20 likes - Weekend lunch"))
        }
        ui.onNodeWithText("Weekend lunch").assertIsDisplayed()
        ui.onNodeWithText("20 likes", substring = true).assertDoesNotExist()
        ui.onNodeWithText("instagram.com").performTouchInput { longClick() }
        ui.runOnIdle { assertEquals(text, menu?.text); assertEquals(target, menu?.link) }
        ui.runOnIdle { previews.enable(false) }
        ui.onNodeWithText(target, substring = true).assertIsDisplayed()
    }

    @Test fun replaceOnlyTheExactStandaloneUrlRepresentedByTheCard() {
        val links = previewLinks(url)
        assertEquals("", url.previewCaption(links))
        assertEquals("Look", "Look\n\n$url".previewCaption(links))
        assertEquals("Look", "$url\r\n\r\nLook".previewCaption(links))
        assertEquals(url, url.previewCaption(emptyList()))
        listOf("Look $url", "[$url]($url)", "More\n$url\nHere", "$url!", "> $url", "$url#section").forEach {
            assertEquals(it, it.previewCaption(links))
        }
    }

    @Test fun aSendRetriesAFailedDraftOnceButSharesTheInFlightAndCompletedResults() {
        val link = previewLinks(url).single()
        previews.request(link)
        previews.receive(frames.single().put("error", "unavailable"))
        previews.request(link)
        assertEquals(1, frames.size)
        repeat(2) { previews.onSend(link) }
        assertEquals(2, frames.size)
        previews.receive(frames.last().put("title", "Report"))
        previews.onSend(link)
        assertEquals(2, frames.size)
        previews.enable(false)
        previews.onSend(link)
        assertEquals(2, frames.size)
    }

    @Test fun privateThreadAndPublicMapHaveSpecificNamesAndNeverNeedAPreviewButton() {
        val maps = "https://maps.google.com/?q=18.65,73.76"
        val data = "[Visit Riverside]($maps) and [Layout study](https://app.t3.codes/threads/example/test)"
        previews.setActiveIds(setOf("map"))
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                Column { MessageLinkCards(previews, "map", previewLinks(data), onHold = {}) }
            }
        }
        ui.onNodeWithText("Layout study").assertIsDisplayed()
        ui.onNodeWithText("T3 Code").assertIsDisplayed()
        ui.onNodeWithText("Preview").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(maps, frames.single().getString("url"))
            assertTrue(frames.single().getBoolean("include_map"))
            previews.receive(frames.single().put("title", "Google Maps").put("description", "Find local businesses"))
        }
        ui.onNodeWithText("Visit Riverside").assertIsDisplayed()
        ui.onNodeWithText("Find local businesses").assertDoesNotExist()
    }

    @Test fun longPressCopiesTheExactSecondLinkWithoutOpeningItEvenWithPreviewsOff() {
        val destination = "https://two.example.org/p?q=A%2BB#detail"
        val body = "[One]($url)   [Second]($destination)"
        val message = ChatMessage("links", Sender.Agent, MessageContent.Text(body), Instant.EPOCH)
        var menu by mutableStateOf<MessageTarget?>(null)
        var opened: String? = null
        val handler = object : UriHandler { override fun openUri(uri: String) { opened = uri } }
        lateinit var clipboard: androidx.compose.ui.platform.ClipboardManager
        previews.enable(false)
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
        val line = ui.onNodeWithText("Second", substring = true, useUnmergedTree = true)
        line.performTouchInput { longClick(centerRight - androidx.compose.ui.geometry.Offset(11f, 0f)) }
        ui.runOnIdle { assertNull(opened); assertEquals(destination, menu?.link) }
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
        assertNull(decodeThumbnail("not-jpeg"))
    }
}
