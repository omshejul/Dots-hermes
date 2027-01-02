package app.dotshermes.device

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.provider.AlarmClock
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.OffsetDateTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PhoneClockTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val access get() = DeviceAccess(app, "fixture")
    private fun args(action: String) = JSONObject().put("tool", "phone_clock").put("action", action)
    private fun alarm(hour: Int, minute: Int) = args("set_alarm").put("hour", hour).put("minute", minute)
    private fun timer(seconds: Int) = args("set_timer").put("seconds", seconds)
    private fun request(args: JSONObject, front: Boolean = true, current: () -> Boolean = { true }) =
        runBlocking { app.phoneClock(access, args, { front }, current) }

    @Test fun statusRespectsSharingAndReportsOnlyClockFields() {
        val status = args("status")
        assertEquals("sharing_off", request(status).getString("error"))
        access.set("status", true)
        assertEquals("open_menaka", request(status, false).getString("error"))
        var checks = 0
        assertEquals("session_changed", request(status) { ++checks == 1 }.getString("error"))
        assertEquals(0L, access.lastShared("status"))
        access.set("background", true)
        val result = request(status, false)
        assertEquals(setOf("local_time", "time_zone", "next_alarm"), result.keys().asSequence().toSet())
        assertTrue(result.isNull("next_alarm"))
        val local = OffsetDateTime.parse(result.getString("local_time"))
        assertEquals(ZoneId.systemDefault().id, result.getString("time_zone"))
        assertEquals(ZoneId.systemDefault().rules.getOffset(local.toInstant()), local.offset)
        assertTrue(access.lastShared("status") > 0L)

        val trigger = System.currentTimeMillis() + 3_600_000
        val fire = PendingIntent.getBroadcast(app, 0, Intent("fixture").setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
        app.getSystemService(AlarmManager::class.java).setAlarmClock(AlarmManager.AlarmClockInfo(trigger, null), fire)
        val next = OffsetDateTime.parse(request(status).getString("next_alarm"))
        assertEquals(trigger, next.toInstant().toEpochMilli())
        assertEquals(ZoneId.systemDefault().rules.getOffset(next.toInstant()), next.offset)
    }

    @Test fun nativeIntentsOnlyReportDispatch() {
        val label = "⏰".repeat(100)
        fun dispatch(args: JSONObject, action: String): Intent {
            val result = request(args)
            assertEquals("dispatched", result.getString("status"))
            assertEquals(1, result.length())
            val intent = shadowOf(app).nextStartedActivity
            assertEquals(action, intent.action)
            assertTrue(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertNull(shadowOf(app).nextStartedActivity)
            return intent
        }
        for ((hour, minute) in listOf(0 to 0, 23 to 59)) {
            val intent = dispatch(alarm(hour, minute).put("label", label), AlarmClock.ACTION_SET_ALARM)
            assertEquals(hour, intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
            assertEquals(minute, intent.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
            assertEquals(label, intent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        }
        for (seconds in listOf(1, 86_400)) {
            val intent = dispatch(timer(seconds), AlarmClock.ACTION_SET_TIMER)
            assertEquals(seconds, intent.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
            assertFalse(intent.hasExtra(AlarmClock.EXTRA_MESSAGE))
        }
    }

    @Test fun malformedOrStaleRequestsNeverLaunch() {
        for (bad in listOf(alarm(-1, 0), alarm(24, 0), alarm(0, -1), alarm(0, 60), timer(0), timer(86_401),
                args("set_alarm").put("hour", 1), args("set_timer"), args("other"), timer(3).put("hour", 4),
                timer(3).put("seconds", "3"), timer(3).put("seconds", 3.5), timer(3).put("tool", "other"),
                timer(3).put("label", 1), timer(3).put("label", "a".repeat(101)))) {
            assertEquals("invalid_clock_request", request(bad).getString("error"))
        }
        access.finishSetup(setOf("status", "background"))
        assertEquals("open_menaka", request(timer(3), false).getString("error"))
        assertEquals("open_main_chat", request(timer(3)) { false }.getString("error"))
        var checks = 0
        assertEquals("session_changed", request(timer(3)) { ++checks == 1 }.getString("error"))
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun unavailableOrDeniedClockIsNeverRetried() {
        for ((failure, error) in listOf(ActivityNotFoundException() to "clock_unavailable",
                SecurityException() to "android_permission_required", IllegalStateException() to "dispatch_unknown")) {
            var attempts = 0
            val context = object : ContextWrapper(app) {
                override fun startActivity(intent: Intent) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    attempts++
                    throw failure
                }
            }
            val result = runBlocking { context.phoneClock(access, timer(10), { true }, { true }) }
            assertEquals(error, result.getString("error"))
            assertFalse(result.has("status"))
            assertEquals(1, attempts)
        }
    }
}
