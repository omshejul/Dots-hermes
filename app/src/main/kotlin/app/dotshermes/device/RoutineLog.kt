package app.dotshermes.device

import android.content.Context
import app.dotshermes.push.PresenceService
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class RoutineDay(val date: String, val exceptional: Boolean, val entries: Map<String, String>)

internal object RoutineLog {
    private const val WINDOW = 30
    private val groups = mapOf(
        "places" to listOf("leave_home", "arrive_work", "leave_work", "arrive_home"),
        "phone" to listOf("first_use", "last_use", "use_minutes"),
        "battery" to listOf("low_battery", "charging_start", "charging_end"),
        "reminders" to listOf("reminder_done", "reminder_later", "reminder_snoozed", "reminder_closed", "commitment_done"),
        "responses" to listOf("suggestion_replied", "suggestion_dismissed", "suggestion_unanswered", "suggestion_appreciated"),
    )
    private val kinds = groups.values.flatten()
    private var started: Long? = null
    private fun prefs(c: Context) = c.getSharedPreferences("routine-log", Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)

    @Synchronized fun enable(c: Context, value: Boolean) {
        if (value) prefs(c).edit().putBoolean("enabled", true).apply()
        else {
            started = null
            prefs(c).edit().clear().apply()
        }
    }

    @Synchronized fun erase(c: Context) {
        started = null
        prefs(c).edit().clear().putBoolean("enabled", enabled(c)).apply()
    }

    private fun window(): ClosedRange<String> {
        val today = LocalDate.now()
        return today.minusDays(WINDOW - 1L).toString()..today.toString()
    }

    private fun dates(c: Context): List<String> {
        val window = window()
        val store = prefs(c)
        return store.all.keys.filter { it.startsWith("day-") }.mapNotNull { key ->
            val date = key.removePrefix("day-")
            if (date in window) date else {
                store.edit().remove(key).apply()
                null
            }
        }.sortedDescending()
    }

    private fun read(c: Context, date: String) =
        JSONObject(prefs(c).getString("day-$date", null) ?: "{}")

    private fun update(c: Context, date: String, change: (JSONObject) -> Unit) {
        if (date !in window()) return
        val day = read(c, date)
        change(day)
        val edit = prefs(c).edit()
        if (kinds.any(day::has)) edit.putString("day-$date", day.toString()) else edit.remove("day-$date")
        edit.apply()
    }

    @Synchronized fun exceptional(c: Context, date: String, value: Boolean) {
        if (enabled(c) && date in dates(c)) update(c, date) { it.put("exceptional", value) }
    }

    @Synchronized fun remove(c: Context, date: String, kind: String) {
        if (!enabled(c) || kind !in kinds || date !in dates(c)) return
        update(c, date) {
            it.remove(kind)
            it.remove("count-$kind")
        }
    }

    private fun local(at: Long) = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    private fun quarter(at: Long) = local(at).toLocalTime().toSecondOfDay() / 900 * 15
    private fun clock(minute: Int) = String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)

    @Synchronized fun record(c: Context, kind: String, at: Long = System.currentTimeMillis()) {
        if (!enabled(c) || kind !in kinds || kind in groups.getValue("phone")) return
        dates(c)
        update(c, local(at).toLocalDate().toString()) { day ->
            val time = quarter(at)
            val last = kind == "arrive_home" || kind == "leave_work" || kind == "charging_end"
            val old = day.optInt(kind, time)
            day.put(kind, if (last) maxOf(old, time) else minOf(old, time))
            day.put("count-$kind", day.optInt("count-$kind") + 1)
        }
    }

    // Hold only the current session in memory. Ignore brief checks and incomplete sessions.
    @Synchronized fun resetSession() { started = null }

    @Synchronized fun phone(c: Context, active: Boolean, at: Long = System.currentTimeMillis()) {
        if (!enabled(c) || !PresenceService.enabled(c)) return resetSession()
        if (active) {
            if (started == null) started = at
            return
        }
        var start = started ?: return
        started = null
        if (at - start !in 120_000L..86_400_000L) return
        dates(c)
        while (start < at) {
            val date = local(start).toLocalDate()
            val stop = minOf(at, date.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
            update(c, date.toString()) { day ->
                day.put("first_use", minOf(day.optInt("first_use", 1440), quarter(start)))
                day.put("last_use", maxOf(day.optInt("last_use"), quarter(stop - 1)))
                day.put("use_minutes", day.optDouble("use_minutes", 0.0) + (stop - start) / 60_000.0)
            }
            start = stop
        }
    }

    @Synchronized fun days(c: Context): List<RoutineDay> {
        if (!enabled(c)) return emptyList()
        return dates(c).map { date ->
            val day = read(c, date)
            val entries = kinds.filter(day::has).associateWith { kind ->
                val n = day.optInt("count-$kind")
                if (kind == "use_minutes") "${day.getDouble(kind).roundToInt()} min"
                else clock(day.getInt(kind)) + if (n > 1) " ($n times)" else ""
            }
            RoutineDay(date, day.optBoolean("exceptional"), entries)
        }
    }

    private fun aggregate(rows: List<JSONObject>, focus: String, today: Boolean): JSONObject {
        val result = JSONObject()
        for ((name, keys) in groups) {
            if (focus != "all" && focus != name) continue
            val group = JSONObject()
            for (kind in keys) {
                val samples = rows.filter { it.has(kind) }
                if (samples.isEmpty()) continue
                val stats = JSONObject()
                if (name != "phone") stats.put("events", samples.sumOf { it.optInt("count-$kind") })
                if (today) {
                    val value = samples.single().getDouble(kind).roundToInt()
                    if (kind == "use_minutes") stats.put("minutes", value) else stats.put("time", clock(value))
                } else stats.put("days", samples.size)
                if (samples.size >= 3) {
                    val values = samples.map { it.getDouble(kind).roundToInt() }.sorted()
                    val median = (values[(values.size - 1) / 2] + values[values.size / 2]) / 2
                    if (kind == "use_minutes") stats.put("median_minutes", median)
                    else if (values.count { abs(it - median) <= 60 } >= maxOf(3, values.size / 2 + 1))
                        stats.put("typical_time", clock(median / 15 * 15))
                }
                group.put(kind, stats)
            }
            if (group.length() > 0) result.put(name, group)
        }
        return result
    }

    @Synchronized fun summary(c: Context, focus: String = "all"): JSONObject {
        if (!enabled(c)) return issue("sharing_off")
        if (focus != "all" && focus !in groups) return issue("invalid_focus")
        RoutineFeedback.expire(c)
        val today = LocalDate.now()
        val rows = dates(c).map { LocalDate.parse(it) to read(c, it) }
        val result = JSONObject().put("window_days", WINDOW)
        for ((bucket, samples) in rows.groupBy { (date, day) ->
            when {
                date == today -> "today"
                day.optBoolean("exceptional") -> "exceptional"
                date.dayOfWeek.value >= 6 -> "weekend"
                else -> "weekday"
            }
        }) {
            val stats = aggregate(samples.map { it.second }, focus, bucket == "today")
            if (stats.length() > 0) {
                result.put(bucket, stats)
                if (bucket == "today") result.put("today_exceptional", samples.single().second.optBoolean("exceptional"))
            }
        }
        return result
    }
}
