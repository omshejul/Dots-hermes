package app.dotshermes.device

import android.content.Context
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

internal enum class Channel(val label: String) { whatsapp("WhatsApp"), sms("SMS"), email("Email") }

internal data class MessageDraft(val channel: Channel, val recipient: String, val body: String, val subject: String) {
    companion object {
        private val unsafe = Regex("[\\p{Cc}&&[^\\n\\t]]|[\\u202a-\\u202e\\u2066-\\u2069]")
        fun parse(args: JSONObject): MessageDraft? {
            val channel = Channel.entries.find { it.name == args.opt("channel") } ?: return null
            val recipient = args.opt("recipient") as? String ?: return null
            val subject = args.opt("subject") as? String ?: return null
            val body = args.opt("body") as? String ?: return null
            if (body.isBlank() || body.toByteArray().size > 6000 || subject.length > 180 ||
                (subject.isNotEmpty() && channel != Channel.email) || recipient.length > 254 ||
                subject.any { it.isISOControl() } || recipient.any { it.isISOControl() } ||
                unsafe.containsMatchIn(body + subject + recipient)) return null
            return MessageDraft(channel, recipient, body, subject)
        }
    }

    // One plain address. Never interpret a recipient as a URI, command, list or extra header.
    fun address(input: String, country: String): String? {
        val value = input.trim()
        if (channel == Channel.email) {
            return value.takeIf { it.length <= 254 && it.matches(
                Regex("[A-Za-z0-9_+.-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")) }
        }
        val number = value.replace(Regex("[- .()]"), "")
        if (!number.matches(Regex("\\+?[0-9]{3,15}"))) return null
        if (channel == Channel.sms) return number
        if (number.matches(Regex("\\+[1-9][0-9]{6,14}"))) return number
        if (!country.matches(Regex("[A-Za-z]{2}"))) return null
        return PhoneNumberUtils.formatNumberToE164(number, country.uppercase())
    }

    fun picker() = Intent(Intent.ACTION_PICK).setType(if (channel == Channel.email) Email.CONTENT_TYPE else Phone.CONTENT_TYPE)

    fun readContact(context: Context, uri: Uri): String? {
        if (uri.scheme != "content" || uri.authority != ContactsContract.AUTHORITY) return null
        val column = if (channel == Channel.email) Email.ADDRESS else Phone.NUMBER
        return context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    // Only compose intents. No SEND_SMS permission, send API or browser fallback.
    fun composer(to: String): Intent {
        require(address(to, "") == to)
        return when (channel) {
            Channel.whatsapp -> Intent(Intent.ACTION_VIEW, Uri.Builder().scheme("https").authority("wa.me")
                .appendPath(to.removePrefix("+")).appendQueryParameter("text", body).build())
                .setPackage("com.whatsapp")
            Channel.sms -> Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$to"))
                .putExtra("sms_body", body)
            Channel.email -> Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(to, "@") +
                "?subject=" + Uri.encode(subject) + "&body=" + Uri.encode(body)))
        }
    }
}

internal fun Context.simCountry(): String = runCatching {
    getSystemService(TelephonyManager::class.java).simCountryIso.orEmpty()
}.getOrDefault("")

internal class DraftReview(
    val agent: String, val draft: MessageDraft, private val current: () -> Boolean,
) {
    private val deadline = SystemClock.elapsedRealtime() + 70_000
    private val result = CompletableDeferred<JSONObject>()

    suspend fun ask(): JSONObject {
        if (!pending.compareAndSet(null, this)) return issue("busy")
        return try {
            withTimeoutOrNull(70_000) { result.await() } ?: issue("expired")
        } finally {
            pending.compareAndSet(this, null)
            result.cancel()
        }
    }

    fun cancel() {
        if (pending.compareAndSet(this, null)) result.complete(issue("cancelled"))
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
