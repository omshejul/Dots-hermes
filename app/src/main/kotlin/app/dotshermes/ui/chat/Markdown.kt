package app.dotshermes.ui.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.*
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

data class MdColors(val ink: Color, val link: Color, val codeBackground: Color = ink.copy(alpha = .09f))

sealed interface MdBlock {
    data class Heading(val level: Int, val text: AnnotatedString) : MdBlock {
        constructor(level: Int, text: String) : this(level, AnnotatedString(text))
    }
    data class Paragraph(val text: AnnotatedString) : MdBlock {
        constructor(text: String) : this(AnnotatedString(text))
    }
    data class ListItem(val depth: Int, val marker: String, val blocks: List<MdBlock>, val checked: Boolean?, val offset: Int)
    data class Bullets(val items: List<ListItem>) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock {
        constructor(text: String) : this(listOf(Paragraph(text)))
    }
    data class Code(
        val language: String, val code: String, val closed: Boolean = true, val previewAllowed: Boolean = true,
    ) : MdBlock {
        val cardFence get() = previewAllowed && (language.equals("html", true) || language.equals("html-preview", true))
        val isHtml get() = closed && cardFence
    }
    data class Table(val cells: List<List<AnnotatedString>>) : MdBlock {
        constructor(header: List<String>, rows: List<List<String>>) :
            this((listOf(header) + rows).map { row -> row.map { AnnotatedString(it) } })
    }
    data class Section(val title: AnnotatedString, val blocks: List<MdBlock>, val open: Boolean) : MdBlock
    data object Rule : MdBlock
}

// Keep raw HTML inert. Inline HTML tokens let us recognize disclosure elements without
// interpreting other HTML or touching code, backtick spans, quoted examples or escaped tags.
private val parser = Parser.builder()
    .enabledBlockTypes(setOf(BlockQuote::class.java, Heading::class.java, FencedCodeBlock::class.java,
        ThematicBreak::class.java, ListBlock::class.java, IndentedCodeBlock::class.java))
    .extensions(listOf(TablesExtension.builder().maxCells(2_048).build(),
        StrikethroughExtension.create(), TaskListItemsExtension.create()))
    .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
    .maxOpenBlockParsers(16)
    .maxInlineNesting(32)
    .customInlineContentParserFactory(BareLinkParser)
    .customInlineContentParserFactory(EquationParser)
    .build()

private fun Node.children() = generateSequence(firstChild) { it.next }

internal const val IMAGE = "chat-image"
internal const val EQUATION = "chat-equation"
internal const val DISPLAY_EQUATION = "chat-display-equation"

private fun AnnotatedString.Builder.appendNode(node: Node, colors: MdColors?, allowLink: Boolean = true) {
    fun children() {
        node.children().forEach { appendNode(it, colors, allowLink) }
    }
    fun styled(style: SpanStyle, marker: String) {
        if (colors == null) {
            append(marker)
            children()
            append(marker)
        } else withStyle(style) { children() }
    }
    when (node) {
        is Text -> append(node.literal)
        is SoftLineBreak, is HardLineBreak -> append('\n')
        is HtmlInline -> append(node.literal)
        is StrongEmphasis -> styled(SpanStyle(fontWeight = FontWeight.SemiBold), if (node.parent is Emphasis) "_" else "*")
        is Emphasis -> {
            val marker = if (node.firstChild is StrongEmphasis) "*" else node.openingDelimiter
            styled(SpanStyle(fontStyle = FontStyle.Italic), marker)
        }
        is Strikethrough -> styled(SpanStyle(textDecoration = TextDecoration.LineThrough), "~")
        is Code -> if (colors == null) append("`${node.literal}`")
            else withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = colors.codeBackground)) { append(node.literal) }
        is BareLink -> {
            val start = length
            append(node.label)
            if (allowLink && colors != null) addLink(webLink(node.target, colors.link), start, length)
        }
        is Link, is Image -> {
            val destination = if (node is Link) node.destination else (node as Image).destination
            val target = webTarget(destination)
            val start = length
            val label = buildAnnotatedString {
                node.children().forEach { appendNode(it, colors, allowLink = false) }
                if (length == 0) append(if (node is Image) "Image" else destination)
            }
            append(label)
            when {
                colors == null -> if (label.text != destination) append(" $destination")
                node is Image && allowLink && target != null && imageOriginAllowed(target.toHttpUrl()) ->
                    addStringAnnotation(IMAGE, target, start, length)
                node is Link && allowLink && target != null ->
                    addLink(webLink(target, colors.link), start, length)
            }
        }
        is Equation -> {
            val start = length
            append(node.source)
            if (colors != null && allowLink) addStringAnnotation(
                if (node.display) DISPLAY_EQUATION else EQUATION, node.latex, start, length,
            )
        }
    }
}

fun parseMarkdown(
    text: String,
    colors: MdColors = MdColors(Color.Black, Color.Blue),
    isFinal: Boolean = true,
): List<MdBlock> = DocumentReader(text, colors, isFinal).read()

// Only offsets supplied by the Markdown task parser may toggle a marker.
internal fun checklistText(source: String, toggles: Set<Int>): String {
    if (toggles.isEmpty()) return source
    val text = StringBuilder(source)
    for (offset in toggles) {
        if (offset !in source.indices) continue
        val match = taskPrefix.matchAt(source, offset) ?: continue
        val index = match.range.last - 1
        text[index] = if (source[index] == ' ') 'x' else ' '
    }
    return text.toString()
}

private val taskPrefix = Regex("""[ \t]*(?:[-+*]|[0-9]{1,9}[.)])[ \t]+\[[ xX]\]""")
private val orderedMarker = Regex("""[ \t]*([0-9]{1,9}[.)])""")
private val detailStart = Regex("""<details(?:\s+(open))?\s*>""", RegexOption.IGNORE_CASE)

private class DocumentReader(val source: String, val colors: MdColors?, val isFinal: Boolean) {
    private var previewClaimed = false

    private fun fence(node: FencedCodeBlock, inSection: Boolean): MdBlock {
        // CommonMark decodes entities in info strings. Only the exact literal tag is an opt-in.
        val opening = node.sourceSpans.first()
        val info = source.substring(opening.inputIndex, opening.inputIndex + opening.length)
            .trimStart().drop(node.openingFenceLength).trim()
        val block = MdBlock.Code(
            language = node.info.takeWhile { !it.isWhitespace() },
            code = node.literal.removeSuffix("\n"),
            closed = isFinal && node.closingFenceLength != null,
            previewAllowed = node.parent is Document && !inSection && !previewClaimed &&
                info == node.info && info.none { it.isWhitespace() },
        )
        // Don't flash the markup or start a renderer while a card is streaming.
        if (!isFinal && block.cardFence) return MdBlock.Paragraph("…")
        if (block.isHtml) previewClaimed = true
        return block
    }

    fun read(): List<MdBlock> = try {
        blocks(parser.parse(source).children()).ifEmpty {
            if (source.isBlank()) emptyList() else listOf(MdBlock.Paragraph(source))
        }
    } catch (_: IllegalArgumentException) {
        // Oversized tables exceed the parser's budget. All of the original text stays available.
        listOf(MdBlock.Paragraph(if (colors == null) AnnotatedString(source) else linkedText(source, colors.link)))
    }

    private fun inline(node: Node) = buildAnnotatedString {
        node.children().forEach { appendNode(it, colors) }
    }

    private class Disclosure(val parent: MutableList<MdBlock>, val open: Boolean) {
        val content = mutableListOf<MdBlock>()
        var title = AnnotatedString("Details")
        var summary = false
    }

    private fun blocks(nodes: Sequence<Node>, depth: Int = 0): List<MdBlock> {
        val sections = ArrayDeque<Disclosure>()
        var result = mutableListOf<MdBlock>()
        val items = mutableListOf<MdBlock.ListItem>()
        fun flushItems() {
            if (items.isEmpty()) return
            result.add(MdBlock.Bullets(items.toList()))
            items.clear()
        }
        fun closeSection(incomplete: Boolean) {
            val section = sections.removeLast()
            result = section.parent
            result.add(MdBlock.Section(section.title, section.content, incomplete || section.open))
        }
        fun paragraph(node: Paragraph) {
            var line = AnnotatedString.Builder()
            fun flush() {
                val value = line.toAnnotatedString()
                line = AnnotatedString.Builder()
                if (value.isBlank()) return
                val section = sections.lastOrNull()
                if (section?.summary == true) section.title = value.trimLines()
                else result.add(MdBlock.Paragraph(value.trimLines()))
            }
            for (part in node.children()) {
                val tag = (part as? HtmlInline)?.literal
                val start = tag?.let { detailStart.matchEntire(it) }
                when {
                    start != null && sections.size < 8 -> {
                        flush()
                        val section = Disclosure(result, start.groupValues[1].isNotEmpty())
                        sections.add(section)
                        result = section.content
                    }
                    tag.equals("</details>", true) && sections.isNotEmpty() -> {
                        flush()
                        closeSection(false)
                    }
                    (tag.equals("<summary>", true) || tag.equals("</summary>", true)) && sections.isNotEmpty() -> {
                        flush()
                        sections.last().summary = tag.equals("<summary>", true)
                    }
                    else -> line.appendNode(part, colors)
                }
            }
            flush()
        }
        for (node in nodes) {
            if (node !is ListBlock) flushItems()
            when (node) {
                is Paragraph -> paragraph(node)
                is Heading -> result.add(MdBlock.Heading(node.level, inline(node)))
                is BlockQuote -> result.add(MdBlock.Quote(blocks(node.children(), depth)))
                is ThematicBreak -> result.add(MdBlock.Rule)
                is ListBlock -> {
                    val start = (node as? OrderedList)?.markerStartNumber
                    node.children().forEachIndexed { index, item ->
                        val checked = (item.firstChild as? TaskListItemMarker)?.isChecked
                        val offset = item.sourceSpans.firstOrNull()?.inputIndex ?: index
                        val marker = if (start == null) "•" else
                            orderedMarker.matchAt(source, offset)?.groupValues?.get(1) ?: "${start + index}."
                        val content = blocks(item.children(), depth + 1)
                        val first = content.takeWhile { it !is MdBlock.Bullets }
                        items.add(MdBlock.ListItem(depth, marker, first, checked, offset))
                        for (child in content.drop(first.size)) {
                            if (child is MdBlock.Bullets) items.addAll(child.items)
                            else items.add(MdBlock.ListItem(depth, "", listOf(child), null, offset))
                        }
                    }
                }
                is FencedCodeBlock -> result.add(fence(node, sections.isNotEmpty()))
                is IndentedCodeBlock -> result.add(MdBlock.Code("", node.literal.removeSuffix("\n")))
                is TableBlock -> result.add(MdBlock.Table(node.children().flatMap { it.children() }.map { row ->
                    val cells = row.children().map { inline(it) }.toMutableList()
                    // GFM discards excess cells. Keep a model's stray pipe and its trailing data.
                    val end = row.lastChild.sourceSpans.lastOrNull()
                    val span = row.sourceSpans.firstOrNull()
                    if (end != null && span != null) {
                        val extra = source.substring(end.inputIndex + end.length, span.inputIndex + span.length)
                            .trim().removeSuffix("|").trim()
                        if (extra.isNotEmpty()) cells[cells.lastIndex] = cells.last() +
                            if (colors == null) AnnotatedString(" $extra") else linkedText(" $extra", colors.link)
                    }
                    cells
                }.toList()))
            }
        }
        flushItems()
        while (sections.isNotEmpty()) closeSection(true)
        return result
    }
}

internal fun AnnotatedString.trimLines(): AnnotatedString =
    if (isBlank() || (first() != '\n' && last() != '\n')) this
    else subSequence(indexOfFirst { it != '\n' }, indexOfLast { it != '\n' } + 1)

internal fun List<MdBlock>.hasHtmlPreview(): Boolean = any { it is MdBlock.Code && it.isHtml }

internal fun whatsAppText(text: String): String {
    val blocks = DocumentReader(text, colors = null, isFinal = true).read()
    // Export just the card, like Share as image. Exclude the rest of the conversation.
    val card = blocks.filterIsInstance<MdBlock.Code>().firstOrNull { it.isHtml }
    return if (card != null) cardWhatsAppText(card.code) else blocks.whatsApp().ifBlank { text }
}

private fun List<MdBlock>.whatsApp(): String = filterNot { it is MdBlock.Rule }.joinToString("\n\n") { block ->
    when (block) {
        is MdBlock.Heading -> "*" + block.text.text.trim('*') + "*"
        is MdBlock.Paragraph -> block.text.text
        is MdBlock.Quote -> block.blocks.whatsApp().prependIndent("> ")
        is MdBlock.Bullets -> block.items.joinToString("\n") {
            val prefix = when (it.checked) {
                true -> "✅"
                false -> "☐"
                null -> if (it.marker == "•") "-" else it.marker
            }
            "  ".repeat(it.depth) + prefix + " " + it.blocks.whatsApp()
        }
        is MdBlock.Code -> "```\n" + block.code + "\n```"
        is MdBlock.Table -> block.cells.drop(1).joinToString("\n\n") { row ->
            block.cells.first().zip(row).joinToString("\n") { (key, value) ->
                "*" + key.text.trim('*') + "* " + value.text
            }
        }.ifEmpty { block.cells.first().joinToString(" | ") }
        is MdBlock.Section -> "*" + block.title + "*\n" + block.blocks.whatsApp()
        MdBlock.Rule -> ""
    }
}
