package app.dotshermes.data.gateway

import android.app.Application
import androidx.room.Room
import app.dotshermes.attach.ImportedFile
import app.dotshermes.data.model.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeliveryRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val link = GatewayConfig("wss://localhost", "fixture")
    private fun db() = Room.databaseBuilder(app, ChatDatabase::class.java, "recovery.db")
        .allowMainThreadQueries().addMigrations(LocalChat.migrateDelivery).build()
    private fun outgoing(id: String, content: MessageContent = MessageContent.Text("same")) =
        ChatMessage(id, Sender.User, content, Instant.ofEpochMilli(10), Delivery.Sending)
    private fun event(id: String, chat: String = MAIN_CHAT) = JSONObject()
        .put("type", "message").put("id", id).put("seq", 1).put("chat", chat)
        .put("role", "agent").put("text", "hello").put("ts", 5)

    @Test fun migrationKeepsOldOutboxMediaAndReceipts() {
        val old = db()
        val disk = LocalChat(old, "main", link)
        disk.enqueue(MAIN_CHAT, outgoing("queued"), listOf("guest"))
        disk.record(event("earlier"))
        disk.enqueue(MAIN_CHAT, outgoing("voice", MessageContent.Voice(50, emptyList(), "/local/voice")), emptyList())
        disk.record(event("voice-ok").put("seq", 2).put("type", "ack").put("client_id", "voice"))
        disk.record(JSONObject().put("type", "read").put("id", "voice-ok"))
        // Restore the exact version-one Pending schema on the same database.
        old.openHelper.writableDatabase.apply {
            execSQL("DROP TABLE Reaction")
            execSQL("ALTER TABLE Pending RENAME TO oldPending")
            execSQL("CREATE TABLE Pending(position INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL," +
                "account TEXT NOT NULL, chat TEXT NOT NULL, client TEXT NOT NULL, json TEXT NOT NULL)")
            execSQL("INSERT INTO Pending SELECT position,account,chat,client,json FROM oldPending")
            execSQL("DROP TABLE oldPending")
            execSQL("CREATE UNIQUE INDEX index_Pending_account_client ON Pending(account,client)")
            version = 1
        }
        old.close()
        val migrated = db()
        try {
            val restored = LocalChat(migrated, "main", link)
            val rows = restored.page(MAIN_CHAT).rows("events")
            assertEquals("earlier", rows.first().getString("id"))
            assertTrue(rows.last().getBoolean("read"))
            assertEquals("/local/voice", restored.mediaPath(2))
            assertEquals("queued", restored.first()!!.client)
            assertEquals(Delivery.Sending, restored.decode(restored.first()!!).delivery)
            assertTrue(restored.reactions().isEmpty())
        } finally { migrated.close() }
    }

    @Test fun failedMediaAndTextSurviveReopenWithoutBlockingOrDuplicating() {
        val one = db()
        val disk = LocalChat(one, "main", link)
        val file = MessageContent.File("photo.jpg", "image/jpeg", 42, "/private/a", "my caption")
        disk.enqueue(MAIN_CHAT, outgoing("photo", file).copy(replyTo = "original"), emptyList())
        disk.enqueue(MAIN_CHAT, outgoing("first"), listOf("guest"))
        disk.enqueue(MAIN_CHAT, outgoing("second"), emptyList())
        assertEquals(file, disk.fail("photo", SendFailure.Rejected)!!.content)
        disk.fail("first", SendFailure.Unconfirmed)
        assertEquals("second", disk.first()!!.client)
        disk.record(event("sent").put("type", "ack").put("client_id", "second"))
        assertFalse(disk.hasWork())
        one.close()

        val two = db()
        try {
            val restored = LocalChat(two, "main", link)
            assertFalse(restored.hasWork())
            assertEquals(listOf("photo", "first"), restored.pending().map { it.client })
            val failed = restored.decode(restored.pending().first())
            assertEquals(Delivery.Failed, failed.delivery)
            assertEquals(SendFailure.Rejected, failed.failure)
            assertEquals(file, failed.content)
            assertNull(restored.retry("other", "first"))
            assertFalse(restored.cancel("other", "photo"))
            val copy = File(app.filesDir, "replacement.png").apply { writeText("changed") }
            val retry = restored.retry(MAIN_CHAT, "photo", listOf(ImportedFile(copy, copy.name, "image/png")))!!
            assertEquals("photo", retry.id)
            assertEquals("original", retry.replyTo)
            assertEquals(Delivery.Sending, retry.delivery)
            assertEquals(MessageContent.File(copy.name, "image/png", copy.length(), copy.path, file.caption), retry.content)
            assertNull(restored.retry(MAIN_CHAT, "photo"))
            assertFalse(restored.cancel(MAIN_CHAT, "photo"))
            restored.record(event("sent2").put("seq", 2).put("type", "ack").put("client_id", "photo"))
            assertEquals(copy.path, restored.mediaPath(2))
            assertNull(restored.fail("photo", SendFailure.Unavailable))
            assertNull(restored.retry(MAIN_CHAT, "photo"))
            assertNull(restored.retry(MAIN_CHAT, "first"))
            assertNull(restored.first())
            assertEquals("guest", JSONObject(restored.pending().single().json).getJSONArray("room").getString(0))
            assertTrue(restored.cancel(MAIN_CHAT, "first"))
            assertFalse(restored.cancel(MAIN_CHAT, "first"))
            assertTrue(restored.pending().isEmpty())
        } finally { two.close() }
    }

    @Test fun rejectedImportCanOnlyResumeAfterReselectAndAlbumKeepsAllPaths() {
        val db = db()
        try {
            val disk = LocalChat(db, "main", link)
            val file = MessageContent.File("photos", "application/octet-stream", 0, caption = "keep this")
            disk.enqueue(MAIN_CHAT, outgoing("album", file).copy(failure = SendFailure.Unavailable, album = true, replyTo = "linked"), emptyList())
            assertNull(disk.first())
            assertTrue(disk.decode(disk.pending().single()).album)
            assertNull(disk.retry(MAIN_CHAT, "album"))
            val copies = listOf("first.jpg", "second.jpg").map {
                ImportedFile(File(app.filesDir, it).apply { writeText("copy") }, it, "image/jpeg")
            }
            val retry = disk.retry(MAIN_CHAT, "album", copies)!!
            assertEquals("keep this", (retry.content as MessageContent.File).caption)
            assertEquals("linked", retry.replyTo)
            disk.record(event("sent").put("type", "ack").put("client_id", "album"))
            assertEquals(copies[0].file.path, disk.mediaPath(1))
            assertEquals(copies[1].file.path, disk.mediaPath(2))
        } finally { db.close() }
    }

    @Test fun latestReactionWinsAcrossRestartStaleAckReplayAndRemoval() {
        val one = db()
        val disk = LocalChat(one, "main", link)
        val row = event("remote", "other")
        val target = GatewayProtocol.toMessage(row)!!
        disk.record(row)
        disk.react("other", target, "👍")
        val old = disk.reactions().single()
        disk.react("other", target, "❤️")
        val latest = disk.reactions().single()
        assertNotEquals(old.client, latest.client)
        assertTrue(disk.hasWork())
        assertNull(disk.first())
        assertFalse(LocalChat(one, "main", link.copy(token = "other")).hasWork())
        one.close()
        val two = db()
        try {
            val restored = LocalChat(two, "main", link)
            fun reactions() = GatewayProtocol.reactions(restored.page("other").rows("events").single())
            assertEquals("❤️", reactions()[Sender.User])
            assertEquals(latest.client, restored.reactions().single().client)
            val snapshot = JSONObject().put("user", "👍").put("agent", "👀")
            val patch = event("remote", "other").put("reactions", snapshot)
            restored.record(JSONObject().put("type", "welcome").put("history", JSONArray())
                .put("patches", JSONArray().put(patch)).put("seq", 1))
            assertEquals(mapOf(Sender.User to "❤️", Sender.Agent to "👀"), reactions())
            fun ack(client: String, values: JSONObject) = JSONObject().put("type", "reaction_ack")
                .put("message_id", "remote").put("client_id", client).put("ok", true)
                .put("chat", "other").put("reactions", values)
            restored.record(ack(old.client, JSONObject()))
            restored.record(ack(latest.client, JSONObject()).put("chat", MAIN_CHAT))
            assertEquals("❤️", reactions()[Sender.User])
            assertTrue(restored.hasWork())
            restored.record(ack(latest.client, JSONObject().put("user", "❤️").put("agent", "👀")))
            assertFalse(restored.hasWork())
            restored.react("other", target, null)
            val remove = restored.reactions().single()
            assertTrue(JSONObject(GatewayProtocol.reaction(remove)).isNull("emoji"))
            restored.record(ack(latest.client, JSONObject().put("user", "❤️")))
            assertEquals(mapOf(Sender.Agent to "👀"), reactions())
            restored.record(ack(remove.client, JSONObject()))
            assertTrue(reactions().isEmpty())
            assertFalse(restored.hasWork())
            restored.record(JSONObject().put("type", "reaction").put("message_id", "remote").put("emoji", "🤝"))
            assertEquals(mapOf(Sender.Agent to "🤝"), reactions())
            restored.record(JSONObject().put("type", "reaction").put("message_id", "remote")
                .put("actor", "user").put("chat", "other").put("reactions", JSONObject()))
            assertTrue(reactions().isEmpty())
            restored.enqueue("other", outgoing("archived"), emptyList())
            restored.record(JSONObject().put("type", "welcome").put("reset", true)
                .put("dots", JSONArray()).put("history", JSONArray()))
            assertEquals("remote", restored.page("other").rows("events").single().getString("id"))
            assertTrue(restored.page(MAIN_CHAT).rows("events").isEmpty())
            assertFalse(restored.first()!!.isPrivateOwnerMessage())
        } finally { two.close() }
    }

    @Test fun reactionToPendingMessageIsPromotedOnceAndDroppedOnClear() {
        val db = db()
        try {
            val disk = LocalChat(db, "main", link)
            val queued = outgoing("client")
            disk.enqueue(MAIN_CHAT, queued, emptyList())
            disk.react(MAIN_CHAT, queued, "👍")
            assertTrue(disk.reactions().isEmpty())
            assertEquals("👍", disk.decode(disk.first()!!).reactions[Sender.User])
            val ack = event("remote").put("type", "ack").put("client_id", "client")
            repeat(2) { disk.record(ack) }
            assertEquals("remote", disk.reactions().single().target)
            disk.record(JSONObject().put("type", "main_cleared").put("result", "ok"))
            assertFalse(disk.hasWork())
        } finally { db.close() }
    }
}
