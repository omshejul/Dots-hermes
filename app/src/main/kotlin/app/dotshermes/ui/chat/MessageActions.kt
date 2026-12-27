package app.dotshermes.ui.chat

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.automirrored.rounded.ShortText
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import app.dotshermes.R
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

data class MessageTarget(
    val message: ChatMessage, val text: String, val bounds: Rect,
    val shareCard: CardShare? = null, val expandCard: (() -> Unit)? = null,
    val link: String? = null,
    val checklist: String? = null,
) {
    val lift = Animatable(0f)
}

private val quickReactions = listOf("❤️", "👍", "👎", "😂", "😮", "😢")

@Composable
internal fun MessageActions(target: MessageTarget, nav: ChatNavigation, onDismiss: () -> Unit, onReact: (String) -> Unit,
                   onExport: ExportAttachment? = null,
                   onDelete: DeleteChoice? = null, onReport: (() -> Unit)? = null,
                   onMarkUnread: (() -> Unit)? = null,
                   onFollowUp: ((FollowUp) -> Unit)? = null, onReply: () -> Unit) {
    var confirming by remember(target) { mutableStateOf(false) }
    val tick = rememberChatTick()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val palette = LocalDotPalette.current
    val outgoing = target.message.sender == Sender.User
    val original = target.checklist ?: (target.message.content as? MessageContent.Text)?.text
    val scope = rememberCoroutineScope()
    val progress = target.lift
    var closing by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) {
        focus.clearFocus()
        progress.animateTo(1f, tween(260, easing = FastOutSlowInEasing))
    }
    fun finish(shareCard: CardShare? = null, action: () -> Unit = {}) {
        if (closing) return
        closing = true
        scope.launch {
            if (shareCard != null) {
                val shared = try {
                    val uri = shareCard()
                    context.startActivity(shareFileIntent(uri, "image/png", "Menaka.png"))
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                } catch (_: OutOfMemoryError) {
                    false
                }
                if (!shared) Toast.makeText(context, R.string.html_share_failed, Toast.LENGTH_SHORT).show()
            }
            progress.animateTo(0f, tween(155, easing = FastOutLinearInEasing))
            onDismiss()
            action()
        }
    }
    fun close(action: () -> Unit = {}) = finish(action = action)
    fun copy(value: String) = close { clipboard.setText(AnnotatedString(value)) }
    if (confirming && onDelete != null) DeleteDialog(1, onDelete, dismiss = { confirming = false }) { action ->
        confirming = false
        close(action)
    }
    BackHandler { if (selecting) selecting = false else close() }
    Box(Modifier.fillMaxSize().semantics {
        paneTitle = if (selecting) "Select text" else "Message actions"
        dismiss { close(); true }
    }) {
        Box(Modifier.matchParentSize().graphicsLayer { alpha = progress.value }
            .background(Color.Black.copy(alpha = if (Ink.dark) 0.62f else 0.36f))
            .pointerInput(Unit) { detectTapGestures { close() } })
        AnimatedContent(
            targetState = selecting,
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(14.dp),
            transitionSpec = { (fadeIn(tween(150)) + scaleIn(initialScale = 0.96f)) togetherWith
                (fadeOut(tween(120)) + scaleOut(targetScale = 0.96f)) },
            label = "message-selection",
        ) { selection ->
            if (selection) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    SelectMessageText(original.orEmpty(), Modifier.graphicsLayer { alpha = progress.value },
                        onCopy = ::copy, onBack = { selecting = false })
                }
            } else {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = LocalDensity.current
                    val topInset = WindowInsets.safeDrawing.getTop(density) + with(density) { 14.dp.roundToPx() }
                    var height by remember { mutableIntStateOf(0) }
                    // Keep the lifted bubble aligned with its source until a window edge forces a shift.
                    val reactionSize = 48.dp
                    val reactionPadding = 2.dp
                    val gap = 10.dp
                    val start = target.bounds.top - topInset - with(density) {
                        if (target.message.historicalRoom) 0f else (reactionSize + reactionPadding * 2 + gap).toPx()
                    }
                    val end = start.coerceIn(0f, (constraints.maxHeight - height).coerceAtLeast(0).toFloat())
                    val edge = if (outgoing) 1f else 0f
                    fun Modifier.reveal(delay: Float, pivot: Float) = graphicsLayer {
                        val fraction = ((progress.value - delay) / (1f - delay)).coerceIn(0f, 1f)
                        transformOrigin = TransformOrigin(edge, pivot)
                        scaleX = 0.88f + fraction * 0.12f
                        scaleY = scaleX
                        alpha = fraction
                    }
                    Column(
                        Modifier.align(if (outgoing) Alignment.TopEnd else Alignment.TopStart)
                            .onSizeChanged { height = it.height }
                            .graphicsLayer {
                                translationY = (start - end).coerceIn(-size.height, size.height) * (1f - progress.value) + end
                                alpha = if (height == 0) 0f else 1f
                            }
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
                        verticalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        if (!target.message.historicalRoom) Row(Modifier.reveal(0.14f, 1f).clip(CircleShape).background(Ink.Raised)
                            .horizontalScroll(rememberScrollState()).padding(reactionPadding)) {
                            quickReactions.forEachIndexed { index, emoji ->
                                // Reveal from the bubble side, on the same clock as the lift.
                                val order = if (outgoing) quickReactions.lastIndex - index else index
                                val pop by animateFloatAsState(if (picked == emoji) 1.24f else 1f,
                                    tween(85), label = "reaction-pop")
                                Box(Modifier.size(reactionSize).semantics {
                                    selected = target.message.reactions[Sender.User] == emoji
                                    contentDescription = "React with $emoji"
                                }.graphicsLayer {
                                    val reveal = ((progress.value - 0.14f - order * 0.045f) / 0.55f).coerceIn(0f, 1f)
                                    val eased = LinearOutSlowInEasing.transform(reveal)
                                    alpha = eased
                                    translationY = (1f - eased) * size.height * 0.16f
                                    scaleX = pop * (0.78f + 0.22f * eased)
                                    scaleY = scaleX
                                }.clip(CircleShape)
                                    .background(if (target.message.reactions[Sender.User] == emoji) palette.light else Color.Transparent)
                                    .clickable { picked = emoji; close { onReact(emoji) } }, contentAlignment = Alignment.Center) {
                                    Text(emoji, fontSize = 23.sp, maxLines = 1)
                                }
                            }
                        }
                        if (target.shareCard == null) Text(target.text, maxLines = 4, overflow = TextOverflow.Ellipsis,
                            color = if (outgoing) palette.onBase else Ink.Primary, style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.widthIn(max = 296.dp).graphicsLayer {
                                alpha = (progress.value * 3f).coerceAtMost(1f)
                            }.background(if (outgoing) palette.base else Ink.AgentBubble, RoundedCornerShape(20.dp))
                                .padding(horizontal = 14.dp, vertical = 9.dp))
                        Column(Modifier.reveal(0.35f, 0f).width(if (!outgoing || onReport != null) 254.dp else 202.dp)
                            .clip(RoundedCornerShape(22.dp)).background(Ink.Raised).padding(vertical = 4.dp)) {
                            target.link?.let { url ->
                                Action(stringResource(R.string.copy_link), Icons.Rounded.Link) { copy(url) }
                            }
                            if (!target.message.historicalRoom) Action("Reply", Icons.AutoMirrored.Rounded.Reply) { close(onReply) }
                            if (onMarkUnread != null) Action(stringResource(R.string.chat_mark_unread),
                                Icons.Rounded.MarkEmailUnread) { close(onMarkUnread) }
                            target.expandCard?.let { expand ->
                                Action(stringResource(R.string.html_fullscreen), Icons.Rounded.Fullscreen) { close(expand) }
                            }
                            if (onExport != null && target.message.attachmentInfo != null) {
                                Action("Save", Icons.Rounded.Download) { close { onExport(target.message, ExportAction.Save) } }
                                Action("Share", Icons.Rounded.Share) { close { onExport(target.message, ExportAction.Share) } }
                            }
                            if (original != null) {
                                Action("Copy", Icons.Rounded.ContentCopy) { copy(original) }
                                if (!outgoing) Action("Copy for WhatsApp", Icons.Rounded.Forum) {
                                    val value = whatsAppText(original)
                                    if (value.isNotBlank()) copy(value)
                                    else close { Toast.makeText(context, R.string.html_text_unavailable, Toast.LENGTH_SHORT).show() }
                                }
                                if (target.shareCard != null) {
                                    Action(stringResource(R.string.html_share), Icons.Rounded.Share) {
                                        finish(shareCard = target.shareCard)
                                    }
                                }
                                Action("Select text", Icons.Rounded.SelectAll) { selecting = true }
                                if (target.shareCard == null) Action("Share", Icons.Rounded.Share) {
                                    close {
                                        val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                                            .putExtra(Intent.EXTRA_TEXT, original)
                                        context.startActivity(Intent.createChooser(share, null))
                                    }
                                }
                                if (onFollowUp != null && target.message.canFollowUp()) {
                                    Action("Regenerate", Icons.Rounded.Refresh) { close { onFollowUp(FollowUp.Regenerate) } }
                                    Action("Continue", Icons.AutoMirrored.Rounded.ShortText) { close { onFollowUp(FollowUp.Continue) } }
                                }
                            }
                            if (onReport != null) Action("Report a problem", Icons.Rounded.Flag) { close(onReport) }
                            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly) {
                                IconButton({ close {
                                    nav.select(target.message.id)
                                    tick()
                                } }) {
                                    Icon(Icons.Rounded.Checklist, "Select messages", tint = Ink.Primary)
                                }
                                MarkButtons(nav, listOf(target.message), ::close)
                            }
                            if (onDelete != null) Action("Delete", Icons.Rounded.DeleteOutline, MaterialTheme.colorScheme.error) {
                                confirming = true
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Action(label: String, icon: ImageVector, tint: Color = Ink.Primary, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp)
        .padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp), tint = tint)
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = tint)
    }
}

@Composable
private fun SelectMessageText(text: String, modifier: Modifier, onCopy: (String) -> Unit, onBack: () -> Unit) {
    var value by remember(text) { mutableStateOf(TextFieldValue(text, TextRange(0, text.length))) }
    val focus = remember { FocusRequester() }
    Column(modifier.widthIn(max = 480.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp))
        .background(Ink.Raised).padding(18.dp)) {
        Text("Select text", style = MaterialTheme.typography.titleMedium, color = Ink.Primary)
        Spacer(Modifier.height(14.dp))
        BasicTextField(value, { value = it }, readOnly = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Ink.Primary),
            modifier = Modifier.weight(1f, fill = false).fillMaxWidth().focusRequester(focus))
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onBack) { Text("Back", color = Ink.Secondary) }
            TextButton(enabled = !value.selection.collapsed, onClick = {
                onCopy(text.substring(value.selection.min, value.selection.max))
            }) { Text("Copy", color = if (value.selection.collapsed) Ink.Tertiary else LocalDotPalette.current.deep) }
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}
