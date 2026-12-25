package app.dotshermes.data.gateway

import android.app.Application
import androidx.room.Room
import app.dotshermes.data.model.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalChatTest {
    @Test fun onlyUnambiguousPrivateOutboxRowsCanLeaveThePhone() {
        fun allowed(chat: String, json: String) = ChatDatabase.Pending("fixture", chat, "id", json).isPrivateOwnerMessage()
        assertTrue(allowed(MAIN_CHAT, """{"chat":"owner","room":[]}"""))
        assertTrue(allowed(MAIN_CHAT, """{"chat":"owner"}"""))
        assertFalse(allowed("other", """{"chat":"owner"}"""))
        assertFalse(allowed(MAIN_CHAT, """{"chat":"other"}"""))
        assertFalse(allowed(MAIN_CHAT, """{"chat":"owner","room":["guest"]}"""))
        assertFalse(allowed(MAIN_CHAT, """{"chat":"owner","room":"guest"}"""))
        assertFalse(allowed(MAIN_CHAT, """{"chat":"owner","speaker":"guest"}"""))
    }

    private val app get() = RuntimeEnvironment.getApplication()
    private val link = GatewayConfig("wss://localhost", "test")
    private fun db() = Room.databaseBuilder(app, ChatDatabase::class.java, "test-chat.db")
        .allowMainThreadQueries().build()
    private fun message(id: String, content: MessageContent = MessageContent.Text("same")) =
        ChatMessage(id, Sender.User, content, Instant.ofEpochMilli(10), delivery = Delivery.Sending)
    private fun row(seq: Int) = JSONObject().put("type","message").put("role","user")
        .put("text","same").put("id","remote$seq").put("seq",seq).put("ts",seq).put("chat", MAIN_CHAT)
    private fun replay(seq: Int, vararg rows: JSONObject) = JSONObject().put("type","welcome")
        .put("history",JSONArray(rows.toList())).put("seq",seq).put("revision",14).put("dots",JSONArray())

    @Test fun forgottenRowsLeaveThePhoneLiveAndAfterAnOfflineSpell() {
        val one = db()
        val disk = LocalChat(one, "main", link)
        val sent = java.io.File(app.filesDir, "sent.jpg").apply { writeText("x") }
        disk.enqueue(MAIN_CHAT, message("two", MessageContent.File("a.jpg", "image/jpeg", 1, sent.path, "")), emptyList())
        disk.record(replay(4, row(1), row(2).put("client_id","two"), row(3), row(4)))
        assertEquals(sent.path, disk.mediaPath(2))
        disk.record(JSONObject().put("type","forgotten").put("seqs",JSONArray(listOf(2))))
        assertFalse(sent.exists())
        assertNull(disk.mediaPath(2))
        assertEquals(listOf(1L, 3L, 4L), disk.page(MAIN_CHAT).rows("events").map { it.getLong("seq") })
        one.close()
        val two = db()
        try {
            val restored = LocalChat(two, "main", link)
            restored.record(replay(4).put("forgotten",JSONArray(listOf(3, 2))))
            assertEquals(listOf(1L, 4L), restored.page(MAIN_CHAT).rows("events").map { it.getLong("seq") })
            restored.record(replay(5, row(5)))
            assertEquals(listOf(1L, 4L, 5L), restored.page(MAIN_CHAT).rows("events").map { it.getLong("seq") })
        } finally { two.close() }
    }

    @Test fun onlyDeliveredRemindersAndAlarmsGetCardsAcrossReplayAndRestart() {
        fun agent(seq: Int) = row(seq).put("role", "agent").put("final", true)
            .put("text", "Reminder: Water the basil").put("reminder", true)
        val checkin = """{"question":"Finished watering?","options":["Yes","Later"]}"""
        val due = agent(1).put("checkin", checkin)
        val alarm = agent(2).put("urgent", true)
        val place = agent(3).put("id", "place-test").put("checkin", "").put("title", "Water the basil")
        val live = agent(1).put("reminder_group", false)
        val expected = listOf(ReminderKind.Reminder, ReminderKind.Alarm, ReminderKind.Reminder)
        assertEquals(ReminderKind.Reminder, GatewayProtocol.toMessage(live)?.reminderKind)
        assertEquals("", GatewayProtocol.toMessage(live)?.reminderCheckin)
        assertNull(GatewayProtocol.toMessage(agent(6).put("checkin", "voice_call"))?.reminderCheckin)
        assertNull(GatewayProtocol.toMessage(agent(7).put("reminder_group", true))?.reminderCheckin)
        val one = db()
        try {
            val disk = LocalChat(one, "main", link)
            disk.record(live)
            disk.record(replay(3, due, alarm, place))
        } finally { one.close() }
        val two = db()
        try {
            val restored = LocalChat(two, "main", link).page(MAIN_CHAT).rows("events")
            val messages = GatewayProtocol.toMessages(restored)
            assertEquals(expected, messages.map { it.reminderKind })
            assertEquals(listOf(checkin, null, ""), messages.map { it.reminderCheckin })
            assertEquals(MessageContent.Text("Reminder: Water the basil"), messages.first().content)
        } finally { two.close() }
        assertNull(GatewayProtocol.toMessage(agent(4))?.reminderKind)
        for ((key, value) in listOf("reminder" to false, "role" to "user", "chat" to "other",
            "personal_check" to true, "control" to true, "turn" to "work", "final" to false)) {
            val other = agent(5).put("checkin", "").put(key, value)
            assertNull(key, requireNotNull(GatewayProtocol.toMessage(other)).reminderKind)
        }
    }

    @Test fun audioCallSurvivesReplayAndReopenAsOnePrivateRecord() {
        val details = JSONObject().put("direction","outgoing").put("duration_s",252)
            .put("summary","Dinner is on Saturday.")
        val live = row(1).put("role","agent").put("final",true).put("text","Audio call · 4:12")
            .put("audio_call",details)
        val expected = MessageContent.AudioCall(false, 252, "Dinner is on Saturday.")
        assertEquals(expected, GatewayProtocol.toMessage(live)?.content)
        val one = db()
        val disk = LocalChat(one, "main", link)
        disk.record(live)
        disk.record(replay(1, live))
        one.close()
        val two = db()
        try {
            val stored = LocalChat(two, "main", link).page(MAIN_CHAT).rows("events").single()
            assertEquals(expected, GatewayProtocol.toMessage(stored)?.content)
        } finally { two.close() }
    }

    @Test fun malformedAndNonOwnerCallsRemainPlainText() {
        val details = JSONObject().put("direction", "incoming").put("duration_s", 0).put("missed", true)
        val event = row(1).put("role","agent").put("final",true).put("audio_call", details)
        assertEquals(MessageContent.AudioCall(true, 0, "", true), GatewayProtocol.toMessage(event)?.content)
        for ((key, value) in listOf("role" to "user", "chat" to "other", "turn" to "turn", "final" to false)) {
            val variant = JSONObject(event.toString()).put(key, value)
            assertTrue(GatewayProtocol.toMessage(variant)?.content is MessageContent.Text)
        }
        for (n in listOf(-1, 999999, 7)) {
            details.put("duration_s", n)
            assertTrue(GatewayProtocol.toMessage(event)?.content is MessageContent.Text)
        }
    }

    @Test fun replySurvivesOfflineQueueAckAndHydrationWithLegacyText() {
        val body = "> Original\n\nMy answer"
        val source = "remote1"
        val text = JSONObject(GatewayProtocol.message("local", body, replyTo = source))
        assertEquals(source, text.getString("reply_to"))
        assertEquals(body, text.getString("text"))
        assertFalse(JSONObject(GatewayProtocol.message("local", "plain")).has("reply_to"))
        assertFalse(text.has("review_id"))
        assertEquals(source, JSONObject(GatewayProtocol.file("f", byteArrayOf(1), "photo.jpg",
            "image/jpeg", body, replyTo = source)).getString("reply_to"))
        val one = db()
        val queue = LocalChat(one, "main", link)
        queue.record(replay(1, row(1)))
        queue.enqueue(MAIN_CHAT, message("local", MessageContent.Text(body)).copy(replyTo = source), emptyList())
        queue.enqueue(MAIN_CHAT, message("pic", MessageContent.File("a.jpg", "image/jpeg", 8, "/a", body))
            .copy(replyTo = source), emptyList())
        one.close()
        val two = db()
        val restored = LocalChat(two, "main", link)
        assertEquals(listOf(source, source), restored.pending().map { restored.decode(it).replyTo })
        restored.record(row(2).put("type","ack").put("client_id","local"))
        restored.record(row(3).put("type","ack").put("client_id","pic"))
        val rows = GatewayProtocol.toMessages(restored.page(MAIN_CHAT).rows("events"))
        assertEquals(listOf(null, source, source), rows.map { it.replyTo })
        assertEquals(body, (rows[1].content as MessageContent.Text).text)
        assertEquals(body, (rows[2].content as MessageContent.File).caption)
        assertNull(GatewayProtocol.toMessage(row(3).put("reply_to", 9))!!.replyTo)
        assertNull(GatewayProtocol.toMessage(row(4).put("role","agent").put("reply_to",source))!!.replyTo)
        two.close()
    }

    @Test fun actionSurvivesOfflineReplayWithoutReadingOrAnsweringMessages() {
        val one = db()
        val owner = LocalChat(one, "main", link)
        val action = JSONObject().put("type","action").put("id","action-2").put("seq",2)
            .put("label","Reminder set").put("detail","Call mum").put("ts",123456L)
        owner.record(replay(1, row(1)))
        owner.record(action)
        one.close()
        val two = db()
        val restored = LocalChat(two, "main", link)
        restored.record(replay(2, action))
        val rows = GatewayProtocol.toMessages(restored.page(MAIN_CHAT).rows("events"))
        assertEquals(2, rows.size)
        assertEquals(Delivery.Sent, rows.first().delivery)
        assertEquals(Instant.ofEpochMilli(123456L), rows.last().sentAt)
        assertEquals(MessageContent.Action("Reminder set", "Call mum"), rows.last().content)
        assertNull(restored.first())
        assertNull(GatewayProtocol.toMessage(action.put("chat","someone-else")))
        assertNull(GatewayProtocol.toMessage(action.put("chat",MAIN_CHAT).put("detail","")))
        restored.record(JSONObject().put("type","main_cleared").put("result","ok"))
        assertTrue(restored.page(MAIN_CHAT).rows("events").isEmpty())
        two.close()
    }

    @Test fun reopenBeforeAckThenReplaySameTextExactlyOnce() {
        val one = db()
        val a = LocalChat(one, "main", link)
        a.record(replay(1,row(1)).put("reset",true))
        a.enqueue(MAIN_CHAT, message("one"), listOf("reviewer"))
        a.enqueue(MAIN_CHAT, message("two"), emptyList())
        one.close()
        val two = db()
        val b = LocalChat(two, "main",link)
        assertEquals(listOf("one","two"), b.pending().map { it.client })
        assertEquals(Delivery.Sending,b.decode(b.first()!!).delivery)
        assertEquals(1,b.page(MAIN_CHAT).rows("events").size)
        b.record(replay(2,row(2).put("client_id","one")))
        assertEquals("two",b.first()!!.client)
        val ack = row(3).put("type","ack").put("client_id","two")
        repeat(2) { b.record(ack) }
        b.record(replay(3,row(3).put("client_id","two")))
        assertNull(b.first())
        assertEquals(listOf(1,2,3),b.page(MAIN_CHAT).rows("events").map { it.getInt("seq") })
        assertEquals(3,b.restore().getInt("seq"))
        two.close()
    }

    @Test fun clearAndForgetCannotResurrectOrLeakIntoAnotherPairing() {
        val db = db()
        val a = LocalChat(db,"main",link)
        a.record(replay(1,row(1)))
        a.enqueue(MAIN_CHAT,message("pending"),emptyList())
        for (other in listOf(LocalChat(db,"second",link),LocalChat(db,"main",link.copy(token = "different")))) {
            assertNull(other.first())
            assertTrue(other.page(MAIN_CHAT).rows("events").isEmpty())
        }
        a.record(JSONObject().put("type","main_cleared").put("result","ok"))
        a.record(row(1).put("type","ack").put("client_id","pending").put("cleared",true))
        assertTrue(a.page(MAIN_CHAT).rows("events").isEmpty())
        assertNull(a.first())
        a.enqueue(MAIN_CHAT,message("next"),emptyList())
        a.forget()
        assertNull(a.first())
        assertFalse(a.restore().has("seq"))
        db.close()
    }

    @Test fun streamedEditsKeepFinalStateWhenReopenedOffline() {
        val original = row(1).put("role", "agent")
        assertEquals(MessageContent.Text("same"), GatewayProtocol.toMessage(original)?.content)
        val source = "```html\n<h1>Hello</h1>\n```"
        val edit = JSONObject().put("type", "edit").put("id", "remote1").put("text", source)
        val first = db()
        try {
            val chat = LocalChat(first, "main", link)
            chat.record(replay(1, original))
            chat.record(edit.put("final", false))
        } finally { first.close() }
        val reopened = db()
        try {
            val chat = LocalChat(reopened, "main", link)
            fun saved() = GatewayProtocol.toMessages(chat.page(MAIN_CHAT).rows("events")).single().content
            assertEquals(MessageContent.Text(source, false), saved())
            chat.record(edit.put("final", true))
            assertEquals(MessageContent.Text(source, true), saved())
            chat.record(edit.put("text", "Revised").put("edited", true))
            assertEquals(MessageContent.Text("Revised", edited = true), saved())
            val patch = original.put("text", "Corrected").put("edited", true)
            chat.record(replay(1).put("patches", JSONArray().put(patch)))
            assertEquals(MessageContent.Text("Corrected", edited = true), saved())
        } finally { reopened.close() }
    }

    @Test fun pagesEditsAndOfflineMedia() {
        val db = db()
        val a = LocalChat(db,"main",link)
        a.record(replay(90,*(1..90).map { row(it) }.toTypedArray()))
        val page = a.page(MAIN_CHAT)
        assertTrue(page.getBoolean("has_more"))
        assertEquals(80,page.rows("events").size)
        assertEquals(10,a.page(MAIN_CHAT,11).rows("events").size)
        a.record(replay(90).put("patches",JSONArray().put(row(90).put("text","final"))))
        a.record(JSONObject().put("type","read").put("id","remote90"))
        val last = a.page(MAIN_CHAT).rows("events").last()
        assertEquals("final",last.getString("text"))
        assertTrue(last.getBoolean("read"))
        val file = MessageContent.File("note","text/plain",32,"/fixture/note","hello")
        val voice = MessageContent.Voice(100,listOf(.125f),"/fixture/voice")
        listOf(file,voice).forEachIndexed { i, body ->
            a.enqueue(MAIN_CHAT,message("upload$i", body), emptyList())
            assertEquals(body, a.decode(a.pending().last()).content)
        }
        db.close()
    }
}
