package app.dotshermes.attach

import android.content.Intent
import android.net.Uri

internal const val SHARE_TEXT_LIMIT = 16_000
private const val MAX_ITEMS = 10

internal data class IncomingShare(val text: String, val streams: List<Uri>)

// Read only Sharesheet fields. Never coerce ClipData (which can resolve URIs or nested intents)
// or forward the sender's extras, component, destination, flags or review identifiers.
@Suppress("DEPRECATION")
internal fun incomingShare(intent: Intent, packageName: String): IncomingShare? = try {
    val multiple = intent.action == Intent.ACTION_SEND_MULTIPLE
    require(multiple || intent.action == Intent.ACTION_SEND)
    val streams = linkedSetOf<Uri>()
    val text = mutableListOf<String>()
    fun addText(value: CharSequence?) {
        if (!value.isNullOrBlank()) text += value.toString()
    }
    fun addStream(value: Any?) {
        require(value is Uri && value.scheme == "content" && !value.authority.isNullOrBlank())
        require(value.authority!!.substringAfterLast('@') != "$packageName.files")
        streams += value
    }
    val extras = intent.extras
    when (val value = extras?.get(Intent.EXTRA_TEXT)) {
        null -> Unit
        is CharSequence -> addText(value)
        is List<*> -> {
            require(multiple && value.size <= MAX_ITEMS)
            value.forEach { addText(it as CharSequence?) }
        }
        else -> error("Invalid shared text")
    }
    if (intent.hasExtra(Intent.EXTRA_STREAM)) {
        val value = extras?.get(Intent.EXTRA_STREAM)
        if (multiple) {
            require(value is List<*> && value.size in 1..MAX_ITEMS)
            value.forEach(::addStream)
        } else addStream(value)
    }
    // Android mirrors extras into ClipData. Browsers can also place a link thumbnail there.
    val clip = intent.clipData
    if (clip != null) {
        require(clip.itemCount <= MAX_ITEMS)
        val needText = text.isEmpty()
        val needStreams = streams.isEmpty() && (needText || intent.type?.startsWith("text/") != true)
        for (index in 0 until clip.itemCount) {
            val item = clip.getItemAt(index)
            require(item.intent == null)
            if (needText) addText(item.text)
            val uri = item.uri ?: continue
            if (uri.scheme in listOf("https", "http") && !uri.host.isNullOrBlank()) {
                if (needText && item.text.isNullOrBlank()) addText(uri.toString())
            } else if (needStreams) addStream(uri)
        }
    }
    val body = text.joinToString("\n")
    require(body.length <= SHARE_TEXT_LIMIT && '\u0000' !in body)
    require(streams.size <= MAX_ITEMS && (body.isNotBlank() || streams.isNotEmpty()))
    IncomingShare(body, streams.toList())
} catch (_: RuntimeException) {
    // Untrusted parcels can fail while reading even a single extra.
    null
}
