package app.dotshermes.device

import android.content.Context
import app.dotshermes.places.PlaceTarget
import app.dotshermes.places.placeKey
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal enum class Channel(val label: String) { whatsapp("WhatsApp"), sms("SMS"), email("Email"), drive("Google Drive") }

/** What she approves: an exact copy already in chat ([sha256]), or a Drive file and the access it gives ([role]). */
internal data class DraftFile(val id: String, val name: String, val mime: String = "", val size: Long = 0,
                              val sha256: String = "", val role: String = "", val account: String = "") {
    fun json(): JSONObject = if (role.isEmpty()) JSONObject().put("id", id).put("name", name).put("mime", mime)
        .put("size", size).put("sha256", sha256)
    else JSONObject().put("id", id).put("name", name).put("role", role).put("account", account)

    companion object {
        fun parse(json: JSONObject, channel: Channel): DraftFile? {
            val file = DraftFile(json.optString("id"), json.optString("name"), json.optString("mime"),
                json.optLong("size"), json.optString("sha256"), json.optString("role"), json.optString("account"))
            val valid = file.name.isNotBlank() && file.name.length <= 255 && !unsafe.containsMatchIn(file.name) &&
                if (channel == Channel.drive) file.role in setOf("reader", "commenter", "writer") &&
                    file.id.matches(Regex("[A-Za-z0-9_-]{10,200}"))
                else channel != Channel.sms && file.role.isEmpty() && file.size > 0 &&
                    file.id.matches(Regex("[a-f0-9]{32}")) && file.sha256.matches(Regex("[a-f0-9]{64}"))
            return file.takeIf { valid }
        }
    }
}

private val unsafe = Regex("[\\p{Cc}&&[^\\n\\t]]|[\\u202a-\\u202e\\u2066-\\u2069]")

internal data class MessageDraft(val channel: Channel, val recipient: String, val body: String, val subject: String,
                                val delivery: String = "draft", val place: String = "", val replaceId: String = "",
                                val file: DraftFile? = null) {
    val scheduled get() = delivery == "arrive" || delivery == "leave"
    val sendsSms get() = channel == Channel.sms && delivery != "draft"

    companion object {
        fun parse(args: JSONObject): MessageDraft? {
            val channel = Channel.entries.find { it.name == args.opt("channel") } ?: return null
            val recipient = args.opt("recipient") as? String ?: return null
            val subject = args.opt("subject") as? String ?: return null
            val body = args.opt("body") as? String ?: return null
            val switching = args.optString("delivery") == "switch" && channel != Channel.email
            val file = args.optJSONObject("file")?.let { DraftFile.parse(it, channel) ?: return null }
            if ((channel == Channel.drive && (file == null || body.isNotEmpty())) ||
                (file != null && args.optString("delivery") != "now")) return null
            if ((!switching && body.isBlank() && file == null) || body.toByteArray().size > 6000 || subject.length > 180 ||
                (subject.isNotEmpty() && channel != Channel.email) || recipient.length > 254 ||
                subject.any { it.isISOControl() } || recipient.any { it.isISOControl() } ||
                unsafe.containsMatchIn(body + subject + recipient)) return null
            val delivery = args.optString("delivery", "draft")
            val place = placeKey(args.optString("place"))
            val replaceId = args.optString("replace_id")
            val draft = MessageDraft(channel, recipient, body, subject, delivery, place, replaceId, file)
            if (switching) return draft
            if (delivery !in setOf("now", "draft", "arrive", "leave") || draft.scheduled != place.isNotEmpty() ||
                place.length > 40 || unsafe.containsMatchIn(place) || place.any { it.isISOControl() } ||
                (replaceId.isNotEmpty() && !draft.scheduled) ||
                (channel == Channel.email && delivery != "draft" && subject.isBlank())) return null
            return draft
        }
    }

    // One plain address. Never interpret a recipient as a URI, command, list or extra header.
    fun address(input: String, country: String): String? {
        val value = input.trim()
        if (channel == Channel.drive && value == "anyone") return value
        if (channel == Channel.email || channel == Channel.drive) {
            return value.takeIf { it.length <= 254 && it.matches(
                Regex("[A-Za-z0-9_+.-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")) }
        }
        val number = value.replace(Regex("[- .()]"), "")
        if (!number.matches(Regex("\\+?[0-9]{3,15}"))) return null
        if (channel == Channel.sms && !sendsSms) return number
        if (number.matches(Regex("\\+[1-9][0-9]{6,14}"))) return number
        if (!country.matches(Regex("[A-Za-z]{2}"))) return null
        return PhoneNumberUtils.formatNumberToE164(number, country.uppercase())
    }

    fun picker() = Intent(Intent.ACTION_PICK).setType(if (channel == Channel.email || channel == Channel.drive) Email.CONTENT_TYPE else Phone.CONTENT_TYPE)

    fun readContact(context: Context, uri: Uri): String? {
        if (uri.scheme != "content" || uri.authority != ContactsContract.AUTHORITY) return null
        val column = if (channel == Channel.email || channel == Channel.drive) Email.ADDRESS else Phone.NUMBER
        return context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    // A request for a draft can only open the external composer.
    fun composer(to: String): Intent {
        require(delivery == "draft" && address(to, "") == to)
        return when (channel) {
            Channel.whatsapp -> Intent(Intent.ACTION_VIEW, Uri.Builder().scheme("https").authority("wa.me")
                .appendPath(to.removePrefix("+")).appendQueryParameter("text", body).build())
                .setPackage("com.whatsapp")
            Channel.sms -> Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$to"))
                .putExtra("sms_body", body)
            Channel.email -> Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(to, "@") +
                "?subject=" + Uri.encode(subject) + "&body=" + Uri.encode(body)))
            Channel.drive -> error("Drive sharing has no composer")
        }
    }
}

internal fun Context.simCountry(): String = runCatching {
    getSystemService(TelephonyManager::class.java).simCountryIso.orEmpty()
}.getOrDefault("")

internal class DraftReview(
    val agent: String, val draft: MessageDraft, private val current: () -> Boolean,
) {
    // Opening and reading a file takes longer than reading a message.
    private val time = if (draft.file != null) 150_000L else 70_000L
    private val deadline = SystemClock.elapsedRealtime() + time
    private val result = CompletableDeferred<JSONObject>()

    suspend fun ask(): JSONObject {
        if (!pending.compareAndSet(null, this)) return issue("busy")
        return try {
            withTimeoutOrNull(time) { result.await() } ?: issue("expired")
        } finally {
            pending.compareAndSet(this, null)
            result.cancel()
        }
    }

    fun cancel() {
        if (pending.compareAndSet(this, null)) result.complete(issue("cancelled"))
    }

    // OS permission and contact selection only. Neither is permission to send.
    fun inputs(to: String?, failure: String = "cancelled") {
        if (!draft.scheduled || !pending.compareAndSet(this, null)) return
        result.complete(if (to != null && current() && draft.address(to, "") == to)
            JSONObject().put("recipient", to) else issue(failure))
    }

    private var approved: Pair<String, PlaceTarget?>? = null

    fun approveOnce(to: String, target: PlaceTarget?) {
        if (!pending.compareAndSet(this, null)) return
        if (!current() || SystemClock.elapsedRealtime() >= deadline || draft.delivery != "now" ||
            draft.address(to, "") != to || target != null) {
            result.complete(issue("expired"))
            return
        }
        approved = to to target
        result.complete(JSONObject().put("status", "approved"))
    }

    suspend fun resolve(context: Context): JSONObject {
        val answer = ask()
        if (answer.optString("status") != "approved") return answer
        val (to, target) = approved ?: return issue("expired")
        approved = null
        return runCatching { PhoneSend.approve(context, agent, draft.copy(recipient = to), target) }
            .getOrElse { issue("unconfirmed") }
    }

    fun openOnce(to: String, launch: (Intent) -> Unit) {
        // Claim this exact review before leaving the app. No saved, deferred or retryable grants.
        if (!pending.compareAndSet(this, null)) return
        if (SystemClock.elapsedRealtime() >= deadline || !current()) {
            result.complete(issue("expired"))
            return
        }
        try {
            val intent = draft.composer(to)
            try {
                launch(intent)
            } catch (e: android.content.ActivityNotFoundException) {
                if (draft.channel != Channel.whatsapp) throw e
                launch(intent.setPackage("com.whatsapp.w4b"))
            }
            result.complete(JSONObject().put("status", "opened"))
        } catch (_: RuntimeException) {
            result.complete(issue("composer_unavailable"))
        }
    }

    companion object {
        val pending = MutableStateFlow<DraftReview?>(null)
    }
}
