package app.dotshermes.ui.screen

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.data.gateway.LiveBrowserClient
import app.dotshermes.data.model.ScreenInput
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiveBrowserUiTest {
    @get:Rule val ui = createComposeRule()
    private val sent = mutableListOf<JSONObject>()
    private val browser = LiveBrowserClient { sent.add(JSONObject(it)) }
    private var open by mutableStateOf(true)
    private fun receive(grant: Boolean, epoch: Int, desktop: Boolean = false, active: Boolean = false) {
        val frame = JSONObject().put("session", "tab").put("host", "test.example")
            .put("type", if (active) "browser_active" else "browser_frame")
            .put("control", grant).put("epoch", epoch).put("desktop", desktop).put("ts", epoch + 1)
        if (!active) {
            val stream = ByteArrayOutputStream()
            Bitmap.createBitmap(if (desktop) 720 else 360, if (desktop) 360 else 720, Bitmap.Config.ARGB_8888)
                .compress(Bitmap.CompressFormat.JPEG, 65, stream)
            frame.put("data", Base64.getEncoder().encodeToString(stream.toByteArray()))
        }
        browser.receive(frame)
    }
    private fun page() = ui.onNodeWithContentDescription("Browser screen")
    private fun awaitFrame() {
        ui.waitUntil(6_000) { ui.onAllNodesWithContentDescription("Browser screen").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun launch() {
        receive(false, 0, active = true)
        ui.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                if (open) LiveBrowserViewer(browser, "tab", "Menaka") { open = false }
            }
        }
        ui.onNodeWithText("test.example").assertIsDisplayed()
        ui.onNodeWithText("Take over").assertIsNotEnabled()
        assertTrue(sent.single().getBoolean("on"))
        ui.runOnIdle { receive(false, 0) }
        awaitFrame()
        ui.onNodeWithText("Take over").performClick()
        page().performTouchInput { click(center) }
        assertEquals(2, sent.size)
        assertTrue(sent.last().getBoolean("takeover"))
        ui.runOnIdle { receive(true, 1, active = true) }
        page().assertDoesNotExist()
        ui.onNode(hasSetTextAction()).assertDoesNotExist()
        ui.onNodeWithContentDescription("Use desktop view").assertDoesNotExist()
        ui.runOnIdle { receive(true, 1) }
        awaitFrame()
    }

    @Test fun oversizedPasteBlocksBothSendActionsAndRemainsPrivate() {
        launch()
        val field = ui.onNode(hasSetTextAction())
        val enter = ui.onNodeWithContentDescription("Send and press Enter")
        enter.assertIsNotEnabled()
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        field.performTextInput("query")
        ui.onNodeWithContentDescription("Show typed text").performClick()
        ui.onNodeWithContentDescription("Hide typed text").assertIsDisplayed()
        field.performTextInput("x".repeat(1001))
        ui.onNodeWithText("Edit too long.", substring = true).assertIsDisplayed()
        enter.assertIsNotEnabled()
        field.performImeAction()
        assertEquals(2, sent.size)
        field.performTextReplacement("x".repeat(1000))
        enter.assertIsEnabled().performClick()
        assertEquals("x".repeat(1000), sent[sent.lastIndex - 1].getString("text"))
        assertEquals("Enter", sent.last().getString("key"))
        enter.assertIsNotEnabled()
        ui.onNodeWithContentDescription("Show typed text").assertIsNotEnabled()
    }

    @Test fun failedTextWriteNeverSendsEnterAndKeepsTheDraft() {
        val attempted = mutableListOf<ScreenInput>()
        ui.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                TakeoverControls({ attempted.add(it); false }) {}
            }
        }
        ui.onNode(hasSetTextAction()).performTextInput("query")
        ui.onNodeWithContentDescription("Send and press Enter").performClick().assertIsEnabled()
        assertEquals(listOf(ScreenInput.Type("query")), attempted)
    }

    @Test fun controlStartsOnlyAfterGrantAndHandbackNeverTouchesChat() {
        launch()
        page().performTouchInput { click(center) }
        assertEquals("click", sent.last().getString("action"))
        assertEquals(.5, sent.last().getDouble("x"), .02)
        assertEquals(.5, sent.last().getDouble("y"), .02)
        ui.onNode(hasSetTextAction()).performTextInput("Test")
        ui.onNode(hasSetTextAction()).performImeAction()
        assertEquals("type", sent.last().getString("action"))
        ui.onNodeWithText("Hand back").performClick()
        assertFalse(sent.last().getBoolean("takeover"))
        ui.runOnIdle { receive(false, 2) }
        awaitFrame()
        ui.onNodeWithText("Take over").assertIsDisplayed()
        assertTrue(sent.all { it.getString("type") in listOf("browser_input", "browser_watch") })
    }

    @Test fun desktopZoomAndCloseReleaseThePageEvenWhileControlling() {
        launch()
        ui.onNodeWithContentDescription("Use desktop view").performClick()
        assertEquals("viewport", sent.last().getString("action"))
        assertTrue(sent.last().getBoolean("desktop"))
        ui.runOnIdle { receive(true, 2, desktop = true) }
        awaitFrame()
        ui.onNodeWithContentDescription("Enlarge page").performClick()
        ui.onNodeWithContentDescription("Fit to screen").assertIsDisplayed()
        ui.onNodeWithContentDescription("Use mobile view").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.runOnIdle {
            assertFalse(sent.last().getBoolean("on"))
            assertNull(browser.view.value?.jpeg)
            assertFalse(open)
        }
    }
}
