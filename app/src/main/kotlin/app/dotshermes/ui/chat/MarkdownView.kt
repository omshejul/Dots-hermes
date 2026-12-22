package app.dotshermes.ui.chat

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.R
import app.dotshermes.ui.theme.Ink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun MarkdownText(blocks: List<MdBlock>, colors: MdColors, messageId: String) {
    val body = MaterialTheme.typography.bodyLarge.copy(color = colors.ink)
    val selectionColors = TextSelectionColors(colors.link, colors.ink.copy(alpha = 0.28f))
    CompositionLocalProvider(LocalTextSelectionColors provides selectionColors) {
        Blocks(blocks, colors, body, messageId)
    }
}

@Composable
private fun Blocks(blocks: List<MdBlock>, colors: MdColors, body: TextStyle, messageId: String) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (block in blocks) when (block) {
            is MdBlock.Paragraph -> Inline(block.text, colors, body)
            is MdBlock.Heading -> Column(
                Modifier.padding(top = if (block.level <= 2) 4.dp else 0.dp).semantics { heading() },
            ) {
                Inline(block.text, colors, body.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontSize = when (block.level) { 1 -> 21.sp; 2 -> 19.sp; 3 -> 17.sp; else -> body.fontSize },
                ))
            }
            is MdBlock.Bullets -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (item in block.items) {
                    Row(Modifier.padding(start = (item.depth.coerceAtMost(4) * 14).dp)) {
                        if (item.checked == null) {
                            Text(if (item.marker == "•" && item.depth > 0) "◦" else item.marker, style = body,
                                modifier = Modifier.widthIn(min = 20.dp).padding(end = 5.dp))
                        } else TaskCheckbox(item, colors, messageId)
                        Box(Modifier.weight(1f, fill = false).padding(top = if (item.checked == null) 0.dp else 12.dp)) {
                            Blocks(item.blocks, colors, body, messageId)
                        }
                    }
                }
            }
            is MdBlock.Quote -> Box(Modifier.drawBehind {
                drawLine(colors.ink.copy(alpha = .3f), Offset.Zero, Offset(0f, size.height), 5.dp.toPx())
            }.padding(start = 12.dp)) {
                Blocks(block.blocks, colors, body.copy(color = colors.ink.copy(alpha = .85f)), messageId)
            }
            is MdBlock.Code -> CodeBlock(block, colors)
            is MdBlock.Table -> TableBlock(block, colors, body)
            is MdBlock.Section -> {
                var open by rememberSaveable(messageId, block.title.text, block.open) { mutableStateOf(block.open) }
                Row(Modifier.semantics { stateDescription = if (open) "Expanded" else "Collapsed" }
                    .clickable(role = Role.Button) { open = !open }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(block.title, style = body.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.weight(1f, fill = false))
                    Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = colors.link)
                }
                if (open) Blocks(block.blocks, colors, body, messageId)
            }
            MdBlock.Rule -> Box(Modifier.fillMaxWidth().height(1.dp).background(colors.ink.copy(alpha = 0.15f)))
        }
    }
}

@Composable
private fun TaskCheckbox(item: MdBlock.ListItem, colors: MdColors, messageId: String) {
    val tick = rememberChatTick()
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("chat-checklists", Context.MODE_PRIVATE) }
    // A source offset disambiguates repeated labels and stays stable while the reply grows.
    val key = "$messageId/${item.offset}"
    var checked by remember(key, item.checked) { mutableStateOf(prefs.getBoolean(key, item.checked == true)) }
    val label = remember(item) { item.blocks.preview().text.take(120).ifBlank { "Task" } }
    Checkbox(
        checked, onCheckedChange = {
            checked = it
            tick()
            prefs.edit().putBoolean(key, it).apply()
        },
        colors = CheckboxDefaults.colors(checkedColor = colors.link, uncheckedColor = colors.ink.copy(alpha = .7f)),
        modifier = Modifier.semantics { contentDescription = label },
    )
}

@Composable
private fun Inline(value: AnnotatedString, colors: MdColors, style: TextStyle) {
    val embeds = remember(value) {
        (value.getStringAnnotations(IMAGE, 0, value.length) +
            value.getStringAnnotations(DISPLAY_EQUATION, 0, value.length)).sortedBy { it.start }
    }
    if (embeds.isEmpty()) {
        FormulaText(value, style)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        var from = 0
        for (embed in embeds) {
            value.subSequence(from, embed.start).trimLines().takeIf { it.isNotBlank() }?.let { FormulaText(it, style) }
            val part = value.subSequence(embed.start, embed.end)
            if (embed.tag == IMAGE) RemoteImage(embed.item, part.text, colors)
            else FormulaText(part, style, display = true)
            from = embed.end
        }
        value.subSequence(from, value.length).trimLines().takeIf { it.isNotBlank() }?.let { FormulaText(it, style) }
    }
}

// Parse first, collapse second. A shortened link label still carries the complete destination.
// Keep the preview inert for images, code previews and tasks.
internal fun List<MdBlock>.preview(): AnnotatedString = buildAnnotatedString {
    fun add(blocks: List<MdBlock>) {
        for (block in blocks) {
            if (length > 360) break
            if (length > 0) append('\n')
            when (block) {
                is MdBlock.Paragraph -> append(block.text)
                is MdBlock.Heading -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(block.text) }
                is MdBlock.Bullets -> for (item in block.items) {
                    if (length > 360) break
                    append(when (item.checked) { null -> item.marker; true -> "☑"; false -> "☐" } + " ")
                    append(item.blocks.preview())
                    append('\n')
                }
                is MdBlock.Quote -> add(block.blocks)
                is MdBlock.Table -> for (row in block.cells) {
                    if (length > 360) break
                    row.forEachIndexed { i, cell -> if (i > 0) append("  |  "); append(cell) }
                    append('\n')
                }
                is MdBlock.Section -> append(block.title)
                is MdBlock.Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(block.code) }
                MdBlock.Rule -> Unit
            }
        }
    }
    add(this@preview)
}.shortPreview()

internal fun AnnotatedString.shortPreview(): AnnotatedString {
    if (length <= 360) return this
    var end = 360
    if (text[end - 1].isHighSurrogate()) end--
    return subSequence(0, end) + AnnotatedString("…")
}

/** Bloc de code : défile horizontalement (pas de retour à la ligne qui casserait l'indentation), bouton copier. */
@Composable
internal fun CodeBlock(block: MdBlock.Code, colors: MdColors) {
    when {
        block.isHtml -> HtmlPreview(block.code)
        block.cardFence -> Text(stringResource(R.string.html_unavailable), color = Ink.Secondary)
        else -> CodeSource(block, colors)
    }
}

@Composable
private fun CodeSource(block: MdBlock.Code, colors: MdColors) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(block.code) { mutableStateOf(false) }
    if (copied) LaunchedEffect(Unit) { delay(1_500); copied = false }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.ink.copy(alpha = 0.07f))) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(block.language.ifBlank { "code" }, style = MaterialTheme.typography.labelSmall, color = colors.ink.copy(alpha = 0.55f), modifier = Modifier.weight(1f))
            Row(
                Modifier.clip(RoundedCornerShape(8.dp)).clickable { clipboard.setText(AnnotatedString(block.code)); copied = true }.padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy, stringResource(R.string.code_copy), tint = colors.ink.copy(alpha = 0.6f), modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(if (copied) R.string.code_copied else R.string.code_copy), style = MaterialTheme.typography.labelSmall, color = colors.ink.copy(alpha = 0.6f))
            }
        }
        val dark = Ink.dark
        var highlighted by remember(block, dark) { mutableStateOf(AnnotatedString(block.code)) }
        LaunchedEffect(block, dark) {
            highlighted = withContext(Dispatchers.Default) { highlightCode(block, dark) }
        }
        Text(
            highlighted,
            style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp, color = colors.ink),
            // A single minified line can exceed Compose's maximum width. Only wrap beyond that safety margin.
            modifier = Modifier.horizontalScroll(rememberScrollState()).widthIn(max = 4096.dp)
                .padding(start = 12.dp, end = 12.dp, bottom = 10.dp, top = 2.dp),
        )
    }
}

/** Tableau : colonnes à largeur fixe (calculée sur le contenu) pour rester alignées, défilement horizontal. */
@Composable
private fun TableBlock(table: MdBlock.Table, colors: MdColors, body: TextStyle) {
    val widths = remember(table) {
        table.cells.first().indices.map { c ->
            val longest = table.cells.maxOf { it[c].length }
            (longest * 7.5f + 20f).coerceIn(64f, 220f)
        }
    }
    val line = colors.ink.copy(alpha = 0.14f)
    val cell = body.copy(fontSize = 14.sp, lineHeight = 19.sp)
    Box(Modifier.horizontalScroll(rememberScrollState())) {
        Column(Modifier.clip(RoundedCornerShape(10.dp)).border(1.dp, line, RoundedCornerShape(10.dp))) {
            table.cells.forEachIndexed { r, row ->
                Row(Modifier.background(if (r == 0) colors.ink.copy(alpha = 0.06f) else Color.Transparent)) {
                    row.forEachIndexed { c, value ->
                        Column(Modifier.width(widths[c].dp).padding(horizontal = 10.dp, vertical = 7.dp)) {
                            Inline(value, colors, if (r == 0) cell.copy(fontWeight = FontWeight.SemiBold) else cell)
                        }
                    }
                }
                if (r < table.cells.lastIndex) Box(Modifier.width(widths.sum().dp).height(1.dp).background(line))
            }
        }
    }
}
