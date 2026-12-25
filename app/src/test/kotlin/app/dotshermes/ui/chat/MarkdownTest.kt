package app.dotshermes.ui.chat

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {
    @Test fun preserveExplicitNumbersInBubbleAndExport() {
        val text = "2. East gate\n5. West gate\n5. Another entrance"
        val items = (parseMarkdown(text).single() as MdBlock.Bullets).items
        assertEquals(listOf("2.", "5.", "5."), items.map { it.marker })
        assertEquals(text, whatsAppText(text))
    }

    @Test fun checklistPreviewAndExportAgreeWithToggledItems() {
        val text = "- [ ] East\n- [x] West\n\n`[ ] literal`"
        val items = (parseMarkdown(text).first() as MdBlock.Bullets).items
        val updated = checklistText(text, items.map { it.offset }.toSet())
        assertEquals("- [x] East\n- [ ] West\n\n`[ ] literal`", updated)
        assertTrue(parseMarkdown(updated).preview().text.startsWith("☑ East"))
        assertTrue(whatsAppText(updated).startsWith("✅ East\n☐ West"))
    }

    private fun paragraph(text: String) = (parseMarkdown(text).single() as MdBlock.Paragraph).text

    @Test
    fun `inline markers are removed and styled`() {
        val result = paragraph("Salut **Rémi**, lance `ls -la` *vite* et ~pas ça~")
        assertEquals("Salut Rémi, lance ls -la vite et pas ça", result.text)
        val bold = result.spanStyles.single { it.item.fontWeight == FontWeight.SemiBold }
        assertEquals("Rémi", result.text.substring(bold.start, bold.end))
        assertTrue(result.spanStyles.any { it.item.fontStyle == FontStyle.Italic && result.text.substring(it.start, it.end) == "vite" })
        assertTrue(result.spanStyles.any { it.item.textDecoration == TextDecoration.LineThrough })
    }

    @Test
    fun `links and bare urls become clickable, snake_case stays intact`() {
        val result = paragraph("Voir [la doc](https://ex.com/a) ou https://hermes.dev/x. Variable mon_nom_de_var.")
        assertEquals("Voir la doc ou https://hermes.dev/x. Variable mon_nom_de_var.", result.text)
        val urls = result.getLinkAnnotations(0, result.length).map { (it.item as LinkAnnotation.Url).url }
        assertEquals(listOf("https://ex.com/a", "https://hermes.dev/x"), urls)
    }

    @Test
    fun `blocks are recognised`() {
        val blocks = parseMarkdown(
            """
            ## Plan
            Intro sur
            deux lignes.

            - un
              - sous-point
            1. premier
            - [x] fait
            - [ ] à faire

            > citation

            ```kotlin
            val x = 1
            ```

            | Nom | Âge |
            |-----|----:|
            | Rémi | 30 |

            ---
            """.trimIndent(),
        )
        assertEquals(MdBlock.Heading(2, "Plan"), blocks[0])
        assertEquals(MdBlock.Paragraph("Intro sur\ndeux lignes."), blocks[1])
        val list = blocks[2] as MdBlock.Bullets
        assertEquals(listOf(0, 1, 0, 0, 0), list.items.map { it.depth })
        assertEquals("1.", list.items[2].marker)
        assertEquals(listOf(null, null, null, true, false), list.items.map { it.checked })
        assertEquals(MdBlock.Quote("citation"), blocks[3])
        assertEquals(MdBlock.Code("kotlin", "val x = 1"), blocks[4])
        assertEquals(MdBlock.Table(listOf("Nom", "Âge"), listOf(listOf("Rémi", "30"))), blocks[5])
        assertEquals(MdBlock.Rule, blocks[6])
    }

    @Test fun whatsappFormatting() {
        assertEquals("*Today*\n\n- *Call* mum\n- ~Pay~\n\nMap https://example.com/a_b",
            whatsAppText("## Today\n- **Call** mum\n- ~~Pay~~\n\n[Map](https://example.com/a_b)"))
        val code = "```\n**literal**\n\n\nfoo_bar\n```"
        assertEquals(code, whatsAppText(code))
        assertEquals("*Day* Mon\n*Plan* Walk", whatsAppText("| Day | Plan |\n|---|---|\n| Mon | Walk |"))
        assertEquals("Open `**x**` and file__v2__draft", whatsAppText("Open `**x**` and file__v2__draft"))
    }

    @Test fun whatsappPreservesLinksAndLiteralContent() {
        val url = "https://example.com/A_(B)?q=file__v2__draft"
        assertEquals("*Read more $url*", whatsAppText("**[Read more]($url)**"))
        assertEquals(url, whatsAppText("[$url]($url)"))
        assertEquals("Read more", paragraph("[Read more]($url)").text)
        assertEquals("---", whatsAppText("---"))
        assertEquals("*Day* Mon\n*Plan* Walk | Run", whatsAppText("| Day | Plan |\n|---|---|\n| Mon | Walk | Run |"))
        assertEquals("*Bold* _italic_ ~done~", whatsAppText("*Bold* _italic_ ~done~"))
    }
}
