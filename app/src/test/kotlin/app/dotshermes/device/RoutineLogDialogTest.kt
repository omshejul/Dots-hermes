package app.dotshermes.device

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutineLogDialogTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val changes = mutableListOf<Boolean>()

    private fun show() {
        rule.setContent {
            DotsTheme(DotPalettes.Sky) {
                RoutineLogDialog(sharingChanged = { changes.add(RoutineLog.enabled(app)) }, close = {})
            }
        }
    }

    @Test fun startsOffAndRequiresConfirmationToDisableAndErase() {
        show()
        rule.onNodeWithText("Only a summary goes to Menaka", substring = true).assertIsDisplayed()
        val toggle = rule.onNodeWithText("Keep a routine log")
        toggle.performScrollTo().assertIsOff().performClick()
        rule.onNodeWithText("No observations yet.").performScrollTo().assertIsDisplayed()
        assertEquals(listOf(true), changes)
        RoutineLog.record(app, "reminder_closed")
        toggle.performClick()
        rule.onNodeWithText("Cancel").performClick()
        toggle.assertIsOn().performClick()
        assertTrue(RoutineLog.days(app).isNotEmpty())
        rule.onNodeWithText("Turn off and erase").performClick()
        toggle.assertIsOff()
        assertEquals(listOf(true, false), changes)
        toggle.performClick()
        rule.runOnIdle { assertTrue(RoutineLog.days(app).isEmpty()) }
    }

    @Test fun correctOneObservationAndRestoreAnExceptionalDay() {
        RoutineLog.enable(app, true)
        RoutineLog.record(app, "leave_home")
        RoutineLog.record(app, "reminder_snoozed")
        show()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        rule.onNodeWithText("Left home").assertIsDisplayed()
        rule.onNodeWithText("Snoozed a reminder").assertIsDisplayed()
        rule.onNodeWithText("Mark day exceptional").performClick()
        rule.onNodeWithText("Summarized separately").assertIsDisplayed()
        assertTrue(RoutineLog.days(app).single().exceptional)
        rule.onNodeWithText("Restore day").performClick()
        rule.onAllNodesWithText("Remove")[0].performClick()
        rule.onNodeWithText("Left home").assertDoesNotExist()
        val day = RoutineLog.days(app).single()
        assertFalse(day.exceptional)
        assertEquals(setOf("reminder_snoozed"), day.entries.keys)
    }

    @Test fun eraseKeepsLoggingOn() {
        RoutineLog.enable(app, true)
        RoutineLog.record(app, "charging_start")
        show()
        rule.onNodeWithText("Erase log").performClick()
        rule.onNodeWithText("Erase all observations?").assertIsDisplayed()
        rule.onNodeWithText("Erase all observations").performClick()
        rule.onNodeWithText("No observations yet.").performScrollTo().assertIsDisplayed()
        assertTrue(RoutineLog.enabled(app))
        assertTrue(RoutineLog.days(app).isEmpty())
        assertEquals(listOf(true), changes)
    }
}
