package app.dotshermes.widget

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], application=Application::class, qualifiers="w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TaskConfirmationTest {
    @get:Rule val rule = createComposeRule()
    private val task = Task("a".repeat(64), "Send the full set of drawings to the printer", LocalDate.of(2026,12,20))
    private var custom = 0
    private var sent = 0
    private var closed = false
    private fun show(selected: Task = task) {
        rule.setContent {
            DotsTheme(DotPalettes.Sky, dark = true) {
                ConfirmTask(selected, close = { closed = true }, message = { custom++ }) { sent++ }
            }
        }
        rule.onNodeWithText(task.title).assertIsDisplayed()
        rule.onNodeWithText("20 Dec 2026").assertIsDisplayed()
        assertEquals(0, sent)
    }

    @Test fun customDoesNotConfirmEvenOnRapidTaps() {
        show()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Send custom message").assertIsDisplayed().performClick()
        rule.onNodeWithText("Mark done").performClick()
        assertEquals(1, custom)
        assertEquals(0, sent)
        assertTrue(closed)
    }

    @Test fun checkedTaskCanStillBeDiscussedButNotCheckedAgain() {
        show(task.copy(checkedAt = System.currentTimeMillis()))
        rule.onNodeWithText("Mark done").assertDoesNotExist()
        rule.onNodeWithText("When I get home").assertDoesNotExist()
        rule.onNodeWithText("Send custom message").performClick()
        assertEquals(1, custom)
        assertEquals(0, sent)
    }

    @Test fun choosingAnArrivalDoesNotSendOrCompleteTheTask() {
        show()
        rule.onNodeWithText("When I get home").assertIsDisplayed()
        rule.onNodeWithContentDescription("Other arrival places").performClick()
        rule.onNodeWithText("When I reach work").performClick()
        rule.onNodeWithText("Where do you work?").assertIsDisplayed()
        assertEquals(0, sent)
        assertEquals(0, custom)
        assertFalse(closed)
    }

    private fun capture(name: String) {
        val image = rule.runOnIdle {
            val view = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                view.draw(android.graphics.Canvas(it))
            }
        }
        java.io.File("build/zen-previews").apply { mkdirs() }.resolve("$name.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test @Config(qualifiers="w320dp-h620dp-mdpi")
    fun compactWithLargeText() {
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, 1.4f)) {
                DotsTheme(DotPalettes.Bubblegum) {
                    ConfirmTask(task, close = {}, message = { custom++ }) { sent++ }
                }
            }
        }
        rule.onNodeWithText("Mark done").assertIsDisplayed()
        rule.onNodeWithText("Send custom message").assertIsDisplayed()
        capture("widget-message-compact")
    }

    @Test fun cancelSendsNothing() {
        show()
        capture("widget-dialog")
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { assertTrue(closed); assertEquals(0, sent); assertEquals(0, custom) }
    }

    @Test fun confirmationHandsOffImmediatelyAndOnlyOnce() {
        show()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Mark done").performClick()
        rule.onNodeWithText("Mark done").performClick()
        assertEquals(1, sent)
        assertEquals(0, custom)
        assertTrue(closed)
    }
}
