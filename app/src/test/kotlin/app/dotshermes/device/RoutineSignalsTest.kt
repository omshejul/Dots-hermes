package app.dotshermes.device

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.BatteryManager
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.AgentStore
import app.dotshermes.places.Places
import app.dotshermes.push.BatteryCare
import app.dotshermes.push.PresenceService
import com.google.android.gms.location.Geofence
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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

    private fun battery(level: Int, plugged: Int = 0) = Intent(Intent.ACTION_BATTERY_CHANGED)
        .putExtra(BatteryManager.EXTRA_LEVEL, level).putExtra(BatteryManager.EXTRA_SCALE, 100)
        .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)

    @Suppress("DEPRECATION")
    @Test fun lowBatteryWakesOncePerCrossingIncludingAnAlreadyLowConnection() {
        RoutineLog.enable(c, true)
        PresenceService.enable(c, true)
        DeviceAccess(c, "phone").set("status", true)
        val signal = BatteryCare()
        val frames = mutableListOf<String>()
        fun update(change: Intent? = null) = signal.update(c, "phone", true, change, frames::add)
        update(battery(15))
        update(battery(-1))
        update(battery(12, BatteryManager.BATTERY_PLUGGED_USB))
        update(battery(12).apply { removeExtra(BatteryManager.EXTRA_PLUGGED) })
        assertTrue(frames.isEmpty())
        c.sendStickyBroadcast(battery(14))
        update()
        assertEquals(listOf("""{"type":"care_battery"}"""), frames)
        update()
        update(battery(13))
        update(battery(12, BatteryManager.BATTERY_PLUGGED_AC))
        update(battery(12))
        assertEquals(1, frames.size)
        update(battery(15))
        update(battery(14))
        assertEquals(2, frames.size)
        assertTrue(RoutineLog.days(c).isEmpty())
    }

    @Test fun lowBatteryRequiresPresencePersonalAndCurrentStatusConsent() {
        RoutineLog.enable(c, true)
        val access = DeviceAccess(c, "phone")
        val prefs = c.getSharedPreferences("reminders", 0)
        val signal = BatteryCare()
        var sent = 0
        fun update(foreground: Boolean = false) = signal.update(c, "phone", foreground, battery(12)) {
            sent++
            true
        }
        access.finishSetup(setOf("status", "background"))
        update()
        PresenceService.enable(c, true)
        prefs.edit().putBoolean("personal", false).apply()
        update()
        prefs.edit().putBoolean("personal", true).apply()
        access.set("background", false)
        update()
        access.set("status", false)
        update(foreground = true)
        access.set("status", true)
        access.set("background", true)
        val manager = shadowOf(c.getSystemService(BatteryManager::class.java))
        manager.setIsCharging(true)
        update()
        assertEquals(0, sent)
        manager.setIsCharging(false)
        update()
        assertEquals(1, sent)
    }

    @Suppress("DEPRECATION")
    @Test fun routineBatteryDistinguishesPausedChargingFromUnplugged() = runBlocking {
        RoutineLog.enable(c, true)
        val access = DeviceAccess(c, "phone")
        access.set("status", true)
        shadowOf(c.getSystemService(BatteryManager::class.java)).setIsCharging(false)
        suspend fun now(intent: Intent): JSONObject? {
            c.sendStickyBroadcast(intent)
            return access.snapshot(c, setOf("routines"), { true }, { true }, JSONObject().put("focus", "battery"))
                .getJSONObject("routines").optJSONObject("battery_now")
        }
        val paused = requireNotNull(now(battery(12, BatteryManager.BATTERY_PLUGGED_WIRELESS)))
        assertEquals(setOf("percent", "charging", "unplugged"), paused.keys().asSequence().toSet())
        assertEquals(false, paused.get("charging"))
        assertEquals(false, paused.get("unplugged"))
        assertEquals(true, now(battery(12))?.get("unplugged"))
        assertNull(now(battery(12, 99)))
        assertNull(now(battery(12).apply { removeExtra(BatteryManager.EXTRA_PLUGGED) }))
        assertNull(now(battery(101)))
    }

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
