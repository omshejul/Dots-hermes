package app.dotshermes.voice

import android.app.Application
import android.media.ToneGenerator
import android.os.Looper
import android.os.Vibrator
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToneGenerator
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CallFeedbackTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val vibrator get() = shadowOf(requireNotNull(app.getSystemService(Vibrator::class.java)))
    private val tones get() = ShadowToneGenerator.getPlayedTones().map { it.type() }

    @Test fun outgoingRingsThenSignalsBothTransitionsOnce() {
        Settings.System.putInt(app.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1)
        val feedback = CallFeedback(app)
        feedback.connecting()
        feedback.connecting()
        assertFalse(vibrator.isVibrating)
        feedback.connected()
        feedback.connected()
        assertArrayEquals(longArrayOf(0, 35), vibrator.pattern)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        feedback.close()
        feedback.close()
        assertArrayEquals(longArrayOf(0, 30, 65, 30), vibrator.pattern)
        assertEquals(listOf(ToneGenerator.TONE_SUP_RINGTONE, ToneGenerator.TONE_PROP_ACK,
            ToneGenerator.TONE_PROP_BEEP2), tones)
    }

    @Test fun cancelledBeforeAnswerNeverSignalsAConnectionOrDisconnect() {
        val feedback = CallFeedback(app)
        feedback.connecting()
        feedback.close()
        feedback.connected()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertEquals(listOf(ToneGenerator.TONE_SUP_RINGTONE), tones)
        assertFalse(vibrator.isVibrating)
    }

    @Test fun incomingSkipsRingbackAndRespectsBothHapticSettings() {
        val feedback = CallFeedback(app)
        val prefs = app.getSharedPreferences("optional_features", 0)
        Settings.System.putInt(app.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1)
        prefs.edit().putBoolean("voice_haptics", false).apply()
        feedback.connected()
        assertFalse(vibrator.isVibrating)
        prefs.edit().putBoolean("voice_haptics", true).apply()
        Settings.System.putInt(app.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 0)
        feedback.close()
        assertFalse(vibrator.isVibrating)
        assertEquals(listOf(ToneGenerator.TONE_PROP_ACK, ToneGenerator.TONE_PROP_BEEP2), tones)
    }
}
