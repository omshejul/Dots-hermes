package app.dotshermes.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SmsManager
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.places.PlaceTarget
import app.dotshermes.places.Places
import app.dotshermes.push.QuickReply
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal fun Context.smsAllowed() = checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

private fun Context.defaultSim(): Int? = if (smsAllowed()) {
    android.telephony.SubscriptionManager.getDefaultSmsSubscriptionId().takeIf { it >= 0 && it != Int.MAX_VALUE }
} else null

internal object PhoneSend {
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<String>>()

    // A data-only challenge has no send action. Ignore unsolicited, late and duplicate pushes.
    fun receive(data: Map<String, String>) {
        val proof = data["proof"]?.takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: return
        waiting[data["digest"] ?: return]?.complete(proof)
    }

    internal suspend fun proof(payload: String, request: suspend (JSONObject) -> JSONObject?): String? {
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val pending = CompletableDeferred<String>()
        if (waiting.putIfAbsent(digest, pending) != null) return null
        return try {
            withTimeoutOrNull(18_000) {
                val reply = request(JSONObject().put("type", "phone_proof").put("action", "review").put("digest", digest))
                if (reply?.optString("status") == "review") pending.await() else null
            }
        } finally {
            waiting.remove(digest, pending)
        }
    }

    private fun sign(key: String, text: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        return mac.doFinal(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    // This is a device credential, independent of message approvals. Only the server
    // holds pending messages, conditions and consumption state.
    private suspend fun identity(context: Context, link: AgentLink, enroll: Boolean): String? {
        if (link.url != BuildConfig.DEFAULT_GATEWAY_URL) return null
        val agent = link.id
        val identity = context.getSharedPreferences("messaging_identity", 0)
        return identity.getString(agent, null) ?: run {
            if (!enroll) return null
            val paired = proof(UUID.randomUUID().toString()) { QuickReply.request(agent, it, 16_000) } ?: return null
            if (link != AppContainer.agents.store.get(agent) || !identity.edit().putString(agent, paired).commit()) return null
            paired
        }
    }

    internal suspend fun secretExchange(context: Context, link: AgentLink, raw: String, current: () -> Boolean): JSONObject? {
        val key = identity(context, link, enroll = true) ?: return JSONObject().put("status", "unpaired")
        if (!current()) return JSONObject().put("status", "offline")
        val frame = JSONObject().put("type", "secret").put("payload", raw).put("proof", sign(key, "vault:$raw"))
        val reply = QuickReply.request(link.id, frame, 24_000, expected = link.config) ?: return null
        return secretReceipt(key, raw, reply)
    }

    internal fun secretReceipt(key: String, raw: String, reply: JSONObject): JSONObject? {
        val answer = reply.optString("answer")
        val expected = sign(key, "vault-reply:$raw\n$answer")
        if (!MessageDigest.isEqual(expected.toByteArray(), reply.optString("proof").toByteArray())) return null
        return JSONObject(answer)
    }

    // A support proof is unusable by the phone approval or scheduled action dispatcher.
    internal suspend fun supportProof(context: Context, link: AgentLink, payload: String): String? =
        identity(context, link, enroll = true)?.let { sign(it, "support:$payload") }

    internal suspend fun exchange(context: Context, agent: String, request: JSONObject): JSONObject? {
        val link = AppContainer.agents.store.get(agent) ?: return null
        val key = identity(context, link, request.optString("action") in setOf("approve", "inspect")) ?: return null
        val raw = request.put("nonce", UUID.randomUUID().toString()).put("ts", System.currentTimeMillis()).toString()
        val frame = JSONObject().put("type", "phone_proof").put("payload", raw).put("proof", sign(key, "phone:$raw"))
        val reply = QuickReply.request(agent, frame, 46_000) ?: return null
        if (link != AppContainer.agents.store.get(agent)) return null
        return verifiedAnswer(key, raw, reply)
    }

    internal fun verifiedAnswer(key: String, raw: String, reply: JSONObject): JSONObject? {
        val answer = reply.optString("answer")
        val expected = sign(key, "server:$raw\n$answer")
        if (!MessageDigest.isEqual(expected.toByteArray(), reply.optString("proof").toByteArray())) return null
        return JSONObject(answer)
    }

    suspend fun approve(context: Context, agent: String, draft: MessageDraft, target: PlaceTarget?,
                        version: String? = null): JSONObject {
        if (draft.delivery !in setOf("now", "arrive", "leave") || draft.address(draft.recipient, "") != draft.recipient ||
            draft.scheduled != (target != null)) return issue("invalid")
        val sim = if (draft.sendsSms) context.defaultSim() ?: return issue("check_sms_access_and_default_sim") else null
        val places = Places(context)
        val id = UUID.randomUUID().toString()
        val request = JSONObject().put("action", "approve").put("id", id)
            .put("channel", draft.channel.name).put("recipient", draft.recipient).put("subject", draft.subject)
            .put("body", draft.body).put("sim", sim).put("delivery", draft.delivery).put("place", draft.place)
            .put("file", draft.file?.json())
        if (target != null) {
            places.accessProblem()?.let { return issue(it) }
            if (places.target(draft, target.point) != target) return issue("stale")
        }
        val old = target?.replace
        if (old?.monitor != null) {
            if (old.monitor != agent || version == null) return issue("stale")
            request.put("id", old.id).put("action", "replace").put("version", version).put("change", id)
            val answer = runCatching { exchange(context, agent, request) }.getOrNull()
            if (answer?.optString("status") == "scheduled") return answer
            if (answer != null) return issue(answer.optString("status", "changed"))
            // A lost acknowledgement is not permission to write again. Read the committed change ID.
            val found = inspect(context, agent, listOf(old.id), old.id)
            return if (found?.optString("change") == id) JSONObject().put("status", "scheduled")
                   else issue("unconfirmed")
        }
        if (version != null) return issue("stale")
        if (target != null && !places.watch(id, draft, agent, target)) return issue("location_not_saved")
        val result = try {
            exchange(context, agent, request)
        } catch (_: Exception) { null }
        if (target == null) {
            if (result?.optString("status") == "sms" && (!draft.sendsSms ||
                result.optString("recipient") != draft.recipient || result.optString("body") != draft.body)) return issue("invalid")
            return JSONObject().put("status", finish(context, result))
        }
        if (result?.optString("status") != "scheduled" || !places.completeWatch(id, target)) {
            places.remove(id)
            if (result?.optString("status") == "scheduled") cancel(context, agent, id)
            return issue("schedule_unconfirmed")
        }
        return JSONObject().put("status", "scheduled")
    }

    suspend fun inspect(context: Context, agent: String, ids: List<String>, replaceId: String,
                        recipient: String = "", place: String = "", delivery: String = ""): JSONObject? {
        val request = JSONObject().put("action", "inspect").put("id", UUID.randomUUID().toString())
            .put("monitors", org.json.JSONArray(ids)).put("replace_id", replaceId)
            .put("recipient", recipient).put("place", place).put("delivery", delivery)
        return exchange(context, agent, request)
    }

    suspend fun cancel(context: Context, agent: String, id: String): Boolean {
        val request = JSONObject().put("action", "cancel").put("id", id)
        return runCatching { exchange(context, agent, request)?.optString("status") in setOf("cancelled", "closed") }
            .getOrDefault(false)
    }

    suspend fun report(context: Context, agent: String, id: String, event: String, crossing: Long): String {
        val request = JSONObject().put("action", "event").put("id", id).put("event", event).put("crossing", crossing)
        val result = exchange(context, agent, request)
        return finish(context, result)
    }

    // Only an authenticated answer to this live request can dispatch to the SIM.
    @Suppress("DEPRECATION")
    internal fun finish(context: Context, result: JSONObject?): String {
        val status = result?.optString("status") ?: return "unknown"
        if (status != "sms") return status
        val sim = context.defaultSim() ?: return "rejected"
        if (sim != result.optInt("sim", -1)) return "rejected"
        val to = result.getString("recipient")
        val body = result.getString("body")
        if (!to.matches(Regex("\\+[1-9][0-9]{6,14}")) || body.isBlank() || body.toByteArray().size > 6000) return "rejected"
        val service = SmsManager.getSmsManagerForSubscriptionId(sim)
        val parts = service.divideMessage(body)
        if (parts.size == 1) service.sendTextMessage(to, null, body, null, null)
        else service.sendMultipartTextMessage(to, null, parts, null, null)
        return "submitted"
    }
}
