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
    private var sent = 0
    private var closed = false
    private fun show() {
        rule.setContent {
            DotsTheme(DotPalettes.Sky, dark = true) {
                ConfirmTask(task, { closed = true }) { sent++; true }
            }
        }
        rule.onNodeWithText(task.title).assertIsDisplayed()
        rule.onNodeWithText("20 Dec 2026").assertIsDisplayed()
        assertEquals(0, sent)
    }

    @Test fun cancelSendsNothing() {
        show()
        val image = rule.runOnIdle {
            val view = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                view.draw(android.graphics.Canvas(it))
            }
        }
        java.io.File("build/zen-previews").apply { mkdirs() }.resolve("widget-dialog.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { assertTrue(closed); assertEquals(0, sent) }
    }

    @Test fun showsAnimatedCheckAndDisablesRepeatBeforeClosing() {
        show()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Mark done").performClick()
        rule.mainClock.advanceTimeBy(180)
        rule.onNodeWithText("Done").assertIsDisplayed()
        rule.onNodeWithText("Mark done").assertIsNotEnabled()
        assertEquals(1, sent)
        assertFalse(closed)
        rule.mainClock.advanceTimeBy(500)
        assertTrue(closed)
    }
}
