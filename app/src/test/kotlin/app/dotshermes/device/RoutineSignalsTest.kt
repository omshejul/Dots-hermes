package app.dotshermes.device

import android.Manifest
import android.app.Application
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.AgentStore
import app.dotshermes.places.Places
import com.google.android.gms.location.Geofence
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoutineSignalsTest {
    private val c get() = RuntimeEnvironment.getApplication()

    @Test fun onlyConfirmedCrossingsForActivePinsCount() {
        val p = Places(c)
        shadowOf(c).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        RoutineLog.enable(c, true)
        val prefs = c.getSharedPreferences("local_places", 0)
        prefs.edit().putString("routine-work", "routine-work-1").apply()
        val now = System.currentTimeMillis()
        p.deliver("routine-work-2", Geofence.GEOFENCE_TRANSITION_DWELL, now)
        p.deliver("routine-work-1", Geofence.GEOFENCE_TRANSITION_ENTER, now)
        p.deliver("routine-work-1", Geofence.GEOFENCE_TRANSITION_EXIT, now, trusted = false)
        assertTrue(RoutineLog.days(c).isEmpty())
        p.deliver("routine-work-1", Geofence.GEOFENCE_TRANSITION_DWELL, now)
        p.deliver("routine-work-1", Geofence.GEOFENCE_TRANSITION_EXIT, now)
        assertEquals(setOf("arrive_work", "leave_work"), RoutineLog.days(c).single().entries.keys)
        assertTrue(p.rules().isEmpty())
        RoutineLog.enable(c, false)
        p.deliver("routine-work-1", Geofence.GEOFENCE_TRANSITION_DWELL, now)
        assertTrue(RoutineLog.days(c).isEmpty())
    }

    @Test fun aCheckInHasAtMostOneOutcomeEvenAcrossDuplicatePushes() {
        val now = System.currentTimeMillis()
        RoutineFeedback.offered(c, 1, now)
        RoutineLog.enable(c, true)
        assertFalse(RoutineFeedback.pending(c, 1))
        RoutineFeedback.offered(c, 2, now)
        RoutineFeedback.respond(c, 1, "suggestion_dismissed")
        assertTrue(RoutineFeedback.pending(c, 2))
        RoutineFeedback.respond(c, 2, "suggestion_appreciated")
        RoutineFeedback.offered(c, 2, now)
        RoutineFeedback.respond(c, 2, "suggestion_replied")
        assertEquals(setOf("suggestion_appreciated"), RoutineLog.days(c).single().entries.keys)
        RoutineFeedback.offered(c, 3, now)
        RoutineLog.erase(c)
        assertFalse(RoutineFeedback.pending(c, 3))
    }

    @Test fun anUnansweredCheckIsCountedOnceAtItsOriginalTime() {
        RoutineLog.enable(c, true)
        RoutineFeedback.offered(c, 1, System.currentTimeMillis())
        c.getSharedPreferences("routine-log", 0).edit().putLong("offered", System.currentTimeMillis()-7_300_000L).apply()
        repeat(2) { RoutineLog.summary(c) }
        assertEquals(setOf("suggestion_unanswered"), RoutineLog.days(c).single().entries.keys)
        assertFalse(RoutineFeedback.pending(c, 1))
    }

    @Test fun changingTheOwnerClearsTheLogAndConsent() {
        val agents = AgentStore(c)
        val link = AgentLink("phone", BuildConfig.DEFAULT_GATEWAY_URL, "one")
        agents.upsert(link)
        RoutineLog.enable(c, true)
        RoutineLog.record(c, "commitment_done")
        agents.upsert(AgentLink("other", "https://example.test", "second"))
        assertTrue(RoutineLog.days(c).isNotEmpty())
        agents.upsert(link.copy(token = "replacement"))
        assertFalse(RoutineLog.enabled(c))
        assertTrue(c.getSharedPreferences("routine-log", 0).all.isEmpty())
    }
}
