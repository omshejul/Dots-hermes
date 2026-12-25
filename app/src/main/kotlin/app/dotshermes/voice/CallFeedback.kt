package app.dotshermes.voice

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings

/** Owned by one call on the main thread. Incoming calls skip connecting(). */
internal class CallFeedback(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var tone: ToneGenerator? = null
    private var active = false
    private var closed = false
    private val release = Runnable {
        val player = tone ?: return@Runnable
        tone = null
        runCatching { player.stopTone() }
        runCatching { player.release() }
    }

    fun connecting() {
        if (!closed && !active && tone == null) play(ToneGenerator.TONE_SUP_RINGTONE, 20_000)
    }

    fun connected() {
        if (closed || active) return
        active = true
        play(ToneGenerator.TONE_PROP_ACK, 180)
        pulse(longArrayOf(0, 35))
    }

    fun close() {
        if (closed) return
        closed = true
        if (active) {
            play(ToneGenerator.TONE_PROP_BEEP2, 220)
            pulse(longArrayOf(0, 30, 65, 30))
        } else {
            main.removeCallbacks(release)
            release.run()
        }
    }

    private fun play(type: Int, duration: Int) {
        main.removeCallbacks(release)
        runCatching {
            val player = tone ?: ToneGenerator(AudioManager.STREAM_VOICE_CALL, 55).also { tone = it }
            player.stopTone()
            if (player.startTone(type, duration)) main.postDelayed(release, duration + 80L)
            else release.run()
        }.onFailure { release.run() }
    }

    @Suppress("DEPRECATION")
    private fun pulse(pattern: LongArray) {
        runCatching {
            if (!context.getSharedPreferences("optional_features", Context.MODE_PRIVATE)
                    .getBoolean("voice_haptics", true)) return
            if (Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, -1) == 0) return
            context.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(pattern, -1))
        }
    }
}
