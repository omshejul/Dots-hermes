package app.dotshermes.ui.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.commonmark.node.CustomNode
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.beta.Scanner

private val webPrefix = Regex("""(?:https?://|www\.)""", RegexOption.IGNORE_CASE)
private val forbidden = Regex("""[\p{Cc}\p{Cf}\s\\<>"]""")

/** Validate without round-tripping through a URL formatter. Escapes and query order may be signed. */
internal fun webTarget(value: String): String? {
    if (!webPrefix.matchesAt(value, 0) || forbidden.containsMatchIn(value)) return null
    val url = if (value.startsWith("www.", true)) "https://$value" else value
    val authority = url.substringAfter("://").takeWhile { it !in "/?#" }
    if (authority.isEmpty() || '@' in authority || authority.endsWith(':')) return null
    val parsed = url.toHttpUrlOrNull() ?: return null
    if (parsed.host.trimEnd('.').equals("www", true)) return null
    return url
}

internal fun webLink(target: String, color: Color) = LinkAnnotation.Url(
    target, TextLinkStyles(SpanStyle(color = color, textDecoration = TextDecoration.Underline)),
)

private fun boundary(c: Char) = c.isWhitespace() || c in "\u0000([{'\"<“‘*_~>"
private fun terminator(c: Char) = c.isWhitespace() || c in "<>\"`“”‘’" || c.isISOControl()

// Consume the URL as a single token before Markdown sees underscores, ampersands or tildes.
private fun String.linkEnd(before: Char): Int {
    var round = 0
    var square = 0
    var curly = 0
    var end = length
    for (i in indices) {
        when (this[i]) {
            '(' -> round++
            '[' -> square++
            '{' -> curly++
            ')' -> round--
            ']' -> square--
            '}' -> curly--
        }
        if (round < 0 || square < 0 || curly < 0) {
            end = i
            break
        }
    }
    while (end > 0 && (this[end - 1] in ".,;:!?'。，、！？" ||
            (before in "*_~" && this[end - 1] == before))) end--
    return end
}

/** User text and captions retain every character, including markup and trailing punctuation. */
internal fun linkedText(text: String, color: Color): AnnotatedString = buildAnnotatedString {
    append(text)
    var next = 0
    while (next < text.length) {
        val match = webPrefix.find(text, next) ?: break
        val start = match.range.first
        val before = text.getOrNull(start - 1) ?: '\u0000'
        next = match.range.last + 1
        if (!boundary(before)) continue
        while (next < text.length && !terminator(text[next])) next++
        val candidate = text.substring(start, next)
        val end = start + candidate.linkEnd(before)
        val target = webTarget(text.substring(start, end)) ?: continue
        addLink(webLink(target, color), start, end)
        next = end
    }
}

internal class BareLink(val label: String, val target: String) : CustomNode()

internal object BareLinkParser : InlineContentParserFactory {
    override fun getTriggerCharacters() = setOf('h', 'H', 'w', 'W')
    override fun create() = InlineContentParser { state -> parse(state.scanner()) }

    private fun parse(scanner: Scanner): ParsedInline? {
        val before = scanner.peekPreviousCodePoint().toChar()
        if (!boundary(before)) return null
        val start = scanner.position()
        // Only inspect the prefix first so ordinary words stay cheap to parse.
        repeat(4) {
            if (!scanner.hasNext() || terminator(scanner.peek())) return null
            scanner.next()
        }
        if (scanner.getSource(start, scanner.position()).content.lowercase() !in prefixes) return null
        while (scanner.hasNext() && !terminator(scanner.peek())) scanner.next()
        val token = scanner.getSource(start, scanner.position()).content
        val label = token.take(token.linkEnd(before))
        val target = webTarget(label) ?: return null
        if (token.length != label.length) {
            scanner.setPosition(start)
            repeat(label.length) { scanner.next() }
        }
        return ParsedInline.of(BareLink(label, target), scanner.position())
    }

    private val prefixes = setOf("http", "www.")
}
