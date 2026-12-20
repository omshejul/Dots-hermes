package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color.red
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.dotshermes.AppContainer
import app.dotshermes.data.model.*
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import java.io.File
import java.time.Instant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeaderGlassTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun onlyPixelsAboveTheEyesSoften() {
        rule.setContent {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Canvas(Modifier.fillMaxSize().underChatHeader(43.dp, 154.dp, rememberGraphicsLayer())) {
                    for (x in 0 until size.width.toInt() step 4) {
                        drawRect(Color.White, Offset(x.toFloat(), 0f), Size(2f, size.height))
                    }
                }
            }
        }
        val bitmap = snapshot("header-stripes")
        fun intensity(x: Int, y: Int) = red(bitmap.getPixel(x, y))
        assertEquals(0, intensity(80, 12))
        assertTrue("Blur should reach the space between stripes", intensity(82, 55) > 10)
        assertTrue(intensity(80, 55) < intensity(80, 75))
        for (y in listOf(79, 80, 100, 130, 500)) {
            assertEquals(255, intensity(80, y))
            assertEquals(0, intensity(82, y))
        }
    }

    @Test fun floatingProfileKeepsItsActionsWhileScrolling() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        var zen by mutableStateOf(true)
        var profile = 0
        var switch = 0
        val messages = (1..40).map {
            ChatMessage("id$it", if (it % 2 == 0) Sender.User else Sender.Agent,
                MessageContent.Text("A message passing under the header $it"), Instant.now())
        }
        rule.setContent {
            val look = DotAppearance(zenMode = zen)
            DotsTheme(look.palette, dark = zen) {
                val state = ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle, zenMode = zen),
                    messageCount = messages.size)
                ChatScreen(state, ConnectionState.Connected("test", 31), look, {}, {_,_->}, {_,_->}, {_,_->},
                    { profile++ }, VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, {_,_->}),
                    onOpenAgents = { switch++ })
            }
        }
        val title = rule.onNodeWithText("Menaka")
        rule.onNodeWithText("Online").assertDoesNotExist()
        title.performClick()
        assertEquals(1, profile)
        val bounds = title.getUnclippedBoundsInRoot()
        snapshot("header-dark")
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(16)
        assertEquals(bounds, title.getUnclippedBoundsInRoot())
        rule.runOnIdle { zen = false }
        title.performClick()
        assertEquals(1, switch)
        assertEquals(1, profile)
        rule.onNodeWithContentDescription("Menaka").performClick()
        assertEquals(2, profile)
        snapshot("header-light")
    }

    private fun snapshot(label: String): Bitmap {
        // PixelCopy exercises the RenderEffect path that a software Canvas skips.
        val image = rule.runOnIdle {
            val window = rule.activity.window
            val view = window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(window, bitmap, { assertEquals(PixelCopy.SUCCESS, it) }, Handler(Looper.getMainLooper()))
            bitmap
        }
        rule.waitForIdle()
        File("build/zen-previews").apply { mkdirs() }.resolve("$label.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        return image
    }
}
