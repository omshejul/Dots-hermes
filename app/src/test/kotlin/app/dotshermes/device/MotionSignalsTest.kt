package app.dotshermes.device

import android.Manifest
import android.app.Application
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.AgentStore
import com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER as ENTER
import com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_EXIT as EXIT
import com.google.android.gms.location.DetectedActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MotionSignalsTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val now = 1_750_000_000_000L
    private val hour = 3_600_000L
    private fun reading(section: String, since: Long = now - 12 * hour): MotionReading {
        val prefs = c.getSharedPreferences("motion-$section", 0)
        prefs.edit().putLong("since", since).putString("owner", "phone").apply()
        return MotionReading(prefs, section)
    }

    @Test fun currentMovementSurvivesLateAndUnrelatedExitsButExpires() {
        val r = reading("activity")
        for ((index, entry) in listOf(DetectedActivity.STILL to "still", DetectedActivity.RUNNING to "running",
            DetectedActivity.WALKING to "walking", DetectedActivity.ON_BICYCLE to "cycling",
            DetectedActivity.IN_VEHICLE to "in_vehicle").withIndex()) {
            r.transition(entry.first, ENTER, now - 20 + index, now)
            assertEquals(entry.second, r.snapshot(now).getString("state"))
        }
        r.transition(DetectedActivity.RUNNING, EXIT, now - 10, now)
        r.transition(DetectedActivity.RUNNING, ENTER, now - 50, now)
        r.transition(DetectedActivity.WALKING, ENTER, now + 50, now)
        assertEquals("in_vehicle", r.snapshot(now).getString("state"))
        assertEquals("unknown", r.snapshot(now + hour).getString("state"))
        r.transition(DetectedActivity.IN_VEHICLE, EXIT, now, now)
        assertEquals("unknown", r.snapshot(now).getString("state"))
    }

    @Test fun onlyRecentConfidentSleepClassificationsCount() {
        val r = reading("sleep", since = now - 500)
        r.classify(99, now - 501, now)
        assertEquals("unknown", r.snapshot(now).getString("state"))
        r.classify(90, now - 100, now)
        val asleep = r.snapshot(now)
        assertEquals("asleep", asleep.getString("state"))
        assertEquals(setOf("state", "observed_at"), asleep.keys().asSequence().toSet())
        r.classify(51, now - 10, now)
        r.classify(97, now - 20, now)
        assertEquals("unknown", r.snapshot(now).getString("state"))
        r.classify(12, now, now)
        assertEquals("awake", r.snapshot(now).getString("state"))
        assertEquals("unknown", r.snapshot(now + 21 * 60_000).getString("state"))
    }

    @Test fun segmentReplayBeforeConsentCannotWakeOrReplaceRecentResults() {
        val r = reading("sleep")
        r.segment(now - 18 * hour, now - 10 * hour, now)
        r.segment(now - 9 * hour, now + hour, now)
        assertFalse(r.snapshot(now).has("last_sleep_end"))
        r.segment(now - 9 * hour, now, now)
        r.classify(95, now - 60_000, now)
        r.segment(now - 11 * hour, now - hour, now)
        val last = r.snapshot(now)
        assertEquals("unknown", last.getString("state"))
        assertEquals(Instant.ofEpochMilli(now).toString(), last.getString("last_sleep_end"))
        assertEquals(Instant.ofEpochMilli(now - 9 * hour).toString(), last.getString("last_sleep_start"))
        assertFalse(r.snapshot(now + 25 * hour).has("last_sleep_end"))
    }

    @Test fun disablingSleepErasesItsDataAndLateSamplesCannotRestoreIt() {
        AgentStore(c).upsert(AgentLink("phone", BuildConfig.DEFAULT_GATEWAY_URL, "sample"))
        val access = DeviceAccess(c, "phone")
        access.set("sleep", true)
        shadowOf(c).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        val r = reading("sleep")
        r.classify(91, now, now)
        r.segment(now - 9 * hour, now - hour, now)
        access.set("sleep", false)
        r.classify(92, now, now)
        assertTrue(c.getSharedPreferences("motion-sleep", 0).all.isEmpty())
        assertEquals("sharing_off", MotionSignals.snapshot(c, "phone", "sleep").getString("error"))
    }

    @Test fun onlyTheOwnerCanReadAndPermissionLossErasesBothEstimates() {
        AgentStore(c).upsert(AgentLink("phone", BuildConfig.DEFAULT_GATEWAY_URL, "sample"))
        val access = DeviceAccess(c, "phone")
        access.set("activity", true)
        access.set("sleep", true)
        shadowOf(c).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        val at = System.currentTimeMillis()
        reading("sleep", at - hour).classify(99, at, at)
        reading("activity", at - hour).transition(DetectedActivity.WALKING, ENTER, at, at)
        assertEquals("sharing_off", MotionSignals.snapshot(c, "other", "sleep").getString("error"))
        assertEquals("asleep", MotionSignals.snapshot(c, "phone", "sleep").getString("state"))
        assertEquals("walking", MotionSignals.snapshot(c, "phone", "activity").getString("state"))
        shadowOf(c).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        assertEquals("android_permission_required", MotionSignals.snapshot(c, "phone", "sleep").getString("error"))
        assertTrue(c.getSharedPreferences("motion-sleep", 0).all.isEmpty())
        assertTrue(c.getSharedPreferences("motion-activity", 0).all.isEmpty())
    }
}
