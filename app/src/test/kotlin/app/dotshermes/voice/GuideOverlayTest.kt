package app.dotshermes.voice

import android.app.Activity
import android.app.Application
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import android.view.inspector.WindowInspector
import android.view.WindowManager.LayoutParams
import android.widget.TextView
import app.dotshermes.ui.DotAppearance
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSettings
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuideOverlayTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun dragDocksAndSurvivesUpdatesWithoutReturningToCall() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        var taps = 0
        val overlay = GuideOverlay(host.get(), DotAppearance()) { taps++ }
        fun windows() = WindowInspector.getGlobalWindowViews()
        fun face() = windows().filterIsInstance<GuideHead>().single()
        fun bounds() = face().layoutParams as LayoutParams
        fun touch(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(0, 1, action, x, y, 0)
            try { face().onTouchEvent(event) } finally { event.recycle() }
        }
        try {
            ShadowSettings.setCanDrawOverlays(true)
            assertTrue(overlay.show(null, true, "Sending screen…"))
            val initial = bounds().y
            touch(MotionEvent.ACTION_DOWN, 32f, 32f)
            touch(MotionEvent.ACTION_MOVE, -260f, 290f)
            assertTrue(bounds().y > initial)
            assertTrue(overlay.show(null, true, "Reading screen…"))
            touch(MotionEvent.ACTION_UP, -260f, 290f)
            assertEquals(0, taps)
            val left = bounds().x
            assertTrue(left in 0..20)
            val caption = windows().filterIsInstance<CaptionWindow>().single()
            assertTrue(caption.visibleBox.left > left + bounds().width)
            assertEquals("Reading screen…", caption.current!!.captionText.toString())
            assertTrue(overlay.show(null, true, "Screen visible"))
            assertEquals(left, bounds().x)
            touch(MotionEvent.ACTION_DOWN, 32f, 32f)
            touch(MotionEvent.ACTION_MOVE, 600f, -900f)
            touch(MotionEvent.ACTION_CANCEL, 600f, -900f)
            assertEquals(left, bounds().x)
            touch(MotionEvent.ACTION_DOWN, 32f, 32f)
            touch(MotionEvent.ACTION_MOVE, 33f, 32f)
            touch(MotionEvent.ACTION_UP, 33f, 32f)
            assertEquals(1, taps)
        } finally {
            overlay.hide()
            ShadowSettings.setCanDrawOverlays(false)
            host.pause().stop().destroy()
        }
    }

    @Test fun revocationAndClosingRemoveAllWindowsAndEveryNewStepStartsCollapsed() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        var returned = false
        val overlay = GuideOverlay(host.get(), DotAppearance()) { returned = true }
        val hint = GuideHint("Tap Settings", "Use the highlighted button.", RectF(.1f, .7f, .76f, .8f))
        fun windows() = WindowInspector.getGlobalWindowViews().filter {
            it is CaptionWindow || it is GuideInk || it is GuideHead
        }
        fun window() = windows().filterIsInstance<CaptionWindow>().single()
        fun caption() = window().current!!.getChildAt(0) as TextView
        try {
            ShadowSettings.setCanDrawOverlays(false)
            assertFalse(overlay.show(hint, true))
            ShadowSettings.setCanDrawOverlays(true)
            assertTrue(overlay.show(hint, true))
            assertEquals(3, windows().size)
            assertFalse(overlay.mask.isEmpty)
            assertEquals(2, caption().maxLines)
            val initial = window()
            caption().performClick()
            assertSame(initial, window())
            assertEquals(Int.MAX_VALUE, caption().maxLines)
            assertTrue(overlay.show(hint.copy(title = "Tap Display"), true))
            assertEquals(2, caption().maxLines)
            assertTrue(overlay.show(hint, false))
            assertEquals(2, windows().size)
            assertTrue(windows().none { it is CaptionWindow })
            assertTrue(overlay.show(hint, false, "Screen visible"))
            assertEquals("Screen visible", caption().text.toString())
            assertTrue(overlay.show(null, false, "Open the shared app"))
            assertEquals("Open the shared app", caption().text.toString())
            windows().filterIsInstance<GuideHead>().single().performClick()
            assertTrue(returned)
            ShadowSettings.setCanDrawOverlays(false)
            assertFalse(overlay.show(null, false))
            assertTrue(overlay.mask.isEmpty)
            assertTrue(windows().isEmpty())
        } finally {
            overlay.hide()
            ShadowSettings.setCanDrawOverlays(false)
            host.pause().stop().destroy()
        }
    }

    @Test fun rapidChangesKeepOneWindowAndSettleAtTheLatestTextSize() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        val overlay = GuideOverlay(host.get(), DotAppearance()) {}
        fun window() = WindowInspector.getGlobalWindowViews().filterIsInstance<CaptionWindow>().single()
        try {
            ShadowSettings.setCanDrawOverlays(true)
            assertTrue(overlay.show(null, false, "Ready"))
            val shell = window()
            val first = Rect(shell.visibleBox)
            val long = "Open the menu at the top right and choose Settings"
            assertTrue(overlay.show(null, false, long))
            assertSame(shell, window())
            assertEquals(first.right, shell.visibleBox.right)
            assertTrue(shell.childCount <= 2)
            assertTrue(overlay.show(null, false, "Reading screen…"))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofSeconds(1))
            assertSame(shell, window())
            assertEquals(1, shell.childCount)
            assertEquals("Reading screen…", shell.current!!.captionText.toString())
            assertTrue(shell.visibleBox.width() > first.width())
            assertEquals(first.right, shell.visibleBox.right)
            assertTrue(overlay.show(null, false, long))
            overlay.hide()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofSeconds(1))
            assertTrue(WindowInspector.getGlobalWindowViews().none { it is CaptionWindow })
        } finally {
            overlay.hide()
            ShadowSettings.setCanDrawOverlays(false)
            host.pause().stop().destroy()
        }
    }

    @Test fun theDrawingCannotTakeTouchesAndTheCaptionIsPrivate() {
        val box = Rect(16, 301, 359, 442)
        val ink = guideWindow(context, box, true)
        val bubble = guideWindow(context, box, false)
        for (lp in listOf(ink, bubble)) {
            assertEquals(LayoutParams.TYPE_APPLICATION_OVERLAY, lp.type)
            assertTrue(lp.flags and LayoutParams.FLAG_NOT_FOCUSABLE != 0)
            assertTrue(lp.flags and LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
            assertEquals(box.width(), lp.width)
            assertEquals(box.height(), lp.height)
        }
        assertTrue(ink.flags and LayoutParams.FLAG_NOT_TOUCHABLE != 0)
        assertTrue(ink.alpha <= .8f)
        assertTrue(bubble.flags and LayoutParams.FLAG_SECURE != 0)
        assertEquals(0, bubble.flags and LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    @Test fun dockUsesNearestSafeSideOfTarget() {
        val safe = Rect(8, 32, 382, 780)
        val target = RectF(100f, 240f, 250f, 300f)
        assertTrue(guideArea(safe, target, 66, 88, 60).bottom <= target.top)
        assertTrue(guideArea(safe, target, 66, 88, 600).top >= target.bottom)
        target.offset(0f, -165f)
        assertTrue(guideArea(safe, target, 66, 88, 32).top >= target.bottom)
    }

    @Test fun portraitAndExplanationsStayOutsideTheTargetAndSafeInsets() {
        for (safe in listOf(Rect(8, 32, 382, 780), Rect(39, 18, 790, 356))) {
            for (target in listOf(
                RectF(100f, 50f, 312f, 148f), RectF(118f, 230f, 234f, 330f),
                RectF(60f, 120f, 205f, 158f), RectF(146f, 42f, 234f, 346f))) {
                val area = guideArea(safe, target, 66, 88)
                assertTrue(safe.contains(area))
                assertTrue(area.height() >= 66 && area.width() >= 66)
                assertFalse(RectF.intersects(RectF(area), target))
            }
        }
    }

    @Test fun strokeMaskIgnoresDrawingButStillDetectsTargetChanges() {
        val head = Rect(302, 182, 368, 248)
        val target = RectF(30f, 381f, 267f, 451f)
        val ink = GuideInk(context, head, target, Color.BLUE)
        val mask = ink.mask(Rect(0, 0, 390, 820))
        assertFalse(mask.isEmpty)
        assertFalse(mask.contains(150, 400))
        assertTrue(mask.contains(150, 373))
        assertTrue(ink.bounds().contains(150, 373))
    }

    @Test fun multilineExplanationExpandsWithoutTurningTheCaptionIntoAFullScreenWindow() {
        val step = GuideHint("Read these words. ".repeat(7), "Look just below Notifications. ".repeat(25), null)
        var expanded = false
        fun caption() = GuideCaption(context, step, expanded) { expanded = !expanded }.apply {
            measure(View.MeasureSpec.makeMeasureSpec(230, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.AT_MOST))
            layout(0, 0, measuredWidth, measuredHeight)
        }
        val compact = caption().getChildAt(0) as TextView
        assertEquals(2, compact.maxLines)
        compact.performClick()
        assertTrue(expanded)
        val larger = caption()
        assertTrue(larger.height <= 160)
        assertTrue((larger.getChildAt(0) as TextView).text.endsWith(step.detail))
        assertTrue(larger.getChildAt(0).height > larger.height)
    }
}
