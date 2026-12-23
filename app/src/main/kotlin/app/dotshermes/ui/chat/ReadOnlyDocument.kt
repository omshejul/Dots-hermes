package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.ui.theme.Ink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.csv.CSVFormat

// A file is data, even if a message with identical text would render an interactive card.
// Retain CommonMark typography but no URL actions, remote images, equations or checklist state.
internal fun documentMarkdown(text: String, colors: MdColors): List<MdBlock> {
    require(text.length <= 48_000)
    var budget = 600
    fun AnnotatedString.staticText() = AnnotatedString(text = this.text, spanStyles = spanStyles)
    fun clean(blocks: List<MdBlock>): List<MdBlock> = buildList {
        for (block in blocks) {
            require(--budget >= 0)
            when (block) {
                is MdBlock.Heading -> add(block.copy(text = block.text.staticText()))
                is MdBlock.Paragraph -> add(MdBlock.Paragraph(block.text.staticText()))
                is MdBlock.Quote -> add(MdBlock.Quote(clean(block.blocks)))
                is MdBlock.Code -> add(block.copy(previewAllowed = false))
                is MdBlock.Section -> {
                    add(MdBlock.Heading(3, block.title.staticText()))
                    addAll(clean(block.blocks))
                }
                is MdBlock.Bullets -> add(MdBlock.Bullets(block.items.map {
                    val marker = when (it.checked) { true -> "☑"; false -> "☐"; null -> it.marker }
                    it.copy(checked = null, marker = marker, blocks = clean(it.blocks))
                }))
                is MdBlock.Table -> {
                    val width = block.cells.firstOrNull()?.size ?: 0
                    require(width in 1..24 && block.cells.all { it.size == width })
                    budget -= width * block.cells.size
                    require(budget >= 0)
                    add(MdBlock.Table(block.cells.map { row -> row.map { it.staticText() } }))
                }
                MdBlock.Rule -> add(block)
            }
        }
    }
    return clean(parseMarkdown(text, colors))
}

// Bounded, literal cell values. No formula evaluation or fetching external references.
internal fun documentRows(text: String, delimiter: Char): List<List<String>> {
    val format = CSVFormat.RFC4180.builder().setDelimiter(delimiter).build()
    val rows = mutableListOf<List<String>>()
    var width = 0
    format.parse(text.removePrefix("\uFEFF").reader()).use { parser ->
        for (record in parser) {
            width = maxOf(width, record.size())
            require(width in 1..32 && rows.size < 2000 && width * (rows.size + 1) <= 12_000)
            require(record.all { it.length <= 2000 })
            rows.add(record.toList())
        }
    }
    return rows
}

private sealed interface DocumentBody {
    data class Rich(val blocks: List<MdBlock>) : DocumentBody
    data class Sheet(val rows: List<List<String>>) : DocumentBody
    data class Plain(val content: AnnotatedString, val source: Boolean = false) : DocumentBody
}

private val codeExtensions = setOf("kt", "kts", "java", "js", "json", "jsx", "ts", "tsx", "py", "php",
    "rs", "go", "rb", "c", "cpp", "c++", "cs", "swift", "css", "sh", "bash", "zsh", "xml", "sql",
    "yml", "yaml", "toml", "html", "htm", "log", "ini", "diff", "patch")

private fun readBody(name: String, text: String, colors: MdColors, dark: Boolean): DocumentBody {
    val ext = name.substringAfterLast('.', "").lowercase()
    return try {
        when (ext) {
            "md", "mdx", "markdown", "mdown" -> DocumentBody.Rich(documentMarkdown(text, colors))
            "csv", "tsv" -> DocumentBody.Sheet(documentRows(text, if (ext == "csv") ',' else '\t'))
            in codeExtensions -> DocumentBody.Plain(
                if (text.length <= 16_000) highlightCode(MdBlock.Code(ext, text), dark) else AnnotatedString(text),
                source = true,
            )
            else -> DocumentBody.Plain(AnnotatedString(text))
        }
    } catch (_: Exception) {
        // A malformed or very large table should still open as readable source.
        DocumentBody.Plain(AnnotatedString(text), source = true)
    }
}

@Composable
internal fun ReadOnlyDocument(name: String, text: String, modifier: Modifier = Modifier) {
    val colors = MdColors(Ink.Primary, MaterialTheme.colorScheme.secondary)
    val dark = Ink.dark
    // Changing files must not keep the previous note around during parsing or restore it via a Bundle.
    key(name, text) {
        val body by produceState<DocumentBody?>(null, colors, dark) {
            value = withContext(Dispatchers.Default) { readBody(name, text, colors, dark) }
        }
        var source by remember { mutableStateOf(false) }
        Column(modifier.fillMaxSize()) {
            val current = body
            if (current != null && current !is DocumentBody.Plain && text.isNotBlank()) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).selectableGroup()
                    .clip(RoundedCornerShape(14.dp)).background(Ink.Fill).padding(3.dp)) {
                    for (raw in listOf(false, true)) {
                        val active = source == raw
                        Box(Modifier.weight(1f).clip(RoundedCornerShape(11.dp))
                            .then(if (active) Modifier.background(Ink.Raised) else Modifier)
                            .selectable(active, role = Role.Tab) { source = raw }
                            .heightIn(min = 42.dp), contentAlignment = Alignment.Center) {
                            Text(if (raw) "Source" else if (current is DocumentBody.Sheet) "Table" else "Preview",
                                style = MaterialTheme.typography.labelLarge, color = Ink.Primary,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                        }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    text.isBlank() -> Text("This file is empty", color = Ink.Secondary)
                    current == null -> CircularProgressIndicator()
                    source -> DocumentText(AnnotatedString(text), true)
                    current is DocumentBody.Rich -> SelectionContainer {
                        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(current.blocks) { MarkdownText(listOf(it), colors, "document") }
                        }
                    }
                    current is DocumentBody.Sheet -> DocumentSheet(current.rows)
                    current is DocumentBody.Plain -> DocumentText(current.content, current.source)
                }
            }
        }
    }
}

// Avoid one enormous Android text layout. Prefer whole lines, never split a UTF-16 surrogate pair.
internal fun documentChunks(content: AnnotatedString): List<AnnotatedString> = buildList {
    var from = 0
    while (from < content.length) {
        var end = minOf(from + 4096, content.length)
        if (end < content.length) {
            val line = content.text.lastIndexOf('\n', end - 1)
            if (line > from + 2048) end = line + 1
            if (content[end - 1].isHighSurrogate()) end--
        }
        add(content.subSequence(from, end))
        from = end
    }
}

@Composable
private fun DocumentText(content: AnnotatedString, source: Boolean) {
    val parts = remember(content) { documentChunks(content) }
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(18.dp)) {
            items(parts) { part ->
                Text(part, color = Ink.Primary, style = if (source) MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 21.sp,
                ) else MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun DocumentSheet(rows: List<List<String>>) {
    val widths = remember(rows) {
        List(rows.maxOfOrNull { it.size } ?: 0) { column ->
            (rows.maxOf { it.getOrNull(column)?.length ?: 0 } * 8 + 28).coerceIn(88, 256)
        }
    }
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())
            .width((widths.sum() + 32).dp), contentPadding = PaddingValues(16.dp)) {
            items(rows.size) { index ->
                Row(Modifier.background(if (index == 0) MaterialTheme.colorScheme.primaryContainer
                    else if (index % 2 == 0) Ink.Fill else Ink.Surface)) {
                    widths.forEachIndexed { c, width ->
                        Text(rows[index].getOrNull(c).orEmpty(), Modifier.width(width.dp).padding(10.dp),
                            style = MaterialTheme.typography.bodyMedium, color = Ink.Primary,
                            fontWeight = if (index == 0) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}
