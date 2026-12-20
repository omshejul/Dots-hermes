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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.dotshermes.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DraftPrompt(request: DraftReview) {
    val context = LocalContext.current
    val draft = request.draft
    val scope = rememberCoroutineScope()
    val country = remember { context.simCountry() }
    var input by remember { mutableStateOf(draft.recipient) }
    var picking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val address = remember(input) { draft.address(input, country) }
    val contacts = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) picking = false
        else scope.launch {
            val chosen = withContext(Dispatchers.IO) { runCatching { draft.readContact(context, uri) }.getOrNull() }
            input = chosen.orEmpty()
            failed = chosen.isNullOrBlank()
            picking = false
        }
    }
    AlertDialog(
        onDismissRequest = request::cancel,
        title = { Text(stringResource(R.string.draft_review, draft.channel.label)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (address != null) {
                    Text(stringResource(R.string.draft_to, address), style = MaterialTheme.typography.titleSmall,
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
                Text(draft.body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(R.string.draft_send_hint), style = MaterialTheme.typography.bodySmall)
            }
        },
        dismissButton = { TextButton(onClick = request::cancel) { Text(stringResource(android.R.string.cancel)) } },
        confirmButton = {
            Button(enabled = address != null && !picking, onClick = {
                address?.let { request.openOnce(it) { intent: Intent -> context.startActivity(intent) } }
            }) { Text(stringResource(R.string.draft_open)) }
        },
    )
}
