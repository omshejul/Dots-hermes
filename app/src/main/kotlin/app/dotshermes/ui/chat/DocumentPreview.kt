package app.dotshermes.ui.chat

import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.ZipFile
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

private const val TEXT_LIMIT = 100_000
private const val ENTRY_LIMIT = 500
private const val TRUNCATED = "\n… Preview truncated"
internal val officeExtensions = setOf("docx", "xlsx", "pptx", "odt", "ods", "odp")

/** Keep the displayed name intact. Some providers send a bare title and only identify the MIME type. */
internal fun documentName(name: String, mime: String): String {
    val suffix = when (mime.substringBefore(';').trim().lowercase()) {
        "text/markdown", "text/x-markdown" -> "md"
        "text/csv", "application/csv" -> "csv"
        "text/tab-separated-values" -> "tsv"
        "application/json" -> "json"
        "application/zip", "application/x-zip-compressed" -> "zip"
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
        "application/vnd.oasis.opendocument.text" -> "odt"
        "application/vnd.oasis.opendocument.spreadsheet" -> "ods"
        "application/vnd.oasis.opendocument.presentation" -> "odp"
        else -> return name
    }
    return if (name.endsWith(".$suffix", true)) name else "$name.$suffix"
}

// Limit the actual stream, even for compressed entries with misleading header sizes.
private fun excerpt(input: InputStream, limit: Int): String = input.buffered().use { source ->
    source.mark(2)
    val bom = (source.read() shl 8) or source.read()
    source.reset()
    val charset = if (bom == 0xfeff || bom == 0xfffe) Charsets.UTF_16 else Charsets.UTF_8
    val reader = InputStreamReader(source, charset.newDecoder())
    val chars = CharArray(limit + 1)
    var n = 0
    while (n < chars.size) {
        val count = reader.read(chars, n, chars.size - n)
        if (count <= 0) break
        n += count
    }
    val text = String(chars, 0, n).removePrefix("\uFEFF")
    require(text.none { it.isISOControl() && it !in "\t\r\n" })
    text
}

private fun previewText(input: InputStream): String {
    val text = excerpt(input, TEXT_LIMIT)
    return if (text.length > TEXT_LIMIT) text.take(TEXT_LIMIT).trimEnd { it.isHighSurrogate() } + TRUNCATED else text
}

internal data class ArchiveIndex(val paths: List<String>, val incomplete: Boolean) {
    /** ZIPs commonly omit explicit directory entries. Directory paths retain the final slash. */
    fun children(folder: String): List<String> = paths.asSequence()
        .filter { it.startsWith(folder) && it != folder }
        .map { val slash = it.indexOf('/', folder.length); if (slash == -1) it else it.take(slash + 1) }
        .distinct()
        .sortedWith(compareBy<String> { !it.endsWith('/') }.thenBy { it.lowercase() })
        .toList()
}

private val unsafePathChar = Regex("""[\\:\p{Cc}\p{Cf}]""")

internal fun archiveIndex(file: File): ArchiveIndex = ZipFile(file).use { zip ->
    val paths = zip.entries().asSequence().take(ENTRY_LIMIT).map { it.name }.filter { path ->
        path.length in 1..512 && !unsafePathChar.containsMatchIn(path) &&
            path.removeSuffix("/").split('/').none { it.isBlank() || it == "." || it == ".." }
    }.toList()
    ArchiveIndex(paths, paths.size != zip.size())
}

/** Only read within the archive. Never expand a member onto the device or follow it as a path. */
internal fun readArchiveText(file: File, path: String): String = ZipFile(file).use { zip ->
    previewText(zip.getInputStream(requireNotNull(zip.getEntry(path))))
}

internal fun readDocument(file: File, ext: String): String = when (ext) {
    "zip" -> archiveIndex(file).let { it.paths.joinToString("\n") + if (it.incomplete) TRUNCATED else "" }
    in officeExtensions -> ZipFile(file).use { officeText(it, ext) }
    else -> previewText(file.inputStream())
}

// Read displayed text and cached cell values only. Never execute formulas, macros or external references.
private fun officeText(zip: ZipFile, ext: String): String {
    var remaining = 750_000
    var truncated = false
    fun xml(path: String): org.jsoup.nodes.Document {
        val limit = minOf(remaining, 384_000)
        val text = excerpt(zip.getInputStream(requireNotNull(zip.getEntry(path))), limit)
        remaining -= text.length
        if (text.length > limit) truncated = true
        require(!text.contains("<!DOCTYPE", ignoreCase = true))
        return Jsoup.parse(text.take(limit), "", Parser.xmlParser().setMaxDepth(64))
    }

    val output = StringBuilder()
    val numbered = when (ext) {
        "pptx" -> Regex("""ppt/slides/slide([0-9]{1,6})\.xml""")
        "xlsx" -> Regex("""xl/worksheets/sheet([0-9]{1,6})\.xml""")
        else -> null
    }
    val parts = if (numbered == null) listOf(if (ext == "docx") "word/document.xml" else "content.xml")
    else zip.entries().asSequence().take(ENTRY_LIMIT).mapNotNull { numbered.matchEntire(it.name) }
        .sortedBy { it.groupValues[1].toInt() }.map { it.value }.toList()
    if (numbered != null && (parts.size > 12 || zip.size() > ENTRY_LIMIT)) truncated = true
    val strings = "xl/sharedStrings.xml"
    val shared = if (ext == "xlsx" && zip.getEntry(strings) != null)
        xml(strings).getElementsByTag("si").map { it.text() } else emptyList()

    for (path in parts.take(12)) {
        if (remaining <= 0 || output.length >= TEXT_LIMIT) {
            truncated = true
            break
        }
        val doc = xml(path)
        if (numbered != null) {
            val number = numbered.matchEntire(path)!!.groupValues[1]
            output.appendLine(if (ext == "pptx") "Slide $number" else "Sheet $number")
        }
        if (ext == "xlsx") {
            for (row in doc.getElementsByTag("row")) {
                for (cell in row.children()) {
                    val value = cell.getElementsByTag("v").firstOrNull()?.text().orEmpty()
                    val displayed = when (cell.attr("t")) {
                        "s" -> shared.getOrNull(value.toIntOrNull() ?: -1) ?: "…"
                        "inlineStr" -> cell.getElementsByTag("is").firstOrNull()?.text().orEmpty()
                        "b" -> if (value == "1") "TRUE" else "FALSE"
                        else -> value
                    }
                    if (displayed.isBlank()) continue
                    val address = cell.attr("r")
                    if (address.isNotBlank()) output.append(address).append("  ")
                    output.append(displayed).append("    ")
                    if (output.length >= TEXT_LIMIT) break
                }
                output.appendLine()
                if (output.length >= TEXT_LIMIT) break
            }
        } else {
            val tag = when (ext) {
                "docx" -> "w:p"
                "pptx" -> "a:p"
                else -> "text:p"
            }
            for (paragraph in doc.getElementsByTag(tag)) {
                output.appendLine(paragraph.wholeText().trim())
                if (output.length >= TEXT_LIMIT) break
            }
        }
        output.appendLine()
    }
    val text = output.take(TEXT_LIMIT).toString().trim()
    require(text.isNotBlank())
    return text + if (truncated || output.length > TEXT_LIMIT) TRUNCATED else ""
}
