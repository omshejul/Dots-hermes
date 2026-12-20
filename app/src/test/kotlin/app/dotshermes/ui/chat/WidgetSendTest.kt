package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.AppContainer
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.*
import app.dotshermes.push.Notifications
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import app.dotshermes.widget.WidgetDelivery
import java.io.File
import java.time.Instant
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], application=Application::class, qualifiers="w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetSendTest {
    @get:Rule val rule = createComposeRule()
    private lateinit var view: View

    private fun capture(name: String) {
        val bitmap = rule.runOnIdle {
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File("build/zen-previews").apply { mkdirs() }.resolve("widget-send-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun waitsForLoadedVisibleChatAndAnimatesOnlyTheAcknowledgedMessage() = runBlocking {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val agents = AppContainer.agents
        val agent = "widget-motion"
        agents.store.upsert(AgentLink(agent, "wss://localhost", "test"))
        agents.select(agent)
        val delivery = WidgetDelivery("single-send")
        val ready = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { delivery.awaitChat() }
        val request = Notifications.requestedChat
        var loaded by mutableStateOf(false)
        var uncovered by mutableStateOf(true)
        val text = "I’ve finished the task \"Print plan\"."
        val old = ChatMessage("previous", Sender.User, MessageContent.Text(text), Instant.now(), remoteId = "old")
        val prompt = ChatMessage("prompt", Sender.Agent, MessageContent.Text("How did it go?"), Instant.now())
        var messages by mutableStateOf(listOf(old, prompt))
        var sends = 0
        try {
            rule.setContent {
                view = LocalView.current
                DotsTheme(DotAppearance().palette) {
                    ChatScreen(ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle)),
                        ConnectionState.Connected("test", 25), DotAppearance(), { sends++ },
                        {_,_->}, {_,_->}, {_,_->}, {}, VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}),
                        canRead = uncovered, chatLoaded = loaded)
                }
            }
            val draft = rule.onNode(hasSetTextAction())
            draft.performTextInput("My unfinished draft")
            rule.waitForIdle()
            rule.mainClock.autoAdvance = false
            rule.runOnIdle { request.value = Notifications.OpenChat(agent, MAIN_CHAT, completion = delivery) }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(900)
            rule.waitForIdle()
            assertFalse(ready.isCompleted)
            rule.runOnIdle {
                uncovered = false
                loaded = true
            }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(900)
            rule.waitForIdle()
            assertFalse(ready.isCompleted)
            rule.runOnIdle { uncovered = true }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(120)
            rule.waitForIdle()
            assertTrue(ready.isCompleted)
            rule.runOnIdle { delivery.remoteId.value = "new" }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(100)
            rule.onAllNodesWithText(text).assertCountEquals(1)
            assertNotNull(request.value)
            rule.runOnIdle {
                messages = messages + old.copy(id = "completion", remoteId = "new", delivery = Delivery.Sent)
            }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(100)
            rule.waitForIdle()
            rule.onAllNodesWithText(text).assertCountEquals(2)
            fun top() = rule.onAllNodesWithText(text).fetchSemanticsNodes().maxOf { it.boundsInRoot.top }
            val start = top()
            capture("start")
            rule.mainClock.advanceTimeBy(180)
            val middle = top()
            capture("middle")
            rule.mainClock.advanceTimeBy(500)
            val end = top()
            capture("end")
            assertTrue("expected upward motion, got $start, $middle, $end", start > middle && middle > end)
            assertNull(request.value)
            draft.assertTextEquals("My unfinished draft")
            loaded = false
            rule.mainClock.advanceTimeBy(40)
            loaded = true
            rule.mainClock.advanceTimeBy(100)
            assertEquals(end, top(), 1f)
            assertEquals(0, sends)
        } finally {
            ready.cancel()
            request.value = null
            agents.remove(agent)
        }
    }

    @Test fun earlyReceiptCannotPlayDuringAppEntry() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val agents = AppContainer.agents
        val agent = "early-receipt"
        agents.store.upsert(AgentLink(agent, "wss://localhost", "test"))
        agents.select(agent)
        val request = Notifications.requestedChat
        val delivery = WidgetDelivery("confirmed")
        delivery.remoteId.value = "already-delivered"
        request.value = Notifications.OpenChat(agent, MAIN_CHAT, completion = delivery)
        val sent = ChatMessage("sent", Sender.User, MessageContent.Text("I’ve finished the task \"Read book\"."),
            Instant.now(), remoteId = "already-delivered")
        val chat = ChatUiState(rows = buildChatRows(listOf(sent), AgentActivity.Idle))
        var loaded by mutableStateOf(false)
        try {
            rule.setContent {
                DotsTheme(DotAppearance().palette) {
                    ChatScreen(chat, ConnectionState.Connected("test", 25), DotAppearance(), { fail("second send") },
                        {_,_->}, {_,_->}, {_,_->}, {}, VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}),
                        canRead = true, chatLoaded = loaded)
                }
            }
            rule.waitForIdle()
            rule.mainClock.autoAdvance = false
            rule.mainClock.advanceTimeBy(1600)
            assertSame(delivery, request.value?.completion)
            rule.runOnIdle { loaded = true }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(250)
            assertSame(delivery, request.value?.completion)
            rule.mainClock.advanceTimeBy(500)
            assertNull(request.value)
        } finally {
            request.value = null
            agents.remove(agent)
        }
    }
}
