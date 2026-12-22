package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.dotshermes.device.COMMENT_LIMIT
import app.dotshermes.places.ReminderEditor
import app.dotshermes.ui.theme.Ink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SupportDialog(preview: String?, onDismiss: () -> Unit, send: suspend (String) -> String) {
    val scope = rememberCoroutineScope()
    val tick = rememberChatTick()
    val problem = preview != null
    val receipt = if (problem) "Problem report sent" else "Change request sent"
    var comment by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val finished = result == "sent" || result == "unknown"
    val allowed = !sending && (problem || comment.isNotBlank()) && comment.length <= COMMENT_LIMIT
    ReminderEditor(
        onDismissRequest = { if (!sending) onDismiss() },
        title = { Text(if (problem) "Report a problem" else "Request a change", color = Ink.Primary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!finished) {
                    if (preview != null) {
                        Text(preview, color = Ink.Primary, style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 124.dp)
                                .background(Ink.AgentBubble, RoundedCornerShape(16.dp))
                                .verticalScroll(rememberScrollState()).padding(12.dp))
                    }
                    Text(if (problem) "Menaka’s private technical thread receives this preview, a message reference and your comment. " +
                        "It may read the full message, related chat history and diagnostics. Leave out passwords and codes."
                        else "Only your request goes to Menaka’s private technical thread. Leave out passwords and codes.",
                        color = Ink.Primary, style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        value = comment,
                        onValueChange = { comment = it; result = null },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !sending,
                        label = { Text(if (problem) "Comment (optional)" else "What would you change?") },
                        minLines = 3, maxLines = 5,
                        isError = comment.length > COMMENT_LIMIT,
                        supportingText = if (comment.length < COMMENT_LIMIT - 100) null else
                            ({ Text("${comment.length} / $COMMENT_LIMIT") }),
                    )
                }
                result?.let {
                    Text(when (it) {
                        "sent" -> "Sent to Menaka’s technical thread. Tap “$receipt” in chat for details."
                        "busy" -> "The technical thread is busy. Nothing was sent. Try again later."
                        "offline" -> "Reconnect in your private chat to send this."
                        "unpaired" -> "Couldn’t verify this phone. Nothing was sent."
                        "invalid" -> "Check for passwords or codes and make sure the message is still available."
                        "skipped", "unavailable" -> "Nothing was sent. Try again later."
                        else -> "Couldn’t confirm delivery. Check your chat for “$receipt” and don’t resend yet."
                    }, color = if (finished) Ink.Primary else MaterialTheme.colorScheme.error)
                    if (it == "unknown" && comment.isNotBlank()) {
                        SelectionContainer { Text(comment.trim(), color = Ink.Secondary) }
                    }
                }
            }
        },
        dismissButton = {
            if (!finished) TextButton(onClick = onDismiss, enabled = !sending) { Text("Cancel") }
        },
        confirmButton = {
            if (finished) TextButton(onClick = onDismiss) { Text("Close") }
            else TextButton(enabled = allowed, onClick = {
                if (sending) return@TextButton
                tick()
                sending = true
                result = null
                val input = comment.trim()
                scope.launch {
                    result = try {
                        when (val status = send(input)) {
                            "sent", "busy", "offline", "unpaired", "invalid", "skipped", "unavailable" -> status
                            else -> "unknown"
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        "unknown"
                    } finally {
                        sending = false
                    }
                }
            }) { Text(if (sending) "Sending…" else "Send") }
        },
    )
}
