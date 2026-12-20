package app.dotshermes.ui.chat

import app.dotshermes.data.model.AgentActivity
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Delivery
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import app.dotshermes.data.model.ToolCall
import app.dotshermes.data.model.ToolKind
import app.dotshermes.data.model.ToolState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class ChatRowsTest {
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 11, 2)

    private fun msg(id: String, sender: Sender, hour: Int, minute: Int, day: LocalDate = today) =
        ChatMessage(id, sender, MessageContent.Text(id), day.atTime(hour, minute).toInstant(zone))

    @Test
    fun `rows are newest first with day separators`() {
        val rows = buildChatRows(
            listOf(msg("a", Sender.Agent, 18, 0, today.minusDays(1)), msg("b", Sender.User, 9, 0)),
            AgentActivity.Idle, zone, today,
        )
        assertEquals(listOf("b", "day-$today", "a", "day-${today.minusDays(1)}"), rows.map { it.key })
        val day = rows.last() as ChatRow.Day
        assertEquals(today.minusDays(1), day.date)
        assertEquals(today.minusDays(1).atTime(18, 0).toInstant(zone), day.firstAt)
    }

    @Test
    fun `local midnight splits a group even when both messages are on the same UTC day`() {
        val india = java.time.ZoneId.of("Asia/Kolkata")
        val messages = listOf(msg("a", Sender.Agent, 18, 29), msg("b", Sender.Agent, 18, 30))
        for (zen in listOf(true, false)) {
            val rows = buildChatRows(messages, AgentActivity.Idle, zone = india, zenMode = zen)
            assertEquals(listOf("b", "day-${today.plusDays(1)}", "a", "day-$today"), rows.map { it.key })
            assertTrue(rows.filterIsInstance<ChatRow.Bubble>().none { it.groupedWithPrev || it.groupedWithNext })
        }
    }

    @Test
    fun `a pending message from before midnight can trail the new days replies`() {
        val messages = listOf(msg("a", Sender.Agent, 23, 57), msg("b", Sender.Agent, 0, 1, today.plusDays(1)),
            msg("c", Sender.User, 23, 59))
        val rows = buildChatRows(messages, AgentActivity.Idle, zone, zenMode = true)
        assertEquals(rows.size, rows.map { it.key }.distinct().size)
        assertEquals(listOf(today, today.plusDays(1), today), rows.filterIsInstance<ChatRow.Day>().map { it.date })
    }

    @Test
    fun `close messages from same sender are grouped`() {
        val rows = buildChatRows(
            listOf(msg("a", Sender.Agent, 9, 0), msg("b", Sender.Agent, 9, 1), msg("c", Sender.Agent, 9, 10)),
            AgentActivity.Idle, zone, today,
        ).filterIsInstance<ChatRow.Bubble>().associateBy { it.key }
        assertTrue(rows.getValue("a").groupedWithNext)
        assertTrue(rows.getValue("b").groupedWithPrev)
        assertFalse(rows.getValue("c").groupedWithPrev)
    }

    @Test
    fun `typing row and receipt on last user message`() {
        val rows = buildChatRows(
            listOf(msg("u1", Sender.User, 9, 0), msg("u2", Sender.User, 9, 5), msg("a", Sender.Agent, 9, 6)),
            AgentActivity.Typing, zone, today,
        )
        assertEquals(ChatRow.Typing(), rows.first())
        val receipts = rows.filterIsInstance<ChatRow.Bubble>().filter { it.showReceipt }.map { it.key }
        assertEquals(listOf("u2"), receipts)
    }

    @Test
    fun `only the last message in each clock minute shows the time and only the newest outgoing message gets a receipt`() {
        val first = msg("a", Sender.User, 9, 0)
        val messages = listOf(first, first.copy(id = "b", sentAt = first.sentAt.plusSeconds(5)),
            first.copy(id = "c", sentAt = first.sentAt.plusSeconds(30), delivery = Delivery.Sent),
            msg("d", Sender.Agent, 9, 0).copy(sentAt = first.sentAt.plusSeconds(59)),
            msg("e", Sender.User, 9, 1).copy(delivery = Delivery.Sending),
            msg("f", Sender.Agent, 9, 1, today.plusDays(1)))
        for (zen in listOf(false, true)) {
            val bubbles = buildChatRows(messages, AgentActivity.Idle, zone, today, zenMode = zen)
                .filterIsInstance<ChatRow.Bubble>()
            assertEquals(listOf("f", "e", "d"), bubbles.filter { it.showTime }.map { it.key })
            assertEquals(listOf("e"), bubbles.filter { it.showReceipt }.map { it.key })
        }
    }

    private fun said(id: String, speaker: String?, minute: Int) =
        msg(id, Sender.Agent, 10, minute).copy(turn = "q", speaker = speaker)

    @Test
    fun `room shows who speaks each time the voice changes, conclusion included`() {
        val question = msg("q", Sender.User, 10, 0).copy(remoteId = "q")
        val rows = buildChatRows(
            listOf(question, said("p1", "pebble", 1), said("p2", "pebble", 1), said("c1", "cobble", 2), said("h", null, 3)),
            AgentActivity.Idle, zone, today,
        ).filterIsInstance<ChatRow.Bubble>().associateBy { it.key }
        assertTrue(rows.getValue("p1").showSpeaker)
        // Same speaker, same minute: one mascot for both bubbles, glued together.
        assertFalse(rows.getValue("p2").showSpeaker)
        assertTrue(rows.getValue("p2").groupedWithPrev)
        // Another voice never sticks to the previous one.
        assertTrue(rows.getValue("c1").showSpeaker)
        assertFalse(rows.getValue("c1").groupedWithPrev)
        // The host's conclusion is in a room turn: its mascot shows too.
        assertTrue(rows.getValue("h").showSpeaker)
        assertFalse(rows.getValue("q").showSpeaker)
    }

    @Test
    fun `outside a room, agent bubbles carry no mascot`() {
        val rows = buildChatRows(listOf(msg("u", Sender.User, 9, 0), msg("a", Sender.Agent, 9, 1)), AgentActivity.Idle, zone, today)
        assertTrue(rows.filterIsInstance<ChatRow.Bubble>().none { it.showSpeaker })
    }

    @Test
    fun `a thinking room speaker already shows its typing bubble`() {
        val rows = buildChatRows(listOf(msg("u", Sender.User, 9, 0)), AgentActivity.Thinking, zone, today, speaker = "pebble")
        assertEquals(ChatRow.Typing("pebble"), rows.first())
        val plain = buildChatRows(listOf(msg("u", Sender.User, 9, 0)), AgentActivity.Thinking, zone, today)
        assertEquals(ChatRow.Typing(), plain.first())
    }

    @Test
    fun `zen recognizes saved commands without hiding user messages or answers`() {
        val notice = "⚡ Interrupting current task. I'll respond to your message shortly."
        assertTrue(msg(notice + "\n\nTip", Sender.Agent, 9, 0).isCommandProgress())
        assertFalse(msg(notice, Sender.User, 9, 0).isCommandProgress())
        assertFalse(msg("Upload interrupted. Please retry.", Sender.Agent, 9, 0).isCommandProgress())
        val command = "⚙️ exec_command: ls"
        assertTrue(msg(command, Sender.Agent, 9, 0).isCommandProgress())
        assertFalse(msg(command, Sender.User, 9, 0).isCommandProgress())
        assertFalse(msg(command + "\nHere is the result", Sender.Agent, 9, 0).isCommandProgress())
        assertFalse(msg("Here is your command: ls", Sender.Agent, 9, 0).isCommandProgress())
    }

    @Test
    fun `zen keeps a single date above the day without showing the start banner`() {
        val rows = buildChatRows(listOf(msg("u", Sender.User, 9, 0), msg("a", Sender.Agent, 9, 2)),
            AgentActivity.Idle, zone, today, hasOlder = false, zenMode = true)
        assertEquals(listOf("a", "u", "day-$today"), rows.map { it.key })
        assertTrue(rows.filterIsInstance<ChatRow.Bubble>().all { it.showTime })
        assertEquals(listOf("u"), rows.filterIsInstance<ChatRow.Bubble>().filter { it.showReceipt }.map { it.key })
        assertTrue(buildChatRows(emptyList(), AgentActivity.Idle, hasOlder = true, zenMode = true)
            .single() is ChatRow.Older)
    }

    private fun tool(id: String, turn: String, hour: Int, minute: Int, state: ToolState = ToolState.Done) =
        ToolCall(id, turn, ToolKind.Terminal, "Exécute une commande", "ls", state, today.atTime(hour, minute).toInstant(zone))

    @Test
    fun `tools sit above the reply they precede, never as bubbles`() {
        val rows = buildChatRows(
            listOf(
                msg("u", Sender.User, 9, 0),
                msg("a1", Sender.Agent, 9, 2).copy(turn = "u"),
                msg("a2", Sender.Agent, 9, 4).copy(turn = "u"),
            ),
            AgentActivity.Idle, zone, today,
            tools = listOf(tool("t1", "u", 9, 1), tool("t2", "u", 9, 3), tool("t3", "u", 9, 3)),
        ).asReversed()
        assertEquals(listOf("day-$today", "u", "tools-t1", "a1", "tools-t2", "a2"), rows.map { it.key })
        assertEquals(2, (rows[4] as ChatRow.Tools).calls.size)
        assertTrue((rows[5] as ChatRow.Bubble).afterTools)
        assertFalse((rows[3] as ChatRow.Bubble).groupedWithNext) // le sur-message coupe le groupe
    }

    @Test
    fun `running tools without a reply yet trail the conversation`() {
        val rows = buildChatRows(
            listOf(msg("u", Sender.User, 9, 0)),
            AgentActivity.Thinking, zone, today,
            tools = listOf(tool("t1", "u", 9, 1, ToolState.Running)),
        )
        assertEquals(ChatRow.Typing(), rows.first())
        val live = rows[1] as ChatRow.Tools
        assertTrue(live.running)
    }
}
