package app.dotshermes.ui.chat

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h660dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReadOnlyDocumentTest {
    @get:Rule val compose = createComposeRule()

    @Test fun embeddedActionsStayInertEvenInsideAQuoteOrList() {
        val source = "> - [x] **Done** [posting](https://example.org) ![chart](https://example.org/a.png)\n\n" +
            "```html-preview\n<script>fail()</script>\n```"
        val blocks = documentMarkdown(source, MdColors(Color.Black, Color.Blue))
        val item = ((blocks.first() as MdBlock.Quote).blocks.single() as MdBlock.Bullets).items.single()
        assertNull(item.checked)
        assertEquals("☑", item.marker)
        val body = (item.blocks.single() as MdBlock.Paragraph).text
        assertEquals("Done posting chart", body.text)
        assertTrue(body.spanStyles.isNotEmpty())
        assertTrue(body.getLinkAnnotations(0, body.length).isEmpty())
        assertTrue(body.getStringAnnotations(0, body.length).isEmpty())
        assertFalse((blocks.last() as MdBlock.Code).cardFence)
    }

    @Test fun csvHandlesNewlinesAndFormulasLiterally() {
        val cells = documentRows("\uFEFFItem,Cost,Note\r\n\"Tea, green\",22,\"a\nb\"\r\n=1+2,,", ',')
        assertEquals(listOf("Item", "Cost", "Note"), cells.first())
        assertEquals(listOf("Tea, green", "22", "a\nb"), cells[1])
        assertEquals(listOf("=1+2", "", ""), cells.last())
        assertEquals(listOf("a", "b", ""), documentRows("a\tb\t", '\t').single())
        assertTrue(runCatching { documentRows(",".repeat(1000), ',') }.isFailure)
        assertTrue(runCatching { documentRows("x\n".repeat(3000), ',') }.isFailure)
    }

    @Test fun longSourceIsReadInOrderWithoutSplittingEmoji() {
        val text = "a".repeat(4095) + "🌿" + "line\n".repeat(18000)
        val chunks = documentChunks(AnnotatedString(text))
        assertEquals(text, chunks.joinToString("") { it.text })
        assertTrue(chunks.all { it.length in 1..4096 && !it.last().isHighSurrogate() })
    }

    private fun visible(text: String) {
        compose.waitUntil(5000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    @Test fun switchBetweenPreviewAndTheExactOriginal() {
        val source = "# Studio\n\n- [ ] Prepare sketches"
        compose.setContent { DotsTheme(DotPalettes.Sky) { ReadOnlyDocument("plans.md", source) } }
        visible("Studio")
        compose.onNodeWithText("Preview").assertHeightIsEqualTo(48.dp)
        compose.onNodeWithText("Source").assertHeightIsEqualTo(48.dp)
        assertTrue(compose.onNodeWithText("Studio").getUnclippedBoundsInRoot().top <= 56.dp)
        compose.onAllNodes(isToggleable()).assertCountEquals(0)
        compose.onNodeWithText("Source").performClick()
        visible(source)
        compose.onNodeWithText("Preview").performClick()
        visible("Prepare sketches")
    }

    @Test fun smallDarkSpreadsheetRemainsReadableAndHasSource() {
        val source = "Item,Qty\nPaper,12\nClay,3"
        compose.setContent { DotsTheme(DotPalettes.Bubblegum, dark = true) { ReadOnlyDocument("kit.csv", source) } }
        visible("Clay")
        compose.onNodeWithText("Table").assertHeightIsEqualTo(48.dp)
        compose.onNodeWithText("Source").performClick()
        visible(source)
    }
}
