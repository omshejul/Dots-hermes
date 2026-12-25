package app.dotshermes.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.dotshermes.device.SupportEntry
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.readableAccent
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SupportOutboxSheet(
    entries: List<SupportEntry>,
    onDismiss: () -> Unit,
    discard: suspend (String) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<SupportEntry?>(null) }
    var removing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val muted = if (Ink.dark) Ink.Secondary else Color(0xFF606069)
    val accent = MaterialTheme.colorScheme.primary.readableAccent(Ink.dark)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Ink.Grouped,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Ink.Tertiary) },
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Support outbox", Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.headlineSmall, color = Ink.Primary)
            IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, "Close", tint = Ink.Primary) }
        }
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 22.dp, end = 22.dp,
            top = 12.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (entries.isEmpty()) item {
                Text("No reports or requests waiting to send.", color = muted, style = MaterialTheme.typography.bodyLarge)
            }
            items(entries, key = { it.id }) { entry ->
                val queued = entry.failure == null
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (queued) "Queued" else "Couldn’t send", Modifier.semantics { heading() },
                        color = if (queued) accent else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleMedium)
                    val hasText = !entry.preview.isNullOrBlank() || entry.comment.isNotBlank()
                    Text(when (entry.failure) {
                        null -> "Menaka will try again automatically."
                        "missing_message" -> "The original message is unavailable. Report another message in your private chat."
                        "unpaired" -> "This phone couldn’t be verified. Reconnect to Menaka before trying again."
                        else -> "Review the details and send a new report or request."
                    } + when {
                        !hasText -> " Only a message reference is saved."
                        !queued -> " Press and hold the text below to copy it."
                        else -> ""
                    }, style = MaterialTheme.typography.bodyMedium, color = muted)
                    entry.preview?.takeIf { it.isNotBlank() }?.let { preview ->
                        Text("Message preview", style = MaterialTheme.typography.labelMedium, color = muted)
                        SelectionContainer { Text(preview, style = MaterialTheme.typography.bodyMedium, color = Ink.Primary) }
                    }
                    if (entry.comment.isNotBlank()) {
                        if (!entry.preview.isNullOrBlank()) Text("Your comment", style = MaterialTheme.typography.labelMedium, color = muted)
                        SelectionContainer { Text(entry.comment, style = MaterialTheme.typography.bodyLarge, color = Ink.Primary) }
                    }
                    TextButton(onClick = { selected = entry; busy = false }, modifier = Modifier.align(Alignment.End)) {
                        Text(if (queued) "Stop retries" else "Remove", color = accent)
                    }
                    HorizontalDivider(color = Ink.Separator)
                }
            }
        }
    }
    // Never confirm a different action if the queue changes while the dialog is open.
    val target = entries.firstOrNull { it.id == selected?.id && it.failure == selected?.failure }
    if (target != null) {
        val queued = target.failure == null
        AlertDialog(
            onDismissRequest = { if (!removing) selected = null },
            title = { Text(if (queued) "Stop retries?" else "Remove from outbox?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (queued) "This removes the item from your outbox and stops future attempts. It can’t undo a delivery."
                        else "This deletes the saved copy from this phone.")
                    if (busy) Text("The outbox is busy. Try again in a moment.",
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }, enabled = !removing,
                    colors = ButtonDefaults.textButtonColors(contentColor = Ink.Primary)) { Text("Cancel") }
            },
            confirmButton = {
                TextButton(enabled = !removing, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        if (removing) return@TextButton
                        removing = true
                        busy = false
                        scope.launch {
                            try {
                                if (discard(target.id)) selected = null else busy = true
                            } finally {
                                removing = false
                            }
                        }
                    }) {
                    Text(if (removing) "Removing…" else if (queued) "Stop retries" else "Remove")
                }
            },
        )
    }
}
