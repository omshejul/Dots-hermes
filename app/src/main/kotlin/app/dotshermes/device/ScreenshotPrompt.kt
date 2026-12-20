package app.dotshermes.device

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.dotshermes.attach.decodePreview
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File

// Re-encode only the pixels the user approved. Don't forward EXIF, URI or original filename.
internal fun screenshotJpeg(image: Bitmap): String? {
    for (quality in listOf(88, 68, 45)) {
        val bytes = ByteArrayOutputStream()
        if (image.compress(Bitmap.CompressFormat.JPEG, quality, bytes) && bytes.size() <= 1_000_000)
            return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }
    return null
}

private fun preview(context: Context, uri: Uri): Bitmap? {
    if (uri.scheme != "content") return null
    val temp = File.createTempFile("preview", ".image", context.cacheDir)
    try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            temp.outputStream().use { out ->
                val buf = ByteArray(32768)
                var total = 0
                while (true) {
                    val count = input.read(buf)
                    if (count < 0) break
                    total += count
                    if (total > 20 * 1024 * 1024) return null
                    out.write(buf, 0, count)
                }
            }
        }
        return decodePreview(temp, 960)
    } finally {
        temp.delete()
    }
}

@Composable
internal fun ScreenshotPrompt(request: ScreenRequest) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val cancel: () -> Unit = { request.answer.complete(null) }
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri == null) cancel() else scope.launch {
            busy = true
            image = withContext(Dispatchers.IO) { runCatching { preview(context, uri) }.getOrNull() }
            failed = image == null
            busy = false
        }
    }
    AlertDialog(onDismissRequest = cancel, title = { Text("Share a screenshot?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Menaka will receive only the image you choose. Check for passwords or private details before sharing.")
                image?.let { Image(it.asImageBitmap(), "Screenshot preview", Modifier.fillMaxWidth().heightIn(max = 270.dp)) }
                if (failed) Text("Try a smaller screenshot.")
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                val selected = image
                if (selected == null) {
                    try { picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
                    catch (_: android.content.ActivityNotFoundException) { cancel() }
                } else scope.launch {
                    busy = true
                    val jpeg = withContext(Dispatchers.Default) { screenshotJpeg(selected) }
                    if (jpeg == null) { image = null; failed = true } else request.answer.complete(jpeg)
                    busy = false
                }
            }) { Text(if (image == null) "Choose image" else "Share once") }
        })
}
