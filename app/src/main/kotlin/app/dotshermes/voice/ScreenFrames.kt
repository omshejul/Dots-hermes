package app.dotshermes.voice

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val MAX_SCREEN_BYTES = 64 * 1024

internal fun projectionSize(width: Int, height: Int): Point {
    val scale = minOf(1.0, 1024.0 / maxOf(width, height))
    return Point(maxOf(1, (width * scale).roundToInt()), maxOf(1, (height * scale).roundToInt()))
}

// A compact brightness signature keeps normal screen churn off the call socket.
// Ignore the system bars and our own overlay (in both the old and the new position).
internal fun screenSample(
    pixels: ByteBuffer, width: Int, height: Int, stride: Int, region: Rect?, mask: Region?,
): IntArray? {
    val samples = IntArray(64 * 88)
    var low = 255
    var high = 0
    var lit = 0
    for (i in samples.indices) {
        val x = (2 * (i % 64) + 1) * width / 128
        val y = (2 * (i / 64) + 13) * height / 200
        if (region != null && mask?.contains(region.left + x * region.width() / width,
                region.top + y * region.height() / height) == true) {
            samples[i] = -1
            continue
        }
        val p = y * stride + x * 4
        val value = ((pixels[p].toInt() and 255) + (pixels[p + 1].toInt() and 255) * 2 +
            (pixels[p + 2].toInt() and 255)) / 4
        low = minOf(low, value)
        high = maxOf(high, value)
        if (value > 32) lit++
        samples[i] = value
    }
    // No useful content in a blank transition or the black surface of a protected app.
    return samples.takeIf { lit >= 24 && high - low >= 22 }
}

internal class FrameGate {
    private var reference: IntArray? = null
    private var readyAt = Long.MAX_VALUE
    private var deadline = Long.MAX_VALUE
    private var next = 0L

    fun changed(sample: IntArray?, now: Long): Boolean {
        val old = reference
        if (old == null && sample == null) return false
        if (sample != null && old != null) {
            val differences = sample.indices.count {
                sample[it] >= 0 && old[it] >= 0 && abs(sample[it] - old[it]) > 28
            }
            // A cursor or small spinner must not continually cancel screen analysis.
            if (differences < maxOf(8, sample.size / 100)) {
                // Pixels newly revealed after moving our bubble now have a baseline.
                for (i in old.indices) if (old[i] < 0) old[i] = sample[i]
                return false
            }
        }
        reference = sample
        // Prefer a settled frame, but take the newest one after 1.2s of motion.
        deadline = if (sample == null) Long.MAX_VALUE else minOf(deadline, now + 1200)
        readyAt = if (sample == null) Long.MAX_VALUE else maxOf(next, minOf(deadline, now + 400))
        return true
    }

    fun due(now: Long): Boolean {
        if (now < readyAt) return false
        readyAt = Long.MAX_VALUE
        deadline = Long.MAX_VALUE
        next = now + 2000
        return true
    }
}

// Poll the newest buffer instead of posting work at the display's refresh rate.
// Keeping one candidate image allows static screens to settle without a second frame.
internal class ScreenFrames(
    private val worker: Handler,
    private val reader: ImageReader,
    private val region: Rect?,
    private val mask: () -> Region?,
    private val changed: (ScreenFrames, CaptureState) -> Unit,
    private val event: (ScreenFrames, ByteArray) -> Unit,
) : Runnable {
    private val gate = FrameGate()
    private var pending: Image? = null
    private var first = true
    @Volatile private var closed = false

    override fun run() {
        if (closed) return
        try {
            val now = SystemClock.elapsedRealtime()
            val frame = reader.acquireLatestImage()
            if (frame != null) {
                try {
                    val plane = frame.planes[0]
                    check(plane.pixelStride == 4)
                    val sample = screenSample(plane.buffer, frame.width, frame.height, plane.rowStride, region, mask())
                    if (gate.changed(sample, now) || first) {
                        first = false
                        pending?.close()
                        pending = if (sample == null) null else frame
                        changed(this, if (sample == null) CaptureState.Blank else CaptureState.Changing)
                    }
                } finally {
                    if (pending !== frame) frame.close()
                }
            }
            if (gate.due(now)) {
                val image = requireNotNull(pending)
                pending = null
                val bytes = image.use { encodeScreen(it.planes[0].buffer, it.width, it.height, it.planes[0].rowStride) }
                if (!closed) event(this, bytes)
            }
            if (!closed) worker.postDelayed(this, 240)
        } catch (_: Exception) {
            if (!closed) event(this, ByteArray(0))
        }
    }

    fun close() {
        closed = true
        worker.removeCallbacks(this)
        worker.post {
            pending?.close()
            pending = null
            reader.close()
        }
    }
}

internal fun encodeScreen(buffer: ByteBuffer, width: Int, height: Int, stride: Int): ByteArray {
    // ImageReader delivers RGBA bytes, while Bitmap's raw native byte order may
    // be BGRA. Convert to public ARGB integers. Skip any GPU row padding.
    val source = buffer.duplicate().order(java.nio.ByteOrder.BIG_ENDIAN)
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
        source.position(y * stride)
        for (x in 0 until width) pixels[y * width + x] = Integer.rotateRight(source.int, 8)
    }
    val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    try {
        val bytes = ByteArrayOutputStream()
        fun jpeg(image: Bitmap, quality: Int): ByteArray? {
            bytes.reset()
            return if (image.compress(Bitmap.CompressFormat.JPEG, quality, bytes) &&
                bytes.size() in 1..MAX_SCREEN_BYTES) bytes.toByteArray() else null
        }
        for (quality in listOf(76, 55, 38)) jpeg(bitmap, quality)?.let { return it }
        val half = Bitmap.createScaledBitmap(bitmap, maxOf(1, width / 2), maxOf(1, height / 2), true)
        return try { jpeg(half, 62) ?: jpeg(half, 24) ?: ByteArray(0) } finally { half.recycle() }
    } finally {
        bitmap.recycle()
    }
}
