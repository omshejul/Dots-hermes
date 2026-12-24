package app.dotshermes.ui.chat

import androidx.compose.runtime.*
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Delivery
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import app.dotshermes.push.ChatReceipts
import java.time.LocalDate
import java.time.ZoneId

// The local list key survives an ack. Only the remote ID survives a reload.
internal val ChatMessage.reference get() = remoteId ?: id

internal fun ChatMessage.summary(): String? = when (val body = content) {
    is MessageContent.AudioCall -> if (body.missed) "Missed audio call" else
        "Audio call · %d:%02d".format(body.seconds / 60, body.seconds % 60)
    is MessageContent.Text -> body.text
    is MessageContent.File -> listOf(body.name, body.caption).filter { it.isNotBlank() }.joinToString(" · ")
    is MessageContent.Voice -> body.transcript?.takeIf { it.isNotBlank() }?.let { "Voice message · $it" } ?: "Voice message"
    else -> null
}

internal fun ChatMessage.quote(): String {
    val line = summary().orEmpty().lineSequence().joinToString(" ") { it.trim() }.trim()
    return if (line.length <= 240) line else line.take(240).trimEnd { it.isHighSurrogate() } + "…"
}

// Keep the fallback in the outbox and the wire text for Hermes and older clients.
// In the UI only the visible source can supply the excerpt, including for search and copy.
internal fun ChatMessage.withoutReplyFallback(): ChatMessage {
    if (replyTo == null || sender != Sender.User) return this
    fun body(text: String) = if (text.startsWith("> ")) text.substringAfter("\n\n", "") else text
    return when (val value = content) {
        is MessageContent.Text -> copy(content = MessageContent.Text(body(value.text)))
        is MessageContent.File -> copy(content = value.copy(caption = body(value.caption)))
        else -> this
    }
}

internal enum class ChatFilter { All, Media, Files, Links, Pinned, Starred }

internal data class ChatHit(val message: ChatMessage, val url: String? = null) {
    val key get() = message.id + "\u0000" + url.orEmpty()
}

internal class ChatNavigation(private val receipts: ChatReceipts?, private val chat: String) {
    var browser by mutableStateOf<ChatFilter?>(null)
    var selected by mutableStateOf(emptySet<String>())
    var destination by mutableStateOf<String?>(null)
    var highlight by mutableStateOf<String?>(null)
    var pins by mutableStateOf(receipts?.marks(chat, "pins").orEmpty())
        private set
    var stars by mutableStateOf(receipts?.marks(chat, "stars").orEmpty())
        private set

    fun jump(id: String) {
        browser = null
        highlight = null
        destination = id
    }

    fun select(id: String) {
        selected = if (id in selected) selected - id else selected + id
    }

    fun mark(messages: List<ChatMessage>, pin: Boolean) {
        val ids = messages.filter { it.delivery != Delivery.Sending }.mapTo(mutableSetOf()) { it.reference }
        val old = if (pin) pins else stars
        val updated = if (old.containsAll(ids)) old - ids else old + ids
        if (pin) pins = updated else stars = updated
        receipts?.saveMarks(chat, if (pin) "pins" else "stars", updated)
    }

    /** Marks can also go when a message is forgotten on another phone. */
    fun refresh() {
        pins = receipts?.marks(chat, "pins").orEmpty()
        stars = receipts?.marks(chat, "stars").orEmpty()
    }

    fun delete(messages: List<ChatMessage>) {
        val ids = messages.map { it.reference }.toSet()
        pins -= ids
        stars -= ids
        receipts?.saveMarks(chat, "pins", pins)
        receipts?.saveMarks(chat, "stars", stars)
        messages.forEach { message -> message.seq?.let { receipts?.deleteForMe(chat, it) } }
        selected = emptySet()
    }
}

internal fun List<ChatRow>.navigableMessages(): List<ChatMessage> = mapNotNull { row ->
    val message = (row as? ChatRow.Bubble)?.message ?: return@mapNotNull null
    when (message.content) {
        is MessageContent.Text, is MessageContent.Voice, is MessageContent.File, is MessageContent.AudioCall -> message
        else -> null
    }
}

internal fun List<ChatMessage>.searchChat(
    filter: ChatFilter, query: String, date: LocalDate?, pins: Set<String>, stars: Set<String>,
    zone: ZoneId = ZoneId.systemDefault(),
): List<ChatHit> = buildList {
    val needle = query.trim()
    for (message in this@searchChat) {
        if (date != null && message.sentAt.atZone(zone).toLocalDate() != date) continue
        val file = message.content as? MessageContent.File
        val media = message.content is MessageContent.Voice || file != null &&
            (file.isImage || file.mime.startsWith("video/") || file.mime.startsWith("audio/"))
        val include = when (filter) {
            ChatFilter.Pinned -> message.reference in pins
            ChatFilter.Starred -> message.reference in stars
            ChatFilter.Media -> media
            ChatFilter.Files -> file != null && !media
            else -> true
        }
        if (!include) continue
        val body = message.summary() ?: continue
        if (needle.isNotEmpty() && !body.contains(needle, ignoreCase = true)) continue
        if (filter == ChatFilter.Links) {
            if (message.remoteId?.startsWith("review-") == true) continue
            for (url in sharedUrls(file?.caption ?: body)) add(ChatHit(message, url))
        } else add(ChatHit(message))
    }
}

private val webUrl = Regex("""(?i)(?<![\w@/=])(?:https?://|www\.)[^\s<>"`“”‘’]+""")
private val nonLinks = Regex("""`[^`\n]*`|!\[[^\]\n]*]\([^\n)]*\)""")

internal fun sharedUrls(body: String): List<String> {
    val links = linkedSetOf<String>()
    var fence: String? = null
    for (line in body.lineSequence()) {
        val start = line.trimStart(' ', '>')
        if (fence != null) {
            if (start.startsWith(fence)) fence = null
            continue
        }
        if (start.startsWith("```") || start.startsWith("~~~")) {
            fence = start.take(3)
            continue
        }
        for (match in webUrl.findAll(nonLinks.replace(line, " "))) {
            var url = match.value.trimEnd('.', ',', ';', ':', '!', '?', '\'', ']', '}', '*')
            if (url.endsWith(')')) {
                val unmatched = (url.count { it == ')' } - url.count { it == '(' }).coerceAtLeast(0)
                url = url.dropLast(minOf(url.takeLastWhile { it == ')' }.length, unmatched))
            }
            webTarget(url)?.let(links::add)
        }
    }
    return links.toList()
}
