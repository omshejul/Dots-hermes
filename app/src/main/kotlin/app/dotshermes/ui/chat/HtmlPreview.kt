package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.dotshermes.R
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette

@Composable
internal fun HtmlPreview(source: String, inViewer: Boolean = false) = key(source) {
    var failed by remember { mutableStateOf(!source.isCardContent()) }
    if (failed) {
        Text(stringResource(R.string.html_unavailable), color = Ink.Secondary, style = MaterialTheme.typography.bodySmall)
    } else {
        // The chat animates accent colors. Use the target palette to avoid reloading the document.
        val palette = LocalDotPalette.current
        val fontScale = LocalDensity.current.fontScale
        val theme = remember(palette.id, Ink.dark, fontScale) {
            htmlTheme(DotPalettes.fromId(palette.id), dark = Ink.dark, fontScale = fontScale)
        }
        val document = remember(theme, inViewer) { htmlDocument(source, theme, inline = !inViewer) }
        val expanded = LocalCardMenu.current?.expanded.takeUnless { inViewer }
        HtmlFrame(document, onFailure = { expanded?.value = false; failed = true }, zoom = if (inViewer) 100 else null)
        if (expanded?.value == true) {
            val fullDocument = remember(theme) { htmlDocument(source, theme) }
            FullScreenHtml(fullDocument) { expanded.value = false }
        }
    }
}

@Composable
internal fun HtmlFooter(footer: (@Composable () -> Unit)?, avoidJump: Boolean, expand: () -> Unit) {
    // With the bubble's 14 dp inset this clears the floating 48 dp jump button by 6 dp.
    Row(Modifier.fillMaxWidth().padding(end = if (avoidJump) 40.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { footer?.invoke() }
        IconButton(onClick = expand, modifier = Modifier.size(48.dp)) {
            Box(Modifier.size(34.dp).background(Ink.Primary.copy(alpha = .08f), CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Fullscreen, stringResource(R.string.html_fullscreen), Modifier.size(22.dp), tint = Ink.Primary)
            }
        }
    }
}

@Composable
private fun FullScreenHtml(document: String, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var zoom by remember { mutableIntStateOf(100) }
        Column(Modifier.fillMaxSize().background(Ink.AgentBubble).systemBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { zoom -= 25 }, enabled = zoom > 50) {
                    Icon(Icons.Rounded.Remove, stringResource(R.string.html_zoom_out))
                }
                TextButton(onClick = { zoom = 100 }) { Text("$zoom%", color = Ink.Primary) }
                IconButton(onClick = { zoom += 25 }, enabled = zoom < 200) {
                    Icon(Icons.Rounded.Add, stringResource(R.string.html_zoom_in))
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = close) { Icon(Icons.Rounded.Close, stringResource(R.string.action_close), tint = Ink.Primary) }
            }
            HtmlFrame(document, onFailure = close, zoom = zoom)
        }
    }
}
