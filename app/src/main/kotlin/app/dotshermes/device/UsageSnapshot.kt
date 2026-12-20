package app.dotshermes.device

import android.app.AppOpsManager
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import app.dotshermes.push.inUse
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

@Suppress("DEPRECATION")
internal fun Context.hasUsageAccess(): Boolean {
    val ops = getSystemService(AppOpsManager::class.java)
    val op = AppOpsManager.OPSTR_GET_USAGE_STATS
    return (if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(op, Process.myUid(), packageName)
        else ops.checkOpNoThrow(op, Process.myUid(), packageName)) == AppOpsManager.MODE_ALLOWED
}

// Use event boundaries instead of Android's aggregated daily buckets, which may straddle midnight.
// Count just the last resumed app in split screen. No activity names or raw event log leave the phone.
internal class UsageDay(private val start: Long, private val end: Long) {
    private var active: String? = null
    private var since = start
    private val totals = mutableMapOf<String, Long>()
    private val recent = linkedMapOf<String, Long>()
    private var screenStart: Long? = null
    private var screenTime = 0L
    private var screenObserved = false
    private var unlocks = 0

    private fun endApp(at: Long) {
        active?.let { name ->
            val elapsed = at - since
            if (elapsed > 0) totals[name] = (totals[name] ?: 0L) + elapsed
        }
        active = null
    }

    fun event(type: Int, name: String?, timestamp: Long) {
        val at = timestamp.coerceIn(start, end)
        when (type) {
            Event.ACTIVITY_RESUMED -> {
                if (name.isNullOrBlank() || name == active) return
                endApp(at)
                active = name
                since = at
                if (timestamp >= start) {
                    recent.remove(name)
                    recent[name] = at
                }
            }
            Event.ACTIVITY_PAUSED -> if (active == name) endApp(at)
            Event.KEYGUARD_SHOWN -> endApp(at)
            Event.KEYGUARD_HIDDEN -> if (timestamp >= start) unlocks++
            Event.SCREEN_INTERACTIVE -> {
                screenObserved = true
                if (screenStart == null) screenStart = at
            }
            Event.SCREEN_NON_INTERACTIVE, Event.DEVICE_SHUTDOWN, Event.DEVICE_STARTUP -> {
                endApp(at)
                screenStart?.let { screenTime += (at - it).coerceAtLeast(0) }
                screenStart = null
            }
        }
    }

    fun summary(unlocked: Boolean, interactive: Boolean): JSONObject {
        val current = active.takeIf { unlocked }
        endApp(end)
        val measured = screenTime + if (interactive) screenStart?.let { end - it } ?: 0 else 0
        val appTime = totals.values.sum()
        return JSONObject().apply {
            put("since", Instant.ofEpochMilli(start).toString())
            put("estimated", true)
            put("foreground_package", current ?: JSONObject.NULL)
            put("app_foreground_seconds", appTime / 1000)
            if (screenObserved) put("screen_interactive_seconds", measured / 1000)
            if (Build.VERSION.SDK_INT >= 28) put("observed_unlocks", unlocks)
            put("top_apps", JSONArray(totals.entries.sortedByDescending { it.value }.take(12).map {
                JSONObject().put("package", it.key).put("seconds", it.value / 1000)
            }))
            put("recent_apps", JSONArray(recent.entries.toList().takeLast(8).reversed().map {
                JSONObject().put("package", it.key).put("last_opened", Instant.ofEpochMilli(it.value).toString())
            }))
        }
    }
}

internal fun Context.usageSnapshot(): JSONObject {
    if (!hasUsageAccess()) return issue("android_usage_access_required")
    val now = Instant.now()
    val zone = ZoneId.systemDefault()
    val start = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
    val end = now.toEpochMilli()
    val events = getSystemService(UsageStatsManager::class.java).queryEvents(start - 3_600_000, end)
        ?: return issue("usage_unavailable")
    if (!events.hasNextEvent()) return issue("no_usage_events")
    val day = UsageDay(start, end)
    val event = Event()
    while (events.getNextEvent(event)) day.event(event.eventType, event.packageName, event.timeStamp)
    return day.summary(inUse(), getSystemService(android.os.PowerManager::class.java).isInteractive)
}
