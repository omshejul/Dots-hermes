package app.dotshermes.device

import android.content.Context
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.push.QuickReply
import app.dotshermes.push.inUse
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.util.UUID

internal val secretName = Regex("[A-Z][A-Z0-9_]{0,46}_(KEY|TOKEN|PASSWORD|SECRET)")

// Metadata only. Secret text never belongs in chat state or an outbox.
internal class SecretPrompt(
    val agent: String,
    val ref: String,
    val name: String,
    val current: () -> Boolean,
    private val decline: () -> Unit,
) {
    fun close(cancel: Boolean) {
        if (pending.compareAndSet(this, null) && cancel) decline()
    }
    companion object {
        val pending = MutableStateFlow<SecretPrompt?>(null)
    }
}

internal data class SecretInfo(
    val name: String, val version: String = "", val target: String = "", val purpose: String = "",
) {
    val saved get() = version.isNotEmpty()
    val usable get() = purpose.isNotEmpty() && target.isNotEmpty()
}

internal fun secretPayload(action: String, info: SecretInfo, request: String, value: String): String? {
    if (action !in setOf("inspect", "list", "save", "once", "delete", "use") ||
        (if (action == "list") info.name.isNotEmpty() else !secretName.matches(info.name)) ||
        (request.isNotEmpty() && action in setOf("list", "delete")) ||
        ((action == "once" || action == "use") && !info.usable) ||
        ((action == "delete" || action == "use") && !info.saved) ||
        ((action == "save" || action == "once") != value.isNotEmpty()) ||
        (value.isNotEmpty() && (value.isBlank() || value.any { it == '\u0000' || it == '\r' || it == '\n' } ||
            value.toByteArray().size > 4096))) return null
    return JSONObject().put("action", action).put("name", info.name).put("version", info.version)
        .put("target", info.target).put("request", request).put("value", value)
        .put("nonce", UUID.randomUUID().toString().replace("-", "")).put("ts", System.currentTimeMillis()).toString()
}

internal suspend fun secretExchange(
    context: Context, link: AgentLink, prompt: SecretPrompt?, action: String, info: SecretInfo, value: String,
): JSONObject {
    fun issue(code: String) = JSONObject().put("status", code)
    val agents = AppContainer.agents
    val repo = agents.repo(link.id)
    fun current() = link.url == BuildConfig.DEFAULT_GATEWAY_URL && link.url.startsWith("wss://") &&
        !link.remoteId.isNullOrBlank() && agents.activeId.value == link.id && agents.store.get(link.id) == link &&
        !AppContainer.chatRepository.isDemo && AppContainer.inForeground && context.inUse() &&
        repo.activeChat.value == MAIN_CHAT && repo.room.value.isEmpty() &&
        (repo.connection.value as? ConnectionState.Connected)?.online == true &&
        repo.serverAgent.value?.id == link.remoteId &&
        (prompt == null || (prompt === SecretPrompt.pending.value && prompt.agent == link.id &&
            prompt.name == info.name && prompt.current()))
    if (!current()) return issue("offline")
    val raw = secretPayload(action, info, prompt?.ref.orEmpty(), value) ?: return issue("invalid")
    val key = PhoneSend.secretIdentity(context, link) ?: return issue("unpaired")
    if (!current()) return issue("offline")
    val frame = JSONObject().put("type", "secret").put("payload", raw).put("proof", PhoneSend.sign(key, "vault:$raw"))
    val reply = QuickReply.request(link.id, frame, 24_000, expected = link.config) ?: return issue("unconfirmed")
    return PhoneSend.secretReceipt(key, raw, reply) ?: issue("unconfirmed")
}
