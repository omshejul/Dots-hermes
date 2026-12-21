package app.dotshermes.data.gateway

import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class SearchResults(val messages: List<ChatMessage>, val answer: String, val sources: Int)
internal data class Refinement(val queries: List<String> = emptyList(), val anchor: Long? = null)

/** Transient RPCs only. No outbox, automatic retries, conversation events or saved searches. */
internal class ChatSearch(val hidden: StateFlow<Set<String>>, private val send: (String) -> Boolean) {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject?>>()
    val revision = MutableStateFlow(0)

    fun reset() {
        revision.value++
        pending.values.forEach { it.complete(null) }
    }

    fun receive(frame: JSONObject) {
        pending[frame.optString("ref")]?.complete(frame)
    }

    suspend fun find(query: String, day: LocalDate?, previous: Refinement): SearchResults? {
        if (query.isBlank() || query.length > 500) return null
        val excluded = hidden.value
        val version = revision.value
        val zone = ZoneId.systemDefault()
        val ref = UUID.randomUUID().toString()
        val reply = CompletableDeferred<JSONObject?>()
        val frame = JSONObject().put("type", "chat_search").put("chat", MAIN_CHAT).put("ref", ref)
            .put("query", query).put("zone", zone.id).put("day", day?.toString())
            .put("previous", JSONArray(previous.queries.takeLast(3))).put("anchor", previous.anchor)
            .put("hidden", JSONArray(excluded.mapNotNull {
                if (it.startsWith("$MAIN_CHAT:")) it.substringAfter(':').toLongOrNull() else null
            }))
        pending[ref] = reply
        try {
            if (!send(frame.toString())) return null
            val response = withTimeoutOrNull(50_000) { reply.await() } ?: return null
            if (!response.optBoolean("ok") || excluded != hidden.value || version != revision.value) return null
            val hits = response.optJSONArray("hits") ?: return null
            if (hits.length() > 12) return null
            val messages = List(hits.length()) {
                val row = hits.optJSONObject(it) ?: return null
                val id = row.optString("id").takeIf { it.isNotBlank() } ?: return null
                val seq = row.optLong("seq")
                val time = Instant.ofEpochMilli(row.optLong("ts"))
                if (seq <= 0 || "$MAIN_CHAT:$seq" in excluded || (day != null && time.atZone(zone).toLocalDate() != day))
                    return null
                val sender = when (row.optString("sender")) {
                    "user" -> Sender.User
                    "agent" -> Sender.Agent
                    else -> return null
                }
                ChatMessage(id, sender, MessageContent.Text(row.optString("text").take(530)), time, remoteId = id, seq = seq)
            }
            if (messages.distinctBy { it.id }.size != messages.size) return null
            val count = response.optInt("sources").takeIf { it in 1..messages.size } ?: 0
            return SearchResults(messages, if (count > 0) response.optString("answer").take(500) else "", count)
        } finally {
            pending.remove(ref)
            if (!reply.isCompleted) {
                send(JSONObject().put("type", "chat_search").put("ref", ref).put("cancel", true).toString())
            }
        }
    }
}
