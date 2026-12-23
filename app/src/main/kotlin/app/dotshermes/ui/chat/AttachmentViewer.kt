package app.dotshermes.ui.chat

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.dotshermes.attach.decodePreview
import app.dotshermes.attach.formatSize
import app.dotshermes.data.model.MessageContent
import app.dotshermes.ui.theme.Ink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun AttachmentViewer(
    file: File,
    name: String,
    mime: String,
    external: (() -> Unit)? = null,
    captionBar: (@Composable () -> Unit)? = null,
    receivedFile: MessageContent.File? = null,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val previewName = documentName(name, mime)
    val ext = previewName.substringAfterLast('.', "").lowercase()
    var entry by remember(file) { mutableStateOf("") }
    fun back() {
        if (entry.isEmpty()) close()
        else entry = entry.trimEnd('/').let { it.take(it.lastIndexOf('/') + 1) }
    }
    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Ink.Surface).systemBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (entry.isNotEmpty()) IconButton(onClick = ::back) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Up one level", tint = Ink.Primary)
                }
                if (entry.endsWith('/')) FileFolderIcon("Folder")
                else if (entry.isEmpty()) FileTypeIcon(name, mime)
                else FileTypeIcon(entry.substringAfterLast('/'))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    val item = entry.trimEnd('/').substringAfterLast('/')
                    Text(item.ifEmpty { name }, color = Ink.Primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (captionBar == null) {
                        val details = if (entry.isNotEmpty()) name + "/" + entry.trimEnd('/').dropLast(item.length)
                        else listOfNotNull(
                            formatSize(context, file.length()),
                            "Text preview".takeIf { ext in officeExtensions },
                        ).joinToString(" · ")
                        Text(details, color = Ink.Secondary, style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                TextButton(onClick = close) { Text("Close") }
            }
            var failed by remember(file) { mutableStateOf(false) }
            var previewReady by remember(file) { mutableStateOf(false) }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    failed -> CannotPreview(name, mime, external != null)
                    receivedFile?.isHtmlAttachment() == true -> HtmlAttachment(receivedFile, inViewer = true) { file }
                    mime.startsWith("video/") || mime.startsWith("audio/") || ext in listOf("mp4","m4v","mov","webm","mp3","m4a","wav","ogg") -> {
                        var player by remember { mutableStateOf<VideoView?>(null) }
                        LifecycleResumeEffect(Unit) { onPauseOrDispose { player?.pause() } }
                        AndroidView(factory = { c ->
                            VideoView(c).apply {
                                player = this
                                setMediaController(MediaController(c).also { it.setAnchorView(this) })
                                setOnErrorListener { _, _, _ -> failed = true; true }
                                setVideoPath(file.absolutePath)
                                setOnPreparedListener { start() }
                            }
                        }, modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp), onRelease = { it.stopPlayback() })
                    }
                    mime.startsWith("image/") || ext in listOf("jpg","jpeg","png","heic","webp","gif","bmp","avif","pdf") || mime == "application/pdf" -> {
                        var page by remember { mutableIntStateOf(0) }
                        var count by remember { mutableIntStateOf(1) }
                        val pdf = ext == "pdf" || mime == "application/pdf"
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            key(page) {
                                val bitmap by produceState<Bitmap?>(null, file, page) {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching { if (pdf) renderPage(file, page) else requireNotNull(decodePreview(file, 1500)) to 1 }.getOrNull()
                                    }
                                    if (result == null) failed = true else {
                                        count = result.second
                                        value = result.first
                                        previewReady = true
                                    }
                                }
                                var scale by remember { mutableFloatStateOf(1f) }
                                var offset by remember { mutableStateOf(Offset.Zero) }
                                Box(Modifier.weight(1f).fillMaxWidth().graphicsLayer { clip = true }.pointerInput(Unit) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        scale = (scale * zoom).coerceIn(1f, 6f)
                                        val dx = size.width * (scale - 1) / 2
                                        val dy = size.height * (scale - 1) / 2
                                        offset = Offset((offset.x+pan.x).coerceIn(-dx,dx), (offset.y+pan.y).coerceIn(-dy,dy))
                                    }
                                }, contentAlignment = Alignment.Center) {
                                    bitmap?.let { Image(it.asImageBitmap(), name, Modifier.fillMaxSize().graphicsLayer {
                                        scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                                    }) } ?: CircularProgressIndicator()
                                }
                            }
                            if (count > 1) Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(enabled = page > 0, onClick = { page-- }) { Text("Previous") }
                                Text("${page+1} / $count", color = Ink.Primary)
                                TextButton(enabled = page+1 < count, onClick = { page++ }) { Text("Next") }
                            }
                        }
                    }
                    else -> key(file, entry) {
                        if (ext == "zip" && (entry.isEmpty() || entry.endsWith('/'))) {
                            ArchiveFolder(file, entry, external != null) { entry = it }
                        } else {
                            val selected = entry
                            val title = selected.substringAfterLast('/').ifEmpty { previewName }
                            val preview by produceState<Result<String>?>(null) {
                                value = withContext(Dispatchers.IO) {
                                    runCatching {
                                        if (selected.isEmpty()) readDocument(file, ext)
                                        else readArchiveText(file, selected)
                                    }
                                }
                            }
                            val text = preview?.getOrNull()
                            when {
                                preview == null -> CircularProgressIndicator()
                                text == null -> CannotPreview(title, if (entry.isEmpty()) mime else "", external != null)
                                text.isBlank() -> Text("No text to display", color = Ink.Secondary)
                                else -> ReadOnlyDocument(title, text, Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
            if (captionBar != null) {
                if (previewReady && !failed) captionBar()
            } else if (external != null) {
                TextButton(onClick = external, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text(if (entry.isEmpty()) "Open with" else "Open archive with")
                }
            }
        }
    }
}

private fun renderPage(file: File, index: Int): Pair<Bitmap, Int> =
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
        PdfRenderer(descriptor).use { pdf ->
            pdf.openPage(index).use { page ->
                val scale = 2048f / maxOf(page.width, page.height)
                val bmp = Bitmap.createBitmap((page.width*scale).toInt(), (page.height*scale).toInt(), Bitmap.Config.ARGB_8888)
                bmp.eraseColor(android.graphics.Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp to pdf.pageCount
            }
        }
    }

@Composable
private fun ArchiveFolder(file: File, folder: String, external: Boolean, select: (String) -> Unit) {
    val index by produceState<Result<ArchiveIndex>?>(null, file) {
        value = withContext(Dispatchers.IO) { runCatching { archiveIndex(file) } }
    }
    val archive = index?.getOrNull()
    if (archive == null) {
        if (index == null) CircularProgressIndicator()
        else CannotPreview(file.name, "application/zip", external)
        return
    }
    val children = remember(archive, folder) { archive.children(folder) }
    LazyColumn(Modifier.fillMaxSize()) {
        if (archive.incomplete) item {
            Text("Some entries were skipped. Preview shows up to 500 items.", Modifier.padding(16.dp),
                color = Ink.Secondary, style = MaterialTheme.typography.bodyMedium)
        }
        if (children.isEmpty()) item {
            Text("This folder has no visible files", Modifier.padding(16.dp), color = Ink.Secondary)
        }
        items(children, key = { it }) { path ->
            val directory = path.endsWith('/')
            val name = path.removePrefix(folder).trimEnd('/')
            FileEntryRow(name, directory) { select(path) }
        }
    }
}

@Composable
internal fun FileEntryRow(name: String, directory: Boolean, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onOpen)
        .heightIn(min = 52.dp).padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        if (directory) FileFolderIcon("Folder")
        else FileTypeIcon(name, modifier = Modifier.size(24.dp), description = "File")
        Text(name, Modifier.weight(1f), color = Ink.Primary, maxLines = 2,
            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
        if (directory) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Ink.Secondary)
    }
}

@Composable
private fun CannotPreview(name: String, mime: String, external: Boolean) {
    Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FileTypeIcon(name, mime, Modifier.size(40.dp))
        Text("Preview unavailable", color = Ink.Primary, style = MaterialTheme.typography.titleMedium)
        if (external) Text("Try opening this file in another app.", color = Ink.Secondary)
    }
}
