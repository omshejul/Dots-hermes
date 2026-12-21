package app.dotshermes.device

import android.app.Application
import android.app.AppOpsManager
import android.app.usage.UsageEvents.Event
import android.graphics.Bitmap
import android.util.Base64
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.AgentStore
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeviceAccessTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val access get() = DeviceAccess(app, "demo")

    @Test fun historyTracksOnlyChangesAndRespectsRevokedPlaceAccess() {
        val initial = setOf("location", "notifications")
        assertEquals("", PhoneHistory.changes(initial, initial))
        assertEquals("+alarms,-location", PhoneHistory.changes(initial, setOf("alarms", "notifications")))
        val place = "Private studio"
        assertEquals(place, PhoneHistory.displayItem("place_save", place, true))
        for (code in listOf("place_add","place_save","place_remove","monitor_removed","place_edit","place_cancel")) {
            val filtered = PhoneHistory.displayItem(code, place, false)
            assertFalse(filtered.contains(place))
            assertEquals(filtered, PhoneHistory.displayItem(code, filtered, true))
        }
    }

    @Test fun setupRespectsPreviousChoicesAndStartsOverOnlyForANewPairing() {
        assertTrue(access.needsSetup())
        access.set("status", false)
        assertFalse(access.needsSetup())
        access.finishSetup(DeviceAccess.options)
        assertFalse(DeviceAccess.options.any(access::enabled))
        access.clear()
        assertTrue(access.needsSetup())
        access.finishSetup(setOf("places", "background"))
        assertTrue(access.enabled("places"))
        assertFalse(access.enabled("background"))
        assertFalse(access.needsSetup())
        assertTrue(DeviceAccess(app, "other").needsSetup())
    }

    @Test fun deniedByDefaultAndSeparateFromExistingLocationGrants() = runBlocking {
        val result = access.snapshot(app, DeviceAccess.sections, { true }, { true })
        for (name in DeviceAccess.sections)
            assertEquals("sharing_off", result.getJSONObject(name).getString("error"))
        assertNull(ScreenRequest.pending.value)
        assertFalse(result.has("screenshot_jpeg"))
        access.set("location", true)
        access.set("usage", true)
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(), app.packageName, AppOpsManager.MODE_IGNORED)
        val partial = access.snapshot(app, setOf("location", "usage"), { true }, { true })
        assertEquals("android_permission_required", partial.getJSONObject("location").getString("error"))
        assertEquals("android_usage_access_required", partial.getJSONObject("usage").getString("error"))
        assertFalse(partial.has("status"))
    }

    @Test fun locationGrantDoesNotImplyPermissionToShareAndPlacesOmitCoordinates() = runBlocking {
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION)
        access.set("places", true)
        val result = access.snapshot(app, setOf("location", "places"), { true }, { true })
        assertEquals("sharing_off", result.getJSONObject("location").getString("error"))
        assertEquals(setOf("places", "reminders"), result.getJSONObject("places").keys().asSequence().toSet())
    }

    @Test fun statusAndBackgroundAreIndependentlyControlled() = runBlocking {
        access.set("status", true)
        access.observedUnlock()
        val front = access.snapshot(app, setOf("status"), { true }, { true }).getJSONObject("status")
        for (field in listOf("menaka_version", "network", "battery", "do_not_disturb", "last_observed_unlock",
                "local_time", "locked", "interactive", "reminder_alerts")) assertTrue(front.toString(), front.has(field))
        assertTrue(access.lastShared("status") > 0)
        assertEquals("open_menaka", access.blocked("status", false))
        access.set("background", true)
        access.set("location", true)
        access.set("screen", true)
        val back = access.snapshot(app, setOf("status", "location", "screen"), { false }, { true })
        assertFalse(back.getJSONObject("status").getBoolean("menaka_foreground"))
        for (key in listOf("location", "screen")) assertEquals("open_menaka", back.getJSONObject(key).getString("error"))
        assertFalse(DeviceAccess(app, "another").enabled("status"))
        access.set("status", false)
        assertFalse(access.enabled("background"))
    }

    @Test fun disconnectAndRePairResetGrants() {
        val store = AgentStore(app)
        val link = AgentLink("demo", BuildConfig.DEFAULT_GATEWAY_URL, "first")
        store.upsert(link)
        access.set("status", true)
        store.upsert(link.copy(token = "another"))
        assertFalse(access.enabled("status"))
        assertTrue(access.needsSetup())
        access.set("location", true)
        store.remove(link.id)
        assertFalse(access.enabled("location"))
    }

    @Test fun revocationOrChangedSessionDropsPendingImage() = runBlocking {
        access.set("screen", true)
        var connected = true
        fun start() = async(start = CoroutineStart.UNDISPATCHED) {
            access.snapshot(app, setOf("screen"), { true }, { connected })
        }
        val first = start()
        assertNotNull(ScreenRequest.pending.value)
        assertNull(ScreenRequest("other").ask())
        access.set("screen", false)
        assertFalse(first.await().has("screenshot_jpeg"))
        assertNull(ScreenRequest.pending.value)
        access.set("screen", true)
        val second = start()
        connected = false
        ScreenRequest.pending.value!!.answer.complete("image")
        assertEquals("session_changed", second.await().getString("error"))
        assertNull(ScreenRequest.pending.value)
        connected = true
        val third = start()
        val sample = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888)
        ScreenRequest.pending.value!!.answer.complete(screenshotJpeg(sample))
        val bytes = Base64.decode(third.await().getString("screenshot_jpeg"), Base64.NO_WRAP)
        assertTrue(bytes.size in 1..1_000_000)
        assertNull(ScreenRequest.pending.value)
    }

    @Test fun timeEstimatesStopAtLockAndExcludeYesterday() {
        val day = UsageDay(100_000, 180_000)
        day.event(Event.SCREEN_INTERACTIVE, null, 69_000)
        day.event(Event.ACTIVITY_RESUMED, "first", 70_000)
        day.event(Event.ACTIVITY_PAUSED, "first", 112_000)
        day.event(Event.SCREEN_NON_INTERACTIVE, null, 115_000)
        day.event(Event.SCREEN_INTERACTIVE, null, 155_000)
        day.event(Event.KEYGUARD_HIDDEN, null, 156_000)
        day.event(Event.ACTIVITY_RESUMED, "second", 160_000)
        day.event(Event.ACTIVITY_RESUMED, "second", 165_000)
        day.event(Event.ACTIVITY_PAUSED, "first", 167_000)
        val info = day.summary(true, true)
        assertEquals("second", info.getString("foreground_package"))
        assertEquals(40, info.getInt("screen_interactive_seconds"))
        assertEquals(32, info.getInt("app_foreground_seconds"))
        assertEquals(1, info.getInt("observed_unlocks"))
        assertEquals(20, info.getJSONArray("top_apps").getJSONObject(0).getInt("seconds"))
        assertEquals(1, info.getJSONArray("recent_apps").length())
    }
}
