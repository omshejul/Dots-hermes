package app.dotshermes.device

import android.content.Context
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.data.model.MessageContent
import app.dotshermes.push.QuickReply
import app.dotshermes.push.inUse
import org.json.JSONObject
import java.time.Instant

internal const val COMMENT_LIMIT = 1000

private const val REFERENCE_ONLY = "[Message preview omitted]"
internal fun supportPreview(content: MessageContent): String? = when (content) {
    is MessageContent.Text -> content.text.split('\n').filterNot { it.trimStart().startsWith(">") }
        .joinToString("\n").trim().let { text ->
            text.substring(0, text.offsetByCodePoints(0, minOf(1200, text.codePointCount(0, text.length))))
        }
    is MessageContent.AudioCall -> if (content.missed) "Missed audio call" else "Audio call"
    is MessageContent.Voice -> "Voice message"
    is MessageContent.File -> if (content.isImage) "Photo" else "File"
    else -> null
}

private val sensitive = Regex(
    """[\x00-\x08\x0b-\x1f\x7f\u202a-\u202e\u2066-\u2069]|""" +
        """\b(?:password|passcode|passwd|otp|pin|bearer|authorization|cookie|secret|""" +
        """(?:api|private|access)[ _-]?key|(?:access|refresh)?[ _-]?token|verification code)\b|""" +
        """^\s*\d{4,8}\s*$|\b(?:code|passphrase|cvv)\s*(?:is|[:=])?\s*\d{3,8}\b|""" +
        """\b(?:one[ -]?time (?:code|password)|recovery phrase|seed phrase|passphrase)\b|""" +
        """\b(?:sk-|gh[pousr]_|github_pat_|xox[baprs]-|AKIA|AIza)[\w-]+|""" +
        """[a-z0-9_+/=-]{32,}|https?://\S*[?@#]|data:\S+;base64,""", RegexOption.IGNORE_CASE
)

internal fun supportSensitive(link: AgentLink, value: String): Boolean =
    sensitive.containsMatchIn(value) || value.contains(link.token.trim())

internal fun supportPayload(link: AgentLink, message: ChatMessage?, comment: String): String? {
    if (link.url != BuildConfig.DEFAULT_GATEWAY_URL || link.remoteId.isNullOrBlank() || link.token.isBlank()) return null
    if (comment.length > COMMENT_LIMIT || supportSensitive(link, comment) || (message == null && comment.isBlank())) return null
    return JSONObject().apply {
        put("action", if (message == null) "change" else "problem")
        put("agent_id", link.remoteId)
        put("chat", MAIN_CHAT)
        put("ts", System.currentTimeMillis())
        put("comment", comment.trim())
        if (message != null) {
            val preview = supportPreview(message.content) ?: return null
            if (preview.isBlank() || message.speaker != null || message.remoteId.isNullOrBlank()) return null
            // Part of the signed payload. Older dialogs promised a preview-only report.
            put("context", "relevant")
            put("message_id", message.remoteId)
            put("message", if (supportSensitive(link, preview)) REFERENCE_ONLY else preview)
        }
    }.toString()
}

private fun currentSupportLink(context: Context, link: AgentLink): Boolean {
    val agents = AppContainer.agents
    val repo = agents.repo(link.id)
    return agents.activeId.value == link.id && agents.store.get(link.id) == link &&
        !AppContainer.chatRepository.isDemo && AppContainer.inForeground && context.inUse() &&
        repo.activeChat.value == MAIN_CHAT && repo.room.value.isEmpty() &&
        (repo.connection.value as? ConnectionState.Connected)?.online == true &&
        repo.serverAgent.value?.id == link.remoteId
}

internal data class ChangeProgress(val label: String, val at: Instant?)

internal fun parseChangeProgress(result: JSONObject): ChangeProgress? {
    val label = when (result.opt("stage")) {
        "received" -> return ChangeProgress("Request received", null)
        "reviewing" -> "Under review"
        "working" -> "In development"
        "testing" -> "Testing"
        "publishing" -> "Publishing"
        "released" -> "Released"
        "blocked" -> "On hold"
        "closed" -> "Closed without a release"
        else -> return null
    }
    val updated = result.optLong("updated_ms")
    if (updated !in 1L..253402300799999L) return null
    return ChangeProgress(label, Instant.ofEpochMilli(updated))
}

internal suspend fun changeProgress(context: Context, agent: String, id: String): ChangeProgress? {
    val link = AppContainer.agents.store.get(agent) ?: return null
    if (link.url != BuildConfig.DEFAULT_GATEWAY_URL || link.remoteId.isNullOrBlank() ||
        !currentSupportLink(context, link)) return null
    val frame = JSONObject().put("type", "change_progress").put("agent_id", link.remoteId).put("id", id)
    val result = QuickReply.request(agent, frame, 8_000, expected = link.config) ?: return null
    return if (currentSupportLink(context, link)) parseChangeProgress(result) else null
}

internal suspend fun sendSupport(context: Context, link: AgentLink, message: ChatMessage?, comment: String): String {
    if (!currentSupportLink(context, link)) return "offline"
    if (supportSensitive(link, comment)) return "unsafe_comment"
    if (message != null && (message.remoteId.isNullOrBlank() || message.speaker != null ||
            supportPreview(message.content).isNullOrBlank())) return "missing_message"
    val raw = supportPayload(link, message, comment) ?: return "invalid"
    val proof = PhoneSend.supportProof(context, link, raw) ?: return "unpaired"
    if (!currentSupportLink(context, link)) return "offline"
    val frame = JSONObject().put("type", "support").put("payload", raw).put("proof", proof)
    // Dedicated, ref-matched one-shot request. Never enqueue as chat or retry on reconnect.
    return QuickReply.request(link.id, frame, 35_000, expected = link.config)?.optString("status") ?: "unknown"
}
