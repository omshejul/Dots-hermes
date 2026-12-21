package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import app.dotshermes.data.model.MessageContent
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.hex
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class HtmlDocumentTest {
    @get:Rule val files = TemporaryFolder()
    private val sample = "<button onclick=\"this.remove()\">Try</button>"

    @Test fun bothCardFencesRequireCompleteBoundedContent() {
        for (name in listOf("html", "HTML-preview")) {
            assertTrue(MdBlock.Code(name, sample).isHtml)
            assertFalse(MdBlock.Code(name, sample, closed = false).isHtml)
            assertFalse(MdBlock.Code(name, sample, previewAllowed = false).isHtml)
        }
        for (name in listOf("htm", "preview", "html-preview!", "html code", "", "xml"))
            assertFalse(MdBlock.Code(name, sample).isHtml)
        assertTrue("<!doctype html><html>$sample</html>".isCardContent())
        assertFalse("  \n".isCardContent())
        assertFalse("\u0000$sample".isCardContent())
        assertTrue("a".repeat(MAX_HTML_BYTES).isCardContent())
        assertFalse("a".repeat(MAX_HTML_BYTES + 1).isCardContent())
        assertFalse("₹".repeat(MAX_HTML_BYTES / 2).isCardContent())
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

    @Test fun allViewsThemeLegacyMarkupWithoutRewritingItsData() {
        val source = """<style>body{background:white;color:black}</style>
            <article style="background:#fff"><h1 style="color:#123">Inbox</h1>
            <ol><li><strong>Offers</strong><p>Promotions</p></li></ol>
            <svg viewBox="0 0 5 5"><path fill="#5a4" d="M0 0H5V5Z"/></svg></article>"""
        val inline = htmlDocument(source, "", inline = true)
        val viewer = htmlDocument(source, "")
        val notification = notificationDocument(source, "")
        for (page in listOf(inline, viewer, notification)) {
            assertTrue(page.contains("background:var(--background) !important"))
            assertTrue(page.contains("color:var(--foreground) !important"))
            assertTrue(page.contains("color:var(--muted-foreground) !important"))
            assertTrue(page.contains("::marker"))
            assertTrue(page.contains("color:var(--accent) !important"))
            assertTrue(page.contains(source.replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")))
        }
        assertTrue(inline.contains("html[data-more-below]::after"))
        assertTrue(inline.contains("root.scrollHeight - scrollY &gt; innerHeight + 1"))
        assertTrue(inline.contains("pointer-events:none"))
        for (page in listOf(viewer, notification)) assertFalse(page.contains("html[data-more-below]::after"))
        assertFalse(notification.contains("&lt;script&gt;"))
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HtmlThemeTest {
    @Test fun explicitModeAndScaleUseChatColorsWithoutChangingTheAppTheme() {
        val original = Ink.dark
        for (dark in listOf(true, false)) {
            val surface = Ink.agentBubble(dark)
            for (palette in DotPalettes.all) {
                val css = htmlTheme(palette, dark, fontScale = 1.25f)
                assertTrue(css.contains("--background:${surface.hex()}"))
                assertTrue(css.contains("--foreground:${Ink.primary(dark).hex()}"))
                assertTrue(css.contains("font-size:20.0px"))
                for (token in listOf("accent", "muted-foreground")) {
                    val color = Color.parseColor(css.substringAfter("--$token:").take(7))
                    assertTrue("$token on ${palette.id}", ColorUtils.calculateContrast(color, surface.toArgb()) >= 4.5)
                }
                assertEquals(original, Ink.dark)
            }
        }
    }
}
