package app.dotshermes.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.R
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette

/** One stable break for this visit. Read receipts may shrink before the reader moves on. */
internal class UnreadSession {
    private var retained by mutableStateOf(emptySet<Long>())
    private var dismissedThrough by mutableLongStateOf(0)
    var positioned by mutableLongStateOf(0)
    var leaving by mutableStateOf(false)
        private set
    var paused by mutableStateOf(false)
        private set

    fun markHere() {
        retained = emptySet()
        dismissedThrough = 0
        positioned = 0
        leaving = false
        paused = true
    }

    fun resumeReading() {
        paused = false
    }

    fun targets(pending: Set<Long>): Set<Long> {
        if (leaving || pending.isEmpty()) return retained
        val active = pending.filterTo(mutableSetOf()) { it > dismissedThrough }
        // A fresh batch after catching up belongs at its own first message.
        return if (retained.any { it in active }) retained + active else active
    }

    fun hasSeen(first: Long) = first in retained

    fun hold(ids: Set<Long>) {
        if (!leaving) retained = ids
    }

    fun dismiss(ids: Set<Long>) {
        if (ids.isEmpty() || leaving) return
        retained = ids
        leaving = true
    }

    fun finishExit() {
        dismissedThrough = maxOf(dismissedThrough, retained.maxOrNull() ?: 0)
        retained = emptySet()
        leaving = false
    }
}

internal data class UnreadRows(
    val rows: List<ChatRow>,
    val divider: ChatRow.Unread? = null,
    val index: Int = -1,
    val loadBefore: Long? = null,
)

// The list is reversed. Select by position so gaps, dates and action pills don't count.
internal fun List<ChatRow>.unreadFrom(id: String): Set<Long> {
    val index = indexOfFirst { it is ChatRow.Bubble && it.message.id == id }
    if (index < 0) return emptySet()
    return subList(0, index + 1).mapNotNullTo(mutableSetOf()) { (it as? ChatRow.Bubble)?.message?.seq }
}

// Automatic receipts include replies only. A manual selection can also include sent messages.
internal fun List<ChatRow>.withUnread(ids: Set<Long>): UnreadRows {
    val first = ids.minOrNull() ?: return UnreadRows(this)
    val oldest = lastOrNull { it is ChatRow.Bubble && it.message.seq != null } as? ChatRow.Bubble
    val before = oldest?.message?.seq
    if (before != null && first < before && lastOrNull() is ChatRow.Older)
        return UnreadRows(this, loadBefore = before)

    val index = indexOfLast { it is ChatRow.Bubble && it.message.seq in ids }
    if (index < 0) return UnreadRows(this)
    val start = this[index] as ChatRow.Bubble
    val count = count { it is ChatRow.Bubble && it.message.seq in ids }
    val marker = ChatRow.Unread(requireNotNull(start.message.seq), count)
    val rows = toMutableList()
    rows[index] = start.copy(groupedWithPrev = false)
    (getOrNull(index + 1) as? ChatRow.Bubble)?.let { rows[index + 1] = it.copy(groupedWithNext = false) }
    rows.add(index + 1, marker)
    return UnreadRows(rows, marker, index + 1)
}

// In a reverse list, zero is just above the composer. The name and avatar cover the far end.
internal suspend fun LazyListState.showUnread(rows: UnreadRows, header: Int, animate: Boolean) {
    val marker = rows.divider ?: return
    val end = layoutInfo.viewportEndOffset - header
    val item = layoutInfo.visibleItemsInfo.firstOrNull { it.key == marker.key }
    if (firstVisibleItemIndex == 0 && item != null && item.offset >= 0 && item.offset + item.size <= end) return
    // Aim the preceding row at the header edge. The divider lands immediately below it
    // in a single scroll, without measuring, reversing or estimating the text height.
    val hasPrior = rows.index < rows.rows.lastIndex
    val target = if (hasPrior) rows.index + 1 else rows.index
    val offset = if (hasPrior) -end else 0
    if (animate) animateScrollToItem(target, offset) else scrollToItem(target, offset)
}

@Composable
internal fun UnreadDivider(count: Int, progress: () -> Float) {
    val palette = LocalDotPalette.current
    val ink = when {
        palette.custom -> palette.deep
        Ink.dark -> lerp(palette.base, Color.White, .35f)
        else -> lerp(palette.deep, Color.Black, if (palette.onBase == Color.White) .13f else .42f)
    }
    val clear = ink.copy(alpha = 0f)
    val edge = ink.copy(alpha = .68f)
    val label = pluralStringResource(R.plurals.chat_unread_messages, count, count)
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp).graphicsLayer { alpha = progress() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.weight(1f).height(1.dp).graphicsLayer {
            transformOrigin = TransformOrigin(1f, .5f)
            scaleX = progress()
        }.background(Brush.horizontalGradient(listOf(clear, edge))))
        Text(label, color = ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 16.sp,
            modifier = Modifier.background(Ink.Surface).padding(horizontal = 3.dp, vertical = 2.dp))
        Spacer(Modifier.weight(1f).height(1.dp).graphicsLayer {
            transformOrigin = TransformOrigin(0f, .5f)
            scaleX = progress()
        }.background(Brush.horizontalGradient(listOf(edge, clear))))
    }
}

// Keep the animation outside the recycled row. Scrolling it back onscreen must not replay it.
@Composable
internal fun UnreadSession.reveal(first: Long?, ready: Boolean): () -> Float {
    val amount = remember(this, first) { Animatable(0f) }
    LaunchedEffect(amount, ready, leaving) {
        if (leaving) {
            // Complete the fade in place before removing the row. Older bubbles can then
            // close the space without passing through the label, even on software canvases.
            if (first != null && ready) amount.animateTo(0f, tween(145, easing = FastOutLinearInEasing))
            finishExit()
        } else if (first != null && ready) {
            amount.animateTo(1f, tween(210, easing = LinearOutSlowInEasing))
        }
    }
    return { amount.value }
}
