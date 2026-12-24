package app.dotshermes.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import app.dotshermes.data.gateway.ForgetReply
import kotlinx.coroutines.delay

/** [forget] is null when Menaka can't take part, such as in demos and sub-dot chats. */
internal class DeleteChoice(
    val hide: () -> Unit,
    val forgotten: (List<Long>) -> Unit = {},
    val forget: (suspend (List<Long>?) -> ForgetReply)? = null,
)

private enum class DeleteStep { Choose, Check, Waiting, Confirm, Deleting, Failed }

@Composable
internal fun DeleteDialog(count: Int, choice: DeleteChoice, dismiss: () -> Unit, done: (() -> Unit) -> Unit) {
    var step by remember { mutableStateOf(DeleteStep.Choose) }
    var preview by remember { mutableStateOf(ForgetReply("")) }
    val forget = choice.forget
    fun handle(reply: ForgetReply) {
        preview = reply
        step = when (reply.result) {
            "preview", "changed" -> DeleteStep.Confirm
            "busy" -> DeleteStep.Waiting
            else -> DeleteStep.Failed
        }
    }
    if (forget != null) LaunchedEffect(step) {
        when (step) {
            DeleteStep.Check -> handle(forget(null))
            DeleteStep.Waiting -> while (true) {
                delay(2000)
                val reply = forget(null)
                if (reply.result != "busy") { handle(reply); break }
            }
            DeleteStep.Deleting -> {
                val reply = forget(preview.seqs)
                if (reply.result == "ok") done { choice.forgotten(reply.seqs) } else handle(reply)
            }
            else -> Unit
        }
    }
    val them = if (count == 1) "it" else "them"
    val total = preview.count
    val messages = if (total == 1) "1 message" else "$total messages"
    AlertDialog(
        onDismissRequest = { if (step != DeleteStep.Deleting) dismiss() },
        title = { Text(when (step) {
            DeleteStep.Choose -> if (count == 1) "Delete this message?" else "Delete $count messages?"
            DeleteStep.Confirm, DeleteStep.Deleting -> "Make Menaka forget $messages?"
            DeleteStep.Failed -> if (preview.result == "unknown") "Not confirmed" else "Nothing was deleted"
            else -> "One moment"
        }) },
        text = { Text(when (step) {
            DeleteStep.Choose -> if (forget == null) "This hides $them on this phone. Menaka can still remember $them."
                else "Delete for me hides $them on this phone only. Menaka can still remember $them."
            DeleteStep.Check -> "Finding the rest of this exchange…"
            DeleteStep.Waiting -> "Menaka is still replying. I’ll continue when she’s finished."
            DeleteStep.Confirm, DeleteStep.Deleting ->
                "This deletes your message with her replies and files, and she won’t see or search them again. " +
                    "You can’t undo it.\n\nReminders, notes and summaries she already saved will stay. " +
                    "Check Settings → Memories and ask her to forget anything there."
            DeleteStep.Failed -> when (preview.result) {
                "offline" -> "You’re offline. Try again when you’re connected."
                "unsupported" -> "Menaka can’t forget this one. You can still delete it for yourself."
                "unknown" -> "I couldn’t confirm it. Reopen the chat to check."
                else -> "Something went wrong. Please try again."
            }
        }) },
        dismissButton = {
            if (step != DeleteStep.Choose && step != DeleteStep.Deleting) TextButton(dismiss) {
                Text(if (step == DeleteStep.Failed) "Close" else "Cancel")
            }
        },
        confirmButton = {
            when (step) {
                DeleteStep.Choose -> Column(horizontalAlignment = Alignment.End) {
                    TextButton({ done(choice.hide) }) { Text("Delete for me", color = MaterialTheme.colorScheme.error) }
                    if (forget != null) TextButton({ step = DeleteStep.Check }) {
                        Text("Delete and make Menaka forget", color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(dismiss) { Text("Cancel") }
                }
                DeleteStep.Confirm -> TextButton({ step = DeleteStep.Deleting }) {
                    Text("Delete $messages", color = MaterialTheme.colorScheme.error)
                }
                DeleteStep.Deleting -> TextButton({}, enabled = false) { Text("Deleting…") }
                else -> Unit
            }
        },
    )
}
