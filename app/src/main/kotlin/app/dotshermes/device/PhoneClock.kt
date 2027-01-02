package app.dotshermes.device

import android.app.AlarmManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME

internal suspend fun Context.phoneClock(
    access: DeviceAccess, args: JSONObject?, foreground: () -> Boolean, current: () -> Boolean,
): JSONObject {
    if (!current()) return issue("open_main_chat")
    if (args == null || args.opt("tool") != "phone_clock") return issue("invalid_clock_request")
    if (args.opt("action") == "status") {
        if (args.length() != 2) return issue("invalid_clock_request")
        access.blocked("status", foreground())?.let { return issue(it) }
        val next = try {
            getSystemService(AlarmManager::class.java).nextAlarmClock?.triggerTime
        } catch (_: SecurityException) {
            return issue("android_permission_required")
        } catch (_: RuntimeException) {
            return issue("clock_unavailable")
        }
        val now = ZonedDateTime.now()
        if (!current()) return issue("session_changed")
        access.blocked("status", foreground())?.let { return issue(it) }
        access.recordShared("status")
        return JSONObject().put("local_time", now.format(ISO_OFFSET_DATE_TIME))
            .put("time_zone", now.zone.id)
            .put("next_alarm", next?.let { Instant.ofEpochMilli(it).atZone(now.zone).format(ISO_OFFSET_DATE_TIME) }
                ?: JSONObject.NULL)
    }

    val intent = clockIntent(args) ?: return issue("invalid_clock_request")
    if (!foreground()) return issue("open_menaka")
    return withContext(Dispatchers.Main.immediate) {
        if (!current()) return@withContext issue("session_changed")
        if (!foreground()) return@withContext issue("open_menaka")
        try {
            startActivity(intent)
            JSONObject().put("status", "dispatched")
        } catch (_: ActivityNotFoundException) {
            issue("clock_unavailable")
        } catch (_: SecurityException) {
            issue("android_permission_required")
        } catch (_: RuntimeException) {
            issue("dispatch_unknown")
        }
    }
}

private fun clockIntent(args: JSONObject): Intent? {
    val label = args.opt("label") as? String
    if (args.has("label") && (label == null || label.codePointCount(0, label.length) > 100)) return null
    val fields = args.length() - if (label == null) 0 else 1
    val intent = when (args.opt("action")) {
        "set_alarm" -> {
            val hour = args.opt("hour") as? Int ?: return null
            val minute = args.opt("minute") as? Int ?: return null
            if (fields != 4 || hour !in 0..23 || minute !in 0..59) return null
            Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
        }
        "set_timer" -> {
            val seconds = args.opt("seconds") as? Int ?: return null
            if (fields != 3 || seconds !in 1..86_400) return null
            Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds)
        }
        else -> return null
    }
    if (label != null) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
    return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
}
