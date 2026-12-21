package app.dotshermes.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.dotshermes.R
import app.dotshermes.data.model.MessageContent
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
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
internal fun HtmlAttachment(messageId: String, attachment: MessageContent.File, controls: AttachmentControls) {
    if (!attachment.isHtmlAttachment()) return
    key(messageId, attachment) {
        var loading by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        var source by remember { mutableStateOf<String?>(null) }
        if (loading) LaunchedEffect(Unit) {
            source = try {
                val file = controls.load(messageId)
                withContext(Dispatchers.IO) { file?.let { readHtmlAttachment(it, attachment.size) } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            failed = source == null
            loading = false
        }
        Box(Modifier.padding(horizontal = 6.dp)) {
            val code = source
            when {
                loading -> CircularProgressIndicator(Modifier.padding(8.dp), strokeWidth = 2.dp)
                code != null -> HtmlPreview(MdBlock.Code("html", code),
                    MdColors(Ink.Primary, LocalDotPalette.current.deep, Ink.Fill), HtmlPreviewMode.Render)
                failed -> Text(stringResource(R.string.html_unavailable), modifier = Modifier.padding(8.dp),
                    color = Ink.Secondary, style = MaterialTheme.typography.labelMedium)
                else -> RenderHtmlButton { loading = true }
            }
        }
    }
}
