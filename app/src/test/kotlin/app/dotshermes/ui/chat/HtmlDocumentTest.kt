package app.dotshermes.ui.chat

import app.dotshermes.data.model.MessageContent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HtmlDocumentTest {
    @get:Rule val files = TemporaryFolder()
    private val sample = "<button onclick=\"this.remove()\">Try</button>"

    @Test fun onlyExplicitClosedPreviewFencesRunAutomatically() {
        fun mode(language: String, code: String = sample, closed: Boolean = true) =
            MdBlock.Code(language, code, closed).htmlPreviewMode()
        assertEquals(HtmlPreviewMode.Render, mode("HTML-preview"))
        assertNull(MdBlock.Code("html-preview", sample, previewAllowed = false).htmlPreviewMode())
        assertEquals(HtmlPreviewMode.Source, mode("HTML"))
        assertEquals(HtmlPreviewMode.Source, mode("html", "<!doctype html><html>$sample</html>"))
        for (name in listOf("htm", "preview", "html-preview!", "html code", "", "xml")) assertNull(mode(name))
        for (name in listOf("html", "html-preview")) {
            assertNull(mode(name, closed = false))
            assertNull(mode(name, " \n"))
            assertNull(mode(name, "\u0000$sample"))
            assertNull(mode(name, "a".repeat(MAX_HTML_BYTES + 1)))
        }
    }

    @Test fun markupCannotBreakOutOfTheChildDocument() {
        val payload = """"><script>parent.pwned=true</script></iframe><iframe srcdoc="&quot; &lt; ☕">"""
        val document = htmlDocument(payload, "")
        assertFalse(document.contains(payload))
        assertEquals(1, "<iframe ".toRegex().findAll(document).count())
        assertEquals(1, "<script>".toRegex().findAll(document).count())
        assertTrue(document.contains("&quot;&gt;&lt;script&gt;parent.pwned=true&lt;/script&gt;"))
        assertTrue(document.contains("&amp;quot; &amp;lt; ☕"))
        assertTrue(document.contains("sandbox=\"allow-scripts\""))
        for (permission in listOf("allow-same-origin", "allow-forms", "allow-popups", "allow-top-navigation",
            "allow-downloads", "allow-modals", "unsafe-eval")) assertFalse(document.contains(permission))
    }

    @Test fun childInheritsOnlyOfflineContentAndNoAppBridge() {
        val document = htmlDocument(sample, "")
        assertTrue(document.indexOf("Content-Security-Policy") in 0 until document.indexOf("<iframe"))
        for (limit in listOf("default-src 'none'", "base-uri 'none'", "form-action 'none'", "frame-src 'none'",
            "object-src 'none'", "worker-src 'none'", "connect-src 'none'", "img-src data:", "font-src data:",
            "script-src 'unsafe-inline'", "clipboard-read 'none'", "microphone 'none'", "RTCPeerConnection",
            "e.source !== frame.contentWindow", "e.origin !== 'null'", "Number.isFinite(e.data)", "ResizeObserver")) {
            assertTrue(limit, document.contains(limit))
        }
        assertFalse(document.contains("http:"))
        assertFalse(document.contains("https:"))
        assertTrue(document.contains("onclick=&quot;this.remove()&quot;"))
    }

    @Test fun boundedHeightOnly() {
        for (height in listOf(80, 320, 2000, 20000)) assertEquals(height, htmlHeight("height:$height"))
        for (text in listOf(null, "", "320", "height:", "height:-1", "height:79", "height:20001",
            "height:200x", "height:1e4", "height:NaN", "height:2147483648")) assertNull(htmlHeight(text))
    }

    @Test fun attachmentTypeAndSizeLimits() {
        fun accepts(name: String, mime: String, size: Long = 0) = MessageContent.File(name, mime, size).isHtmlAttachment()
        assertTrue(accepts("download", "Text/HTML; charset=utf-8"))
        assertTrue(accepts("index.HTML", "application/octet-stream", MAX_HTML_BYTES.toLong()))
        assertTrue(accepts("index.htm", "text/plain"))
        assertFalse(accepts("index.html.txt", "text/plain"))
        assertFalse(accepts("index.html", "application/pdf"))
        assertFalse(accepts("index.txt", "text/html-other"))
        assertFalse(accepts("index.html", "text/html", -1))
        assertFalse(accepts("index.html", "text/html", MAX_HTML_BYTES + 1L))
    }

    @Test fun onlyCompleteUtf8AttachmentsAreReturned() {
        val file = files.newFile("index.html")
        file.writeText("\uFEFF$sample")
        assertEquals(sample, readHtmlAttachment(file, file.length()))
        assertEquals(sample, readHtmlAttachment(file, 0))
        assertNull(readHtmlAttachment(file, file.length() + 1))
        file.writeText("$sample\u0000")
        assertNull(readHtmlAttachment(file, 0))
        file.writeBytes(byteArrayOf(0xc0.toByte(), 0xaf.toByte()))
        assertThrows(java.nio.charset.CharacterCodingException::class.java) { readHtmlAttachment(file, 0) }
        file.writeBytes(ByteArray(MAX_HTML_BYTES + 1))
        assertNull(readHtmlAttachment(file, 0))
    }
}
