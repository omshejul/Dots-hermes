package app.dotshermes.ui.chat

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Delivery
import app.dotshermes.ui.components.CircleIconButton
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.ui.theme.onAccent
import kotlinx.coroutines.delay

@Composable
internal fun NavigationButtons(nav: ChatNavigation) {
    val tick = rememberChatTick()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircleIconButton(Icons.Rounded.Search, "Search chat", { tick(); nav.browser = ChatFilter.All },
            Modifier.shadow(2.dp, CircleShape))
        if (nav.pins.isNotEmpty()) {
            CircleIconButton(Icons.Rounded.PushPin, "Pinned messages", { tick(); nav.browser = ChatFilter.Pinned },
                Modifier.shadow(2.dp, CircleShape))
        }
    }
}

@Composable
internal fun MarkButtons(nav: ChatNavigation, messages: List<ChatMessage>, done: (() -> Unit) -> Unit) {
    if (messages.any { it.delivery == Delivery.Sending }) return
    val tick = rememberChatTick()
    fun mark(pin: Boolean) = done {
        nav.mark(messages, pin)
        tick()
    }
    val starred = messages.all { it.reference in nav.stars }
    val pinned = messages.all { it.reference in nav.pins }
    IconButton({ mark(pin = false) }) {
        Icon(if (starred) Icons.Rounded.Star else Icons.Outlined.StarOutline,
            if (starred) "Unstar" else "Star", tint = Ink.Primary)
    }
    IconButton({ mark(pin = true) }) {
        Icon(if (pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
            if (pinned) "Unpin" else "Pin", tint = Ink.Primary)
    }
}

internal val SelectionGutter = 32.dp

@Composable
internal fun BoxScope.SelectionOverlay(row: ChatRow.Bubble, nav: ChatNavigation) {
    val message = row.message
    val tick = rememberChatTick()
    val checked = message.id in nav.selected
    val palette = LocalDotPalette.current
    // Keep the entire row tappable, including the gap above a grouped bubble.
    Box(Modifier.matchParentSize()
        .toggleable(checked, role = Role.Checkbox) { nav.select(message.id); tick() }
        .semantics { contentDescription = message.quote() }
        .padding(top = row.topSpacing), contentAlignment = Alignment.CenterStart) {
        val circle = Modifier.size(20.dp)
        if (checked) {
            Box(circle.background(palette.deep, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = palette.deep.onAccent())
            }
        } else {
            Spacer(circle.background(Ink.Surface, CircleShape).border(1.5.dp, Ink.Secondary, CircleShape))
        }
    }
}

@Composable
internal fun SelectionBar(nav: ChatNavigation, messages: List<ChatMessage>, delete: DeleteChoice?, modifier: Modifier) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var confirming by remember { mutableStateOf(false) }
    fun finish() { nav.selected = emptySet() }
    fun export() = messages.asReversed().mapNotNull { it.summary() }.joinToString("\n\n")
    BackHandler { finish() }
    val palette = LocalDotPalette.current
    Row(modifier.fillMaxWidth().background(Ink.Raised).statusBarsPadding().heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(::finish) { Icon(Icons.Rounded.Close, "Cancel selection", tint = Ink.Primary) }
        Box(Modifier.sizeIn(minWidth = 28.dp, minHeight = 28.dp).background(palette.light, CircleShape)
            .padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
            Text(messages.size.toString(), style = MaterialTheme.typography.titleSmall, color = palette.deep)
        }
        // Keep the count and cancel button fixed if the actions need to scroll on a narrow phone.
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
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
                if (delete != null && messages.all { it.seq != null }) {
                    IconButton({ confirming = true }) { Icon(Icons.Rounded.DeleteOutline, "Delete selected", tint = Ink.Danger) }
                }
            }
        }
    }
    if (confirming && delete != null) DeleteDialog(messages.size, delete, dismiss = { confirming = false }) { action ->
        confirming = false
        action()
        finish()
    }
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
