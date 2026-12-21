package app.dotshermes.ui.chat

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Delivery
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.components.CircleIconButton
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import kotlinx.coroutines.delay

@Composable
internal fun NavigationButtons(nav: ChatNavigation) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircleIconButton(Icons.Rounded.Search, "Search chat", { nav.browser = ChatFilter.All },
            Modifier.shadow(2.dp, CircleShape))
        if (nav.pins.isNotEmpty()) {
            CircleIconButton(Icons.Rounded.PushPin, "Pinned messages", { nav.browser = ChatFilter.Pinned },
                Modifier.shadow(2.dp, CircleShape))
        }
    }
}

@Composable
internal fun ReplyExcerpt(source: ChatMessage?, agent: String, ink: Color, onJump: () -> Unit) {
    Row(Modifier.padding(bottom = 6.dp).clip(RoundedCornerShape(10.dp))
        .background(ink.copy(alpha = .12f)).clickable(onClickLabel = "Jump to original", onClick = onJump)
        .padding(9.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.AutoMirrored.Rounded.Reply, "Jump to original", Modifier.size(18.dp), tint = ink)
        Column(Modifier.weight(1f, fill = false)) {
            val who = when (source?.sender) {
                Sender.User -> "You"
                Sender.Agent -> source.speakerName ?: agent
                null -> "View original"
            }
            Text(who, style = MaterialTheme.typography.labelMedium, color = ink, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            if (source != null) Text(source.quote(), style = MaterialTheme.typography.bodyMedium, color = ink,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun MarkButtons(nav: ChatNavigation, messages: List<ChatMessage>, done: (() -> Unit) -> Unit) {
    if (messages.any { it.delivery == Delivery.Sending }) return
    val starred = messages.all { it.reference in nav.stars }
    val pinned = messages.all { it.reference in nav.pins }
    IconButton({ done { nav.mark(messages, pin = false) } }) {
        Icon(if (starred) Icons.Rounded.Star else Icons.Outlined.StarOutline,
            if (starred) "Unstar" else "Star", tint = Ink.Primary)
    }
    IconButton({ done { nav.mark(messages, pin = true) } }) {
        Icon(if (pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
            if (pinned) "Unpin" else "Pin", tint = Ink.Primary)
    }
}

@Composable
internal fun BoxScope.SelectionOverlay(message: ChatMessage, nav: ChatNavigation) {
    val checked = message.id in nav.selected
    val palette = LocalDotPalette.current
    Box(Modifier.matchParentSize().selectable(checked, role = Role.Checkbox, onClick = { nav.select(message.id) }),
        contentAlignment = if (message.sender == Sender.User) Alignment.CenterStart else Alignment.CenterEnd) {
        Icon(if (checked) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            message.quote(), Modifier.background(Ink.Surface, CircleShape),
            tint = if (checked) palette.deep else Ink.Secondary)
    }
}

@Composable
internal fun SelectionBar(nav: ChatNavigation, messages: List<ChatMessage>, canDelete: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var confirming by remember { mutableStateOf(false) }
    fun finish() { nav.selected = emptySet() }
    fun export() = messages.asReversed().mapNotNull { it.summary() }.joinToString("\n\n")
    BackHandler { finish() }
    Row(modifier.fillMaxWidth().statusBarsPadding().padding(8.dp)
        .shadow(3.dp, CircleShape).background(Ink.Raised).horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(::finish) { Icon(Icons.Rounded.Close, "Cancel selection", tint = Ink.Primary) }
        Text(messages.size.toString(), style = MaterialTheme.typography.titleMedium, color = Ink.Primary,
            modifier = Modifier.padding(horizontal = 6.dp))
        IconButton({
            clipboard.setText(AnnotatedString(export()))
            finish()
        }) { Icon(Icons.Rounded.ContentCopy, "Copy selected", tint = Ink.Primary) }
        IconButton({
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, export())
            context.startActivity(Intent.createChooser(intent, null))
            finish()
        }) { Icon(Icons.Rounded.Share, "Share selected text", tint = Ink.Primary) }
        MarkButtons(nav, messages) { action -> action(); finish() }
        if (canDelete && messages.all { it.seq != null }) {
            IconButton({ confirming = true }) { Icon(Icons.Rounded.DeleteOutline, "Delete selected for me", tint = Ink.Danger) }
        }
    }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Delete selected messages for me?") },
        text = { Text("This hides them on this phone. Menaka can still remember them.") },
        dismissButton = { TextButton({ confirming = false }) { Text("Cancel") } },
        confirmButton = { TextButton({ nav.delete(messages) }) { Text("Delete", color = Ink.Danger) } },
    )
}

@Composable
internal fun JumpToMessage(
    nav: ChatNavigation, rows: List<ChatRow>, state: LazyListState, header: Int,
    cursor: Long?, more: Boolean, online: Boolean, loadOlder: () -> Unit,
) {
    val context = LocalContext.current
    val target = nav.destination
    val index = if (target == null) -1 else rows.indexOfFirst { it is ChatRow.Bubble && it.message.reference == target }
    LaunchedEffect(nav, target, index, cursor, more, online, header) {
        if (target == null) return@LaunchedEffect
        if (index >= 0) {
            // Reverse layout measures up from the composer. Place even a tall original below the header.
            val edge = (state.layoutInfo.viewportEndOffset - header).coerceAtLeast(0)
            if (index < rows.lastIndex) state.scrollToItem(index + 1, -edge) else state.scrollToItem(index)
            nav.highlight = target
        } else {
            if (more) {
                loadOlder()
                delay(10_000) // No cursor change, including after a disconnect.
            }
            if (!more) delay(100) // The final page and its visible rows can arrive on adjacent frames.
            val hint = if (more) "Couldn’t load older messages. Try again." else "Original message unavailable"
            Toast.makeText(context, hint, Toast.LENGTH_SHORT).show()
        }
        nav.destination = null
    }
    LaunchedEffect(nav, nav.highlight) {
        if (nav.highlight != null) {
            delay(1600)
            nav.highlight = null
        }
    }
}
