package app.dotshermes.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.dotshermes.data.model.MessageContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.File

internal fun MessageContent.File.isHtmlAttachment(): Boolean {
    if (size !in 0L..MAX_HTML_BYTES.toLong()) return false
    val type = mime.substringBefore(';').trim().lowercase()
    return type == "text/html" || (type in listOf("", "text/plain", "application/octet-stream") &&
        name.substringAfterLast('.', "").lowercase() in listOf("htm", "html"))
}

// Never run a truncated excerpt or a file decoded with replacement characters.
internal fun readHtmlAttachment(file: File, expectedSize: Long): String? {
    val size = file.length()
    if (size !in 1L..MAX_HTML_BYTES.toLong() || expectedSize != 0L && expectedSize != size) return null
    val bytes = ByteArray(size.toInt())
    DataInputStream(file.inputStream()).use {
        it.readFully(bytes)
        if (it.read() != -1) return null
    }
    return bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        .takeUnless { it.isBlank() || '\u0000' in it }
}

@Composable
internal fun HtmlAttachment(attachment: MessageContent.File, inViewer: Boolean = false, load: suspend () -> File?) {
    // Null while loading. Empty or malformed files use the same unavailable state as inline cards.
    val source by produceState<String?>(null, attachment) {
        value = try {
            val file = load()
            withContext(Dispatchers.IO) { file?.let { readHtmlAttachment(it, attachment.size) }.orEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
    }
    Box(if (inViewer) Modifier else Modifier.padding(horizontal = 14.dp)) {
        source?.let { HtmlPreview(it, inViewer) }
            ?: CircularProgressIndicator(Modifier.padding(8.dp), strokeWidth = 2.dp)
    }
}
