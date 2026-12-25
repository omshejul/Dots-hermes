package app.dotshermes.voice

import android.app.Activity
import android.content.Context
import android.media.AudioTrack
import android.media.audiofx.AudioEffect
import android.media.audiofx.HapticGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants

/** Detect phrase starts in mono PCM16, independent of socket and track write boundaries. */
internal class PhraseDetector {
    private var count = 0
    private var energy = 0L
    private var quiet = 12

    fun sample(value: Int): Boolean {
        energy += value * value
        if (++count < SAMPLE_RATE / 100) return false
        val loud = energy > count * 900L * 900
        val onset = loud && quiet >= 12
        if (loud) quiet = 0 else if (energy < count * 400L * 400) quiet++
        count = 0
        energy = 0
        return onset
    }
}

internal class VoiceHaptics(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var detector = PhraseDetector()
    private var written = 0L
    private var nextTap = 0L
    private var effect: AudioEffect? = null
    private var attempted = false
    private var closed = false

    fun bufferedMs(track: AudioTrack): Long =
        (written - (track.playbackHeadPosition.toLong() and 0xffffffffL)).coerceAtLeast(0) * 1000 / SAMPLE_RATE

    // Only accepted playback frames count. The call's write lock also serializes flush.
    fun written(track: AudioTrack, data: ByteArray, offset: Int, size: Int) {
        for (i in offset until offset + size - 1 step 2) {
            written++
            if (!detector.sample((data[i].toInt() and 255) or (data[i + 1].toInt() shl 8))) continue
            val queued = written - (track.playbackHeadPosition.toLong() and 0xffffffffL)
            val delay = (queued * 1000 / SAMPLE_RATE - 10).coerceAtLeast(0)
            val due = SystemClock.uptimeMillis() + delay
            handler.postAtTime({
                val now = SystemClock.uptimeMillis()
                if (!closed && now >= nextTap && now - due < 80) {
                    nextTap = now + 550
                    runCatching { tap(track) }
                }
            }, due)
        }
    }

    @Suppress("DEPRECATION")
    private fun tap(track: AudioTrack) {
        if (!context.getSharedPreferences("optional_features", Context.MODE_PRIVATE)
                .getBoolean("voice_haptics", true)) return
        // Where the old setting is unavailable, let Android apply touch preferences itself.
        val feedback = Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, -1)
        if (feedback == 0) return
        if (feedback == 1 && !attempted && Build.VERSION.SDK_INT >= 31) {
            attempted = true
            effect = runCatching {
                if (track.audioSessionId > 0 && HapticGenerator.isAvailable())
                    HapticGenerator.create(track.audioSessionId) else null
            }.getOrNull()
        }
        val generator = effect.takeIf { feedback == 1 }
        if (generator != null) {
            if (runCatching { generator.setEnabled(true) }.getOrNull() == AudioEffect.SUCCESS) {
                handler.postDelayed({
                    if (runCatching { generator.setEnabled(false) }.getOrNull() != AudioEffect.SUCCESS) release()
                }, 50)
                return
            }
            release()
        }
        (context as? Activity)?.window?.decorView?.performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
    }

    private fun release() {
        runCatching { effect?.release() }
        effect = null
    }

    fun flush() {
        written = 0
        detector = PhraseDetector()
        handler.removeCallbacksAndMessages(null)
        handler.post { release(); attempted = false }
    }

    fun close() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        release()
    }
}
