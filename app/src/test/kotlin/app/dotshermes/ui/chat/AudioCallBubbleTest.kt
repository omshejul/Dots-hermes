package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.platform.LocalView
import java.io.File
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.dotshermes.data.model.MessageContent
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
import java.time.Instant
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AudioCallBubbleTest {
    @get:Rule val ui = createComposeRule()
    private val endedAt = Instant.parse("2026-12-22T12:38:12Z")
    private val call = MessageContent.AudioCall(incoming = false, seconds = 252, summary = "Book **Olive** for Saturday.")

    private lateinit var view: View
    private fun render(label: String) = ui.runOnIdle {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/zen-previews").apply { mkdirs() }.resolve("audio-call-$label.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun show(record: MessageContent.AudioCall = call, fontScale: Float = 1f, onHold: () -> Unit = {}) {
        ui.setContent {
            view = LocalView.current
            DotsTheme(DotPalettes.Sky) {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        AudioCallBubble(record, endedAt, onHold)
                    }
                }
            }
        }
    }

    @Test fun tapShowsLiteralSummaryDirectionAndTimeRangeUntilClosed() {
        show()
        ui.onNodeWithText(call.summary).assertDoesNotExist()
        ui.onNodeWithText("4m 12s").assertIsDisplayed()
        ui.onNodeWithText("Audio call").assertHasClickAction().performClick()
        ui.onAllNodesWithText("Audio call").assertCountEquals(2)
        ui.onNodeWithText("Outgoing", substring = true).assert(hasText("4m 12s", substring = true)).assertIsDisplayed()
        val clock = DateFormat.getTimeFormat(RuntimeEnvironment.getApplication())
        val from = clock.format(Date.from(endedAt.minusSeconds(252)))
        val until = clock.format(Date.from(endedAt))
        ui.onNodeWithText("$from to $until", substring = true).assertIsDisplayed()
        ui.onNodeWithText(call.summary).assertIsDisplayed()
        ui.onNodeWithContentDescription("Close call details").performClick()
        ui.onNodeWithText(call.summary).assertDoesNotExist()
        ui.onNodeWithText("Audio call").assertIsDisplayed()
    }

    @Test fun missedCallHasNoDurationAndHandlesAnEmptySummary() {
        show(MessageContent.AudioCall(incoming = true, seconds = 0, summary = "", missed = true))
        ui.onNodeWithText("0s").assertDoesNotExist()
        ui.onNodeWithText("Missed audio call").performClick()
        ui.onAllNodesWithText("Missed audio call").assertCountEquals(2)
        ui.onNodeWithText("Incoming").assertIsDisplayed()
        ui.onNodeWithText("No summary available.").assertIsDisplayed()
    }

    @Test fun longPressOpensTheMessageMenuWithoutShowingDetails() {
        var holds = 0
        show { holds++ }
        ui.onNodeWithText("Audio call").performTouchInput { longClick() }
        ui.onNodeWithContentDescription("Close call details").assertDoesNotExist()
        assertEquals(1, holds)
    }

    @Test fun compactPhoneWithLargeTextKeepsBothLabelsReadable() {
        show(fontScale = 1.35f)
        render("compact")
        for (label in listOf("Audio call", "4m 12s")) {
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val result = layouts.single()
            assertFalse("$label is clipped: ${result.size} x=${result.didOverflowWidth} y=${result.didOverflowHeight} paragraph=${result.multiParagraph.width}x${result.multiParagraph.height}", result.hasVisualOverflow)
        }
    }
}
