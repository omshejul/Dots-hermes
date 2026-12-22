package app.dotshermes.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.telecom.TelecomManager
import org.json.JSONObject

internal fun Context.hasPhoneState() =
    checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

// Telecom includes ringing, held and managed calls. Communication audio also
// covers many internet calls. Neither requires a number or a call log lookup.
internal fun Context.liveCall(): String {
    if (!hasPhoneState()) return "unknown"
    val mode = runCatching { getSystemService(AudioManager::class.java)?.mode }.getOrNull()
    if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE ||
        mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_CALL_SCREENING) return "busy"
    return when (runCatching { getSystemService(TelecomManager::class.java)?.isInCall }.getOrNull()) {
        true -> "busy"
        false -> "idle"
        null -> "unknown"
    }
}

internal fun Context.liveCallSnapshot() = JSONObject().put("state", liveCall())
