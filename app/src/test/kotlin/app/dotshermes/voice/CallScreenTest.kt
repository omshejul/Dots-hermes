package app.dotshermes.voice

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.push.DueReminder
import app.dotshermes.push.ReminderScreen
import app.dotshermes.ui.DotAppearance
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h550dp")
class CallScreenTest {
    @get:Rule val ui = createComposeRule()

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
