package app.dotshermes.ui.chat

import android.app.Application
import android.content.ClipboardManager
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.descendants
import app.dotshermes.R
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.ui.theme.Ink
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HtmlPreviewTest {
    @get:Rule val ui = createComposeRule()
    @get:Rule val files = TemporaryFolder()
    private val sample = "<strong>Estimate ₹2800</strong>"
    private val colors = MdColors(Color.Black, Color.Blue, Color.LightGray)
    private lateinit var root: View

    private fun webViews() = (root.rootView as ViewGroup).descendants.filterIsInstance<WebView>().toList()

    private fun assertPreviewUi(canExpand: Boolean = false) {
        for (label in listOf("HTML", "Source", "Render", sample)) ui.onNodeWithText(label).assertDoesNotExist()
        val expand = ui.onNodeWithContentDescription("Open full screen")
        if (canExpand) expand.assertIsDisplayed().assertHasClickAction().assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        else expand.assertDoesNotExist()
    }

    @Test fun mixedReplyOpensActionsFromTheCardAndNeverFallsBackToHtmlOnCaptureFailure() {
        val text = "Before\n\n~~~html-preview\n$sample\n~~~\n\nAfter"
        val message = ChatMessage("estimate", Sender.Agent, MessageContent.Text(text), Instant.EPOCH)
        val nav = ChatNavigation(null, "owner")
        var target by mutableStateOf<MessageTarget?>(null)
        ui.setContent {
            root = LocalView.current
            DotsTheme(DotPalettes.Sky) {
                val scope = rememberCoroutineScope()
                MessageRow(0, ChatRow.Bubble(message, false, false, true, false), {}, {}, {},
                    onMenu = { target = it }, onReply = {}, replySource = null, agentName = "Menaka",
                    nav = nav, timeReveal = remember { TimestampReveal(scope, 80f) })
                target?.let { MessageActions(it, nav, { target = null }, {}, onReply = {}) }
            }
        }
        val clipboard = root.context.getSystemService(ClipboardManager::class.java)
        ui.runOnIdle {
            val view = webViews().single()
            // Robolectric stubs WebView.performLongClick, so dispatch to its installed listener.
            assertTrue(shadowOf(view).onLongClickListener.onLongClick(view))
            assertNotNull(target?.shareCard)
        }
        ui.onNodeWithText("Copy").performClick()
        ui.runOnIdle { assertEquals(text, clipboard.primaryClip!!.getItemAt(0).text) }
        ui.onNodeWithText("Before").performTouchInput { longClick() }
        ui.runOnIdle { assertNotNull(target?.shareCard) }
        ui.onNodeWithText("Copy as image").assertDoesNotExist()
        ui.onNodeWithText("Share").assertDoesNotExist()
        ui.onNodeWithText("Copy for WhatsApp").performClick()
        ui.runOnIdle { assertEquals("Estimate ₹2800", clipboard.primaryClip!!.getItemAt(0).text) }
        ui.onNodeWithText("Before").performTouchInput { longClick() }
        ui.onNodeWithText("Share as image").performClick()
        ui.runOnIdle {
            assertEquals(root.context.getString(R.string.html_share_failed), ShadowToast.getTextOfLatestToast())
            assertEquals("Estimate ₹2800", clipboard.primaryClip!!.getItemAt(0).text)
        }
    }

    @Test fun plainHtmlOpensDirectlyAndKeepsFullScreenAndZoomInMessageActions() {
        val text = "~~~html\n$sample\n~~~"
        val message = ChatMessage("plain", Sender.Agent, MessageContent.Text(text), Instant.EPOCH)
        val nav = ChatNavigation(null, "owner")
        var target by mutableStateOf<MessageTarget?>(null)
        var visible by mutableStateOf(true)
        var avoidJump by mutableStateOf(false)
        ui.setContent {
            root = LocalView.current
            DotsTheme(DotPalettes.Sky) {
                if (visible) {
                    val scope = rememberCoroutineScope()
                    MessageRow(0, ChatRow.Bubble(message, false, false, true, false), {}, {}, {},
                        onMenu = { target = it }, onReply = {}, replySource = null, agentName = "Menaka",
                        nav = nav, timeReveal = remember { TimestampReveal(scope, 80f) }, avoidJump = avoidJump)
                    target?.let { MessageActions(it, nav, { target = null }, {}, onReply = {}) }
                }
            }
        }
        assertPreviewUi(canExpand = true)
        val view = ui.runOnIdle {
            val view = webViews().single()
            val data = shadowOf(view).lastLoadDataWithBaseURL
            assertNull(data.baseUrl)
            assertNull(data.historyUrl)
            assertEquals("text/html", data.mimeType)
            assertTrue(data.data.contains("sandbox=\"allow-scripts\""))
            assertTrue(data.data.contains("&lt;strong"))
            shadowOf(view).webChromeClient.onReceivedTitle(view, "height:275")
            view
        }
        ui.runOnIdle {
            assertEquals(275, (view.parent as View).height)
            avoidJump = true
        }
        val expand = ui.onNodeWithContentDescription("Open full screen")
        assertTrue(expand.getUnclippedBoundsInRoot().right <= 360.dp - 48.dp)
        expand.performTouchInput { click() }
        ui.runOnIdle { assertNull(target) }
        ui.onNodeWithContentDescription("Zoom out").performClick()
        ui.onNodeWithText("75%").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.runOnIdle { shadowOf(view).webChromeClient.onReceivedTitle(view, "height:18000") }
        ui.runOnIdle {
            assertTrue((view.parent as View).height in 276..500)
            assertTrue(shadowOf(view).onLongClickListener.onLongClick(view))
            assertNotNull(target?.shareCard)
        }
        ui.onNodeWithText("Open full screen").performClick()
        ui.onNodeWithContentDescription("Zoom in").performClick()
        ui.onNodeWithText("125%").performClick()
        ui.onNodeWithText("100%").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        assertPreviewUi(canExpand = true)
        ui.runOnIdle {
            assertSame(view, webViews().single())
            visible = false
        }
        ui.runOnIdle {
            assertTrue(shadowOf(view).wasDestroyCalled())
            assertTrue(webViews().isEmpty())
        }
    }

    @Test fun longCardScrollsFirstThenHandsOffBothAtTheEdgeAndOnTheNextDrag() {
        val chat = LazyListState(1)
        val text = "~~~html-preview\n$sample\n~~~"
        val message = ChatMessage("card", Sender.Agent, MessageContent.Text(text), Instant.EPOCH)
        val nav = ChatNavigation(null, "owner")
        var target: MessageTarget? = null
        ui.setContent {
            root = LocalView.current
            DotsTheme(DotPalettes.Sky) {
                val scope = rememberCoroutineScope()
                LazyColumn(Modifier.fillMaxSize(), state = chat, reverseLayout = true) {
                    item { Spacer(Modifier.height(900.dp)) }
                    item {
                        Box(Modifier.testTag("row")) {
                            MessageRow(0, ChatRow.Bubble(message, false, false, true, false), {}, {}, {},
                                onMenu = { target = it }, onReply = {}, replySource = null, agentName = "Menaka",
                                nav = nav, timeReveal = remember { TimestampReveal(scope, 80f) })
                        }
                    }
                    item { Spacer(Modifier.height(900.dp)) }
                }
            }
        }
        ui.runOnIdle {
            val view = webViews().single()
            shadowOf(view).webChromeClient.onReceivedTitle(view, "height:620")
        }
        val card = ui.onNode(hasScrollAction() and hasAnyAncestor(hasTestTag("row")), useUnmergedTree = true)
        val axis = card.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        fun top() = ui.onNodeWithTag("row").getUnclippedBoundsInRoot().top
        fun drag(dy: Float) {
            card.performTouchInput {
                down(center)
                moveBy(Offset(0f, dy))
                advanceEventTime(180)
                moveBy(Offset.Zero)
                up()
            }
            ui.waitForIdle()
        }
        val start = top()
        drag(-80f)
        assertTrue(axis.value() > 0 && axis.value() < axis.maxValue())
        assertEquals(start, top())
        drag(-165f)
        assertEquals(axis.maxValue(), axis.value(), 0f)
        val bottom = top()
        assertTrue(bottom < start)
        drag(-70f)
        val afterBottom = top()
        assertTrue(afterBottom < bottom)
        drag(80f)
        assertTrue(axis.value() > 0 && axis.value() < axis.maxValue())
        assertEquals(afterBottom, top())
        drag(165f)
        assertEquals(0f, axis.value(), 0f)
        val beforeTop = top()
        assertTrue(beforeTop > afterBottom)
        drag(70f)
        assertTrue(top() > beforeTop)
        assertNull(target)
        card.performTouchInput { longClick() }
        ui.runOnIdle { assertNotNull(target?.shareCard) }
    }

    @Test fun noMarkupWhileStreamingOrIfTheRendererTimesOut() {
        val text = "~~~html-preview\n$sample\n~~~"
        var final by mutableStateOf(false)
        ui.setContent {
            root = LocalView.current
            DotsTheme(DotPalettes.Sky) { MarkdownText(parseMarkdown(text, isFinal = final), colors, "card") }
        }
        assertPreviewUi()
        ui.runOnIdle {
            assertTrue(webViews().isEmpty())
            final = true
        }
        assertPreviewUi()
        ui.runOnIdle { assertEquals(1, webViews().size) }
        ui.mainClock.advanceTimeBy(8_100)
        ui.onNodeWithText("Preview unavailable").assertIsDisplayed()
        assertPreviewUi()
        ui.runOnIdle { assertTrue(webViews().isEmpty()) }
    }

    @Test fun onlyBoundedUnexpiredReceivedHtmlFilesLoadAutomatically() {
        val file = files.newFile("visual.html").apply { writeText(sample) }
        val attachment = MessageContent.File(file.name, "text/html", file.length())
        val loads = mutableListOf<String>()
        var held = false
        val controls = AttachmentControls({ loads.add(it); file }, { _, _ -> fail("Opened externally") })
        ui.setContent {
            root = LocalView.current
            DotsTheme(DotPalettes.Sky) {
                Column {
                    FileBubble("mine", attachment, true, controls)
                    FileBubble("other", MessageContent.File("plain.txt", "text/plain", 10), false, controls)
                    FileBubble("expired", attachment.copy(ticketUntil = 1), false, controls)
                    FileBubble("unknown", attachment.copy(size = 0), false, controls)
                    FileBubble("oversize", attachment.copy(size = MAX_HTML_BYTES.toLong() + 1), false, controls)
                    FileBubble("received", attachment, false, controls, onLongClick = { held = true })
                }
            }
        }
        ui.waitUntil(5_000) { ui.runOnIdle { webViews().isNotEmpty() } }
        assertPreviewUi(canExpand = true)
        val view = ui.runOnIdle { webViews().single() }
        ui.onNodeWithContentDescription("Open full screen").performTouchInput { click() }
        ui.onNodeWithContentDescription("Zoom in").performClick()
        ui.onNodeWithText("125%").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.runOnIdle {
            assertEquals(listOf("received"), loads)
            assertSame(view, webViews().single())
            assertTrue(shadowOf(view).onLongClickListener.onLongClick(view))
            assertTrue(held)
        }
        ui.mainClock.advanceTimeBy(8_100)
        ui.onNodeWithText("Preview unavailable").assertIsDisplayed()
        assertPreviewUi()
    }

    @Test fun incompleteAndOversizeCardsNeverExposeSourceOrCreateARenderer() {
        ui.setContent {
            root = LocalView.current
            DotsTheme(DotPalettes.Sky) {
                Column {
                    CodeBlock(MdBlock.Code("html", sample, closed = false), colors)
                    CodeBlock(MdBlock.Code("html-preview", "a".repeat(MAX_HTML_BYTES + 1)), colors)
                }
            }
        }
        ui.onAllNodesWithText("Preview unavailable").assertCountEquals(2)
        assertPreviewUi()
        ui.runOnIdle { assertTrue(webViews().isEmpty()) }
    }

    @Suppress("DEPRECATION")
    @Test fun webViewDenyRulesAreIndependentOfThePagePolicy() {
        val view = WebView(org.robolectric.RuntimeEnvironment.getApplication())
        try {
            val heights = mutableListOf<Int>()
            view.configurePreview({ heights.add(it) }, { fail("Renderer failure") })
            with(view.settings) {
                assertTrue(javaScriptEnabled)
                assertTrue(blockNetworkLoads)
                assertFalse(allowFileAccess)
                assertFalse(allowContentAccess)
                assertFalse(allowUniversalAccessFromFileURLs)
                assertFalse(allowFileAccessFromFileURLs)
                assertFalse(domStorageEnabled)
                assertFalse(javaScriptCanOpenWindowsAutomatically)
                assertEquals(WebSettings.LOAD_NO_CACHE, cacheMode)
                assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, mixedContentMode)
            }
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, view.importantForAutofill)
            val shadow = shadowOf(view)
            assertTrue(shadow.createdPorts.isEmpty())
            assertNull(shadow.getJavascriptInterface("Android"))
            val client = shadow.webViewClient
            for (url in listOf("https://example.org", "http://localhost", "file:///android_asset/secret",
                "content://test", "intent://open", "javascript:alert(1)", "tel:123", "blob:null/x", "about:blank")) {
                for (main in listOf(true, false)) {
                    val req = request(url, main)
                    assertTrue(url, client.shouldOverrideUrlLoading(view, req))
                    assertEquals(url, 403, client.shouldInterceptRequest(view, req)?.statusCode)
                }
            }
            assertFalse(client.shouldOverrideUrlLoading(view, request("about:srcdoc", false)))
            assertTrue(client.shouldOverrideUrlLoading(view, request("about:srcdoc", true)))
            assertNull(client.shouldInterceptRequest(view, request("data:image/png;base64,AAAA", false)))
            for (title in listOf("browser", "height:70", "height:20001", "height:140")) {
                shadow.webChromeClient.onReceivedTitle(view, title)
            }
            assertEquals(listOf(140), heights)
        } finally {
            view.destroy()
        }
    }

    @Test fun themeCoversTheInlineVisualPaletteInBothModes() {
        val light = htmlTheme(DotPalettes.Sky)
        Ink.dark = true
        val dark = try { htmlTheme(DotPalettes.Sky) } finally { Ink.dark = false }
        assertTrue(light.contains("color-scheme: light"))
        assertTrue(dark.contains("color-scheme: dark"))
        assertNotEquals(light, dark)
        for (style in listOf(light, dark)) {
            for (name in listOf("background", "foreground", "muted", "card", "popover", "secondary", "border",
                "ring", "primary", "accent", "destructive", "warning", "success", "info", "code-background",
                "chart-1", "chart-2", "chart-3", "chart-4", "chart-5", "chart-6", "radius", "font-sans", "font-mono")) {
                assertTrue(name, style.contains("--$name:"))
            }
        }
    }

    private fun request(url: String, main: Boolean) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = main
        override fun isRedirect() = false
        override fun hasGesture() = true
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }
}
