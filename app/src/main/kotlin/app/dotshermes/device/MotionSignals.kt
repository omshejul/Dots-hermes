package app.dotshermes.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import app.dotshermes.data.AgentStore
import app.dotshermes.widget.TaskWidget
import com.google.android.gms.location.*
import org.json.JSONObject
import java.time.Instant

internal fun Context.hasActivityAccess(): Boolean {
    val permission = if (Build.VERSION.SDK_INT >= 29) Manifest.permission.ACTIVITY_RECOGNITION
        else "com.google.android.gms.permission.ACTIVITY_RECOGNITION"
    return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}

private val activities = mapOf(
    DetectedActivity.WALKING to "walking", DetectedActivity.RUNNING to "running",
    DetectedActivity.ON_BICYCLE to "cycling", DetectedActivity.IN_VEHICLE to "in_vehicle",
    DetectedActivity.STILL to "still",
)

class MotionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        MotionSignals.receive(context, intent)
        if (intent.action == "sleep") app.dotshermes.push.QuietReminders.recheck(context)
    }
}

internal object MotionSignals {
    private val registered = mutableMapOf<String, PendingIntent>()
    private fun owner(c: Context) = TaskWidget.owner(AgentStore(c).agents.value)?.id
    private fun prefs(c: Context, section: String) = c.getSharedPreferences("motion-$section", 0)

    // Called on a sharing change or foreground entry. Play services loses requests on boot and upgrade.
    @SuppressLint("MissingPermission")
    @Synchronized fun refresh(context: Context, force: Boolean = false) {
        val c = context.applicationContext
        val agent = if (c.hasActivityAccess()) owner(c) else null
        val access = agent?.let { DeviceAccess(c, it) }
        for (section in DeviceAccess.motionSections) {
            val p = prefs(c, section)
            val allowed = agent != null && access?.enabled(section) == true
            val callback = Intent(c, MotionReceiver::class.java).setAction(section)
            // Play services fills in the results. Keep the target explicit and private.
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            if (!allowed || p.getString("owner", null) != agent) {
                if (p.contains("owner")) {
                    p.edit().clear().apply()
                    val old = registered.remove(section) ?: PendingIntent.getBroadcast(
                        c, 0, callback, flags or PendingIntent.FLAG_NO_CREATE)
                    if (old != null) {
                        runCatching {
                            val client = ActivityRecognition.getClient(c)
                            if (section == "activity") client.removeActivityTransitionUpdates(old)
                            else client.removeSleepSegmentUpdates(old)
                        }
                        old.cancel()
                    }
                }
                if (!allowed) continue
                p.edit().putString("owner", agent).putLong("since", System.currentTimeMillis()).apply()
            }
            if (!force && section in registered) continue
            val pending = PendingIntent.getBroadcast(c, 0, callback, flags or PendingIntent.FLAG_UPDATE_CURRENT)
            val request = runCatching {
                val client = ActivityRecognition.getClient(c)
                if (section == "sleep") client.requestSleepSegmentUpdates(pending, SleepSegmentRequest.getDefaultSleepSegmentRequest())
                else {
                    val transitions = activities.keys.flatMap { kind ->
                        listOf(ActivityTransition.ACTIVITY_TRANSITION_ENTER, ActivityTransition.ACTIVITY_TRANSITION_EXIT).map {
                            ActivityTransition.Builder().setActivityType(kind).setActivityTransition(it).build()
                        }
                    }
                    client.requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), pending)
                }
            }.getOrNull() ?: continue
            registered[section] = pending
            request.addOnFailureListener {
                synchronized(this) { if (registered[section] === pending) registered.remove(section) }
            }
        }
    }

    @Synchronized fun snapshot(c: Context, agent: String, section: String): JSONObject {
        if (agent != owner(c) || !DeviceAccess(c, agent).enabled(section)) return issue("sharing_off")
        if (!c.hasActivityAccess()) {
            refresh(c)
            return issue("android_permission_required")
        }
        val p = prefs(c, section)
        if (p.getString("owner", null) != agent) return issue("unavailable")
        return MotionReading(p, section).snapshot(System.currentTimeMillis())
    }

    @Synchronized fun receive(c: Context, intent: Intent) {
        val section = intent.action?.takeIf { it in DeviceAccess.motionSections } ?: return
        val agent = owner(c)
        val p = prefs(c, section)
        if (agent == null || agent != p.getString("owner", null) || !c.hasActivityAccess() ||
            !DeviceAccess(c, agent).enabled(section)) {
            refresh(c)
            return
        }
        val now = System.currentTimeMillis()
        val reading = MotionReading(p, section)
        if (section == "activity") {
            val elapsed = SystemClock.elapsedRealtimeNanos()
            ActivityTransitionResult.extractResult(intent)?.transitionEvents?.forEach {
                val nanos = it.getElapsedRealTimeNanos()
                if (nanos in 0..elapsed) reading.transition(it.activityType, it.transitionType,
                    now - (elapsed - nanos) / 1_000_000L, now)
            }
        } else {
            SleepClassifyEvent.extractEvents(intent).forEach {
                reading.classify(it.confidence, it.timestampMillis, now)
            }
            SleepSegmentEvent.extractEvents(intent).forEach {
                if (it.status == SleepSegmentEvent.STATUS_SUCCESSFUL) reading.segment(it.startTimeMillis, it.endTimeMillis, now)
            }
        }
    }
}

// One coarse estimate per switch, plus the last completed sleep interval. Never keep a sensor log.
internal class MotionReading(private val prefs: SharedPreferences, section: String) {
    private val ttl = if (section == "activity") 30 * 60_000L else 20 * 60_000L
    private val since get() = prefs.getLong("since", Long.MAX_VALUE)

    private fun record(state: String, at: Long, now: Long) {
        if (at < since || at < prefs.getLong("at", 0) || at !in (now - ttl)..now) return
        prefs.edit().putString("state", state).putLong("at", at).apply()
    }

    fun transition(kind: Int, transition: Int, at: Long, now: Long) {
        val state = activities[kind] ?: return
        when (transition) {
            ActivityTransition.ACTIVITY_TRANSITION_ENTER -> record(state, at, now)
            ActivityTransition.ACTIVITY_TRANSITION_EXIT -> if (prefs.getString("state", null) == state)
                record("unknown", at, now)
        }
    }

    fun classify(confidence: Int, at: Long, now: Long) {
        val state = when (confidence) {
            in 80..100 -> "asleep"
            in 0..20 -> "awake"
            else -> "unknown"
        }
        record(state, at, now)
    }

    fun segment(start: Long, end: Long, now: Long) {
        // Registration can replay yesterday. A segment is historical context, never a wake trigger.
        if (start < since || start >= end || end !in (now - 86_400_000L)..now || end <= prefs.getLong("end", 0)) return
        prefs.edit().putLong("start", start).putLong("end", end).apply()
    }

    fun snapshot(now: Long): JSONObject {
        val out = JSONObject().put("state", "unknown")
        val at = prefs.getLong("at", 0)
        val end = prefs.getLong("end", 0)
        val state = prefs.getString("state", "unknown")
        if (at >= since && at in (now - ttl)..now && !(state == "asleep" && end in at..now)) {
            out.put("state", state).put("observed_at", Instant.ofEpochMilli(at).toString())
        }
        if (end >= since && end in (now - 86_400_000L)..now) {
            out.put("last_sleep_start", Instant.ofEpochMilli(prefs.getLong("start", 0)).toString())
                .put("last_sleep_end", Instant.ofEpochMilli(end).toString())
        }
        return out
    }
}
