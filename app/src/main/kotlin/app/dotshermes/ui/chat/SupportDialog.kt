package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.device.COMMENT_LIMIT
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.onAccent
import app.dotshermes.ui.theme.readableAccent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SupportDialog(
    preview: String?,
    onDismiss: () -> Unit,
    referenceOnly: Boolean = false,
    send: suspend (String) -> String,
) {
    val scope = rememberCoroutineScope()
    val tick = rememberChatTick()
    val problem = referenceOnly || preview != null
    var comment by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val finished = result == "queued" || result == "sent" || result == "unknown" || result == "missing_message"
    val allowed = !sending && (problem || comment.isNotBlank()) && comment.length <= COMMENT_LIMIT
    val muted = if (Ink.dark) Ink.Secondary else Color(0xFF606069)
    val accent = MaterialTheme.colorScheme.primary.readableAccent(Ink.dark)
    val scroll = rememberScrollState()
    LaunchedEffect(result) {
        if (result != null) scroll.scrollTo(if (finished) 0 else scroll.maxValue)
    }
    ModalBottomSheet(
        onDismissRequest = { if (!sending) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || !sending }),
        containerColor = Ink.Grouped,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Ink.Tertiary) },
    ) {
        val focus = LocalFocusManager.current
        Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll).padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (finished) {
                    SupportReceipt(problem, result, comment.trim(), accent)
                } else {
                    Text(if (problem) "Report a problem" else "Request a change",
                        Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall, color = Ink.Primary)
                    if (referenceOnly) {
                        Text("Preview hidden because it contains the app’s connection token.",
                            color = Ink.Primary, style = MaterialTheme.typography.bodyMedium)
                    } else if (preview != null) ReportPreview(preview, accent)
                    val overLimit = comment.length > COMMENT_LIMIT
                    OutlinedTextField(
                        value = comment,
                        onValueChange = { comment = it; result = null },
                        modifier = Modifier.fillMaxWidth(),
                        readOnly = sending,
                        label = { Text(if (problem) "Comment (optional)" else "What would you change?") },
                        placeholder = { Text(if (problem) "What went wrong?" else "Describe your idea and how it would help.", color = muted) },
                        shape = MaterialTheme.shapes.large,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = accent, focusedLabelColor = accent, cursorColor = accent,
                            unfocusedLabelColor = muted, unfocusedBorderColor = Ink.Primary.copy(alpha = .45f),
                            focusedContainerColor = Ink.Surface, unfocusedContainerColor = Ink.Surface),
                        minLines = 3, maxLines = 5,
                        isError = overLimit,
                        supportingText = if (comment.length < COMMENT_LIMIT - 100) null else
                            ({ Text(if (overLimit) "Shorten by ${comment.length - COMMENT_LIMIT} characters"
                                else "${comment.length} / $COMMENT_LIMIT") }),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Lock, null, Modifier.padding(top = 2.dp).size(15.dp), tint = muted)
                        val shared = when {
                            referenceOnly -> "Only a message reference and your comment go to Menaka’s private support chat."
                            problem -> "Menaka’s private support chat gets this preview, a message reference and your comment."
                            else -> "Only your request goes to Menaka’s private support chat."
                        }
                        val access = if (problem) " Support may read the full message, related chat history and diagnostics." else ""
                        Text(shared + access,
                            color = muted, style = MaterialTheme.typography.bodySmall)
                    }
                    result?.let {
                        Text(supportError(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!finished) TextButton(onClick = onDismiss, enabled = !sending,
                    colors = ButtonDefaults.textButtonColors(contentColor = Ink.Primary)) { Text("Cancel") }
                Button(modifier = Modifier.weight(1f).heightIn(min = 50.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    enabled = finished || allowed, colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = accent.onAccent()),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    onClick = {
                        if (finished) return@Button onDismiss()
                        if (sending) return@Button
                        focus.clearFocus()
                        tick()
                        sending = true
                        result = null
                        val input = comment.trim()
                        scope.launch {
                            result = try {
                                when (val status = send(input)) {
                                    "sent", "busy", "offline", "unpaired", "invalid", "skipped", "unavailable",
                                    "queued", "save_failed", "connection_token", "missing_message" -> status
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
                    }) {
                    if (sending) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Ink.Primary)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(when {
                        finished -> "Done"
                        sending -> "Sending…"
                        problem -> "Send report"
                        else -> "Send request"
                    }, color = if (sending) Ink.Primary else LocalContentColor.current)
                }
            }
        }
    }
}

@Composable
private fun ReportPreview(preview: String, accent: Color) {
    var expanded by remember(preview) { mutableStateOf(false) }
    var truncated by remember(preview) { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        Spacer(Modifier.matchParentSize().wrapContentWidth(Alignment.Start).width(3.dp).background(accent, CircleShape))
        Column(Modifier.padding(start = 14.dp)) {
            Text("Message preview", color = accent, style = MaterialTheme.typography.labelMedium)
            Text(preview, Modifier.padding(top = 4.dp), color = Ink.Primary, style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded) truncated = it.hasVisualOverflow })
            if (truncated || expanded) {
                Text(if (expanded) "Show less" else "Show full preview",
                    Modifier.clickable(role = Role.Button) { expanded = !expanded }.heightIn(min = 48.dp).wrapContentHeight(),
                    color = accent, style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}

@Composable
private fun SupportReceipt(problem: Boolean, status: String?, comment: String, accent: Color) {
    val sent = status == "sent"
    val queued = status == "queued"
    val missing = status == "missing_message"
    val receipt = if (problem) "Problem report sent" else "Change request sent"
    Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite; heading() },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(when {
            sent -> Icons.Rounded.CheckCircle
            missing -> Icons.Rounded.Info
            else -> Icons.Rounded.Schedule
        }, null, Modifier.size(28.dp), tint = accent)
        Text(when {
            queued -> if (problem) "Report queued" else "Request queued"
            sent -> receipt
            missing -> "Message unavailable"
            else -> "Couldn’t confirm delivery"
        }, style = MaterialTheme.typography.headlineSmall, color = Ink.Primary)
    }
    Text(when {
        queued -> "Saved on this phone. We’ll retry automatically when support is reachable. " +
            "You can check Settings → Support outbox."
        missing -> "Nothing was sent. " + (if (comment.isNotBlank()) "Copy your comment before closing. " else "") +
            "In your private chat, press and hold another message and choose “Report a problem”."
        !sent -> "Check your chat for “$receipt” before sending again. Your message may have gone through."
        problem -> "If a receipt appears in chat, tap it to see your report details."
        else -> "If a receipt appears in chat, tap it to check progress on your request."
    }, color = Ink.Primary, style = MaterialTheme.typography.bodyLarge)
    if (!sent && !queued && comment.isNotBlank()) {
        SelectionContainer { Text(comment, Modifier.fillMaxWidth().background(Ink.Surface, MaterialTheme.shapes.large)
            .padding(14.dp), color = Ink.Primary) }
    }
}

private fun supportError(status: String) = when (status) {
    "save_failed" -> "Couldn’t save on this phone. Check your storage and try again."
    "busy" -> "Support is busy. Nothing was sent. Try again in a moment."
    "offline" -> "Reconnect to your private chat and try again."
    "unpaired" -> "Couldn’t verify this phone. Check your connection to Menaka and try again."
    "connection_token" -> "Remove the app’s connection token and try again."
    "invalid" -> "Couldn’t verify these details. Nothing was sent."
    else -> "Support is unavailable. Nothing was sent. Try again later."
}
