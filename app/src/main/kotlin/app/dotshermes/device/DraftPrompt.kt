package app.dotshermes.device

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PersonSearch
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.dotshermes.R
import app.dotshermes.attach.formatSize
import app.dotshermes.ui.chat.AttachmentViewer
import app.dotshermes.ui.chat.FileTypeIcon
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun DraftPrompt(request: DraftReview, load: suspend (String) -> File? = { null },
                         external: (File, String) -> Unit = { _, _ -> }) {
    val context = LocalContext.current
    val draft = request.draft
    var smsAllowed by remember { mutableStateOf(!draft.sendsSms || context.smsAllowed()) }
    var denied by remember { mutableStateOf(false) }
    val smsPermission = rememberLauncherForActivityResult(RequestPermission()) {
        smsAllowed = it
        denied = !it
    }
    val scope = rememberCoroutineScope()
    val country = remember { context.simCountry() }
    var input by remember { mutableStateOf(draft.recipient) }
    var picking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val address = remember(input) { draft.address(input, country) }
    val contacts = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) {
            picking = false
            if (draft.scheduled) request.inputs(null)
        }
        else scope.launch {
            val chosen = withContext(Dispatchers.IO) { runCatching { draft.readContact(context, uri) }.getOrNull() }
            input = chosen.orEmpty()
            failed = draft.address(chosen.orEmpty(), country) == null
            picking = false
        }
    }
    if (draft.scheduled) {
        LaunchedEffect(address, denied, smsAllowed, failed, picking) {
            when {
                failed -> request.inputs(null, "contact_unavailable")
                denied -> request.inputs(null, "check_sms_access_and_default_sim")
                picking -> Unit
                address == null -> {
                    picking = true
                    try { contacts.launch(draft.picker()) }
                    catch (_: RuntimeException) { request.inputs(null, "contact_unavailable") }
                }
                !smsAllowed -> smsPermission.launch(android.Manifest.permission.SEND_SMS)
                else -> request.inputs(address)
            }
        }
        return
    }
    val file = draft.file
    val drive = draft.channel == Channel.drive
    var loading by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf<File?>(null) }
    if (file != null) opened?.let {
        AttachmentViewer(it, file.name, file.mime, { external(it, file.mime) }) { opened = null }
    }
    AlertDialog(
        onDismissRequest = request::cancel,
        title = { Text(if (drive) "Share from Google Drive" else stringResource(R.string.draft_review, draft.channel.label)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (address != null) {
                    Text(stringResource(R.string.draft_to, if (address == "anyone") "anyone with the link" else address), style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.secondary)
                } else {
                    OutlinedButton(enabled = !picking, onClick = {
                        picking = true
                        try { contacts.launch(draft.picker()) }
                        catch (_: RuntimeException) { failed = true; picking = false }
                    }) {
                        Icon(Icons.Outlined.PersonSearch, null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.draft_contact))
                    }
                    if (failed || input.isNotBlank()) Text(stringResource(R.string.draft_picker_failed),
                        color = MaterialTheme.colorScheme.error)
                }
                if (draft.subject.isNotEmpty()) Text(draft.subject, style = MaterialTheme.typography.titleMedium)
                if (file != null) {
                    OutlinedCard(onClick = {
                        if (!loading) scope.launch {
                            loading = true
                            opened = runCatching { load(file.id) }.getOrNull()
                            unavailable = opened == null
                            loading = false
                        }
                    }, enabled = !drive, modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.outlinedCardColors(
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            disabledContentColor = MaterialTheme.colorScheme.onSurface)) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            FileTypeIcon(file.name, file.mime)
                            Column(Modifier.weight(1f)) {
                                Text(file.name, style = MaterialTheme.typography.bodyLarge)
                                Text(when {
                                    drive -> when (file.role) {
                                        "writer" -> "Can edit"
                                        "commenter" -> "Can comment"
                                        else -> "Can view"
                                    }
                                    loading -> "Opening…"
                                    else -> formatSize(context, file.size) + " · Tap to check"
                                }, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (unavailable) Text("Couldn’t open this file. Cancel if you’re unsure.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (draft.body.isNotEmpty()) Text(draft.body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                val hint = when {
                    draft.delivery == "draft" -> stringResource(R.string.draft_send_hint)
                    denied -> "SMS access is unavailable. You can still ask for a draft."
                    !smsAllowed -> "Allow SMS access first. You’ll still approve each message separately."
                    drive -> "This shares just this file now."
                    file != null -> "This sends just this file now."
                    else -> "This sends just this message now."
                }
                Text(hint, style = MaterialTheme.typography.bodySmall)
            }
        },
        dismissButton = { TextButton(onClick = request::cancel) { Text(stringResource(android.R.string.cancel)) } },
        confirmButton = {
            Button(enabled = address != null && !picking && !denied, onClick = {
                address?.let {
                    when {
                        draft.delivery == "draft" -> request.openOnce(it) { intent: Intent -> context.startActivity(intent) }
                        !smsAllowed -> smsPermission.launch(android.Manifest.permission.SEND_SMS)
                        else -> request.approveOnce(it, null)
                    }
                }
            }) { Text(when {
                draft.delivery == "draft" -> stringResource(R.string.draft_open)
                !smsAllowed -> "Allow SMS"
                drive -> "Share now"
                else -> "Send now"
            }) }
        },
    )
}
