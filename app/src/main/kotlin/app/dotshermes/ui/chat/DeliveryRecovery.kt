package app.dotshermes.ui.chat

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dotshermes.AppContainer
import app.dotshermes.R
import app.dotshermes.attach.ImportedFile
import app.dotshermes.attach.importAlbum
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.SendFailure
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.ui.theme.readableAccent
import kotlinx.coroutines.launch

/** Keep recovery attached to its original bubble and independent of the current draft. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeliveryRecovery(message: ChatMessage, agent: String, chat: String) {
    val reason = message.failure ?: return
    val file = message.content is MessageContent.File
    val prompt = when (reason) {
        SendFailure.Unconfirmed -> R.string.delivery_unconfirmed
        SendFailure.TooLarge -> if (file) R.string.chat_file_too_big else R.string.delivery_voice_large
        SendFailure.Unavailable -> when {
            message.album -> R.string.delivery_album_missing
            file -> R.string.delivery_file_missing
            else -> R.string.delivery_voice_missing
        }
        SendFailure.Rejected -> when {
            message.album -> R.string.delivery_rejected_album
            file -> R.string.delivery_rejected_file
            else -> R.string.delivery_rejected
        }
    }
    val repo = AppContainer.agents.repo(agent)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val accent = LocalDotPalette.current.deep.readableAccent(Ink.dark)
    var importing by remember(message.id) { mutableStateOf(false) }
    fun toast(id: Int) = Toast.makeText(context, id, Toast.LENGTH_LONG).show()
    Column(Modifier.widthIn(max = 296.dp).padding(top = 6.dp), horizontalAlignment = Alignment.End) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            Icon(Icons.Rounded.ErrorOutline, null, tint = Ink.Danger, modifier = Modifier.size(18.dp))
            Text(stringResource(prompt), color = Ink.Primary, style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { repo.cancelDelivery(chat, message.id) }, enabled = !importing) {
                Text(stringResource(R.string.action_cancel), color = Ink.Primary)
            }
            if (file && reason != SendFailure.Unconfirmed) {
                if (message.album) {
                    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
                        if (uris.isNotEmpty()) scope.launch {
                            if (uris.size !in 2..10) return@launch toast(R.string.delivery_choose_range)
                            importing = true
                            val files = importAlbum(context, uris)
                            if (files == null) toast(R.string.delivery_album_missing)
                            else repo.retryDelivery(chat, message.id, files.map { ImportedFile(it, it.name, "image/jpeg") })
                            importing = false
                        }
                    }
                    TextButton(onClick = {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }, enabled = !importing) { Text(stringResource(R.string.delivery_choose_photos), color = accent) }
                } else {
                    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        if (uri != null) scope.launch {
                            importing = true
                            var error = R.string.delivery_file_missing
                            val copy = runCatching {
                                AppContainer.attachments.import(uri) { error = R.string.chat_file_too_big }
                            }.getOrNull()
                            if (copy == null) toast(error)
                            else repo.retryDelivery(chat, message.id, listOf(copy))
                            importing = false
                        }
                    }
                    TextButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !importing) {
                        Text(stringResource(R.string.delivery_choose), color = accent)
                    }
                }
            }
            if (reason == SendFailure.Rejected || reason == SendFailure.Unconfirmed) {
                TextButton(onClick = { repo.retryDelivery(chat, message.id) }, enabled = !importing) {
                    Text(stringResource(R.string.update_action_retry), color = accent)
                }
            }
        }
    }
}
