package app.dotshermes.device

import android.Manifest
import android.app.Application
import android.app.AppOpsManager
import android.app.usage.UsageEvents.Event
import android.graphics.Bitmap
import android.provider.CallLog.Calls
import android.util.Base64
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.AgentStore
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.fakes.RoboCursor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeviceAccessTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val access get() = DeviceAccess(app, "demo")

    @Test fun routineSummaryRequiresItsOwnConsentAndCurrentSession() = runBlocking {
        suspend fun read(focus: String, live: () -> Boolean = { true }) =
            access.snapshot(app, setOf("routines"), { false }, live, JSONObject().put("focus", focus))
        access.finishSetup(DeviceAccess.options)
        assertEquals("sharing_off", read("all").getString("error"))
        RoutineLog.enable(app, true)
        try {
            RoutineLog.record(app, "leave_home")
            RoutineLog.record(app, "low_battery")
            val summary = read("places").getJSONObject("routines")
            assertEquals(setOf("places"), summary.getJSONObject("today").keys().asSequence().toSet())
            assertFalse(summary.has("battery_now"))
            assertFalse(access.snapshot(app, setOf("status"), { true }, { true }).has("routines"))
            assertEquals("invalid_sections", read("raw").getString("error"))
            assertEquals("invalid_sections", access.snapshot(app, setOf("routines", "status"),
                { true }, { true }).getString("error"))
            access.set("status", false)
            assertFalse(read("all").getJSONObject("routines").has("battery_now"))
            var checks = 0
            assertEquals("session_changed", read("all") { ++checks == 1 }.getString("error"))
        } finally {
            RoutineLog.enable(app, false)
        }
        assertEquals("sharing_off", read("all").getString("error"))
    }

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
        assertEquals(setOf("calls"), access.setupOptions())
        access.finishSetup(emptySet())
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

    @Test fun callChecksRequireSeparateAndroidAndBackgroundGrants() = runBlocking {
        val args = JSONObject().put("call_number", "+12025550101").put("call_since_ms", System.currentTimeMillis()-1000)
        val cursor = RoboCursor()
        shadowOf(app.contentResolver).setCursor(Calls.CONTENT_URI, cursor)
        suspend fun checkCall(front: Boolean = true) =
            access.snapshot(app, setOf("calls"), { front }, { true }, args).getJSONObject("calls")
        access.set("calls", true)
        val denied = checkCall()
        assertEquals("unknown", denied.getString("status"))
        assertEquals("android_permission_required", denied.getString("error"))
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG)
        assertEquals("open_menaka", checkCall(false).getString("error"))
        access.set("calls", false)
        assertEquals("sharing_off", checkCall().getString("error"))
        assertNull(cursor.uri)
        assertEquals(0L, access.lastShared("calls"))
        access.set("calls", true)
        access.set("background", true)
        assertEquals("no_match", checkCall(false).getString("status"))
        assertTrue(access.lastShared("calls") > 0)
        access.set("calls", false)
        assertFalse(access.enabled("background"))
    }

    @Test fun callChecksOnlyReadBoundedOutgoingRowsAndReturnStatus() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG)
        val since = System.currentTimeMillis() - 120_000
        val number = "+12025550101"
        val args = JSONObject().put("call_number", number).put("call_since_ms", since)
        fun query(expected: String, vararg rows: Array<Any>) {
            val cursor = RoboCursor().apply { setResults(rows) }
            shadowOf(app.contentResolver).setCursor(Calls.CONTENT_URI, cursor)
            val result = app.callSnapshot(args)
            assertEquals(setOf("status"), result.keys().asSequence().toSet())
            assertEquals(expected, result.getString("status"))
            assertEquals(listOf(Calls.NUMBER, Calls.DURATION, Calls.COUNTRY_ISO), cursor.projection.toList())
            assertEquals("${Calls.TYPE} = ? AND ${Calls.DATE} BETWEEN ? AND ?", cursor.selection)
            assertEquals(Calls.OUTGOING_TYPE.toString(), cursor.selectionArgs[0])
            assertEquals(since.toString(), cursor.selectionArgs[1])
            assertTrue(cursor.selectionArgs[2].toLong() in since..System.currentTimeMillis())
            assertTrue(cursor.closeWasCalled)
        }
        query("no_match", arrayOf("+442025550101", 20L, "GB"), arrayOf("5550101", 5L, "US"))
        query("attempted", arrayOf("(202) 555-0101", 0L, "us"))
        query("positive_duration", arrayOf(number, 0L, "US"), arrayOf("+1 202-555-0101", 3L, "US"))
        assertNull(loggedNumber("2025550101", ""))
        assertNull(loggedNumber("+12025550101,23", "US"))
    }

    @Test fun invalidTargetsAndStaleOrFutureTimesNeverQueryCalls() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG)
        val cursor = RoboCursor()
        shadowOf(app.contentResolver).setCursor(Calls.CONTENT_URI, cursor)
        val now = System.currentTimeMillis()
        val valid = "+12025550101"
        for ((number, since) in listOf("5550101" to now, "A name" to now, "+1*" to now,
                valid to now-86_500_000, valid to now+60_000)) {
            val args = JSONObject().put("call_number", number).put("call_since_ms", since)
            assertEquals("invalid_call_check", app.callSnapshot(args).getString("error"))
        }
        assertNull(cursor.uri)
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
