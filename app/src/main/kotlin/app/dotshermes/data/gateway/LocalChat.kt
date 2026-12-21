package app.dotshermes.data.gateway

import android.content.Context
import androidx.room.Room
import app.dotshermes.data.gateway.ChatDatabase.Event
import app.dotshermes.data.gateway.ChatDatabase.Pending
import app.dotshermes.data.model.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** All database access runs on IO or the socket reader. A replacement pairing cannot inherit a queue. */
internal class LocalChat(private val db: ChatDatabase, agent: String, config: GatewayConfig) {
    companion object {
        @Volatile private var instance: ChatDatabase? = null

        fun open(context: Context, agent: String, config: GatewayConfig): LocalChat {
            val database = instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(context.applicationContext, ChatDatabase::class.java, "chat.db")
                    .build().also { instance = it }
            }
            return LocalChat(database, agent, config)
        }
    }

    private val key = "$agent:" + android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256")
        .digest((config.url + "\u0000" + config.token).toByteArray()), android.util.Base64.NO_WRAP)
    private val dao = db.messages()
    private fun meta() = dao.get(key, "")?.let { JSONObject(it.json) } ?: JSONObject()
    private fun storeMeta(value: JSONObject) = dao.put(Event(key, "", 0, "", value.toString()))

    fun forget() = db.runInTransaction {
        dao.clearAll(key)
        dao.discardAll(key)
        dao.clearAllMedia(key)
    }

    fun enqueue(chat: String, item: ChatMessage, room: List<String>, album: List<File> = emptyList()) {
        val data = JSONObject().put("type","message").put("id",item.id).put("client_id",item.id)
            .put("role","user").put("chat",chat).put("ts",item.sentAt.toEpochMilli())
        when (val body = item.content) {
            is MessageContent.Text -> data.put("text", body.text).put("room", JSONArray(room))
            is MessageContent.File -> data.put("kind","file").put("name",body.name).put("mime",body.mime)
                .put("size",body.size).put("text",body.caption).put("path",body.localPath)
            is MessageContent.Voice -> data.put("kind","voice").put("duration_ms",body.durationMs)
                .put("waveform",JSONArray(body.waveform)).put("path",body.localPath)
            else -> error("Unsupported outgoing content")
        }
        if (album.isNotEmpty()) data.put("albumPaths", JSONArray(album.map { it.path }))
        dao.enqueue(Pending(key, chat, item.id, data.toString()))
    }

    fun mediaPath(seq: Long): String? = dao.mediaPath(key, seq)
    fun first(): Pending? = dao.first(key)
    fun pending() = dao.pending(key)
    fun remove(client: String) = dao.remove(key, client)

    // Only the locally created outbox may supply a local file path. Never trust paths in server JSON.
    fun decode(item: Pending): ChatMessage {
        val data = JSONObject(item.json)
        val message = requireNotNull(GatewayProtocol.toMessage(data))
        val body = when (val value = message.content) {
            is MessageContent.File -> value.copy(localPath = data.getString("path"))
            is MessageContent.Voice -> value.copy(localPath = data.getString("path"))
            else -> value
        }
        return message.copy(content = body, remoteId = null, delivery = Delivery.Sending)
    }

    fun restore(): JSONObject = meta()
    fun page(chat: String, before: Long = Long.MAX_VALUE): JSONObject {
        val rows = dao.page(key, chat, before, 81)
        return JSONObject().put("type","history_page").put("chat",chat)
            .put("events", JSONArray(rows.take(80).asReversed().map { JSONObject(it.json) }))
            .put("has_more", rows.size > 80 || meta().optJSONObject("more")?.optBoolean(chat) == true)
    }

    private fun store(event: JSONObject) {
        val seq = event.optLong("seq")
        val id = event.optString("id")
        if (seq <= 0 || id.isBlank()) return
        val chat = GatewayProtocol.chatOf(event)
        dao.put(Event(key, chat, seq, id, event.toString()))
        if (event.optString("role") != "user") return
        val item = dao.find(key, event.optString("client_id")) ?: return
        val queued = JSONObject(item.json)
        val album = queued.optJSONArray("albumPaths")
        if (album != null) {
            // The gateway commits every photo in one contiguous transaction.
            for (i in 0 until album.length())
                dao.keep(ChatDatabase.Media(key, chat, seq + i, album.getString(i)))
        } else if (queued.has("path")) {
            dao.keep(ChatDatabase.Media(key, chat, seq, queued.getString("path")))
        }
        dao.remove(key, item.client)
    }

    private fun ack(frame: JSONObject) {
        val item = dao.find(key, frame.optString("client_id")) ?: return
        if (frame.optBoolean("cleared")) {
            remove(item.client)
            return
        }
        val event = JSONObject(item.json).put("id", frame.getString("id"))
            .put("seq", frame.getLong("seq")).put("ts", frame.getLong("ts"))
        event.remove("path")
        event.remove("albumPaths")
        store(event)
    }

    private fun pageInfo(info: JSONObject, chat: String, more: Boolean) {
        val all = info.optJSONObject("more") ?: JSONObject()
        info.put("more", all.put(chat, more))
    }

    private fun updateDots(info: JSONObject, dots: JSONArray) {
        val known = GatewayProtocol.toDots(dots).map { it.id }.toSet() + MAIN_CHAT
        for (old in GatewayProtocol.toDots(info.optJSONArray("dots"))) if (old.id !in known) {
            dao.clear(key, old.id)
            dao.clearMedia(key, old.id, Long.MAX_VALUE)
            dao.discardChat(key, old.id)
        }
        info.put("dots", dots)
    }

    // A resume point is advanced only in the transaction that stores the complete replay.
    // Later live frames are idempotently replayed if the process stops before the next welcome.
    fun record(frame: JSONObject) {
        val kind = frame.optString("type")
        when (kind) {
            "welcome" -> db.runInTransaction {
                val info = meta()
                val dots = frame.optJSONArray("dots") ?: JSONArray()
                updateDots(info, dots)
                if (frame.optBoolean("reset")) {
                    dao.clearAll(key)
                    dao.clearMedia(key, MAIN_CHAT, frame.optLong("reset_seq"))
                    info.remove("more")
                    pageInfo(info, MAIN_CHAT, frame.optBoolean("has_more"))
                }
                frame.rows("history").forEach(::store)
                frame.rows("patches").forEach { if (dao.get(key, it.optString("id")) != null) store(it) }
                storeMeta(info.put("seq", frame.optLong("seq")).put("revision", frame.optLong("revision")))
            }
            "history_page" -> db.runInTransaction {
                frame.rows("events").forEach(::store)
                val info = meta()
                pageInfo(info, GatewayProtocol.chatOf(frame), frame.optBoolean("has_more"))
                storeMeta(info)
            }
            "dots" -> db.runInTransaction {
                val info = meta()
                updateDots(info, frame.getJSONArray("dots"))
                storeMeta(info)
            }
            "dot_deleted" -> db.runInTransaction {
                dao.clear(key, frame.getString("id"))
                dao.clearMedia(key, frame.getString("id"), Long.MAX_VALUE)
                dao.discardChat(key, frame.getString("id"))
            }
            "main_cleared" -> if (frame.optString("result") == "ok") db.runInTransaction {
                dao.clear(key, MAIN_CHAT)
                dao.clearMedia(key, MAIN_CHAT, Long.MAX_VALUE)
                val info = meta()
                pageInfo(info, MAIN_CHAT, false)
                storeMeta(info.put("seq", 0))
            }
            "ack" -> db.runInTransaction { ack(frame) }
            "message", "tool", "approval", "clarify", "action" -> db.runInTransaction { store(frame) }
            "read", "transcript", "edit", "approval_resolved", "tool_update", "takeover_done" -> {
                val id = frame.optString(if (kind == "approval_resolved") "approval_id" else "id")
                if (id.isEmpty()) return
                val row = dao.get(key,id) ?: return
                val event = JSONObject(row.json)
                when (kind) {
                    "read" -> event.put("read", true)
                    "transcript" -> event.put("transcript", frame.optString("text"))
                    "edit" -> GatewayProtocol.textContent(frame).let {
                        event.put("text", it.text).put("final", it.isFinal)
                    }
                    "approval_resolved" -> event.put("resolved", frame.optString("choice"))
                    "takeover_done" -> event.put("status", "done")
                    "tool_update" -> event.put("state", frame.optString("state")).put("duration_ms", frame.optLong("duration_ms"))
                }
                dao.put(Event(key,row.chat,row.seq,id,event.toString()))
            }
        }
    }
}

internal fun JSONObject.rows(name: String): List<JSONObject> {
    val rows = optJSONArray(name) ?: return emptyList()
    return List(rows.length()) { rows.getJSONObject(it) }
}
