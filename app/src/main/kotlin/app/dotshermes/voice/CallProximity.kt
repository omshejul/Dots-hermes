// Adapted from AOSP Dialer's ProximitySensor (Apache-2.0). Menaka uses its confirmed
// earpiece route and checks display state on stop. See assets/call-audio-notices.txt.
package app.dotshermes.voice

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK
import android.view.Display

internal class CallProximity(context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val lock = runCatching {
        if (power.isWakeLockLevelSupported(PROXIMITY_SCREEN_OFF_WAKE_LOCK))
            power.newWakeLock(PROXIMITY_SCREEN_OFF_WAKE_LOCK, "Menaka:call") else null
    }.getOrNull()

    // Proximity blanks the display while Android remains interactive. Locking the phone doesn't.
    val active get() = runCatching {
        lock?.isHeld == true && power.isInteractive &&
            displays.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_OFF
    }.getOrDefault(false)

    @SuppressLint("WakelockTimeout") // Held only for the earpiece route, released when the call closes.
    fun setEarpiece(enabled: Boolean) {
        // A vendor power service failure must never interrupt audio or call cleanup.
        runCatching {
            if (lock == null || lock.isHeld == enabled) return
            if (enabled) lock.acquire() else lock.release()
        }
    }
}
