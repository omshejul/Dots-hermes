package app.dotshermes.data.gateway

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class PreviewLink(val url: String, val domain: String, val label: String) {
    // The fragment belongs to the browser. In particular, never send fragment tokens to the gateway.
    val lookup = url.substringBefore('#')
}

private val domainName = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{1,62}""")
private val secret = Regex("""(?:^|[-_])(token|key|apikey|password|passwd|secret|auth|authorization|signature|sig|code)$""", RegexOption.IGNORE_CASE)
private val linkStart = Regex("""\[([^\[\]]{0,512})]\(\s*""")
private val linkEnd = Regex("""(?:\s+(?:"[^"]*"|'[^']*'))?\s*\)""")
private val excludedSuffixes = listOf(".local", ".localhost", ".internal", ".home.arpa", ".onion")

private fun eligible(url: String, label: String): PreviewLink? {
    if (url.length !in 10..2048 || '\\' in url || '@' in url.substring(8).substringBefore('/')) return null
    val parsed = url.toHttpUrlOrNull() ?: return null
    if (!parsed.isHttps || parsed.port != 443 || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
        !domainName.matches(parsed.host) || excludedSuffixes.any { parsed.host.endsWith(it) } ||
        parsed.queryParameterNames.any { secret.containsMatchIn(it) }) return null
    return PreviewLink(url, parsed.host, label.take(140))
}

// Read balanced destinations without treating the URL in an image embed or a code sample as a source.
private fun destinationEnd(line: String, start: Int): Int {
    var depth = 0
    var end = start
    while (end < line.length) {
        val c = line[end]
        if (c.isWhitespace() || c.isISOControl() || c in "<>\"‘’“”[]{}|`") break
        if (c == '(') depth++
        if (c == ')' && depth-- == 0) break
        end++
    }
    return end
}

internal fun previewLinks(text: String, limit: Int = 3): List<PreviewLink> {
    if (limit <= 0 || !text.contains("https://", ignoreCase = true)) return emptyList()
    val result = linkedMapOf<String, PreviewLink>()
    var fence: String? = null
    var inline: String? = null
    var html = false
    for (raw in text.take(64_000).lineSequence()) {
        val line = raw.trimStart()
        val block = line.trimStart('>', ' ')
        if (fence != null) {
            if (block.startsWith(fence)) fence = null
            continue
        }
        if (block.startsWith("```") || block.startsWith("~~~")) {
            fence = block.takeWhile { it == block.first() }
            inline = null
            continue
        }
        if (block.startsWith("<!doctype html", true) || block.startsWith("<html", true)) html = true
        if (html) {
            if (block.contains("</html>", true)) html = false
            continue
        }
        if (raw.startsWith("    ") || raw.startsWith('\t')) continue
        var i = 0
        while (i < line.length) {
            if (line[i] == '`') {
                val start = i
                while (i < line.length && line[i] == '`') i++
                val run = line.substring(start, i)
                if (inline == null) inline = run else if (inline == run) inline = null
                continue
            }
            if (inline != null) { i++; continue }
            if (line[i] == '<' && line.getOrNull(i + 1)?.isLetter() == true &&
                !line.startsWith("<https://", i, true)) {
                i = line.indexOf('>', i).let { if (it < 0) line.length else it + 1 }
                continue
            }
            val markdown = if (line[i] == '[') linkStart.matchAt(line, i) else null
            if (markdown == null && (!line.startsWith("https://", i, true) ||
                    (i > 0 && (line[i - 1].isLetterOrDigit() || line[i - 1] in "_/=@:")))) {
                i++
                continue
            }
            val dest = markdown?.let { it.range.last + 1 } ?: i
            val angled = markdown != null && line.getOrNull(dest) == '<'
            val start = if (angled) dest + 1 else dest
            val end = destinationEnd(line, start)
            val label = markdown?.groupValues?.get(1).orEmpty()
            val embed = markdown != null && line.getOrNull(i - 1) == '!'
            val close = if (markdown == null || (angled && line.getOrNull(end) != '>')) null
                else linkEnd.matchAt(line, if (angled) end + 1 else end)
            val complete = markdown == null || close != null
            val rawUrl = line.substring(start, end)
            val url = if (markdown != null) rawUrl else rawUrl.trimEnd('.', ',', ';', ':', '!', '?', '\'', '*', '~')
            i = close?.let { it.range.last + 1 } ?: end
            if (embed || !complete || !url.startsWith("https://", true)) continue
            val link = eligible(url, label) ?: continue
            result.putIfAbsent(link.lookup, link)
            if (result.size == limit) return result.values.toList()
        }
    }
    return result.values.toList()
}
