package app.dotshermes.ui.chat

import app.dotshermes.data.model.AgentActivity
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Lignes prêtes à afficher : la logique de regroupement reste hors des composables (et testable). */
sealed interface ChatRow {
    val key: String

    /** Séparateur de jour : [date] et l'heure du premier message [firstAt], mis en forme à l'affichage (langue du téléphone). */
    data class Day(override val key: String, val date: LocalDate, val firstAt: Instant) : ChatRow

    data class Action(override val key: String, val at: Instant, val record: MessageContent.Action) : ChatRow

    data class Unread(val first: Long, val count: Int) : ChatRow {
        override val key = "unread-$first"
    }

    data class Bubble(
        val message: ChatMessage,
        val groupedWithPrev: Boolean,
        val groupedWithNext: Boolean,
        val showTime: Boolean,
        val showReceipt: Boolean,
        /**
         * Salon de groupe : la mascotte et le nom de qui parle, au-dessus de la bulle. Seulement quand
         * la voix change (chaque intervenant, puis le dot qui conclut), pas sur chaque bulle.
         */
        val showSpeaker: Boolean = false,
    ) : ChatRow {
        override val key: String get() = message.id
    }

    data object Older : ChatRow {
        override val key: String = "older"
    }

    data object Typing : ChatRow {
        override val key: String = "typing"
    }
}

private val GroupWindow: Duration = Duration.ofMinutes(3)

/**
 * Construit les lignes du fil, **de la plus récente à la plus ancienne** : la liste est affichée
 * en `reverseLayout`, ce qui garde le dernier message collé au champ de saisie, clavier ouvert ou non.
 */
fun buildChatRows(
    messages: List<ChatMessage>,
    activity: AgentActivity,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
    hasOlder: Boolean? = null,
): List<ChatRow> {
    val rows = ArrayList<ChatRow>(messages.size + 8)
    if (hasOlder == true) rows += ChatRow.Older
    val lastUserIndex = messages.indexOfLast { it.sender == Sender.User }
    val days = mutableSetOf<LocalDate>()
    // Tours joués en salon : là, chaque réponse dit qui parle, y compris celle du dot qui conclut.
    val roomTurns = messages.mapNotNullTo(HashSet()) { m -> m.turn.takeIf { m.speaker != null || m.historicalRoom } }

    messages.forEachIndexed { index, message ->
        val previous = messages.getOrNull(index - 1)
        val next = messages.getOrNull(index + 1)
        val day = message.sentAt.atZone(zone).toLocalDate()
        if (previous == null || previous.sentAt.atZone(zone).toLocalDate() != day) {
            // An offline draft can follow newer server messages from the next day.
            val key = if (days.add(day)) "day-$day" else "day-$day-${message.id}"
            rows += ChatRow.Day(key = key, date = day, firstAt = message.sentAt)
        }
        if (message.content is MessageContent.Action) {
            rows += ChatRow.Action(message.id, message.sentAt, message.content)
            return@forEachIndexed
        }
        // Older cached pages may identify a room only on a reply from a guest.
        val historical = message.historicalRoom || message.speaker != null ||
            message.turn in roomTurns || message.reference in roomTurns
        val inRoom = message.sender == Sender.Agent && historical
        val visible = message.withoutReplyFallback()
        val sameVoice = previous != null && previous.sender == Sender.Agent && previous.speaker == message.speaker
        // Collapse repeated clock labels even when a conversation alternates speakers.
        val endsMinute = next == null || next.content is MessageContent.Action ||
            message.content is MessageContent.AudioCall || next.content is MessageContent.AudioCall ||
            message.sentAt.truncatedTo(ChronoUnit.MINUTES) != next.sentAt.truncatedTo(ChronoUnit.MINUTES)
        rows += ChatRow.Bubble(
            message = if (historical && !visible.historicalRoom) visible.copy(historicalRoom = true) else visible,
            groupedWithPrev = previous != null && sameGroup(previous, message, zone),
            groupedWithNext = next != null && sameGroup(message, next, zone),
            showTime = endsMinute && message.reminderKind == null, // A reminder has its own clock.
            showReceipt = index == lastUserIndex,
            showSpeaker = inRoom && !sameVoice,
        )
    }
    if (activity != AgentActivity.Idle && activity != AgentActivity.Reacting) rows += ChatRow.Typing
    return rows.asReversed()
}

/** Deux bulles se collent si même auteur (même intervenant en salon), même jour, < 3 min d'écart, et toutes deux du texte. */
private fun sameGroup(a: ChatMessage, b: ChatMessage, zone: ZoneId): Boolean =
    a.sender == b.sender && a.speaker == b.speaker &&
        a.reminderKind == null && b.reminderKind == null &&
        a.content is MessageContent.Text && b.content is MessageContent.Text &&
        a.sentAt.atZone(zone).toLocalDate() == b.sentAt.atZone(zone).toLocalDate() &&
        Duration.between(a.sentAt, b.sentAt) < GroupWindow


// Older gateways saved Codex progress as ordinary assistant messages.
private val commandProgress = Regex("""⚙️? (?:exec_command|write_stdin|apply_patch|functions[.]\w+|mcp__\w+): .*""")

internal fun ChatMessage.isCommandProgress(): Boolean {
    if (sender != Sender.Agent) return false
    val text = (content as? MessageContent.Text)?.text ?: return false
    if (text.substringBefore('\n').trim() == "⚡ Interrupting current task. I'll respond to your message shortly.") return true
    return text.trim().lineSequence().all(commandProgress::matches)
}
