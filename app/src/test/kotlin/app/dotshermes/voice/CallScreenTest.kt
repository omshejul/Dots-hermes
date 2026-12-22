package app.dotshermes.voice

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.push.DueReminder
import app.dotshermes.push.ReminderScreen
import app.dotshermes.ui.DotAppearance
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h550dp")
class CallScreenTest {
    @get:Rule val ui = createComposeRule()

    @Config(qualifiers = "w390dp-h820dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun incomingPressesCanBeCancelledWithoutTakingAction() {
        val item = DueReminder("sample", "Collect tickets", "agent", checkin = "voice_call")
        lateinit var view: View
        var result = ""
        ui.setContent {
            view = LocalView.current
            ReminderScreen(item, DotAppearance()) { result = it }
        }
        fun render(suffix: String) = ui.runOnIdle {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/zen-previews").apply { mkdirs() }.resolve("call-incoming$suffix.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        render("")
        for (label in listOf("Snooze 10 min", "Decline", "Answer")) {
            val button = ui.onNodeWithText(label).assertIsDisplayed().assertIsEnabled()
            button.performTouchInput { down(center) }
            ui.mainClock.advanceTimeBy(160)
            render("-${label.substringBefore(' ').lowercase()}-pressed")
            button.performTouchInput { cancel() }
            ui.mainClock.advanceTimeBy(400)
            button.assertIsEnabled()
            Assert.assertEquals("", result)
        }
    }

    @Test fun incomingKeepsReasonPrivateAndAnswerIsExplicit() {
        val item = DueReminder("sample", "Collect tickets", "agent", checkin = "voice_call")
        var result = ""
        ui.setContent { ReminderScreen(item, DotAppearance()) { result = it } }
        ui.onNodeWithText("Collect tickets").assertDoesNotExist()
        for (label in listOf("Menaka", "Decline", "Snooze 10 min", "Answer"))
            ui.onNodeWithText(label).assertIsDisplayed()
        val decline = ui.onNodeWithText("Decline").fetchSemanticsNode().boundsInRoot
        Assert.assertEquals(ui.onRoot().fetchSemanticsNode().boundsInRoot.center.x, decline.center.x, 1f)
        Assert.assertEquals("", result)
        ui.onNodeWithText("Answer").performClick()
        Assert.assertEquals("answer", result)
    }
}
