package app.dotshermes.push

import android.content.Context
import app.dotshermes.AppContainer
import app.dotshermes.ui.chat.renderNotificationCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val sequences = MutableStateFlow(prefs.all.keys.filter { it.startsWith("pending:") }
        .map { it.removePrefix("pending:") }.associateWith { pending(it).map(String::toLong).toSet() }.filterValues { it.isNotEmpty() })
    // Manual marks belong only to the chat UI. Keep delivery, alerts and replay deduplication
    // on the original sequence stream, even after a restart.
    private fun combined(chat: String) = sequences.value[chat].orEmpty() + marks(chat, "manual").map(String::toLong)
    private val displayed = MutableStateFlow((sequences.value.keys + prefs.all.keys
        .filter { it.startsWith("manual:") }.map { it.removePrefix("manual:") })
        .associateWith(::combined).filterValues { it.isNotEmpty() })
    val unread = displayed.asStateFlow()
    val counts = MutableStateFlow(displayed.value.mapValues { it.value.size })

    private fun publish(chat: String, ids: Set<String>) {
        sequences.value = if (ids.isEmpty()) sequences.value - chat
            else sequences.value + (chat to ids.map(String::toLong).toSet())
        refresh(chat)
    }

    private fun refresh(chat: String) {
        val ids = combined(chat)
        displayed.value = if (ids.isEmpty()) displayed.value - chat else displayed.value + (chat to ids)
        counts.value = displayed.value.mapValues { it.value.size }
    }

    @Synchronized fun markUnread(chat: String, ids: Set<Long>) {
        if (removed) return
        val visible = ids.filter { it > 0 && "$chat:$it" !in hidden.value }
        if (visible.isEmpty()) return
        saveMarks(chat, "manual", visible.mapTo(mutableSetOf(), Long::toString))
        refresh(chat)
    }

    @Synchronized fun clearManual(chat: String, through: Long = Long.MAX_VALUE, exact: Boolean = false) {
        val ids = marks(chat, "manual")
        if (ids.isEmpty()) return
        val rest = if (exact) ids - through.toString() else ids.filterTo(mutableSetOf()) { it.toLong() > through }
        if (rest.size != ids.size) {
            saveMarks(chat, "manual", rest)
            refresh(chat)
        }
    }

    // Store only IDs in the agent's existing private preferences, cleared on unpair.
    fun marks(chat: String, kind: String) = prefs.getStringSet("$kind:$chat", emptySet()).orEmpty()

    @Synchronized fun saveMarks(chat: String, kind: String, ids: Set<String>) {
        if (!removed) prefs.edit().putStringSet("$kind:$chat", ids).apply()
    }

    val hidden = MutableStateFlow(prefs.getStringSet("hidden", emptySet()).orEmpty())

    @Synchronized fun deleteForMe(chat: String, seq: Long) {
        if (removed || seq <= 0) return
        val key = "$chat:$seq"
        val next = hidden.value + key
        prefs.edit().putStringSet("hidden", next).apply()
        hidden.value = next
        clearManual(chat, seq, exact = true)
        val previous = pending(chat)
        if (seq.toString() in previous) {
            val remaining = previous - seq.toString()
            prefs.edit().putStringSet("pending:$chat", remaining).apply()
            publish(chat, remaining)
            Notifications.readThrough(context, agent, chat, seq, remaining.size, exact = true)
        }
    }

    // A first install must not ring for the entire transcript. Only replay gaps since a prior connection.
    @Synchronized fun checkpoint(seq: Long): Long {
        val previous = prefs.getLong("checkpoint", seq)
        if (!prefs.contains("checkpoint") || seq > previous) prefs.edit().putLong("checkpoint", seq).apply()
        return previous
    }

    fun incoming(chat: String, seq: Long, body: String, title: String = "", replay: Boolean = false, cardId: String? = null,
                 personal: Boolean = false) {
        if (seq <= 0 || body.isBlank()) return
        if (!AppContainer.inForeground) {
            if (record(chat, seq)) notifyIfPending(chat, seq, body, title, cardId, personal)
            return
        }
        // Capture missed replies before the restored chat can mark them read. For a live message
        // already on screen, allow the existing read check to suppress both divider and alert.
        if (replay && !record(chat, seq)) return
        scope.launch {
            delay(850)
            if (replay || record(chat, seq)) notifyIfPending(chat, seq, body, title, cardId, personal)
        }
    }

    @Synchronized private fun record(chat: String, seq: Long): Boolean {
        if (removed || "$chat:$seq" in hidden.value || seq <= prefs.getLong("read:$chat", 0)) return false
        val previous = pending(chat)
        if (seq.toString() in previous) return false
        val next = previous + seq.toString()
        prefs.edit().putStringSet("pending:$chat", next).apply()
        publish(chat, next)
        return true
    }

    @Synchronized internal fun resumeCheck(seq: Long, now: Long) {
        val chat = app.dotshermes.data.model.MAIN_CHAT
        if (sequences.value[chat]?.contains(seq) != true) return QuietReminders.discardCheck(context, agent, seq)
        notifyIfPending(chat, seq, "New check-in from Menaka", "", null, true, now)
    }

    @Synchronized private fun notifyIfPending(chat: String, seq: Long, body: String, title: String, cardId: String?, personal: Boolean, retryAt: Long? = null) {
        val ids = sequences.value[chat] ?: return
        if (seq !in ids) return
        if (personal && chat == app.dotshermes.data.model.MAIN_CHAT && QuietReminders.holdCheck(context, agent, seq, retryAt)) return
        val html = Notifications.showAgentMessage(context, agent, "message", body, chat, title, ids.size, seq)
        if (ids.maxOrNull() != seq) return
        if (html != null) scope.launch { renderCard(chat, seq, html) }
        else if (cardId != null) NotificationCardWorker.schedule(context, agent, chat, seq, cardId)
    }

    suspend fun renderCard(chat: String, seq: Long, html: String) {
        if (sequences.value[chat]?.maxOrNull() != seq) return
        val bitmap = renderNotificationCard(context, html, Notifications.appearance(agent, chat).palette) ?: return
        synchronized(this) {
            if (sequences.value[chat]?.maxOrNull() != seq ||
                !Notifications.showCardPicture(context, agent, chat, seq, bitmap)) bitmap.recycle()
        }
    }

    @Synchronized fun readThrough(chat: String, seq: Long) {
        if (removed) return
        clearManual(chat, seq)
        if (seq <= prefs.getLong("read:$chat", 0)) return
        val previous = pending(chat)
        val remaining = previous.filterTo(mutableSetOf()) { it.toLong() > seq }
        prefs.edit().putLong("read:$chat", seq).apply {
            if (remaining.isEmpty()) remove("pending:$chat") else putStringSet("pending:$chat", remaining)
        }.apply()
        publish(chat, remaining)
        Notifications.readThrough(context, agent, chat, seq, remaining.size)
    }

    @Synchronized fun forget() {
        removed = true
        counts.value.keys.forEach { Notifications.readThrough(context, agent, it, Long.MAX_VALUE, 0) }
        prefs.edit().clear().apply()
        sequences.value = emptyMap()
        displayed.value = emptyMap()
        counts.value = emptyMap()
    }
}
