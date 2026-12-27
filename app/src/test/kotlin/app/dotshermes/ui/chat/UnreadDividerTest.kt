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
import app.dotshermes.push.ChatReceipts
import app.dotshermes.push.Notifications
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import app.dotshermes.widget.Task
import app.dotshermes.widget.TaskWidget
import app.dotshermes.widget.saveTasks
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], application=Application::class, qualifiers="w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnreadDividerTest {
    @get:Rule val ui = createComposeRule()
    private val id = "divider"
    private lateinit var inbox: ChatReceipts
    private lateinit var view: View
    private var messages by mutableStateOf(emptyList<ChatMessage>())
    private var ready by mutableStateOf(true)
    private var saved = true
    private var marked: String? = null
    private val at = Instant.parse("2026-12-20T11:42:00Z")
    private fun note(i: Int, text: String = "Reply $i", from: Sender = Sender.Agent) =
        ChatMessage("msg$i",from,MessageContent.Text(text),at.plusSeconds(i.toLong()), seq = i.toLong())

    @Before fun setup() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        AppContainer.inForeground = false
        val agents = AppContainer.agents
        agents.store.upsert(AgentLink(id, app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL, "test"))
        agents.select(id)
        inbox = agents.repo(id).receipts
        Notifications.requestedChat.value = null
    }

    @After fun teardown() {
        AppContainer.inForeground = false
        Notifications.requestedChat.value = null
        AppContainer.agents.remove(id)
    }

    private fun open(unread: IntRange, dark: Boolean = true) {
        unread.forEach { inbox.incoming(MAIN_CHAT, it.toLong(),"Reply $it") }
        ui.setContent {
            view = LocalView.current
            DotsTheme(DotAppearance().palette, dark = dark) {
                ChatScreen(
                    ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle)),
                    ConnectionState.Connected("fixture", 0), DotAppearance(),
                    {}, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}),
                    canRead = true, chatLoaded = ready, onQueue = { _, review, _, _, complete -> marked = review; complete(saved) },
                )
            }
        }
    }

    private fun capture(name: String): Bitmap {
        val bitmap = ui.runOnIdle {
            Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File("build/zen-previews").apply { mkdirs() }.resolve("unread-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG,100,it)
        }
        return bitmap
    }

    @Test fun privateConfirmationIsLiteralAndDirectYesMarksOnlyTheDisplayedReview() {
        val question = "Send “**exact**” to +12025550101 via WhatsApp instead of SMS when you get home?"
        messages = listOf(note(1,"WhatsApp instead?",Sender.User), note(2, question).copy(remoteId="review-test"))
        open(2..2)
        ui.onNodeWithText(question).assertIsDisplayed()
        ui.mainClock.advanceTimeBy(1100)
        ui.onNode(hasSetTextAction()).performTextInput("Yes")
        ui.onNodeWithContentDescription("Send").performClick()
        ui.runOnIdle { assertEquals("review-test", marked) }
    }

    @Test fun dividerStaysAfterReadAndOnlyASavedReplyDismissesIt() {
        messages = listOf(note(1,"Is the cake ready?", Sender.User), note(2,"They said they’d text by 5."),
            note(3,"Okay, keep me posted", Sender.User), note(4,"Your cake’s ready! 🎂"),
            note(5,"The bakery closes at 8."), note(6,"Want a reminder at 6?"))
        open(4..6)
        val label = ui.onNodeWithText("3 unread messages")
        label.assertIsDisplayed()
        val last = ui.onNodeWithText("Want a reminder at 6?")
        val before = last.fetchSemanticsNode().boundsInRoot.top
        ui.mainClock.advanceTimeBy(1100)
        ui.waitForIdle()
        assertTrue(inbox.counts.value.isEmpty())
        label.assertIsDisplayed()
        assertEquals(before,last.fetchSemanticsNode().boundsInRoot.top,1f)
        capture("three")
        saved = false
        ui.onNode(hasSetTextAction()).performTextInput("Yes")
        ui.onNodeWithContentDescription("Send").performClick()
        label.assertIsDisplayed()
        saved = true
        ui.onNodeWithContentDescription("Send").performClick()
        ui.mainClock.advanceTimeBy(500)
        label.assertDoesNotExist()
        assertEquals(before,last.fetchSemanticsNode().boundsInRoot.top,1f)
    }

    @Test fun singleIncomingSplitsOneMinuteGroupAndIgnoresAnUnrelatedChat() {
        messages = listOf(note(1),note(2),note(3))
        inbox.incoming("elsewhere",3,"Other")
        open(3..3, dark = false)
        val marker = ui.onNodeWithText("1 unread message").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(ui.onNodeWithText("Reply 2").fetchSemanticsNode().boundsInRoot.bottom < marker.top)
        assertTrue(ui.onNodeWithText("Reply 3").fetchSemanticsNode().boundsInRoot.top > marker.bottom)
        ui.mainClock.advanceTimeBy(800)
        capture("single")
        assertEquals(mapOf("elsewhere" to 1),inbox.counts.value)
    }

    @Test fun delayedHistoryAndLongBacklogOpenAtFirstUnreadBelowHeader() {
        ready = false
        Notifications.requestedChat.value = Notifications.OpenChat(id, MAIN_CHAT)
        open(11..50)
        ui.mainClock.advanceTimeBy(500)
        ui.runOnIdle { messages = (1..50).map { note(it) } }
        ui.mainClock.advanceTimeBy(800)
        assertEquals(40,inbox.counts.value[MAIN_CHAT])
        ui.runOnIdle { ready = true }
        ui.mainClock.advanceTimeBy(1100)
        ui.waitForIdle()
        capture("long")
        val label = ui.onNodeWithText("40 unread messages").assertIsDisplayed()
        assertTrue(label.fetchSemanticsNode().boundsInRoot.top > 95)
        ui.onNodeWithText("Reply 11").assertIsDisplayed()
        assertTrue(inbox.counts.value.getValue(MAIN_CHAT) in 1..39)
        assertNull(Notifications.requestedChat.value)
        ui.onNodeWithContentDescription("Jump to latest").performClick()
        ui.mainClock.advanceTimeBy(1600)
        ui.waitForIdle()
        ui.onNodeWithText("Reply 50").assertIsDisplayed()
        assertTrue(inbox.counts.value.isEmpty())
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
        label.assertDoesNotExist()
    }

    @Test fun arrivalsWhileReadingOlderRowsNeverStealScrollPosition() {
        messages = (1..46).map { note(it) }
        open(IntRange.EMPTY)
        ui.mainClock.advanceTimeBy(700)
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(27)
        val visible = ui.onNodeWithText("Reply 16")
        val y = visible.fetchSemanticsNode().boundsInRoot.top
        ui.runOnIdle {
            messages = messages + note(47) + note(48)
            inbox.incoming(MAIN_CHAT,47,"New")
            inbox.incoming(MAIN_CHAT,48,"Newer")
        }
        ui.mainClock.advanceTimeBy(1000)
        assertEquals(y,visible.fetchSemanticsNode().boundsInRoot.top,1f)
        ui.onNodeWithContentDescription("Jump to unread").performClick()
        ui.mainClock.advanceTimeBy(1500)
        ui.onNodeWithText("2 unread messages").assertIsDisplayed()
        ui.onNodeWithText("Reply 47").assertIsDisplayed()
    }

    @Test fun customWidgetReplyDoesNotJumpToUnreadOrClearThePendingBatch() {
        val task = Task("a".repeat(64), "Pick up the cake", null)
        TaskWidget.prefs(RuntimeEnvironment.getApplication()).edit().saveTasks(listOf(task)).apply()
        messages = (1..46).map { note(it) }
        open(IntRange.EMPTY)
        ui.mainClock.advanceTimeBy(700)
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(27)
        ui.runOnIdle {
            messages = messages + note(47)
            inbox.incoming(MAIN_CHAT, 47, "New")
        }
        ui.mainClock.advanceTimeBy(500)
        ui.runOnIdle { Notifications.requestedChat.value = Notifications.OpenChat(id, MAIN_CHAT, reminderKey = task.key) }
        ui.mainClock.advanceTimeBy(1000)
        ui.onNodeWithText(task.title).assertIsDisplayed()
        ui.onNodeWithText("Reply 16").assertIsDisplayed()
        ui.onNodeWithContentDescription("Jump to unread").assertIsDisplayed()
        assertEquals(setOf(47L), inbox.unread.value[MAIN_CHAT])
        assertNull(Notifications.requestedChat.value)
    }

    @Test fun reconnectedBacklogStartsAfterTheLastCachedMessage() {
        messages = (1..25).map { note(it) }
        open(IntRange.EMPTY)
        ui.mainClock.advanceTimeBy(900)
        ui.runOnIdle {
            AppContainer.inForeground = true
            (26..65).forEach { inbox.incoming(MAIN_CHAT, it.toLong(), "Reply $it", replay = true) }
            messages = (1..65).map { note(it) }
        }
        ui.mainClock.advanceTimeBy(1300)
        ui.onNodeWithText("40 unread messages").assertIsDisplayed()
        capture("reconnected")
        val top = ui.onNodeWithText("Reply 26").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        assertTrue("First unread should be near the top, was at $top", top in 95f..270f)
        val count = inbox.counts.value[MAIN_CHAT] ?: 0
        assertTrue("Expected only visible replies to be read, $count remain", count in 1..39)
    }

    @Test fun revealAndExitKeepTheUnreadBubbleStill() {
        ready = false
        messages = (1..4).map { note(it) }
        open(3..4)
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
        ui.runOnIdle { ready = true }
        val row = ui.onNodeWithText("Reply 3")
        val initial = row.fetchSemanticsNode().boundsInRoot
        val label = ui.onNodeWithText("2 unread messages").fetchSemanticsNode().boundsInRoot
        fun frame(name: String, ms: Long): Int {
            ui.mainClock.advanceTimeBy(ms)
            ui.waitForIdle()
            assertEquals(initial.top, row.fetchSemanticsNode().boundsInRoot.top, 1f)
            val bitmap = capture(name)
            var bright = 0
            for (x in 0 until bitmap.width) for (y in label.top.toInt()..label.bottom.toInt()) {
                val rgb = bitmap.getPixel(x,y)
                bright += (android.graphics.Color.blue(rgb) - android.graphics.Color.red(rgb)).coerceAtLeast(0)
            }
            return bright
        }
        val start = frame("start",16)
        val mid = frame("mid",64)
        val end = frame("end",540)
        assertTrue("reveal $start $mid $end",start < mid && mid < end)
        ui.onNode(hasSetTextAction()).performTextInput("Ok")
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithContentDescription("Send").performClick()
        val exit = frame("fading",80)
        val settled = frame("settled",500)
        assertTrue("exit $end $exit $settled",end > exit && exit > settled)
        ui.onNodeWithText("2 unread messages").assertDoesNotExist()
    }

    @Test fun cancelledDragDoesNotConsumeTheDividerTwice() {
        messages = (1..40).map { note(it) }
        open(14..40)
        ui.mainClock.advanceTimeBy(750)
        val marker = ui.onNodeWithText("27 unread messages").assertIsDisplayed()
        val root = ui.onRoot()
        ui.mainClock.autoAdvance = false
        root.performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f,-105f),120)
        }
        ui.mainClock.advanceTimeBy(320)
        root.performTouchInput {
            moveBy(androidx.compose.ui.geometry.Offset(0f,113f),130)
            cancel()
        }
        ui.mainClock.advanceTimeBy(600)
        ui.waitForIdle()
        marker.assertIsDisplayed()
        assertTrue(inbox.counts.value.getValue(MAIN_CHAT) > 0)
    }

    @Test fun longPressMarksBothSidesAndClosingMenuDoesNotReadThemAgain() {
        messages = listOf(note(1), note(4, "Sketch", Sender.User), note(6), note(9, "Finished", Sender.User))
        open(IntRange.EMPTY)
        ui.mainClock.advanceTimeBy(800)
        fun mark(text: String) {
            ui.onNodeWithText(text).performTouchInput { longClick() }
            ui.onNodeWithText("Mark unread from here").performClick()
            ui.mainClock.advanceTimeBy(1200)
            ui.waitForIdle()
        }
        mark("Sketch")
        ui.onNodeWithText("3 unread messages").assertIsDisplayed()
        assertEquals(setOf(4L, 6L, 9L), inbox.unread.value[MAIN_CHAT])
        mark("Reply 6")
        ui.onNodeWithText("2 unread messages").assertIsDisplayed()
        mark("Finished")
        ui.onNodeWithText("1 unread message").assertIsDisplayed()
        assertEquals(setOf(9L), inbox.unread.value[MAIN_CHAT])
        ui.onNode(hasSetTextAction()).performTextInput("Okay")
        ui.onNodeWithContentDescription("Send").performClick()
        ui.mainClock.advanceTimeBy(1000)
        ui.onNodeWithText("1 unread message").assertDoesNotExist()
        assertTrue(inbox.counts.value.isEmpty())
    }

    @Test fun selectedRangeSkipsActionPillsAndUnsentMessages() {
        val rows = buildChatRows(listOf(note(1), note(5),
            note(6).copy(content = MessageContent.Action("Recorded", "Example")),
            note(7, "Sketch", Sender.User), note(8).copy(seq = null)), AgentActivity.Idle)
        assertEquals(setOf(5L, 7L), rows.unreadFrom("msg5"))
        assertTrue(rows.unreadFrom("missing").isEmpty())
    }

    @Test fun pageInOldestMatchBeforeClearingNewerOnes() {
        val end = (61..90).map { note(it) }
        val raw = buildChatRows(end,AgentActivity.Idle,hasOlder=true)
        val missing = raw.withUnread(setOf(55L,71L))
        assertEquals(61L, missing.loadBefore)
        assertNull(missing.divider)
        val full = buildChatRows((50..60).map { note(it) } + end,AgentActivity.Idle,hasOlder=false)
        val recent = full.withUnread(setOf(55L,71L))
        assertEquals(ChatRow.Unread(55,2),recent.divider)
        assertEquals("msg55",recent.rows[recent.index - 1].key)
        assertFalse((recent.rows[recent.index - 1] as ChatRow.Bubble).groupedWithPrev)
        assertFalse((recent.rows[recent.index + 1] as ChatRow.Bubble).groupedWithNext)
        assertSame(raw,raw.withUnread(emptySet()).rows)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], application=Application::class)
@OptIn(ExperimentalTestApi::class)
class UnreadMotionTest {
    @get:Rule val ui = createComposeRule(effectContext = object : androidx.compose.ui.MotionDurationScale {
        override val scaleFactor: Float = 0f
    })

    @Test fun disabledMotionSkipsTheTweenAndKeepsNewArrivals() {
        val session = UnreadSession()
        val ids = setOf(71L,72L)
        session.hold(ids)
        lateinit var reveal: () -> Float
        ui.mainClock.autoAdvance = false
        ui.setContent {
            reveal = session.reveal(session.targets(emptySet()).minOrNull(), true)
        }
        ui.mainClock.advanceTimeBy(48)
        ui.runOnIdle {
            assertEquals(1f,reveal(),0f)
            session.dismiss(ids)
            assertEquals(ids,session.targets(setOf(73L)))
        }
        ui.waitForIdle()
        ui.mainClock.advanceTimeBy(64)
        ui.runOnIdle {
            assertEquals(0f,reveal(),0f)
            assertFalse(session.leaving)
            assertEquals(setOf(73L),session.targets(ids + 73L))
        }
    }
}
