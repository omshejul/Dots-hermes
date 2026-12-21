package app.dotshermes.ui.chat

internal data class NotificationCardText(val caption: String, val html: String?)

// Push previews can lose their fences or end in the middle of a tag. These markers
// only suppress source in the notification. Chat's parser decides what can render.
private val cardSyntax = Regex(
    """(?im)(?:```|~~~)[ \t]*html\b|^[ \t>]*html-preview\b|<!doctype\b|<!--|""" +
        """(?<!\w)</?[a-z][a-z0-9-]*(?=[\s>…]|/>|$)"""
)
private val cardTitle = Regex("""(?i)<title(?:\s+[^<>]*)?>([^<>]{1,256})</title\s*>""")

internal fun notificationCardText(body: String): NotificationCardText? {
    if (!cardSyntax.containsMatchIn(body)) return null
    val blocks = parseMarkdown(body)
    val card = blocks.filterIsInstance<MdBlock.Code>().firstOrNull { it.isHtml }
    val caption = blocks.firstOrNull().captionLine()
        ?: card?.let { blocks.getOrNull(blocks.indexOf(it) + 1).captionLine() }
        ?: cardTitle.find(card?.code ?: body)?.groupValues?.get(1)?.let {
            parseMarkdown(it).firstOrNull().captionLine()
        }
        ?: "View card in chat"
    return NotificationCardText(caption, card?.code?.takeIf { it.isCardContent() })
}

private fun MdBlock?.captionLine(): String? {
    val line = when (this) {
        is MdBlock.Paragraph -> text.text
        is MdBlock.Heading -> text.text
        else -> return null
    }.lineSequence().first().trim()
    if (line.isBlank() || line.equals("html", true) || line.contains("html-preview", true) ||
        line.contains("~~~") || line.any { it in "<>{}`" }) return null
    return if (line.length <= 120) line else line.take(119).trimEnd { it.isWhitespace() || it.isHighSurrogate() } + "…"
}
