package app.dotshermes.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.data.model.Sender
import app.dotshermes.push.Notifications

internal class WidgetSendMotion(val key: String, val modifier: Modifier)

// Only animate the actual outgoing bubble identified by the worker's receipt. The UI never sends.
@Composable
internal fun widgetSendMotion(
    target: Notifications.OpenChat, rows: List<ChatRow>, list: LazyListState, composerHeight: Int, ready: Boolean,
): WidgetSendMotion? {
    val delivery = target.completion ?: return null
    val remoteId by delivery.remoteId.collectAsStateWithLifecycle()
    val bubble = remoteId?.let { id ->
        rows.firstOrNull { it is ChatRow.Bubble && it.message.sender == Sender.User && it.message.remoteId == id }
    }
    val progress = remember(delivery) { Animatable(0f) }
    LaunchedEffect(delivery, ready, remoteId, bubble?.key) {
        if (!ready) return@LaunchedEffect
        // The root transition, foreground window, header and composer must all be ready first.
        withFrameNanos { }
        if (remoteId == null) {
            list.scrollToItem(0)
            delivery.chatVisible()
            return@LaunchedEffect
        }
        if (!remoteId.isNullOrEmpty()) {
            if (bubble == null) return@LaunchedEffect
            // Leave room for a typing indicator or a reply that arrived with the receipt.
            list.scrollToItem(0)
            if (list.layoutInfo.visibleItemsInfo.none { it.key == bubble.key }) {
                list.scrollToItem(rows.indexOf(bubble))
            }
            withFrameNanos { }
            progress.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
        }
        Notifications.requestedChat.compareAndSet(target, null)
    }
    return bubble?.let {
        WidgetSendMotion(it.key, Modifier.graphicsLayer {
            val remaining = 1f - progress.value
            transformOrigin = TransformOrigin(.84f, 1f)
            translationY = (composerHeight * .55f + size.height * .45f) * remaining
            scaleX = 1f - .16f * remaining
            scaleY = scaleX
            alpha = (progress.value * 2f).coerceAtMost(1f)
        })
    }
}
