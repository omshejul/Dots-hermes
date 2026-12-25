package app.dotshermes.voice

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import app.dotshermes.ui.DotAppearance
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuidedCallUiTest {
    @get:Rule val ui = createComposeRule()
    private val guide = CallGuide().apply { available = true }
    private var share = 0
    private var stop = 0
    private var back = 0
    private var end = 0
    private lateinit var view: View

    private fun open(scale: Float = 1f) {
        val phone = CallOutput(1, OutputKind.Phone, "Phone")
        val speaker = CallOutput(2, OutputKind.Speaker, "Speaker")
        ui.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                ActiveCallScreen(DotAppearance(), null, 73L, false, CallRoutes(listOf(phone, speaker), phone),
                    {}, { end++ }, { true }, guide, { share++ }, { stop++ }, { back++ })
            }
        }
    }

    private fun render(name: String) = ui.runOnIdle {
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        File("build/zen-previews").apply { mkdirs() }.resolve("call-$name.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }

    private fun sharing() {
        guide.sharing = true
        guide.showChat = true
        guide.messages = listOf(
            CallLine(true, "How do I switch on dark mode?"),
            CallLine(false, "Tap Display & touch\nIt’s just below Notifications, next to the blue sun.")
        )
        guide.hint = GuideHint("Tap Display & touch", "It’s just below Notifications, next to the blue sun.",
            RectF(.1f, .56f, .75f, .66f))
    }

    private fun viewPortrait() {
        ui.onNodeWithContentDescription("View Menaka portrait").assertIsDisplayed().performClick()
        ui.onNodeWithContentDescription("Menaka portrait").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithContentDescription("Menaka portrait").assertDoesNotExist()
    }

    @Test fun bothPortraitsOpenWithoutEndingOrSharingAndControlsStayAtThumbHeight() {
        open()
        val circle = ui.onNodeWithText("End").fetchSemanticsNode().boundsInRoot
        val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
        assertEquals(root.center.x, circle.center.x, 1f)
        assertTrue((circle.top + 40f) / root.height in .70f.. .80f)
        render("share")
        viewPortrait()
        assertEquals(0, share)
        ui.onNodeWithText("Share screen").performClick()
        assertEquals(1, share)
        ui.runOnIdle { sharing() }
        ui.onNodeWithText("Tap Display & touch", substring = true).assertIsDisplayed()
        ui.onNodeWithText("How do I switch on dark mode?").assertIsDisplayed()
        ui.onNodeWithText("Sharing paused", substring = true).assertIsDisplayed()
        render("in-chat")
        viewPortrait()
        assertEquals(0, end)
        assertEquals(circle, ui.onNodeWithText("End").fetchSemanticsNode().boundsInRoot)
        ui.onNodeWithContentDescription("Show floating instructions").assertIsOn().performClick().assertIsOff()
        ui.onNodeWithText("Tap Display & touch", substring = true).assertIsDisplayed()
        assertNotNull(guide.hint?.target)
        ui.onNodeWithText("Back to screen").performClick()
        assertEquals(1, back)
        ui.onNodeWithText("Stop sharing").performClick()
        assertEquals(1, stop)
    }

    @Test fun unsentDraftRemainsUntilAcceptedAndCanSurviveCollapse() {
        open()
        ui.onNodeWithContentDescription("Show chat").performClick()
        ui.onNodeWithContentDescription("Send").assertIsNotEnabled()
        val field = ui.onNode(hasSetTextAction())
        field.performTextInput("Where do I tap?")
        ui.onNodeWithContentDescription("Send").performClick()
        ui.onNodeWithText("Couldn’t send. Try again.").assertIsDisplayed()
        ui.onNodeWithContentDescription("Hide chat").performClick()
        field.assertDoesNotExist()
        ui.onNodeWithContentDescription("Show chat").performClick()
        assertEquals("Where do I tap?", guide.draft)
        var sent = ""
        guide.send = { sent = it; true }
        field.performImeAction()
        ui.waitForIdle()
        assertEquals("Where do I tap?", org.json.JSONObject(sent).getString("text"))
        assertEquals("", guide.draft)
        ui.onNodeWithText("Where do I tap?").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w320dp-h540dp-mdpi")
    fun compactChatKeepsActionsReachableAndTranscriptScrollable() {
        sharing()
        guide.messages = List(18) { CallLine(it % 2 == 1, "Line $it") }
        open(1.3f)
        ui.onNodeWithText("Return").assertIsDisplayed()
        ui.onNodeWithText("Stop sharing").assertIsDisplayed().performClick()
        ui.onNodeWithText("End").assertIsDisplayed()
        ui.onNodeWithContentDescription("Send").assertIsDisplayed()
        ui.onNodeWithText("Line 17").assertIsDisplayed()
        render("in-chat-compact")
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(17)
        ui.onNodeWithText("Line 0").assertIsDisplayed()
    }
}
