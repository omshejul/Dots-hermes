package app.dotshermes.ui.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class RichReplyTest {
    private fun AnnotatedString.urls() = getLinkAnnotations(0, length).map { (it.item as LinkAnnotation.Url).url }
    private fun paragraph(text: String) = (parseMarkdown(text).single() as MdBlock.Paragraph).text
    private val destination = "https://example.org/A_(B_(C))?x=a__b__c&q=%2F%2B&track=A#here"

    @Test fun standardEmphasisIncludesNestedRunsEscapesAndLiteralCode() {
        val text = paragraph("""*one* **two _three_** and ~~four~~ \*five\* `*six*` snake_case""")
        assertEquals("one two three and four *five* *six* snake_case", text.text)
        fun spans(test: (androidx.compose.ui.text.SpanStyle) -> Boolean) =
            text.spanStyles.filter { test(it.item) }.map { text.text.substring(it.start, it.end) }
        assertEquals(listOf("one", "three"), spans { it.fontStyle == FontStyle.Italic })
        assertEquals(listOf("two three"), spans { it.fontWeight == FontWeight.SemiBold })
        assertEquals(listOf("four"), spans { it.textDecoration == TextDecoration.LineThrough })
        assertTrue(paragraph("~single~").spanStyles.any { it.item.textDecoration == TextDecoration.LineThrough })
        assertEquals(listOf("*six*"), spans { it.fontFamily == FontFamily.Monospace })
        assertTrue(paragraph("`$destination`").urls().isEmpty())
    }

    @Test fun commonMarkKeepsReferenceAndInlineCitationsAcrossCollapse() {
        val text = "**From [1][note]** or [another]($destination \"Title\")\n\n[note]: <$destination>"
        val rich = parseMarkdown(text).preview()
        assertEquals("From 1 or another", rich.text)
        assertEquals(listOf(destination, destination), rich.urls())
        val long = "a".repeat(333) + " ($destination)." + "x".repeat(800)
        for (preview in listOf(parseMarkdown(long).preview(), linkedText(long, Color.Blue).shortPreview())) {
            assertEquals(listOf(destination), preview.urls())
            assertTrue(preview.text.endsWith("…"))
        }
        val prefix = "a".repeat(359)
        assertEquals(prefix + "…", parseMarkdown(prefix + "🙂 more").preview().text)
    }

    @Test fun bareAddressesKeepOriginalCharactersAndBalancedDelimiters() {
        val token = "https://ex.org/नमस्ते_(क)_**x**?q=a+b&z=2&y=%2b#part"
        val source = "💡 ($token), <HTTPS://Ex.org/Path_(A)>. www.EX.org/a_b!"
        val plain = linkedText(source, Color.Blue)
        assertEquals(source, plain.text)
        val expected = listOf(token, "HTTPS://Ex.org/Path_(A)", "https://www.EX.org/a_b")
        assertEquals(expected, plain.urls())
        assertEquals(expected, paragraph(source).urls())
        val literal = "## Hello *ordinary* _draft_ [name]($destination)  \n`x`"
        assertEquals(literal, linkedText(literal, Color.Blue).text)
        assertEquals(listOf(destination), linkedText(literal, Color.Blue).urls())
        assertEquals(listOf(destination), paragraph("**$destination**").urls())
        assertEquals(listOf(destination), paragraph("[$destination]($destination)").urls())
    }

    @Test fun schemeAndAuthorityChecksCoverCitationsImagesAndAutoLinks() {
        for (url in listOf("javascript:alert(1)", "intent://open", "file:///sdcard/a", "content://contacts",
                "data:text/html,hi", "//origin.example", "http:///bad", "https://user@host.test/a",
                "https://a:b@example.org", "https://ex.org\\@evil", "https://ex.org/\u202Ehtml", "https://")) {
            assertNull(url, webTarget(url))
            assertTrue(url, paragraph("[label]($url)").urls().isEmpty())
        }
        assertTrue(paragraph("<javascript:alert(1)> [https://safe.org](file:///bad)").urls().isEmpty())
        val text = paragraph("![safe](https://img.example/a.png) ![bad](file:///bad) ![http](http://host/a)")
        assertEquals("safe bad http", text.text)
        assertEquals(listOf("https://img.example/a.png"), text.getStringAnnotations(IMAGE, 0, text.length).map { it.item })
        assertTrue(text.urls().isEmpty())
        for (blocked in listOf("localhost", "printer.local", "127.0.0.1", "[::1]", "host.example:3000")) {
            val image = paragraph("![blocked](https://$blocked/private)")
            assertTrue(image.getStringAnnotations(IMAGE, 0, image.length).isEmpty())
        }
        listOf("127.0.0.1", "192.168.1.2", "169.254.169.254", "100.64.1.1", "::1", "fd00::1", "fe80::1").forEach {
            assertFalse(it, publicImageAddress(InetAddress.getByName(it)))
        }
        assertTrue(publicImageAddress(InetAddress.getByName("1.1.1.1")))
    }

    @Test fun tableHasEscapedPipesAndFormattedLinksInCells() {
        val table = parseMarkdown("| a | b |\n|---|---|\n| `x\\|y` | [A\\|B]($destination) |\n| a\\|b |").single() as MdBlock.Table
        assertEquals(listOf("x|y", "A|B"), table.cells[1].map { it.text })
        assertEquals(listOf(destination), table.cells[1][1].urls())
        assertEquals(listOf("a|b", ""), table.cells[2].map { it.text })
        assertEquals("*a* A|B\n*b* C", whatsAppText("|a|b|\n|-|-|\n|A\\|B|C|"))
    }

    @Test fun nestedTasksAndQuotesKeepBlockStructure() {
        val list = parseMarkdown("3. **plan**\n   - [ ] call\n     - [x] book\n4. finish\n\n   > first\n   >\n   > > second")
            .single() as MdBlock.Bullets
        assertEquals(listOf("3.", "•", "•", "4."), list.items.map { it.marker })
        assertEquals(listOf(null, false, true, null), list.items.map { it.checked })
        assertEquals(listOf(0, 1, 2, 0), list.items.map { it.depth })
        assertNotEquals(list.items[1].offset, list.items[2].offset)
        val quote = list.items.last().blocks.last() as MdBlock.Quote
        assertEquals(MdBlock.Quote("second"), quote.blocks.last())
    }

    @Test fun onlyCompleteExplicitFinalHtmlFencesQualify() {
        for (name in listOf("html", "HTML", "Html-Preview")) {
            val source = "before\n\n````$name\n<p>x</p>\n```\n````\n\nafter"
            val blocks = parseMarkdown(source)
            assertEquals(MdBlock.Code(name, "<p>x</p>\n```", true), blocks[1])
            assertTrue(blocks.hasHtmlPreview())
            assertFalse(parseMarkdown(source, isFinal = false).hasHtmlPreview())
        }
        for (end in listOf("", "~~~", "``", "``` nope", "    ```", "```   x")) {
            val blocks = parseMarkdown("```html\n<h1>x</h1>\n$end")
            assertFalse((blocks.single() as MdBlock.Code).closed)
            assertFalse(blocks.hasHtmlPreview())
        }
        for (language in listOf("html5", "htm", "htmlpreview", "xhtml", "xml", "")) {
            assertFalse(parseMarkdown("~~~$language\n<p>x\n~~~").hasHtmlPreview())
        }
        assertFalse(parseMarkdown("<script>doSomething()</script>").hasHtmlPreview())
        assertTrue(parseMarkdown("~~~html-preview\nA\n~~~~").hasHtmlPreview())
    }

    @Test fun highlightsDoNotChangeCopySourceOrWhitespace() {
        val body = "val π = \"!!\" // keep   \n\n"
        val code = parseMarkdown("```kotlin\n$body\n```").single() as MdBlock.Code
        assertEquals(body, code.code)
        for (dark in listOf(true, false)) {
            val text = highlightCode(code, dark)
            assertTrue(text.spanStyles.isNotEmpty())
            assertEquals(body, text.text)
        }
        assertEquals("fish", highlightCode(MdBlock.Code("unknown", "fish"), true).text)
    }

    @Test fun preventMultiplePreviewsOrActivationFromExamplesAndDecoratedInfoStrings() {
        val html = "```html-preview\n<h1>Example</h1>\n```"
        val quote = parseMarkdown(html.prependIndent("> ")).single() as MdBlock.Quote
        assertFalse((quote.blocks.single() as MdBlock.Code).isHtml)
        val list = parseMarkdown("- Example\n" + html.prependIndent("  ")).single() as MdBlock.Bullets
        assertFalse((list.items.single().blocks.last() as MdBlock.Code).isHtml)
        val details = parseMarkdown("<details>\n\n$html\n\n</details>").single() as MdBlock.Section
        assertFalse(details.blocks.hasHtmlPreview())
        for (info in listOf("html-preview title", "html foo", "&#104;tml-preview", "html&#45;preview")) {
            assertFalse(parseMarkdown(html.replace("html-preview", info)).hasHtmlPreview())
        }
        val blocks = parseMarkdown("$html\n\n$html\n\n" + html.replace("html-preview", "html"))
            .filterIsInstance<MdBlock.Code>()
        assertEquals(listOf(true, false, false), blocks.map { it.isHtml })
        assertTrue(blocks.all { it.closed })
    }

    @Test fun mathematicalTextIsDistinctFromMoneyAndCode() {
        val inline = paragraph("Total $5 and $10. Then \$x_1^2$ and \\(\\frac{a}{b}\\), `\$x$`.")
        assertEquals(listOf("x_1^2", "\\frac{a}{b}"), inline.getStringAnnotations(EQUATION, 0, inline.length).map { it.item })
        for (display in listOf("$$\n\\sqrt{a^2 + b^2}\n$$", "\\[\\sqrt{a^2 + b^2}\\]")) {
            val text = paragraph(display)
            assertEquals("\\sqrt{a^2 + b^2}", text.getStringAnnotations(DISPLAY_EQUATION, 0, text.length).single().item)
        }
        assertTrue(safeEquation("\\frac{1}{\\sqrt{x}}"))
        for (bad in listOf("\\newcommand{\\x}{a}", "\\includegraphics{a}", "\\input{file}", "\\href{url}{a}", "x{", "{".repeat(100))) {
            assertFalse(bad, safeEquation(bad))
        }
    }

    @Test fun disclosuresDoNotEatStreamingContentOrCode() {
        val start = "<details><summary>**Steps**</summary>\n\n"
        val content = start + "First\n\n- one\n- two\n\n"
        val section = parseMarkdown(content + "</details>").single() as MdBlock.Section
        assertEquals("Steps", section.title.text)
        assertFalse(section.open)
        assertEquals(2, section.blocks.size)
        assertTrue((parseMarkdown(content).single() as MdBlock.Section).open)
        assertEquals("<details>", paragraph("`<details>`").text)
        assertEquals("safe", (parseMarkdown("<details open><summary>Read</summary>safe</details>").single() as MdBlock.Section)
            .blocks.preview().text)
    }

    @Test fun streamingPrefixesNeverLoseOriginalPendingTextOrExecuteHtml() {
        val reply = "Text *abc* [read]($destination)\n\n- [x] test\n\n```html\n<div>ok</div>\n```"
        for (end in 0..reply.length) assertFalse(parseMarkdown(reply.take(end), isFinal = false).hasHtmlPreview())
        assertEquals("**still typing", paragraph("**still typing").text)
        assertEquals("x = 1", (parseMarkdown("```py\nx = 1").single() as MdBlock.Code).code)
    }
}
