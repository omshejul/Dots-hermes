package app.dotshermes.ui.chat

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import app.dotshermes.R

internal val LocalLinkMenu = compositionLocalOf<((String) -> Unit)?> { null }

// Draft and gallery links don't have a message action sheet.
@Composable
internal fun rememberCopyLinkMenu(url: String): () -> Unit {
    var show by remember(url) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    if (show) DropdownMenu(expanded = true, onDismissRequest = { show = false }) {
        DropdownMenuItem(text = { Text(stringResource(R.string.copy_link)) }, onClick = {
            clipboard.setText(AnnotatedString(url))
            show = false
        })
    }
    return { show = true }
}

// Keep Compose's normal link handling for taps, accessibility and scrolling.
// A hold targets the annotated destination under the finger, even inside a wrapped label.
@Composable
internal fun LinkText(
    text: AnnotatedString,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    inlineContent: Map<String, InlineTextContent> = emptyMap(),
) {
    val menu = LocalLinkMenu.current
    val links = remember(text) { text.getLinkAnnotations(0, text.length) }
    if (menu == null || links.isEmpty()) {
        Text(text, modifier, color, style = style, maxLines = maxLines, overflow = overflow, inlineContent = inlineContent)
        return
    }
    val currentMenu by rememberUpdatedState(menu)
    val layout = remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    Text(text, modifier.pointerInput(text) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val result = layout.value ?: return@awaitEachGesture
            val offset = result.getOffsetForPosition(down.position)
            val link = links.firstOrNull { range ->
                // A cursor can land just after the last character when pressing its right half.
                (offset - 1..offset).any { it in range.start until range.end &&
                    result.getBoundingBox(it).contains(down.position) }
            }?.item as? LinkAnnotation.Url ?: return@awaitEachGesture
            // Skip the down pass consumed by Compose’s built-in link tap detector.
            awaitPointerEvent(PointerEventPass.Final)
            if (awaitLongPressOrCancellation(down.id) != null) {
                currentMenu(link.url)
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }
    }, color, style = style, maxLines = maxLines, overflow = overflow, inlineContent = inlineContent,
        onTextLayout = { layout.value = it })
}
