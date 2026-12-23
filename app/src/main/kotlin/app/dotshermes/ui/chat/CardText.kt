package app.dotshermes.ui.chat

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

// Read the same static cells the phone displays, including cards saved before this version.
// No second model response, running scripts, or loading remote content.
internal fun cardWhatsAppText(source: String): String {
    val body = Jsoup.parse(source).body()
    body.select("style,script,template,noscript,[hidden],[aria-hidden=true],svg:not(:has(text))").remove()
    fun bold(s: String) = if (s.isBlank()) "" else "*$s*"
    fun Element.line(value: String) = replaceWith(TextNode("\n$value\n"))

    // Keep both option names attached to the right values when WhatsApp wraps narrow lines.
    for (table in body.select("table")) {
        val rows = table.select("tr").map { row -> row.children().map { it.text() } }
        val names = rows.firstOrNull() ?: continue
        if (names.size == 3 && names.first().isBlank() && rows.all { it.size == 3 }) {
            table.line((1..2).joinToString("\n\n") { i ->
                bold(names[i]) + "\n" + rows.drop(1).joinToString("\n") { it[0] + "  " + it[i] }
            })
        } else {
            table.line(rows.joinToString("\n") { it.joinToString(" | ") })
        }
    }
    for (row in body.select(".line, .facts > div")) {
        val label = row.firstElementChild() ?: continue
        label.replaceWith(TextNode(bold(label.text()) + "  "))
        val gap = if (row.hasClass("sum")) "\n" else ""
        row.replaceWith(TextNode(gap + row.wholeText() + "\n"))
    }
    for (label in body.select(".stops > aside")) {
        label.replaceWith(TextNode("\n" + bold(label.text()) + "  "))
    }
    for (take in body.select(".take")) take.before(TextNode("\n"))
    for (note in body.select(".stop > aside")) note.before(TextNode("\n  "))
    for (time in body.select(".when time + time")) time.before(TextNode("  "))
    for (title in body.select("h1,h2,h3,h4,h5,h6")) title.line(bold(title.text()) + "\n")
    for (item in body.select("li")) item.prependText("• ")
    for (block in body.select("div:not(.stop),p,address,section,article,li,br,dt,dd,figcaption")) {
        block.after(TextNode("\n"))
    }
    return body.wholeText().trim().replace(Regex("\\n{3,}"), "\n\n")
}
