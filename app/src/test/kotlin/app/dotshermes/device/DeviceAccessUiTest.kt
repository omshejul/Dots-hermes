package app.dotshermes.device

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import java.io.File
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeviceAccessUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun backgroundRequiresOptInAndAllCanBeRevoked() {
        val access = DeviceAccess(RuntimeEnvironment.getApplication(), "demo")
        var open by mutableStateOf(true)
        rule.setContent {
            DotsTheme(DotPalettes.Sky, dark = true) {
                if (open) DeviceAccessDialog("demo") { open = false }
            }
        }
        rule.onNodeWithText("While using other apps").assertDoesNotExist()
        rule.onNodeWithText("Phone status").performClick()
        rule.onNodeWithText("While using other apps").performScrollTo().performClick()
        rule.onNodeWithText("Screenshot requests").performScrollTo().performClick()
        rule.onNodeWithText("Choose what Menaka can request", substring = true).performScrollTo()
        rule.waitForIdle()
        Assert.assertTrue(access.enabled("background"))
        val node = rule.onNode(isDialog()).fetchSemanticsNode()
        val root = (node.root as android.view.View).rootView
        val bitmap = rule.runOnIdle {
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { root.draw(Canvas(it)) }
        }
        File("build/zen-previews").apply { mkdirs() }.resolve("device-access.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        rule.onNodeWithText("Turn all off").performClick()
        rule.onNodeWithText("While using other apps").assertDoesNotExist()
        Assert.assertFalse(access.enabled("screen"))
        Assert.assertFalse(access.enabled("status"))
        rule.onNodeWithText("Done").performClick()
        rule.onNodeWithText("Device access").assertDoesNotExist()
    }

    @Test fun screenshotCannotBeSentWithoutSelectionAndApproval() {
        val request = ScreenRequest("demo")
        rule.setContent { DotsTheme(DotPalettes.Sky) { ScreenshotPrompt(request) } }
        rule.onNodeWithText("Share once").assertDoesNotExist()
        rule.onNodeWithText("Choose image").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        Assert.assertTrue(request.answer.isCompleted)
    }
}
