package app.dotshermes.attach

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import app.dotshermes.AppContainer
import app.dotshermes.places.ReminderEditor
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.chat.AttachmentViewer
import app.dotshermes.ui.chat.fileIcon
import app.dotshermes.ui.chat.rememberChatTick
import app.dotshermes.ui.displayName
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val agents = AppContainer.agents
        setContent {
            val review = viewModel { ShareReview(applicationContext, intent, agents.activeId.value?.let(agents.store::get)) }
            val look = remember { review.owner?.let { agents.appearance(it.id).state.value } ?: DotAppearance() }
            val dark = when (agents.theme.state.value.theme) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            DotsTheme(look.palette, dark) {
                SharePreview(look.displayName, review) { finish() }
            }
            LaunchedEffect(review.finished) {
                if (review.finished) {
                    Toast.makeText(applicationContext, "Queued for ${look.displayName}", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }
}

@Composable
internal fun SharePreview(name: String, review: ShareReview, close: () -> Unit) {
    val tick = rememberChatTick()
    var preview by remember { mutableStateOf<ImportedFile?>(null) }
    ReminderEditor(
        onDismissRequest = { if (!review.sending) close() },
        title = { Text("Share with $name") },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!review.ready && review.error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (review.ready) {
                    review.files.forEach { file ->
                        key(file) { SharedFile(file, enabled = !review.sending) { preview = file } }
                    }
                    val tooLong = review.text.length > SHARE_TEXT_LIMIT
                    OutlinedTextField(
                        value = review.text, onValueChange = { review.text = it },
                        modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 8,
                        enabled = !review.sending, isError = tooLong,
                        label = { Text(when (review.files.size) {
                            0 -> "Message"
                            1 -> "Caption (optional)"
                            else -> "Caption for first file (optional)"
                        }) },
                        supportingText = if (tooLong) ({ Text("${review.text.length} / $SHARE_TEXT_LIMIT") }) else null,
                    )
                }
                review.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !review.sending) { Text("Cancel") } },
        confirmButton = {
            Button(onClick = { tick(); review.send() }, enabled = review.canSend) {
                Text(if (review.sending) "Sending…" else "Send")
            }
        },
    )
    preview?.let { file ->
        AttachmentViewer(file.file, file.name, file.mime) { preview = null }
    }
}

@Composable
private fun SharedFile(file: ImportedFile, enabled: Boolean, open: () -> Unit) {
    val thumbnail by produceState<ImageBitmap?>(null, file) {
        if (file.mime.startsWith("image/")) value = withContext(Dispatchers.IO) {
            runCatching { decodePreview(file.file, 160)?.asImageBitmap() }.getOrNull()
        }
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Preview", onClick = open)
        .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        val icon = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp))
        thumbnail?.let { Image(it, null, icon, contentScale = ContentScale.Crop) }
            ?: Icon(fileIcon(file.mime, file.name), null, icon.padding(10.dp), tint = MaterialTheme.colorScheme.secondary)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(file.name, style = MaterialTheme.typography.labelLarge)
            Text(formatSize(LocalContext.current, file.file.length()), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
