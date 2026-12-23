package app.dotshermes.ui.screen

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.chat.ComposerMenu
import app.dotshermes.ui.theme.DotsTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BrowserLauncherTest {
    @get:Rule val ui = createComposeRule()

    @Test fun bothMenusOpenAndCancelWithoutSendingOrConnecting() {
        var zen by mutableStateOf(true)
        var expanded by mutableStateOf(true)
        var browser by mutableStateOf(false)
        var requests = 0
        ui.setContent {
            DotsTheme(DotAppearance().palette, dark = zen) {
                ComposerMenu(expanded, { expanded = it }, if (zen) ({ fail() }) else null,
                    null, { fail() }, { fail() }, { fail() }, { fail() }, { browser = true })
                if (browser) BrowserDialog({ requests++; null }) { browser = false }
            }
        }
        repeat(2) {
            ui.onNodeWithText("Camera").assertExists()
            ui.onNodeWithText("Photos").assertExists()
            ui.onNodeWithText("Browser").performScrollTo().performClick()
            ui.onNodeWithText("Website").assertIsDisplayed()
            ui.onNode(hasSetTextAction()).performTextInput("http://example.org")
            ui.onNodeWithText("Open browser").performClick()
            ui.onNodeWithText("Enter a public HTTPS address.").assertExists()
            ui.onNodeWithText("Cancel").performClick()
            ui.runOnIdle {
                assertFalse(expanded)
                assertFalse(browser)
                assertEquals(0, requests)
                zen = false
                expanded = true
            }
        }
    }
}
