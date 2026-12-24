package app.dotshermes.ui.chat

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.data.gateway.ForgetReply
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeleteMessagesTest {
    @get:Rule val ui = createComposeRule()
    private val calls = mutableListOf<List<Long>?>()
    private var hidden = 0
    private var finished = false

    private fun open(vararg replies: ForgetReply) {
        val queue = ArrayDeque(replies.toList())
        ui.setContent {
            DeleteDialog(1, DeleteChoice({ hidden++ }) { calls += it; queue.removeFirst() }, {}) { it(); finished = true }
        }
    }
    private fun click(text: String) = ui.onNodeWithText(text).performClick()
    private val seen = ForgetReply("preview", listOf(4, 5, 6), 2)

    @Test fun hidingNeverAsksMenaka() {
        open()
        click("Delete for me")
        ui.runOnIdle { assertEquals(1, hidden); assertTrue(calls.isEmpty()) }
    }

    @Test fun waitsForMenakaThenDeletesOnlyWhatWasShown() {
        open(ForgetReply("busy"), ForgetReply("busy"), seen, ForgetReply("ok", seen.seqs, 2))
        click("Delete and make Menaka forget")
        ui.onNodeWithText("Menaka is still replying. I’ll continue when she’s finished.").assertExists()
        ui.mainClock.advanceTimeBy(5000)
        ui.onNodeWithText("Make Menaka forget 2 messages?").assertExists()
        ui.runOnIdle { assertFalse(finished) }
        click("Delete 2 messages")
        ui.runOnIdle {
            assertEquals(listOf(null, null, null, seen.seqs), calls)
            assertTrue(finished)
            assertEquals(0, hidden)
        }
    }

    @Test fun asksAgainWhenTheExchangeGrew() {
        open(seen, ForgetReply("changed", listOf(4, 5, 6, 7), 3), ForgetReply("ok", listOf(4, 5, 6, 7), 3))
        click("Delete and make Menaka forget")
        click("Delete 2 messages")
        ui.runOnIdle { assertFalse(finished) }
        click("Delete 3 messages")
        ui.runOnIdle { assertTrue(finished); assertEquals(listOf(4L, 5L, 6L, 7L), calls.last()) }
    }

    @Test fun failuresAreHonest() {
        open(seen, ForgetReply("unknown"))
        click("Delete and make Menaka forget")
        click("Delete 2 messages")
        ui.onNodeWithText("Not confirmed").assertExists()
        ui.onNodeWithText("Couldn’t delete").assertDoesNotExist()
        ui.runOnIdle { assertFalse(finished) }
    }
}
