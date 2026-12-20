package app.dotshermes.device

import android.content.Context
import android.os.SystemClock
import app.dotshermes.places.PlaceTarget
import app.dotshermes.places.Places
import app.dotshermes.places.resolveChatPlace
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject

// Lives only on the socket which requested review. No outbox replay, notification
// reply, assistant message or synthetic socket decision can create a typed intent.
internal class ChatConsent(val ref: String, val question: String) {
    val id = "review-$ref"
    private val deadline = SystemClock.elapsedRealtime() + 70_000
    val result = CompletableDeferred<Boolean>()
    private var client: String? = null
    private var yes = false

    @Synchronized fun typed(visible: String?, displayed: String?, text: String, clientId: String) {
        if (client != null || result.isCompleted || visible != id || displayed != question ||
            SystemClock.elapsedRealtime() >= deadline) return
        yes = when (text.trim().lowercase()) {
            "yes", "yes!", "yes.", "yes please" -> true
            "no", "no.", "cancel" -> false
            else -> return
        }
        client = clientId
    }

    @Synchronized fun marker(clientId: String): String? =
        id.takeIf { client == clientId && !result.isCompleted && SystemClock.elapsedRealtime() < deadline }

    @Synchronized fun accept(frame: JSONObject, lastClient: String?) {
        if (frame.optString("ref") != ref || lastClient == null || marker(lastClient) == null ||
            frame.optString("client_id") != lastClient || frame.opt("yes") != yes) return
        result.complete(yes)
    }
}

internal data class SchedulePlan(
    val draft: MessageDraft, val target: PlaceTarget, val version: String?, val previous: Channel?,
) {
    fun question(): String {
        val where = if (draft.place == "here") "here" else draft.place.replaceFirstChar { it.uppercase() }
        val trigger = when {
            draft.delivery == "leave" -> "leave $where"
            draft.place == "home" -> "get home"
            draft.place == "here" -> "get here"
            else -> "arrive at $where"
        }
        val change = when {
            previous != null -> " instead of ${previous.label}"
            target.replace != null -> " instead of the reminder “${target.replace.command.task}”"
            else -> ""
        }
        val subject = draft.subject.takeIf { it.isNotBlank() }?.let { " with subject “$it”" }.orEmpty()
        return "Send “${draft.body}”$subject to ${draft.recipient} via ${draft.channel.label}$change when you $trigger?"
    }
}

// Recover a channel-only correction from the live approval. Never let guessed tool
// arguments replace the recipient, text, trigger or expiry of a pending message.
internal suspend fun planSchedule(
    context: Context, agent: String, requested: MessageDraft, current: () -> Boolean,
    inspect: suspend (List<String>, String, String, String, String) -> JSONObject? =
        { ids, id, to, place, delivery -> PhoneSend.inspect(context, agent, ids, id, to, place, delivery) },
    review: suspend (SchedulePlan) -> JSONObject,
): JSONObject {
    val places = Places(context)
    val rules = places.rules()
    val old = rules.find { it.id == requested.replaceId }
    val monitors = rules.filter { it.monitor == agent }
    val switching = requested.delivery == "switch"
    var draft = requested
    var previous: Channel? = null
    var version: String? = null
    val number = requested.address(requested.recipient, context.simCountry())
    val check = switching || old?.monitor != null || (old == null && monitors.isNotEmpty() &&
        requested.channel != Channel.email && number != null && monitors.any { it.command.place == draft.place })
    if (check) {
        if (monitors.isEmpty()) return issue("closed")
        val prior = inspect(monitors.map { it.id }, requested.replaceId, number.orEmpty(), requested.place,
            if (switching) "" else requested.delivery) ?: return issue("unavailable")
        when (prior.optString("status")) {
            "pending" -> {
                val priorId = prior.optString("id")
                val monitor = monitors.singleOrNull { it.id == priorId } ?: return issue("switch_protocol_mismatch")
                val original = MessageDraft.parse(prior) ?: return issue("switch_protocol_mismatch")
                if (!original.scheduled || original.place != monitor.command.place ||
                    (requested.replaceId.isNotBlank() && priorId != requested.replaceId)) return issue("switch_protocol_mismatch")
                if (requested.channel == original.channel) return issue(if (switching || requested.body == original.body) "already" else "ambiguous")
                if (requested.channel == Channel.email || original.channel == Channel.email) return issue("ambiguous")
                if (!switching && requested.replaceId.isEmpty() && original.body != requested.body) return issue("ambiguous")
                version = prior.optString("version").takeIf { it.isNotBlank() } ?: return issue("switch_protocol_mismatch")
                previous = original.channel
                draft = original.copy(channel = requested.channel, replaceId = priorId)
            }
            "closed" -> if (switching || requested.replaceId.isNotEmpty()) return issue("closed")
            "ambiguous" -> return issue("ambiguous")
            else -> return issue("unavailable")
        }
    }
    if (!current()) return issue("stale")
    if (draft.replaceId.isNotBlank() && rules.none { it.id == draft.replaceId }) return issue("closed")
    places.accessProblem()?.let { return issue(it) }
    val resolved = if (draft.replaceId.isBlank()) {
        resolveChatPlace(context, draft.place, current) ?: return issue("missing_place")
    } else null
    if (resolved != null) draft = draft.copy(place = resolved.name)
    val target = places.target(draft, resolved?.point) ?: return issue("stale")
    if (target.replace?.monitor != null && version == null) return issue("closed")
    if (!current()) return issue("stale")
    var address = draft.address(draft.recipient, context.simCountry())
    if (address == null || draft.sendsSms && !context.smsAllowed()) {
        val input = DraftReview(agent, draft, current).ask()
        address = input.optString("recipient").ifBlank { return input }
    }
    if (!current()) return issue("stale")
    return review(SchedulePlan(draft.copy(recipient = address), target, version, previous))
}
