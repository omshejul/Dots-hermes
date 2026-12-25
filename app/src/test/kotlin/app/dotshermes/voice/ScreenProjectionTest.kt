package app.dotshermes.voice

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.os.Handler
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenProjectionTest {
    @Test fun retryOnlyTheCurrentFrameWhenTheSocketDrains() {
        val main = Handler(Looper.getMainLooper())
        val sent = mutableListOf<Int>()
        var busy = true
        val delivery = CallGuide().apply {
            available = true
            sharing = true
            send = { payload ->
                val event = org.json.JSONObject(payload)
                if (event.has("jpeg")) sent.add(android.util.Base64.decode(event.getString("jpeg"), 0).first().toInt())
                !busy
            }
        }
        delivery.frame(byteArrayOf(1))
        delivery.clearFrame()
        shadowOf(main.looper).idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(1), sent)
        delivery.frame(byteArrayOf(2))
        delivery.frame(byteArrayOf(3))
        busy = false
        shadowOf(main.looper).idleFor(Duration.ofSeconds(3))
        assertEquals(listOf(1, 2, 3, 3), sent)
    }

    @Test fun animationCannotStarveCaptureAndBlankCancelsTheDeadline() {
        fun poll(count: Int): List<Int> {
            val gate = FrameGate()
            return (0..20).filter { tick ->
                val now = tick * 240L
                val sample = IntArray(64 * 88) { if (it < count && tick % 2 == 0) 255 else 0 }
                gate.changed(sample, now)
                gate.due(now)
            }
        }
        assertEquals(listOf(2), poll(12)) // A blinking cursor should leave guidance alone.
        assertEquals(listOf(5, 14), poll(1800)) // Latest image, still rate limited.
        val gate = FrameGate()
        repeat(5) { n -> gate.changed(IntArray(128) { n * 40 }, n * 240L) }
        assertTrue(gate.changed(null, 1200))
        assertFalse(gate.due(1400))
        assertTrue(gate.changed(IntArray(128), 1500))
        assertFalse(gate.due(1600))
        assertTrue(gate.due(1900))
    }

    @Test fun getLatestStableFrameOnlyAndDismissOldTargetImmediately() {
        val gate = FrameGate()
        val initial = IntArray(128) { if (it < 64) 0 else 200 }
        assertTrue(gate.changed(initial, 0))
        assertFalse(gate.due(150))
        assertTrue(gate.changed(initial.reversedArray(), 200))
        assertFalse(gate.due(400))
        assertTrue(gate.due(600))
        assertFalse(gate.changed(initial.reversedArray(), 750))
        assertFalse(gate.due(1400))
        assertTrue(gate.changed(initial, 1500))
        assertFalse(gate.due(2100))
        assertTrue(gate.changed(null, 2400))
        assertFalse(gate.due(3200))
        assertFalse(gate.changed(null, 3400))
        assertTrue(gate.changed(initial, 3600))
        assertTrue(gate.due(4100))
    }

    @Test fun discardBlackAndSkipTheOverlaysInBothPositions() {
        val buffer = ByteBuffer.allocate(128 * 200 * 4)
        val area = Rect(12, 60, 268, 460)
        fun sample(mask: Region? = null) = screenSample(buffer, 128, 200, 512, area, mask)
        assertNull(sample())
        // Bright notification bar on a protected screen.
        for (y in 0..9) for (x in 0 until 128) buffer.putInt((y * 128 + x) * 4, -1)
        assertNull(sample())
        for (y in 30..79) for (x in 0 until 128) buffer.putInt((y * 128 + x) * 4, -1)
        val gate = FrameGate()
        assertTrue(gate.changed(sample(), 10))
        assertTrue(gate.due(500))
        val before = Region(12, 120, 92, 220)
        for (y in 30..79) for (x in 0 until 40) buffer.putInt((y * 128 + x) * 4, 0)
        assertFalse(gate.changed(sample(before), 600))
        val hidden = FrameGate()
        assertTrue(hidden.changed(sample(before), 610))
        // Clearing the overlay reveals pixels. Their previous state was unknown.
        for (y in 30..79) for (x in 0 until 40) buffer.putInt((y * 128 + x) * 4, -1)
        assertFalse(hidden.changed(sample(), 620))
        assertFalse(gate.changed(sample(), 630))
        // Subsequent genuine changes in that area must no longer be ignored.
        for (y in 30..79) for (x in 0 until 40) buffer.putInt((y * 128 + x) * 4, 0)
        assertTrue(hidden.changed(sample(), 660))
    }

    @Test fun noisyScreenFitsUploadBudget() {
        val bytes = ByteArray(1024 * 1024 * 4)
        java.util.Random(42).nextBytes(bytes)
        val jpeg = encodeScreen(ByteBuffer.wrap(bytes), 1024, 1024, 4096)
        assertTrue(jpeg.size in 1..MAX_SCREEN_BYTES)
    }

    @Test fun encodePaddedRowsWithoutStretchingOrLeakingExtraPixels() {
        assertEquals(Point(512, 1024), projectionSize(1080, 2160))
        assertEquals(Point(1024, 512), projectionSize(2160, 1080))
        assertEquals(Point(360, 720), projectionSize(360, 720))
        val width = 64
        val height = 96
        val stride = width * 4 + 16
        val input = ByteBuffer.allocateDirect(stride * height - 16)
        for (y in 0 until height) {
            input.position(y * stride)
            repeat(width) { input.putInt(if (y < 48) 0xff0000ff.toInt() else 0x0000ffff) }
        }
        input.rewind()
        val jpeg = encodeScreen(input, width, height, stride)
        assertTrue(jpeg.size in 1..MAX_SCREEN_BYTES)
        val image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals(width, image.width)
        assertEquals(height, image.height)
        assertTrue(Color.red(image.getPixel(0, 0)) > 220)
        assertTrue(Color.blue(image.getPixel(width - 1, height - 1)) > 220)
        image.recycle()
    }

    @Test fun foregroundNotificationReturnsToCallAndOnlyStopsThisGrant() {
        val controller = Robolectric.buildService(ScreenShareService::class.java).create()
        val service = controller.get()
        var started = 0
        var stopped = 0
        try {
            ScreenShareService.pending = ShareStart("new", { owner ->
                started++
                owner.end = { stopped++; owner.end = null }
            }, { fail("Foreground start failed") })
            val grant = Intent().setAction("new")
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(grant, 0, 1))
            assertNull(ScreenShareService.pending)
            service.onStartCommand(grant, 0, 2)
            assertEquals(1, started)
            assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                service.foregroundServiceType)
            assertTrue(runCatching { service.share("stale") }.isFailure)
            service.share("new")
            assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service.foregroundServiceType)
            service.updateStatus("Menaka can see this screen")
            val notification = shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(710)
            assertEquals("Menaka can see this screen", notification.extras.getString(Notification.EXTRA_TITLE))
            val open = shadowOf(notification.contentIntent).savedIntent
            assertEquals(VoiceCallActivity::class.java.name, open.component?.className)
            assertTrue(open.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT != 0)
            service.onStartCommand(Intent().setAction("stop-old"), 0, 3)
            assertEquals(0, stopped)
            val stop = shadowOf(notification.actions.single().actionIntent).savedIntent
            service.onStartCommand(stop, 0, 4)
            assertEquals(1, stopped)
        } finally {
            ScreenShareService.pending = null
            controller.destroy()
        }
    }

    @Test fun serviceFailureDiscardsGrantAndCannotRestartCapture() {
        val controller = Robolectric.buildService(ScreenShareService::class.java).create()
        val service = controller.get()
        var failed = false
        try {
            shadowOf(service).setThrowInStartForeground(SecurityException("No permission"))
            ScreenShareService.pending = ShareStart("denied", { fail("Capture without service") }, { failed = true })
            service.onStartCommand(Intent().setAction("denied"), 0, 1)
            assertTrue(failed)
            assertNull(ScreenShareService.pending)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 2))
            assertEquals(2, shadowOf(service).stopSelfResultId)
        } finally {
            ScreenShareService.pending = null
            controller.destroy()
        }
    }
}
