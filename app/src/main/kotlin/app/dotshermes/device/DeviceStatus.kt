package app.dotshermes.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.*
import androidx.core.content.ContextCompat
import app.dotshermes.BuildConfig
import app.dotshermes.push.Alarms
import app.dotshermes.push.PresenceService
import app.dotshermes.push.reminderAlertsEnabled
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.time.Instant
import java.time.ZonedDateTime
import java.util.Locale

internal fun Context.hasLocation() = listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    .any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

@SuppressLint("MissingPermission")
internal suspend fun Context.locationSnapshot(): JSONObject {
    if (!hasLocation()) return issue("android_permission_required")
    val cancel = CancellationTokenSource()
    val request = CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_HIGH_ACCURACY)
        .setMaxUpdateAgeMillis(15_000).setDurationMillis(12_000).build()
    val fix = try {
        LocationServices.getFusedLocationProviderClient(this).getCurrentLocation(request, cancel.token).await()
    } finally { cancel.cancel() } ?: return issue("no_location_fix")
    val age = (SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos) / 1_000_000
    if (age !in 0L..30_000L || !fix.hasAccuracy()) return issue("no_recent_fix")
    return JSONObject().put("latitude", fix.latitude).put("longitude", fix.longitude)
        .put("accuracy_m", fix.accuracy).put("age_ms", age).put("fix_at", Instant.ofEpochMilli(fix.time).toString())
        .put("precise_permission", ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
}

private fun Context.network(): JSONObject {
    val manager = getSystemService(ConnectivityManager::class.java)
    val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return issue("no_active_network")
    return JSONObject().put("wifi", caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        .put("cellular", caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        .put("ethernet", caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        .put("vpn", caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        .put("validated", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        .put("metered", manager.isActiveNetworkMetered)
}

internal fun Context.battery(routine: Boolean = false, change: Intent? = null): JSONObject {
    val value = change ?: registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return issue("unknown")
    val level = value.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = value.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    val power = when (value.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)) {
        0 -> "unplugged"
        BatteryManager.BATTERY_PLUGGED_AC -> "ac"
        BatteryManager.BATTERY_PLUGGED_USB -> "usb"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
        BatteryManager.BATTERY_PLUGGED_DOCK -> "other"
        else -> null
    }
    return JSONObject().apply {
        if (scale > 0 && level in 0..scale) put("percent", (level * 100L / scale).toInt())
        put("charging", getSystemService(BatteryManager::class.java).isCharging)
        if (routine) {
            // Charging may be paused even with a power source connected.
            if (power != null) put("unplugged", power == "unplugged")
        } else put("power", power ?: "other")
    }
}

internal fun Context.deviceStatus(): JSONObject {
    val power = getSystemService(PowerManager::class.java)
    val lock = getSystemService(KeyguardManager::class.java)
    val local = ZonedDateTime.now()
    val filter = getSystemService(NotificationManager::class.java).currentInterruptionFilter
    return JSONObject().apply {
        put("model", Build.MODEL)
        put("manufacturer", Build.MANUFACTURER)
        put("android", Build.VERSION.RELEASE)
        put("menaka_version", BuildConfig.VERSION_NAME)
        put("local_time", local.toOffsetDateTime().toString())
        put("time_zone", local.zone.id)
        put("language", Locale.getDefault().toLanguageTag())
        put("menaka_foreground", app.dotshermes.AppContainer.inForeground)
        put("interactive", power.isInteractive)
        put("locked", lock.isKeyguardLocked || lock.isDeviceLocked)
        put("night_00_to_04_local", local.hour < 4)
        put("battery", battery())
        put("battery_saver", power.isPowerSaveMode)
        put("network", network())
        put("do_not_disturb", when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "total_silence"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms_only"
            else -> "unknown"
        })
        put("ringer", when (getSystemService(AudioManager::class.java).ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "normal"
        })
        put("reminder_alerts", reminderAlertsEnabled())
        put("exact_alarm_permission", Alarms.exact(this@deviceStatus))
        put("unlock_detection_enabled", PresenceService.enabled(this@deviceStatus))
        put("battery_optimization_exempt", power.isIgnoringBatteryOptimizations(packageName))
        put("free_storage_mb", filesDir.usableSpace / 1_048_576)
    }
}
