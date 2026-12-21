package app.dotshermes.ui.chat

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import app.dotshermes.R
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import java.time.Instant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RichReplyViewTest {
    @get:Rule val rule = createComposeRule()
    private val colors = MdColors(Color.Black, Color.Blue)
    private val app get() = RuntimeEnvironment.getApplication()

    @Composable
    private fun Bubble(message: ChatMessage) {
        val scope = rememberCoroutineScope()
        val reveal = remember { TimestampReveal(scope, 64f) }
        MessageRow(0, ChatRow.Bubble(message, false, false, false, false),
            onReact = { error("unexpected reaction") }, onApproval = {}, onClarify = {},
            attachments = AttachmentControls({ error("unexpected file request") }, { _, _ -> }),
            onMenu = { error("unexpected menu") }, onReply = { error("unexpected reply") }, timeReveal = reveal, replySource = null, agentName = "Menaka", nav = ChatNavigation(null, "owner"))
    }

    @Test fun tasksAreLocalToOneMessageAndDisclosureTogglesWithoutSending() {
        var id by mutableStateOf("a")
        val source = "- [ ] Buy tea\n- [x] Leave\n\n<details><summary>Instructions</summary>\n\n**Inside**\n\n</details>"
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = false) {
                Bubble(ChatMessage(id, Sender.Agent, MessageContent.Text(source), Instant.EPOCH))
            }
        }
        val tea = rule.onNodeWithContentDescription("Buy tea")
        tea.assertIsOff().performClick().assertIsOn()
        rule.onNodeWithContentDescription("Leave").assertIsOn()
        rule.runOnIdle { id = "b" }
        tea.assertIsOff()
        rule.runOnIdle { id = "a" }
        tea.assertIsOn()
        rule.onNodeWithText("Inside").assertDoesNotExist()
        rule.onNodeWithText("Instructions").performClick()
        rule.onNodeWithText("Inside").assertIsDisplayed()
        rule.onNodeWithText("Instructions").performClick()
        rule.onNodeWithText("Inside").assertDoesNotExist()
    }

    @Test fun imageIsOptInAndCodeCopyIncludesTrailingSpaces() {
        val code = "val count = 1  "
        val blocks = parseMarkdown("![Scene](https://cdn.example/image.jpg)\n\n```kt\n$code\n```", colors)
        lateinit var clipboard: androidx.compose.ui.platform.ClipboardManager
        rule.setContent {
            clipboard = LocalClipboardManager.current
            MarkdownText(blocks, colors, "example")
        }
        rule.onNodeWithText("Load image · cdn.example").assertIsDisplayed().assertHasClickAction()
        rule.onNodeWithText("Scene").assertIsDisplayed()
        rule.onNodeWithText(app.getString(R.string.code_copy)).performClick()
        rule.runOnIdle { assertEquals(code, clipboard.getText()?.text) }
    }

    @Test fun inlineAndDisplayMathAreDrawnWithAccessibleSourceAndUnsupportedTexStaysLiteral() {
        val tex = "\\frac{a}{b}"
        val text = "Result \\(x^2\\)\n\n\\[$tex\\]\n\n\\(\\input{file}\\)"
        assertNotNull(equationDrawable(app, tex, 16f, 0xff000000.toInt()))
        rule.setContent {
            Column(Modifier.width(260.dp)) { MarkdownText(parseMarkdown(text, colors), colors, "math") }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithContentDescription(tex, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithContentDescription("x^2", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithContentDescription(tex, useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("\\(\\input{file}\\)").assertIsDisplayed()
    }

    @Test fun tapsReachExactTargetsInBothDirectionsAndCaptionsWithoutOpeningBubbleMenu() {
        val destination = "https://ex.org/A_(B)?q=a_b"
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) { opened.add(uri) }
        }
        rule.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                DotsTheme(DotAppearance().palette, dark = false) {
                    Column {
                        Bubble(ChatMessage("u", Sender.User, MessageContent.Text("*a* $destination."), Instant.EPOCH))
                        Bubble(ChatMessage("a", Sender.Agent, MessageContent.Text("[Visit]($destination)"), Instant.EPOCH))
                        for (sender in Sender.entries) Bubble(ChatMessage(sender.name, sender,
                            MessageContent.File("note.txt", "text/plain", 0, caption = "$sender $destination"), Instant.EPOCH))
                    }
                }
            }
        }
        for (label in listOf("*a* $destination.", "Visit", "User $destination", "Agent $destination")) {
            val node = rule.onNodeWithText(label, useUnmergedTree = true)
            val results = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val layout = results.single()
            val link = layout.layoutInput.text.getLinkAnnotations(0, label.length).single()
            val tap = layout.getBoundingBox(link.start + 1).center
            node.performTouchInput { click(tap) }
            rule.mainClock.advanceTimeBy(600)
        }
        assertEquals(List(4) { destination }, opened)
    }

    @Test fun reviewRemainsLiteralAndStreamingTextDoesNotCollapse() {
        val raw = "**Review** https://unsafe.example\n\n" + "item\n".repeat(10)
        var review by mutableStateOf(true)
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = false) {
                Bubble(ChatMessage("r", Sender.Agent, MessageContent.Text(raw, isFinal = review),
                    Instant.EPOCH, remoteId = if (review) "review-1" else "agent-1"))
            }
        }
        val shown = rule.onNodeWithText(raw, useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertTrue(shown.getLinkAnnotations(0, shown.length).isEmpty())
        rule.runOnIdle { review = false }
        rule.onNodeWithText("Review https://unsafe.example").assertIsDisplayed()
        rule.onNodeWithText("Read more").assertDoesNotExist()
    }

    @Test fun wideTableScrollsInsideTheBubbleAndRetainsEscapedPipes() {
        val source = "| Header | Value | More information | Last column |\n" +
            "|---|---|---|---|\n| a\\|b | 12 | Running on Monday | Visible at end |"
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                Bubble(ChatMessage("table", Sender.Agent, MessageContent.Text(source), Instant.EPOCH))
            }
        }
        rule.onNodeWithText("a|b", useUnmergedTree = true).assertIsDisplayed()
        val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
            useUnmergedTree = true)
        scroll.performSemanticsAction(SemanticsActions.ScrollBy) { it(1000f, 0f) }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Visible at end", useUnmergedTree = true).assertIsDisplayed()
    }
}
