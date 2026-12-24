package app.dotshermes.ui.dot

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import app.dotshermes.ui.localDay
import app.dotshermes.ui.theme.DotPalettes
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaperFaceTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun anInterruptedTurnResumesPreciselyAndTheBellSettles() {
        val listening = PaperPose.forMood(DotMood.Listening)
        val thinking = PaperPose.forMood(DotMood.Thinking)
        val turn = poseAt(listening, thinking, 245f)
        assertEquals(thinking.gazeX, turn.gazeX)
        assertTrue(turn.tilt > thinking.tilt && turn.tilt < listening.tilt)
        assertTrue(turn.swing > 0)
        assertTrue(poseAt(listening, thinking, 530f).swing < 0)
        assertEquals(turn, poseAt(turn, PaperPose.Rest, 0f))
        assertEquals(PaperPose.Rest, poseAt(turn, PaperPose.Rest, 720f))
    }

    @Test fun eyelidsMeetForSeveralFramesEvenAtThirtyFps() {
        assertEquals(0f, blinkAt(0f))
        assertTrue(blinkAt(42f) in 0.4f..0.6f)
        for (phase in 0..33) {
            val closed = (phase..320 step 34).count { blinkAt(it.toFloat()) == 1f }
            assertTrue(closed >= 2)
        }
        assertTrue(blinkAt(235f) in 0.4f..0.6f)
        assertEquals(0f, blinkAt(305f))
    }

    @Test fun blinkingChangesOnlyTheEyesAtHeaderSize() {
        for (palette in DotPalettes.all) {
            val face = requireNotNull(PaperFace.create(app, palette.id, 62, HairStyle.SideKnot))
            fun draw(b: Float) = Bitmap.createBitmap(62, 62, Bitmap.Config.ARGB_8888).apply {
                face.draw(Canvas(this), PaperPose(blink = b))
            }
            val before = draw(0f)
            val after = draw(1f)
            assertEquals(0, after.getPixel(0, 0))
            val changed = (0 until 62).flatMap { y ->
                (0 until 62).filter { x -> before.getPixel(x, y) != after.getPixel(x, y) }.map { x -> x to y }
            }
            assertTrue(changed.count { it.first < 24 } > 12)
            assertTrue(changed.count { it.first >= 24 } > 12)
            assertTrue(changed.all { it.second in 33..44 })
        }
    }

    @Test fun changesOnMondayAtSixLocalWithoutARepeatForTwelveWeeks() {
        for (boundary in listOf("2025-12-29T06:00", "2026-03-09T06:00", "2026-11-02T06:00")) {
            val six = LocalDateTime.parse(boundary)
            val today = six.toLocalDate()
            assertEquals(today.minusDays(1), localDay(six.minusNanos(1), 6))
            assertEquals(today, localDay(six.minusHours(6), 0))
            assertEquals(today, localDay(six, 6))
            assertEquals(today, localDay(six.plusHours(23), 6))
            val weeks = (0L..12L).map { HairStyle.on(today.plusWeeks(it)) }
            assertEquals(12, weeks.take(12).distinct().size)
            assertEquals(weeks.first(), weeks.last())
            assertEquals(weeks.first(), HairStyle.current(six.plusWeeks(1).minusNanos(1)))
            assertEquals(weeks[1], HairStyle.current(six.plusWeeks(1)))
        }
    }

    @Test fun everyStyleHasADistinctSilhouetteAtHeaderSize() {
        val size = 62
        val portraits = HairStyle.entries.map { style ->
            val face = requireNotNull(PaperFace.create(app, "bubblegum", size, style))
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
                face.draw(Canvas(this), PaperPose.Rest)
            }
        }
        for ((i, a) in portraits.withIndex()) for (b in portraits.take(i)) {
            var changed = 0
            for (x in 0 until size) for (y in 0 until size) {
                if (kotlin.math.abs(android.graphics.Color.red(a.getPixel(x, y)) -
                        android.graphics.Color.red(b.getPixel(x, y))) > 28) changed++
            }
            assertTrue("style $i has only $changed distinct pixels", changed > 18)
        }
    }

    @Test fun quietMovementsStaySmallAndCanBeInterruptedAtAnyFrame() {
        val typing = PaperPose.forMood(DotMood.Keyboard)
        for (moment in QuietMoment.entries) {
            assertEquals(PaperPose.Rest, moment.frame(0f))
            assertEquals(PaperPose.Rest, moment.frame(3_400f))
            var last = PaperPose.Rest
            for (ms in 0..3400 step 16) {
                val frame = moment.frame(ms.toFloat())
                assertTrue(kotlin.math.abs(frame.tilt) <= 2f)
                assertTrue(kotlin.math.abs(frame.drop) < 20f)
                assertTrue(kotlin.math.abs(frame.gazeX - last.gazeX) < 8f)
                assertTrue(kotlin.math.abs(frame.blink - last.blink) < .32f)
                assertEquals(frame, poseAt(frame, typing, 0f))
                assertEquals(typing, poseAt(frame, typing, 720f))
                last = frame
            }
        }
    }
}
