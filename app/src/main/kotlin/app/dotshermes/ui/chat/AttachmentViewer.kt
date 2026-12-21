package app.dotshermes.ui.chat

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile

@Composable
internal fun AttachmentViewer(
    file: File,
    name: String,
    mime: String,
    external: (() -> Unit)? = null,
    captionBar: (@Composable () -> Unit)? = null,
    historyAgent: String? = null,
    receivedFile: MessageContent.File? = null,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime.ifBlank { "application/octet-stream" })) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { requireNotNull(context.contentResolver.openOutputStream(uri)).use { out -> file.inputStream().use { it.copyTo(out) } } }.isSuccess
            }
            if (ok && historyAgent != null) app.dotshermes.device.PhoneHistory.save(context, "file_saved", name, historyAgent)
            Toast.makeText(context, if (ok) "Saved" else "Couldn’t save file", Toast.LENGTH_SHORT).show()
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Ink.Surface).systemBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), color = Ink.Primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = close) { Text("Close") }
            }
            val ext = name.substringAfterLast('.', "").lowercase()
            var failed by remember(file) { mutableStateOf(false) }
            var previewReady by remember(file) { mutableStateOf(false) }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    failed -> Text("Preview unavailable", color = Ink.Secondary)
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
                    else -> {
                        val preview by produceState<String?>(null, file) {
                            value = withContext(Dispatchers.IO) { runCatching { readDocument(file, ext) }.getOrNull() ?: "Preview unavailable" }
                        }
                        SelectionContainer {
                            Text(preview.orEmpty(), Modifier.padding(18.dp).verticalScroll(rememberScrollState()), color = Ink.Primary)
                        }
                    }
                }
            }
            if (captionBar != null) {
                if (previewReady && !failed) captionBar()
            } else Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(formatSize(context, file.length()), Modifier.weight(1f), color = Ink.Secondary)
                TextButton(onClick = { save.launch(name.substringAfterLast('/')) }) { Text("Save") }
                if (external != null) TextButton(onClick = external) { Text("Open with") }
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

internal fun readDocument(file: File, ext: String): String {
    fun excerpt(input: java.io.InputStream): String = input.bufferedReader().use { reader ->
        val chars = CharArray(100001)
        var n = 0
        while (n < chars.size) {
            val len = reader.read(chars, n, chars.size - n)
            if (len < 0) break
            n += len
        }
        String(chars, 0, n).also { require('\u0000' !in it && it.count { ch -> ch == '\uFFFD' } < 10) } +
            if (n == chars.size) "\n… Preview truncated" else ""
    }
    if (ext !in listOf("zip","docx","xlsx","pptx","odt","ods","odp")) return excerpt(file.inputStream())
    return ZipFile(file).use { zip ->
        val entries = zip.entries().asSequence().take(500).toList()
        if (ext == "zip") entries.joinToString("\n") { it.name.take(160) }
        else entries.filter { it.name in listOf("word/document.xml","content.xml","xl/sharedStrings.xml","xl/worksheets/sheet1.xml") ||
            it.name.matches(Regex("ppt/slides/slide[0-9]+[.]xml")) }.take(12).joinToString("\n") {
            excerpt(zip.getInputStream(it)).replace(Regex("</(w:p|a:p|row|text:p)>"), "\n")
                .replace(Regex("<[^>]{1,1024}>"), " ").replace(Regex("[ \\t]+"), " ").trim().take(8000)
        }.ifBlank { "Preview unavailable" }
    }
}
