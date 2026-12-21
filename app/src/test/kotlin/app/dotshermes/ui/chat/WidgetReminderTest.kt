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
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.*
import app.dotshermes.push.Notifications
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import app.dotshermes.widget.Task
import app.dotshermes.widget.TaskWidget
import app.dotshermes.widget.saveTasks
import java.io.File
import java.time.Instant
import java.time.LocalDate
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], application=Application::class, qualifiers="w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetReminderTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val agent = "widget-owner"
    private val task = Task("a".repeat(64), "Book the site visit", LocalDate.of(2026,12,22))
    private val other = task.copy(key = "b".repeat(64), date = null)
    private val request = Notifications.requestedChat
    private val queued = mutableListOf<String>()
    private var accept = true
    private var privateRoom = false
    private var ready by mutableStateOf(true)
    private lateinit var view: View

    @Before fun prepare() {
        AppContainer.init(app)
        AppContainer.agents.store.upsert(AgentLink(agent, BuildConfig.DEFAULT_GATEWAY_URL, "test"))
        AppContainer.agents.select(agent)
        TaskWidget.prefs(app).edit().saveTasks(listOf(other, task)).apply()
    }

    @After fun cleanup() {
        request.value = null
        AppContainer.agents.remove(agent)
    }

    private fun chat() {
        var state by mutableStateOf(ChatUiState())
        rule.setContent {
            view = LocalView.current
            DotsTheme(DotAppearance().palette) {
                ChatScreen(state, ConnectionState.Connected("test", 12, online = false), DotAppearance(),
                    { fail("must use the offline queue") }, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}),
                    canRead = true, chatLoaded = ready, onSetRoom = { privateRoom = it.isEmpty() },
                    onQueue = { text, _, _, _, saved ->
                        queued.add(text)
                        if (accept) {
                            val msg = ChatMessage("local", Sender.User, MessageContent.Text(text), Instant.now(), Delivery.Sending)
                            state = ChatUiState(rows = buildChatRows(listOf(msg), AgentActivity.Idle))
                        }
                        saved(accept)
                    })
            }
        }
    }

    private fun open(key: String) {
        rule.runOnIdle { request.value = Notifications.OpenChat(agent, MAIN_CHAT, reminderKey = key) }
        rule.waitForIdle()
    }

    private fun capture(name: String) {
        val bitmap = rule.runOnIdle {
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File("build/zen-previews").apply { mkdirs() }.resolve("$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun attachesTheSelectedReminderUntilAnExplicitSendIsSaved() {
        ready = false
        chat()
        open(task.key)
        rule.onNodeWithText(task.title).assertDoesNotExist()
        rule.runOnIdle { ready = true }
        rule.onNodeWithText("Reminder · Due 22 Dec 2026").assertIsDisplayed()
        rule.onNodeWithText(task.title).assertIsDisplayed()
        rule.onNodeWithContentDescription("Send").assertDoesNotExist()
        assertTrue(privateRoom)
        assertTrue(queued.isEmpty())
        val input = rule.onNode(hasSetTextAction())
        input.assertIsFocused().assertTextEquals("").performTextInput("Can we do this on Friday instead?")
        rule.mainClock.advanceTimeBy(450)
        capture("widget-message-draft")
        accept = false
        rule.onNodeWithContentDescription("Send").performClick()
        input.assertTextEquals("Can we do this on Friday instead?")
        rule.onNodeWithText(task.title).assertIsDisplayed()
        accept = true
        rule.onNodeWithContentDescription("Send").performClick()
        rule.mainClock.advanceTimeBy(700)
        val expected = "> Reminder · Due 22 Dec 2026\n> Book the site visit\n\nCan we do this on Friday instead?"
        assertEquals(listOf(expected, expected), queued)
        input.assertTextEquals("")
        rule.onNodeWithContentDescription("Cancel reply").assertDoesNotExist()
        rule.onNodeWithText(task.title).assertIsDisplayed()
        rule.onNodeWithText("Can we do this on Friday instead?").assertIsDisplayed()
        capture("widget-message-sent")
        assertEquals(listOf(task,other), TaskWidget.snapshot(app))
    }

    @Test fun detachKeepsDraftAndStaleKeysCannotAttach() {
        chat()
        val input = rule.onNode(hasSetTextAction())
        input.performTextInput("Keep this draft")
        open("c".repeat(64))
        rule.onNodeWithText(task.title).assertDoesNotExist()
        open(other.key)
        rule.onNodeWithText("Reminder").assertIsDisplayed()
        input.assertTextEquals("Keep this draft")
        rule.onNodeWithContentDescription("Cancel reply").performClick()
        rule.mainClock.advanceTimeBy(400)
        rule.onNodeWithText(task.title).assertDoesNotExist()
        input.assertTextEquals("Keep this draft")
        assertTrue(queued.isEmpty())
        rule.onNodeWithContentDescription("Send").performClick()
        rule.waitForIdle()
        assertEquals(listOf("Keep this draft"), queued)
    }

    @Test fun discussionOfAnAlreadyCheckedTaskDoesNotResetIt() {
        val checked = task.copy(checkedAt = System.currentTimeMillis())
        TaskWidget.prefs(app).edit().saveTasks(listOf(checked)).apply()
        chat()
        open(checked.key)
        rule.onNodeWithText(task.title).assertIsDisplayed()
        assertTrue(queued.isEmpty())
        assertEquals(checked, TaskWidget.snapshot(app).single())
    }

    @Test fun normalRepliesStayPlainAndLongTaskNamesKeepTheirFullText() {
        val long = other.copy(title = "Project ".repeat(40) + "A\nB")
        assertEquals("Reminder\n" + "Project ".repeat(40) + "A B", long.reminderQuote())
        assertNull(reminderAttachment("> Reminder\n\nTomorrow"))
        assertNull(reminderAttachment("> Some note\n> task\n\nTomorrow"))
        assertEquals(long.reminderQuote(), reminderAttachment(long.reminderQuote().prependIndent("> ") + "\n\nTomorrow"))
    }
}
