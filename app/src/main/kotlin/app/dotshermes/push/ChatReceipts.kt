package app.dotshermes.push

import android.content.Context
import app.dotshermes.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** The socket, reconnect history and FCM can all deliver the same server sequence. */
internal class ChatReceipts(
    private val context: Context,
    private val agent: String,
    private val scope: CoroutineScope,
) {
    private var removed = false
    private val prefs = context.getSharedPreferences("receipts-$agent", Context.MODE_PRIVATE)
    private fun pending(chat: String) = prefs.getStringSet("pending:$chat", emptySet()).orEmpty()
    val counts = MutableStateFlow(prefs.all.keys.filter { it.startsWith("pending:") }
        .map { it.removePrefix("pending:") }.associateWith { pending(it).size })

    val hidden = MutableStateFlow(prefs.getStringSet("hidden", emptySet()).orEmpty())

    @Synchronized fun deleteForMe(chat: String, seq: Long) {
        if (removed || seq <= 0) return
        val key = "$chat:$seq"
        val next = hidden.value + key
        prefs.edit().putStringSet("hidden", next).apply()
        hidden.value = next
        if (seq.toString() in pending(chat)) readThrough(chat, seq)
    }

    // A first install must not ring for the entire transcript. Only replay gaps since a prior connection.
    @Synchronized fun checkpoint(seq: Long): Long {
        val previous = prefs.getLong("checkpoint", seq)
        if (!prefs.contains("checkpoint") || seq > previous) prefs.edit().putLong("checkpoint", seq).apply()
        return previous
    }

    fun incoming(chat: String, seq: Long, body: String, title: String = "") {
        if (seq <= 0 || body.isBlank()) return
        if (AppContainer.inForeground) scope.launch {
            // Let a focused chat lay out the bubble before deciding whether to alert.
            delay(850)
            deliver(chat, seq, body, title)
        } else deliver(chat, seq, body, title)
    }

    @Synchronized private fun deliver(chat: String, seq: Long, body: String, title: String) {
        if (removed || "$chat:$seq" in hidden.value || seq <= prefs.getLong("read:$chat", 0)) return
        val previous = pending(chat)
        if (seq.toString() in previous) return
        val next = previous + seq.toString()
        prefs.edit().putStringSet("pending:$chat", next).apply()
        counts.value += chat to next.size
        Notifications.showAgentMessage(context, agent, "message", body.take(1500), chat, title, next.size, seq)
    }

    @Synchronized fun readThrough(chat: String, seq: Long) {
        if (seq <= prefs.getLong("read:$chat", 0)) return
        val previous = pending(chat)
        val remaining = previous.filterTo(mutableSetOf()) { it.toLong() > seq }
        prefs.edit().putLong("read:$chat", seq).apply {
            if (remaining.isEmpty()) remove("pending:$chat") else putStringSet("pending:$chat", remaining)
        }.apply()
        counts.value = if (remaining.isEmpty()) counts.value - chat else counts.value + (chat to remaining.size)
        Notifications.readThrough(context, agent, chat, seq, remaining.size)
    }

    @Synchronized fun forget() {
        removed = true
        counts.value.keys.forEach { Notifications.readThrough(context, agent, it, Long.MAX_VALUE, 0) }
        prefs.edit().clear().apply()
        counts.value = emptyMap()
    }
}
