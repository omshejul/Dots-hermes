package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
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
        val document = remember(palette.id, Ink.dark) {
            htmlDocument(source, htmlTheme(DotPalettes.fromId(palette.id)))
        }
        val expanded = LocalCardMenu.current?.expanded
        HtmlFrame(document, onFailure = { expanded?.value = false; failed = true }, zoom = if (inViewer) 100 else null)
        if (expanded?.value == true) FullScreenHtml(document) { expanded.value = false }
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
