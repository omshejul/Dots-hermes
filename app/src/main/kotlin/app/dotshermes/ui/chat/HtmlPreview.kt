package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.dotshermes.R
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette

@Composable
internal fun RenderHtmlButton(onRender: () -> Unit) {
    Text(
        stringResource(R.string.html_render), style = MaterialTheme.typography.labelMedium,
        color = LocalDotPalette.current.deep,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onRender)
            .padding(horizontal = 10.dp, vertical = 10.dp),
    )
}

@Composable
internal fun HtmlPreview(block: MdBlock.Code, colors: MdColors, initialMode: HtmlPreviewMode) = key(block) {
    var mode by remember { mutableStateOf(initialMode) }
    var failed by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val palette = LocalDotPalette.current
    Column(Modifier.fillMaxWidth()) {
        if (failed) Text(stringResource(R.string.html_unavailable), color = colors.ink, style = MaterialTheme.typography.bodySmall)
        if (mode == HtmlPreviewMode.Source || failed) {
            CodeSource(block.copy(language = "html"), colors) {
                failed = false
                mode = HtmlPreviewMode.Render
            }
        } else {
            // Use the target palette. The chat animates accent colors without reloading the document.
            val document = remember(palette.id, Ink.dark) {
                htmlDocument(block.code, htmlTheme(DotPalettes.fromId(palette.id)))
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("HTML", style = MaterialTheme.typography.labelSmall, color = colors.ink.copy(alpha = .65f),
                    modifier = Modifier.weight(1f).padding(start = 8.dp))
                TextButton(onClick = { mode = HtmlPreviewMode.Source }) {
                    Text(stringResource(R.string.html_source), color = colors.link, style = MaterialTheme.typography.labelMedium)
                }
                IconButton(onClick = { expanded = true }) {
                    Icon(Icons.Rounded.Fullscreen, stringResource(R.string.html_fullscreen), tint = colors.ink)
                }
            }
            HtmlFrame(document, onFailure = { expanded = false; failed = true })
            if (expanded) FullScreenHtml(document) { expanded = false }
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
