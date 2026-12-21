package app.dotshermes.device

import android.app.Application
import app.dotshermes.push.PresenceService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoutineLogTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val today get() = LocalDate.now()
    private val prefs get() = app.getSharedPreferences("routine-log", 0)
    private fun at(day: LocalDate, hour: Int, minute: Int = 0) =
        day.atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test fun optInLimitsStoredKindsAndOptOutForgetsEverything() {
        assertFalse(RoutineLog.enabled(app))
        RoutineLog.record(app, "leave_home")
        assertTrue(prefs.all.isEmpty())
        assertEquals("sharing_off", RoutineLog.summary(app).getString("error"))
        RoutineLog.enable(app, true)
        for (kind in listOf("unlock", "first_use", "arrive_private", "calls", "app.name", "text"))
            RoutineLog.record(app, kind)
        assertTrue(RoutineLog.days(app).isEmpty())
        RoutineLog.record(app, "reminder_later")
        assertEquals(setOf("reminder_later"), RoutineLog.days(app).single().entries.keys)
        RoutineLog.erase(app)
        assertTrue(RoutineLog.enabled(app))
        assertTrue(RoutineLog.days(app).isEmpty())
        RoutineLog.record(app, "suggestion_replied")
        prefs.edit().putLong("pending", 42L).apply()
        RoutineLog.enable(app, false)
        assertTrue(prefs.all.isEmpty())
        RoutineLog.enable(app, true)
        assertTrue(RoutineLog.days(app).isEmpty())
    }

    @Test fun dailyLogUsesLocalDatesCoalescesAndRemovesIndividualKinds() {
        RoutineLog.enable(app, true)
        prefs.edit().putString("day-${today.minusDays(30)}", """{"leave_home":480}""").apply()
        val oldest = today.minusDays(29)
        RoutineLog.record(app, "low_battery", at(oldest, 17, 18))
        RoutineLog.record(app, "charging_start", at(oldest, 18, 29))
        RoutineLog.record(app, "charging_start", at(oldest, 21))
        RoutineLog.record(app, "charging_end", at(oldest, 22))
        RoutineLog.record(app, "leave_home", at(today.minusDays(31), 8))
        val day = RoutineLog.days(app).single()
        assertEquals(oldest.toString(), day.date)
        assertEquals(mapOf("low_battery" to "17:15", "charging_start" to "18:15 (2 times)",
            "charging_end" to "22:00"), day.entries)
        assertFalse(prefs.contains("day-${today.minusDays(30)}"))
        RoutineLog.remove(app, day.date, "charging_start")
        assertFalse(RoutineLog.summary(app, "battery").toString().contains("charging_start"))
        RoutineLog.remove(app, day.date, "low_battery")
        RoutineLog.remove(app, day.date, "charging_end")
        assertTrue(RoutineLog.days(app).isEmpty())
    }

    @Test fun onlyCompletedSustainedUseWithDetectionIsCounted() {
        RoutineLog.enable(app, true)
        val day = today.minusDays(1)
        val start = at(day, 8, 11)
        RoutineLog.phone(app, true, start)
        RoutineLog.phone(app, false, start + 600_000)
        PresenceService.enable(app, true)
        RoutineLog.phone(app, true, start)
        RoutineLog.phone(app, false, start + 119_999)
        RoutineLog.phone(app, true, start)
        assertTrue(RoutineLog.days(app).isEmpty())
        RoutineLog.phone(app, true, start + 60_000)
        RoutineLog.phone(app, false, start + 120_000)
        RoutineLog.phone(app, true, at(day, 20))
        RoutineLog.phone(app, false, at(day, 20, 16))
        assertEquals(mapOf("first_use" to "08:00", "last_use" to "20:15", "use_minutes" to "18 min"),
            RoutineLog.days(app).single().entries)
        assertFalse(prefs.all.toString().contains(start.toString()))
        RoutineLog.phone(app, true, at(day, 21))
        RoutineLog.erase(app)
        RoutineLog.phone(app, false, at(day, 22))
        assertTrue(RoutineLog.days(app).isEmpty())
    }

    @Test fun midnightSplitsDurationAndTodayDoesNotAffectTheBaseline() {
        RoutineLog.enable(app, true)
        PresenceService.enable(app, true)
        RoutineLog.phone(app, true, at(today.minusDays(1), 23, 54))
        RoutineLog.phone(app, false, at(today, 0, 4))
        assertEquals(listOf("4 min", "6 min"), RoutineLog.days(app).map { it.entries["use_minutes"] })
        RoutineLog.exceptional(app, today.toString(), true)
        val summary = RoutineLog.summary(app, "phone")
        assertTrue(summary.getBoolean("today_exceptional"))
        assertEquals(4, summary.getJSONObject("today").getJSONObject("phone")
            .getJSONObject("use_minutes").getInt("minutes"))
        assertFalse(summary.has("exceptional"))
        assertFalse(summary.toString().contains("median_minutes"))
    }

    @Test fun separateBaselinesNeedConsistentEvidenceFromMultipleDays() {
        RoutineLog.enable(app, true)
        val past = (1L..20L).map { today.minusDays(it) }
        val weekdays = past.filter { it.dayOfWeek.value <= 5 }
        val weekends = past.filter { it.dayOfWeek.value > 5 }
        for (date in weekdays.take(3)) RoutineLog.record(app, "leave_home", at(date, 8, 21))
        for (date in weekends.take(3)) RoutineLog.record(app, "leave_home", at(date, 11))
        for ((i, date) in weekdays.take(3).withIndex()) RoutineLog.record(app, "arrive_home", at(date, 10+i*4))
        repeat(5) { RoutineLog.record(app, "suggestion_dismissed", at(weekdays.first(), 19)) }
        val stats = RoutineLog.summary(app, "places")
        assertFalse(stats.toString().contains("responses"))
        assertFalse(stats.toString().contains(weekdays.first().toString()))
        fun leave(bucket: String) = stats.getJSONObject(bucket).getJSONObject("places").getJSONObject("leave_home")
        assertEquals("08:15", leave("weekday").getString("typical_time"))
        assertEquals("11:00", leave("weekend").getString("typical_time"))
        assertFalse(stats.getJSONObject("weekday").getJSONObject("places").getJSONObject("arrive_home").has("typical_time"))
        val responses = RoutineLog.summary(app, "responses").getJSONObject("weekday")
            .getJSONObject("responses").getJSONObject("suggestion_dismissed")
        assertEquals(5, responses.getInt("events"))
        assertEquals(1, responses.getInt("days"))
        assertFalse(responses.has("typical_time"))
        RoutineLog.exceptional(app, weekdays.first().toString(), true)
        val changed = RoutineLog.summary(app, "places")
        assertFalse(changed.getJSONObject("weekday").toString().contains("typical_time"))
        assertEquals(1, changed.getJSONObject("exceptional").getJSONObject("places")
            .getJSONObject("leave_home").getInt("days"))
        RoutineLog.exceptional(app, weekdays.first().toString(), false)
        assertFalse(RoutineLog.summary(app).has("exceptional"))
    }
}
