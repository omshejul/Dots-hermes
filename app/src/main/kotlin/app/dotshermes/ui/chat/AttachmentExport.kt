package app.dotshermes.ui.chat

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import app.dotshermes.attach.safeAttachmentName
import app.dotshermes.attach.attachmentMime
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.device.PhoneHistory
import kotlinx.coroutines.*
import java.io.File

internal enum class ExportAction { Save, Share }
internal typealias ExportAttachment = (ChatMessage, ExportAction) -> Unit

internal val ChatMessage.attachmentInfo: Pair<String, String>?
    get() = when (val body = content) {
        is MessageContent.File -> body.name to body.mime
        is MessageContent.Voice -> body.name to body.mime
        else -> null
    }

@Composable
internal fun rememberChatExport(controls: AttachmentControls?): ExportAttachment? {
    val export = rememberAttachmentExport(controls?.historyAgent)
    if (controls == null) return null
    return { message, action ->
        message.attachmentInfo?.let { (name, mime) ->
            export(action, name, mime) { controls.load(message.id) }
        }
    }
}

@Composable
internal fun AttachmentButtons(onClick: (ExportAction) -> Unit) {
    TextButton(onClick = { onClick(ExportAction.Save) }) { Text("Save") }
    TextButton(onClick = { onClick(ExportAction.Share) }) { Text("Share") }
}

// Keep the picker outside lazy rows and transient menus so it retains the exact selected file.
@Composable
internal fun rememberAttachmentExport(historyAgent: String?):
    (ExportAction, String, String, suspend () -> File?) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by rememberSaveable { mutableStateOf<File?>(null) }
    var pendingName by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf<Job?>(null) }

    fun notice(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val source = pending
        val name = pendingName
        pending = null
        pendingName = ""
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && source != null) scope.launch(Dispatchers.Main.immediate) {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    require(uri != null && uri.scheme == "content" && uri.authority != "${context.packageName}.files")
                    source.inputStream().use { input ->
                        requireNotNull(context.contentResolver.openOutputStream(uri)).use { output -> input.copyTo(output) }
                    }
                }.isSuccess
            }
            if (ok && historyAgent != null) PhoneHistory.save(context, "file_saved", name, historyAgent)
            notice(if (ok) "Saved" else "Couldn’t save file")
        }
    }
    loading?.let { job ->
        var show by remember(job) { mutableStateOf(false) }
        LaunchedEffect(job) { delay(350); show = true }
        if (show) AlertDialog(onDismissRequest = { job.cancel() },
            text = { Text("Loading attachment…") },
            confirmButton = { TextButton({ job.cancel() }) { Text("Cancel") } })
    }

    return { action, original, type, load ->
        if (loading == null && pending == null) {
            val job = scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
                try {
                    val file = load()
                    ensureActive()
                    if (file == null || !file.isFile) {
                        notice("Couldn’t load this file")
                        return@launch
                    }
                    val name = safeAttachmentName(original, "Attachment")
                    val mime = attachmentMime(type).takeUnless { it == "application/octet-stream" }
                        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                        ?: "application/octet-stream"
                    when (action) {
                        ExportAction.Save -> {
                            pending = file
                            pendingName = name
                            picker.launch(ActivityResultContracts.CreateDocument(mime).createIntent(context, name))
                        }
                        ExportAction.Share -> {
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, name)
                            val send = Intent(Intent.ACTION_SEND).setType(mime)
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            send.clipData = ClipData.newRawUri(name, uri)
                            context.startActivity(Intent.createChooser(send, null))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    pending = null
                    pendingName = ""
                    notice(if (action == ExportAction.Save) "Couldn’t save file" else "Couldn’t share file")
                } finally {
                    loading = null
                }
            }
            loading = job
            job.start()
        }
    }
}
