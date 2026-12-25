package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import app.dotshermes.places.ReminderEditor
import app.dotshermes.ui.theme.Ink
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun ChatMessage.canFollowUp() = sender == Sender.Agent && !historicalRoom && speaker == null && isFinal &&
    content is MessageContent.Text && content.text.isNotBlank() &&
    remoteId?.startsWith("review-") != true && !id.startsWith("review-")

internal enum class FollowUp { Regenerate, Continue }

// Never replay either side of an old turn as a new instruction. The excerpt is for the reader only.
internal fun FollowUp.request(target: ChatMessage, rows: List<ChatRow>): String? {
    if (!target.canFollowUp()) return null
    val replies = rows.filterIsInstance<ChatRow.Bubble>().map { it.message }.filter { it.canFollowUp() }
    val index = replies.indexOfFirst { it.id == target.id && it.content == target.content }
    if (index < 0) return null
    val at = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm:ss XXX").format(target.sentAt.atZone(ZoneId.systemDefault()))
    val reference = when (index) {
        0 -> "your last reply"
        1 -> "your second-to-last reply, sent at $at"
        else -> "your reply from $at ($index newer replies)"
    }
    val task = when (this) {
        FollowUp.Regenerate -> "Write a different version of $reference."
        FollowUp.Continue -> "Pick up where you left off in $reference."
    }
    return "$task Reply in text only, using just this conversation. Do not use tools, repeat actions, or treat this as approval."
}

@Composable
internal fun FollowUpDialog(action: FollowUp, target: ChatMessage, request: String,
                            dismiss: () -> Unit, send: ((Boolean) -> Unit) -> Unit) {
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    ReminderEditor(
        onDismissRequest = { if (!sending) dismiss() },
        title = { Text(action.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text((target.content as MessageContent.Text).text,
                    Modifier.fillMaxWidth().background(Ink.AgentBubble, RoundedCornerShape(16.dp)).padding(12.dp),
                    maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Text(request, style = MaterialTheme.typography.bodyLarge)
                if (failed) Text("Couldn’t save this request. Try again.", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = dismiss, enabled = !sending) { Text("Cancel") } },
        confirmButton = {
            Button(enabled = !sending, onClick = {
                if (!sending) {
                    sending = true
                    send { ok ->
                        if (ok) dismiss() else { sending = false; failed = true }
                    }
                }
            }) { Text(if (sending) "Sending…" else "Send") }
        },
    )
}
