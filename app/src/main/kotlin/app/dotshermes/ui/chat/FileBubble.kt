package app.dotshermes.ui.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.attach.decodePreview
import app.dotshermes.attach.formatSize
import app.dotshermes.data.model.MessageContent
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.compose.ui.platform.LocalContext

/** Accès aux fichiers des bulles : récupération (locale ou gateway) et ouverture dans l'app adaptée. */
class AttachmentControls(
    val load: suspend (messageId: String) -> File?,
    val open: (File, mime: String) -> Unit,
    val historyAgent: String? = null,
) {
    // A ticket can expire or a download can fail while the viewer is opening.
    internal suspend fun loadPreview(id: String): File? = try {
        load(id)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}

/**
 * Pièce jointe. Une image s'affiche en aperçu (téléchargée d'office si elle vient d'ailleurs) ;
 * les autres fichiers prennent la forme d'une carte nom + taille. Un tap ouvre le fichier.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun FileBubble(
    messageId: String,
    attachment: MessageContent.File,
    fromUser: Boolean,
    controls: AttachmentControls,
    footer: (@Composable () -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    excerpt: (@Composable () -> Unit)? = null,
    avoidJump: Boolean = false,
    displayCaption: String = attachment.caption,
    linkCards: @Composable () -> Unit = {},
) {
    val palette = LocalDotPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember(messageId) { mutableStateOf(false) }
    var preview by remember(messageId, attachment.localPath) { mutableStateOf<ImageBitmap?>(null) }
    var unavailable by remember(messageId, attachment.localPath) { mutableStateOf(false) }

    // Once a private ticket expires, opening the original again requires a tap.
    val current = (attachment.ticketUntil ?: Long.MAX_VALUE) > System.currentTimeMillis()
    val showImage = attachment.isImage && current
    val html = !fromUser && attachment.isHtmlAttachment()
    // Unknown-size files and expired tickets still require opening the file first.
    val inlineHtml = html && current && attachment.size > 0
    val fullScreen = remember(messageId, attachment) { mutableStateOf(false) }
    var canExpand by remember(messageId, attachment) { mutableStateOf(false) }
    if (showImage) {
        LaunchedEffect(messageId, attachment.localPath) {
            val file = controls.loadPreview(messageId)
            preview = file?.let { withContext(Dispatchers.IO) { decodePreview(it)?.asImageBitmap() } }
            unavailable = preview == null
        }
    }

    var opened by remember(messageId) { mutableStateOf<File?>(null) }
    opened?.let { file ->
        AttachmentViewer(file, attachment.name, attachment.mime, { controls.open(file, attachment.mime) },
            receivedFile = attachment.takeUnless { fromUser }) { opened = null }
    }

    fun open() {
        if (loading) return
        scope.launch {
            loading = true
            opened = controls.loadPreview(messageId)
            if (opened == null) android.widget.Toast.makeText(context, "Couldn’t load this file", android.widget.Toast.LENGTH_SHORT).show()
            loading = false
        }
    }

    val container = if (fromUser) palette.base else if (inlineHtml) Ink.AgentBubble else Ink.Fill
    val ink = if (fromUser) palette.onBase else Ink.Primary
    Column(
        Modifier.widthIn(max = if (attachment.isImage) 240.dp else if (inlineHtml) 720.dp else 280.dp)
            .bubbleSurface(RoundedCornerShape(20.dp), container, fromUser).combinedClickable(onLongClick = onLongClick, onClick = ::open)
    ) {
        if (showImage && !unavailable) {
            val image = preview
            Box(Modifier.background(Ink.Fill), contentAlignment = Alignment.Center) {
                if (image != null) {
                    Image(image, attachment.name, Modifier.width(240.dp).aspectRatio(image.width / image.height.toFloat()), contentScale = ContentScale.Crop)
                } else {
                    Box(Modifier.size(200.dp, 150.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(22.dp), color = palette.base, strokeWidth = 2.dp)
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.padding(start = 10.dp, end = 16.dp, top = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(if (fromUser) ink.copy(alpha = 0.18f) else palette.light),
                    contentAlignment = Alignment.Center,
                ) {
                    if (loading) {
                        CircularProgressIndicator(Modifier.size(18.dp), color = if (fromUser) ink else palette.base, strokeWidth = 2.dp)
                    } else {
                        Icon(fileIcon(attachment.mime, attachment.name), null, tint = if (fromUser) ink else palette.deep, modifier = Modifier.size(22.dp))
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(attachment.name, style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (!html || attachment.size > 0) Text(
                        listOfNotNull(typeLabel(attachment.mime, attachment.name).takeUnless { html },
                            attachment.size.takeIf { it > 0 }?.let { formatSize(context, it) }).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = ink.copy(alpha = 0.7f),
                    )
                }
            }
            if (inlineHtml) key(messageId) {
                CompositionLocalProvider(
                    LocalCardMenu provides CardMenu(onLongClick ?: ::open, fullScreen) { canExpand = it != null },
                ) {
                    HtmlAttachment(attachment) { controls.loadPreview(messageId) }
                }
            }
        }
        if (excerpt != null) Box(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) { excerpt() }
        if (!attachment.isImage || attachment.caption.isNotBlank() || footer != null) {
            val inset = Modifier.padding(horizontal = 14.dp)
            Column(inset) {
                linkCards()
                if (displayCaption.isNotBlank()) {
                    val caption = remember(displayCaption, fromUser, ink, palette.deep) {
                        linkedText(displayCaption, if (fromUser) ink else palette.deep)
                    }
                    LinkText(caption, style = MaterialTheme.typography.bodyMedium, color = ink,
                        modifier = Modifier.padding(top = 6.dp))
                }
            }
            val bottom = inset.padding(bottom = 7.dp)
            if (inlineHtml && canExpand) Box(bottom) { HtmlFooter(footer, avoidJump) { fullScreen.value = true } }
            else if (footer != null) BubbleFooter(footer, bottom)
            else Spacer(Modifier.height(7.dp))
        }
    }
}

internal fun fileIcon(mime: String, name: String): ImageVector = when {
    mime == "application/pdf" || name.endsWith(".pdf", true) -> Icons.Rounded.PictureAsPdf
    mime.startsWith("image/") -> Icons.Rounded.Image
    mime.startsWith("video/") -> Icons.Rounded.Movie
    mime.startsWith("audio/") -> Icons.Rounded.MusicNote
    mime.startsWith("text/") || name.substringAfterLast('.', "").lowercase() in
        officeExtensions + listOf("md", "markdown", "txt", "csv", "tsv", "json") -> Icons.Rounded.Description
    else -> Icons.Rounded.InsertDriveFile
}

private fun typeLabel(mime: String, name: String): String =
    name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 5 }?.uppercase()
        ?: mime.substringAfter('/').uppercase().take(8)
