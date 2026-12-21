package app.dotshermes.ui.chat

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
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

    @Test fun citationsWaitForGestureIgnoreOldResultsAndRespectCollapseAndStreaming() {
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
        ui.onNodeWithContentDescription("Load preview for example.com").performClick()
        ui.runOnIdle {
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
}
