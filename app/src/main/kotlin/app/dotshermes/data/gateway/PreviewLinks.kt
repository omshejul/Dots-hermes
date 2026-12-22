package app.dotshermes.data.gateway

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private fun String.secureLookup() = if (startsWith("http://", true)) "https://" + drop(7) else this

internal data class PreviewLink(val url: String, val domain: String, val label: String) {
    // Keep fragments for opening and copying. They can contain private tokens.
    val lookup = url.substringBefore('#').secureLookup()
    val isThreadLink get() = domain == "app.t3.codes"
}

private val mapsHosts = setOf("google.com", "www.google.com", "maps.google.com",
    "google.co.in", "www.google.co.in", "maps.google.co.in")
private val shortMapsPath = Regex("/[A-Za-z0-9_-]{5,80}/?")

internal fun HttpUrl.mapsPage() = isHttps && port == 443 && username.isEmpty() && password.isEmpty() &&
    host in mapsHosts && (pathSegments.first() == "maps" || (host.startsWith("maps.") && encodedPath == "/"))

internal fun isMapsLink(link: PreviewLink): Boolean {
    if (link.domain !in mapsHosts && link.domain != "maps.app.goo.gl" && link.domain != "goo.gl") return false
    val url = link.lookup.toHttpUrlOrNull() ?: return false
    return when (url.host) {
        "maps.app.goo.gl" -> shortMapsPath.matches(url.encodedPath)
        "goo.gl" -> url.encodedPath.startsWith("/maps/") && shortMapsPath.matches(url.encodedPath.removePrefix("/maps"))
        else -> url.mapsPage()
    }
}

private val domainName = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{1,62}""")
private val secret = Regex("""(?:^|[-_])((?:access|refresh|id|auth)?token|key|apikey|authkey|password|passwd|secret|clientsecret|auth|authorization|session|sessionid|credential|signature|sig|code)$""", RegexOption.IGNORE_CASE)
private val linkStart = Regex("""\[([^\[\]]{0,512})]\(\s*""")
private val linkEnd = Regex("""(?:\s+(?:"[^"]*"|'[^']*'))?\s*\)""")
private val excludedSuffixes = listOf(".local", ".localhost", ".internal", ".home.arpa", ".onion", ".lan", ".home")
private val htmlStart = Regex("""<!--|<!doctype\s+html|<([a-z][a-z0-9-]*)(?=\s|/?>|$)""", RegexOption.IGNORE_CASE)
private val voidTags = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")

internal fun eligible(url: String, label: String): PreviewLink? {
    if (url.length !in 10..2048 || '\\' in url || '@' in url.substring(8).substringBefore('/')) return null
    val parsed = url.toHttpUrlOrNull() ?: return null
    if (!parsed.isHttps || parsed.port != 443 || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
        !domainName.matches(parsed.host) || excludedSuffixes.any { parsed.host.endsWith(it) }) return null
    // Public Instagram thumbnails include a cache identifier, not an API credential.
    if (parsed.queryParameterNames.any {
        secret.containsMatchIn(it) && !(it == "ig_cache_key" && parsed.host.endsWith(".cdninstagram.com"))
    }) return null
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
    if (limit <= 0 || !text.contains("http", true) && !text.contains("www.", true)) return emptyList()
    val result = linkedMapOf<String, PreviewLink>()
    var fence: String? = null
    var inline: String? = null
    var htmlEnd: String? = null
    for (raw in text.take(64_000).lineSequence()) {
        val line = raw.trimStart()
        if (htmlEnd != null) {
            if (line.contains(htmlEnd, true)) htmlEnd = null
            continue
        }
        if (line.startsWith('>')) continue
        if (fence != null) {
            if (line.startsWith(fence)) fence = null
            continue
        }
        if (line.startsWith("```") || line.startsWith("~~~")) {
            fence = line.takeWhile { it == line.first() }
            inline = null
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
            val tag = if (line[i] == '<') htmlStart.matchAt(line, i) else null
            if (tag != null) {
                val name = tag.groupValues[1].lowercase()
                val end = when {
                    tag.value == "<!--" -> "-->"
                    name.isEmpty() -> "</html>"
                    name in voidTags || line.getOrNull(line.indexOf('>', i) - 1) == '/' -> ">"
                    else -> "</$name>"
                }
                val close = line.indexOf(end, i, ignoreCase = true)
                if (close < 0) {
                    htmlEnd = end
                    break
                }
                i = close + end.length
                continue
            }
            val markdown = if (line[i] == '[') linkStart.matchAt(line, i) else null
            if (markdown == null && (
                    !(line.startsWith("https://", i, true) || line.startsWith("http://", i, true) || line.startsWith("www.", i, true)) ||
                    (i > 0 && (line[i - 1].isLetterOrDigit() || line[i - 1] in "._-/=@:")))) {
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
            if (embed || !complete) continue
            val target = if (url.startsWith("www.", true)) "https://$url" else url
            if (!target.startsWith("https://", true) && !target.startsWith("http://", true)) continue
            // Upgrade only the preview fetch. Tapping or copying keeps the original destination.
            val link = eligible(target.secureLookup(), label)?.copy(url = target) ?: continue
            result.putIfAbsent(link.lookup, link)
            if (result.size == limit) return result.values.toList()
        }
    }
    return result.values.toList()
}
