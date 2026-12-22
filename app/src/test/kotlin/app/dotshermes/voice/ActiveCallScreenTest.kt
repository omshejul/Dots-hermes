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
import app.dotshermes.ui.theme.DotPalettes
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

    private fun open(scale: Float = 1f, elapsed: Long = 73, look: DotAppearance = DotAppearance(),
                     select: (Int) -> Boolean = { false }) {
        ui.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, scale), LocalHapticFeedback provides haptics) {
                ActiveCallScreen(look, status, elapsed, muted, routes, { muted = !muted }, { ended = true }, select)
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
        bitmap
    }

    @Test fun holdingControlsOnlyChangesTheCircularSurface() {
        routes = CallRoutes(listOf(phone, speaker), phone)
        open(look = DotAppearance(palette = DotPalettes.Grape))
        fun hold(label: String, name: String, before: Bitmap) {
            val button = ui.onNodeWithText(label)
            val bounds = button.fetchSemanticsNode().boundsInRoot
            val x = bounds.center.x.toInt()
            val y = bounds.top.toInt() + 40 // 80 dp circle at mdpi
            button.performTouchInput { down(center) }
            ui.mainClock.advanceTimeBy(250)
            val held = try { render("held-$name") } finally { button.performTouchInput { cancel() } }
            // Sample inside the old rectangular ripple, beyond the circle, then on the fill beside the icon.
            assertEquals(name, before.getPixel(x + 34, y - 32), held.getPixel(x + 34, y - 32))
            assertNotEquals(name, before.getPixel(x + 26, y), held.getPixel(x + 26, y))
        }
        val idle = render("idle")
        hold("Speaker", "speaker", idle)
        hold("End", "end", idle)
        hold("Mute", "mute", idle)
        ui.runOnIdle { muted = true }
        render("mute-on")
        ui.runOnIdle { routes = routes.copy(active = speaker) }
        val selected = render("selected")
        hold("Unmute", "unmute", selected)
        hold("Speaker", "speaker-on", selected)
        ui.runOnIdle { routes = CallRoutes(listOf(phone, speaker, bluetooth), phone); muted = false }
        hold("Phone", "output", render("multi"))
        assertTrue(feedback.isEmpty())
        assertFalse(ended)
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
        render("switching")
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

    @Test fun outputPickerShowsTheConfirmedDeviceWhileAHeadsetIsConnecting() {
        val wired = CallOutput(4, OutputKind.Wired, "Wired headphones")
        routes = CallRoutes(listOf(phone, speaker, wired, bluetooth), wired)
        open { id -> routes = routes.copy(pending = id); true }
        ui.onNodeWithText("Headset").assertIsEnabled()
        render("wired")
        ui.onNodeWithText("Headset").performClick()
        ui.onNodeWithText("Wireless buds").performClick().assertIsNotEnabled()
        ui.onNodeWithText("Wired headphones").assertIsSelected()
        render("picker-pending", popup())
        ui.runOnIdle { routes = routes.copy(active = bluetooth, pending = null) }
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        ui.onNodeWithText("Bluetooth").assertIsDisplayed()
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
        render("switch-failed")
        center()
    }

    @Test fun speakerAndMuteCanBeChangedWhileDialingAndStaySelectedOnConnection() {
        status = CALL_CONNECTING
        routes = CallRoutes(listOf(phone, speaker), phone)
        val requests = mutableListOf<Int>()
        open(elapsed = 0) { id ->
            requests += id
            routes = routes.copy(active = routes.outputs.single { it.id == id })
            true
        }
        ui.onNodeWithText("Audio call").assertIsDisplayed()
        ui.onNodeWithText("Connecting…").assertIsDisplayed()
        render("calling")
        val toggle = ui.onNodeWithText("Speaker")
        toggle.assertIsEnabled().assertIsOff().performClick().assertIsOn()
        render("calling-speaker")
        toggle.performClick().assertIsOff()
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        ui.onNodeWithText("Mute").assertIsEnabled().performClick()
        render("calling-muted")
        ui.onNodeWithText("Unmute").assertIsOn().performClick()
        toggle.performClick().assertIsOn()
        ui.onNodeWithText("Mute").assertIsOff().performClick()
        ui.onNodeWithText("Connecting…  ·  Muted").assertIsDisplayed()
        assertEquals(listOf(speaker.id, phone.id, speaker.id), requests)
        assertEquals(List(6) { HapticFeedbackType.TextHandleMove }, feedback)
        render("calling-selected")
        ui.runOnIdle { status = null }
        toggle.assertIsOn().assertIsEnabled()
        ui.onNodeWithText("Unmute").assertIsOn().assertIsEnabled()
        ui.onNodeWithText("00:00  ·  Muted").assertIsDisplayed()
        render("connected-selected")
        center()
    }

    @Test fun pickerAcceptsAHeadsetWhileDialingAndStaysUsableAcrossConnection() {
        status = CALL_CONNECTING
        open(elapsed = 0) { id ->
            routes = routes.copy(active = routes.outputs.single { it.id == id })
            true
        }
        ui.onNodeWithContentDescription("Audio output, Phone").assertIsEnabled().performClick()
        render("calling-outputs", popup())
        ui.onNodeWithText("Wireless buds").performClick()
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        render("calling-bluetooth")
        ui.onNodeWithContentDescription("Audio output, Wireless buds").performClick()
        ui.runOnIdle { status = null }
        ui.onNodeWithText("Wireless buds").assertIsSelected()
        render("bluetooth-outputs", popup())
        ui.onNodeWithText("Speaker").performClick()
        ui.onNodeWithContentDescription("Audio output, Speaker").assertIsDisplayed()
    }

    @Test fun failedCallClosesOutputPickerAndDisablesBothControls() {
        status = CALL_CONNECTING
        open(elapsed = 0)
        val output = ui.onNodeWithContentDescription("Audio output, Phone")
        output.performClick()
        ui.onNodeWithText("Audio output").assertIsDisplayed()
        ui.runOnIdle { status = "Couldn’t connect" }
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        output.assertIsNotEnabled()
        ui.onNodeWithText("Mute").assertIsNotEnabled()
        ui.onNodeWithText("End").assertIsEnabled()
        ui.runOnIdle { routes = CallRoutes() }
        render("failed")
    }

    @Test fun singleOutputDuringDialingOnlyDisablesSpeaker() {
        status = CALL_CONNECTING
        routes = CallRoutes(listOf(speaker), speaker)
        open(elapsed = 0)
        ui.onNodeWithText("Speaker").assertIsNotEnabled()
        ui.onNodeWithText("Mute").assertIsEnabled()
        render("single-output")
        ui.runOnIdle { status = null }
        ui.onNodeWithText("Speaker").assertIsNotEnabled()
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        center()
    }

    @Test fun unavailableOutputsAndTerminalStatesKeepEndAccessible() {
        status = CALL_CONNECTING
        routes = CallRoutes()
        open(elapsed = 0)
        ui.onNodeWithText("Speaker").assertIsNotEnabled()
        ui.onNodeWithText("Mute").assertIsEnabled()
        render("no-outputs")
        ui.runOnIdle { status = "Microphone permission needed" }
        ui.onNodeWithText("Mute").assertIsNotEnabled()
        ui.onNodeWithText("End").assertIsEnabled()
        render("permission-needed")
        ui.runOnIdle { status = "Open the chat to reconnect" }
        render("reconnect")
    }

    @Test fun hapticsOnlyForActionsAndEndStaysCenteredDuringRouting() {
        var request = 0
        open { id -> request = id; true }
        center()
        render("active")
        ui.onNodeWithText("Mute").performClick()
        ui.onNodeWithText("01:13  ·  Muted").assertIsDisplayed()
        render("muted")
        ui.onNodeWithText("Unmute").performClick()
        ui.onNodeWithContentDescription("Audio output, Phone").performClick()
        center()
        render("outputs", popup())
        ui.onNodeWithText("Wireless buds").performClick()
        ui.runOnIdle { assertEquals(bluetooth.id, request); routes = routes.copy(active = bluetooth) }
        ui.onNodeWithText("Audio output").assertDoesNotExist()
        ui.onNodeWithContentDescription("Audio output, Wireless buds").assertIsDisplayed()
        render("bluetooth")
        center()
        ui.onNodeWithText("Bluetooth").performClick()
        ui.onNodeWithText("End").performClick()
        assertTrue(ended)
        assertEquals(List(5) { HapticFeedbackType.TextHandleMove } + HapticFeedbackType.LongPress, feedback)
        ui.runOnIdle { status = "Call ended"; routes = CallRoutes() }
        ui.onNodeWithText("Mute").assertIsNotEnabled()
        render("ended")
    }

    @Config(qualifiers = "w320dp-h540dp-mdpi")
    @Test fun failureDoesNotClaimTheRouteChangedAndEndIsNeverCovered() {
        open(scale = 1.45f)
        ui.onNodeWithText("Phone").performClick()
        ui.onNodeWithText("Speaker").performScrollTo().performClick()
        ui.onNodeWithText("Output unavailable.", substring = true).assertExists()
        render("picker-failed", popup())
        center()
        ui.onNodeWithContentDescription("Close audio output").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Audio output, Phone").assertExists()
        center()
        render("compact")
    }

    @Config(qualifiers = "w720dp-h320dp-land-mdpi")
    @Test fun landscapeAndUnavailableMicKeepEndUsable() {
        status = "Microphone permission needed"
        routes = CallRoutes()
        open(elapsed = 0)
        ui.onNodeWithText("Mute").assertIsNotEnabled()
        center()
        render("landscape")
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
