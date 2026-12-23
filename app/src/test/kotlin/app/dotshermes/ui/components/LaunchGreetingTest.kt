package app.dotshermes.ui.components

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LaunchGreetingTest {
    @get:Rule val rule = createComposeRule()

    @Test fun rotatesThroughEachLocalPeriodWithoutRepeatingLastThree() {
        var recent = ""
        val pools = listOf(6 to "2037", 12 to "1573", 18 to "0461", 23 to "2643")
        for ((hour, pool) in pools) {
            val seen = mutableSetOf<Char>()
            repeat(4) {
                val choice = nextGreeting(hour, recent).digitToChar()
                assertFalse(choice in recent)
                seen += choice
                recent = (choice + recent).take(3)
            }
            assertEquals(pool.toSet(), seen)
        }
    }

    @Test fun greetingRendersThenReleasesTheScreen() {
        rule.mainClock.autoAdvance = false
        var showing by mutableStateOf(true)
        lateinit var view: View
        rule.setContent {
            view = LocalView.current
            DotsTheme(DotPalettes.Bubblegum, dark = true) {
                if (showing) LaunchGreeting(DotAppearance(palette = DotPalettes.Bubblegum)) { showing = false }
            }
        }
        fun frame(ms: Long): Bitmap {
            rule.mainClock.advanceTimeBy(ms)
            return rule.runOnIdle {
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                    view.draw(Canvas(it))
                    val dir = File("build/zen-previews").apply { mkdirs() }
                    dir.resolve("launch-$ms.png").outputStream().use { out ->
                        it.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                }
            }
        }
        val hello = frame(480)
        rule.onNodeWithText("Menaka").assertExists()
        assertFalse(hello.sameAs(frame(460)))
        rule.mainClock.advanceTimeBy(400)
        rule.onNodeWithText("Menaka").assertDoesNotExist()
    }
}
