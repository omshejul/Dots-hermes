package app.dotshermes.voice

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.*
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import app.dotshermes.ui.DotAppearance
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ActiveCallScreenTest {
    @get:Rule val ui = createComposeRule()
    private val phone = CallOutput(1, OutputKind.Phone, "Phone")
    private val speaker = CallOutput(2, OutputKind.Speaker, "Speaker")
    private val bluetooth = CallOutput(3, OutputKind.Bluetooth, "Wireless buds")
    private var routes by mutableStateOf(CallRoutes(listOf(phone, speaker, bluetooth), phone))
    private var status by mutableStateOf<String?>(null)
    private var muted by mutableStateOf(false)
    private var ended = false
    private val feedback = mutableListOf<HapticFeedbackType>()
    private val haptics = object : HapticFeedback {
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { feedback += hapticFeedbackType }
    }
    private lateinit var view: View

    private fun open(scale: Float = 1f, elapsed: Long = 73, select: (Int) -> Boolean = { false }) {
        ui.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, scale), LocalHapticFeedback provides haptics) {
                ActiveCallScreen(DotAppearance(), status, elapsed, muted, routes, { muted = !muted }, { ended = true }, select)
            }
        }
    }

    private fun center() {
        val root = ui.onNode(isRoot() and hasAnyDescendant(hasText("End"))).fetchSemanticsNode().boundsInRoot
        val end = ui.onNodeWithText("End").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(root.center.x, end.center.x, 1f)
        if (root.height > root.width) {
            val circleY = end.top + 40f  // mdpi, 80 dp circle with the caption beneath
            assertTrue("End circle at $circleY of ${root.height}", circleY / root.height in 0.70f..0.80f)
        }
    }

    private fun popup() = (ui.onNode(isPopup()).fetchSemanticsNode().root as View).rootView

    private fun render(name: String, menu: View? = null) = ui.runOnIdle {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)
        if (menu != null) {
            val offset = menu.layoutParams as WindowManager.LayoutParams
            val origin = IntArray(2).also(view::getLocationInWindow)
            canvas.translate((offset.x - origin[0]).toFloat(), (offset.y - origin[1]).toFloat())
            menu.draw(canvas)
        }
        File("build/zen-previews").apply { mkdirs() }.resolve("call-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun twoOutputsSwitchDirectlyAndOnlyShowConfirmedSpeakerState() {
        routes = CallRoutes(listOf(phone, speaker), phone)
        val requests = mutableListOf<Int>()
        open { id -> requests += id; routes = routes.copy(pending = id); true }
        center()
        fun x(label: String) = ui.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.x
        assertTrue(x("Speaker") < x("End") && x("End") < x("Mute"))
        render("binary")
        val toggle = ui.onNodeWithText("Speaker")
        toggle.assertIsOff().performClick().assertIsNotEnabled().assertIsOff()
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        ui.runOnIdle { routes = routes.copy(active = speaker, pending = null) }
        toggle.assertIsOn().assertIsEnabled()
        render("speaker-on")
        toggle.performClick().assertIsOn()
        ui.runOnIdle { routes = routes.copy(active = phone, pending = null) }
        toggle.assertIsOff()
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        assertEquals(listOf(speaker.id, phone.id), requests)
        assertEquals(List(2) { HapticFeedbackType.TextHandleMove }, feedback)
    }

    @Config(qualifiers = "w412dp-h940dp-mdpi")
    @Test fun tallPhoneKeepsControlsReachableWhenPickerOpens() = checkPicker("tall")

    @Config(qualifiers = "w320dp-h540dp-mdpi")
    @Test fun shortPhoneKeepsControlsReachableWhenPickerOpens() = checkPicker("short")

    private fun checkPicker(size: String) {
        open()
        center()
        val output = ui.onNodeWithContentDescription("Audio output, Phone")
        fun controls() = listOf(output, ui.onNodeWithText("End"), ui.onNodeWithText("Mute"))
            .map { it.assertIsDisplayed().fetchSemanticsNode().boundsInWindow }
        val before = controls()
        val (left, end, right) = before
        assertTrue(left.center.x < end.center.x && end.center.x < right.center.x)
        assertEquals(end.top, left.top, 1f)
        assertEquals(end.top, right.top, 1f)
        render(size)
        output.performClick()
        ui.onNodeWithText("Audio call").assertIsDisplayed()
        ui.onNodeWithText("01:13").assertIsDisplayed()
        ui.onNodeWithText("Wireless buds").assertIsDisplayed()
        assertEquals(before, controls())
        val menu = popup()
        val offset = menu.layoutParams as WindowManager.LayoutParams
        val gap = left.top - (offset.y + menu.height)
        assertTrue("Gap above output on $size phone was $gap dp", gap in 0f..24f)
        assertTrue(offset.x <= left.center.x && left.center.x < offset.x + menu.width)
        assertTrue(offset.x + menu.width / 2f < end.center.x)
        render("$size-outputs", menu)
        ui.runOnIdle {
            val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, -1f, -1f, 0)
            try { menu.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        ui.onNode(isPopup()).assertDoesNotExist()
        output.assertIsNotSelected()
        assertEquals(before, controls())
    }

    @Test fun routeChangesCloseThePickerAndUseTheRemainingNonSpeakerOutput() {
        val requests = mutableListOf<Int>()
        open { id -> requests += id; true }
        ui.onNodeWithContentDescription("Audio output, Phone").performClick()
        ui.onNodeWithText("Audio output").assertIsDisplayed()
        ui.runOnIdle { routes = CallRoutes(listOf(speaker, bluetooth), speaker) }
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        ui.onNodeWithText("Speaker").assertIsOn().performClick()
        ui.runOnIdle { routes = routes.copy(active = bluetooth) }
        ui.onNodeWithText("Speaker").assertIsOff().performClick()
        assertEquals(listOf(bluetooth.id, speaker.id), requests)
        ui.runOnIdle { routes = CallRoutes(listOf(phone, speaker, bluetooth), bluetooth) }
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        ui.onNodeWithContentDescription("Audio output, Wireless buds").performClick()
        ui.onNodeWithText("Audio output").assertIsDisplayed()
        center()
    }

    @Test fun failedDirectSwitchKeepsSpeakerOffAndEndAvailable() {
        routes = CallRoutes(listOf(speaker, phone), phone)
        open { id -> assertEquals(speaker.id, id); routes = routes.copy(failed = true); false }
        ui.onNodeWithText("Speaker").performClick().assertIsOff().assertIsEnabled()
        ui.onNodeWithText("Output unavailable", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        center()
    }

    @Test fun connectingAndSingleOutputNeverOfferThePicker() {
        status = "Connecting…"
        routes = CallRoutes(listOf(phone, speaker), phone)
        open(elapsed = 0)
        ui.onNodeWithText("Audio call").assertIsDisplayed()
        ui.onNodeWithText("Connecting…").assertIsDisplayed()
        ui.onNodeWithText("Speaker").assertIsNotEnabled()
        render("calling")
        ui.runOnIdle { status = null; routes = CallRoutes(listOf(speaker), speaker) }
        ui.onNodeWithText("Speaker").assertIsNotEnabled()
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        center()
    }

    @Test fun hapticsOnlyForActionsAndEndStaysCenteredDuringRouting() {
        var request = 0
        open { id -> request = id; true }
        center()
        render("active")
        ui.onNodeWithText("Mute").performClick()
        ui.onNodeWithText("01:13  ·  Muted").assertIsDisplayed()
        ui.onNodeWithText("Unmute").performClick()
        ui.onNodeWithContentDescription("Audio output, Phone").performClick()
        center()
        render("outputs", popup())
        ui.onNodeWithText("Wireless buds").performClick()
        ui.runOnIdle { assertEquals(bluetooth.id, request); routes = routes.copy(active = bluetooth) }
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        ui.onNodeWithContentDescription("Audio output, Wireless buds").assertIsDisplayed()
        center()
        ui.onNodeWithText("Bluetooth").performClick()
        ui.onNodeWithText("End").performClick()
        assertTrue(ended)
        assertEquals(List(5) { HapticFeedbackType.TextHandleMove } + HapticFeedbackType.LongPress, feedback)
    }

    @Config(qualifiers = "w320dp-h540dp-mdpi")
    @Test fun failureDoesNotClaimTheRouteChangedAndEndIsNeverCovered() {
        open(scale = 1.45f)
        ui.onNodeWithText("Phone").performClick()
        ui.onNodeWithText("Speaker").performScrollTo().performClick()
        ui.onNodeWithText("Output unavailable.", substring = true).assertExists()
        center()
        ui.onNodeWithContentDescription("Close audio output").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Audio output, Phone").assertExists()
        center()
        render("compact")
    }

    @Config(qualifiers = "w720dp-h320dp-land-mdpi")
    @Test fun landscapeAndUnavailableMicKeepEndUsable() {
        status = "Microphone permission needed"
        open()
        ui.onNodeWithText("Mute").assertIsNotEnabled()
        center()
        ui.onNodeWithText("End").performClick()
        assertTrue(ended)
        assertEquals(1, feedback.size)
    }

    @Test fun successOnlyOnceWhenAudioIsReadyAndNeverOnConnectionFailure() {
        val signals = mutableListOf<Int>()
        status = "Connecting…"
        ui.setContent {
            val context = LocalView.current.context
            val receiver = remember { object : View(context) {
                override fun performHapticFeedback(effect: Int): Boolean = signals.add(effect)
            } }
            CompositionLocalProvider(LocalView provides receiver) {
                ActiveCallScreen(DotAppearance(), status, 0, muted, routes, { muted = !muted }, {}, { false })
            }
        }
        ui.runOnIdle { status = "Couldn’t connect" }
        ui.runOnIdle { assertTrue(signals.isEmpty()); status = null }
        ui.onNodeWithText("Mute").performClick()
        ui.runOnIdle { routes = routes.copy(active = bluetooth) }
        ui.runOnIdle { status = "Call ended" }
        ui.runOnIdle { assertEquals(listOf(HapticFeedbackConstants.CONFIRM), signals) }
    }

    @Test fun onlyTemporaryProximityStopsCanKeepTheMicOpen() {
        assertTrue(keepCallOnStop(false, false, true))
        assertFalse(keepCallOnStop(false, true, true))
        assertFalse(keepCallOnStop(true, false, true))
        assertFalse(keepCallOnStop(false, false, false))
    }
}
