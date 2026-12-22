package app.dotshermes.places

import android.app.Application
import app.dotshermes.AppContainer
import app.dotshermes.push.ChatSound
import app.dotshermes.push.dueReminder
import app.dotshermes.ui.theme.DotPalettes
import android.app.NotificationManager
import com.google.android.gms.location.Geofence
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class CommandsTest {
    @Test fun save() {
        assertEquals(PlaceCommand("home"), parsePlaceCommand("This location is my home."))
        assertEquals(PlaceCommand("work"), parsePlaceCommand("This is my office"))
        assertEquals(PlaceCommand("work"), parsePlaceCommand("Set my workplace to my current location"))
        assertEquals(PlaceCommand("yoga studio"), parsePlaceCommand("Please save here as Yoga Studio"))
    }
    @Test fun leaving() {
        assertEquals(PlaceCommand("here", true, "get milk"), parsePlaceCommand("Remind me to get milk when I leave this location"))
        assertEquals(PlaceCommand("here", true, ""), parsePlaceCommand("Remind me when I leave here"))
        assertEquals(PlaceCommand("home", true, "take keys", true), parsePlaceCommand("Every time I leave home, remind me to take keys"))
    }
    @Test fun arriving() {
        assertEquals(PlaceCommand("work", false, "clock in"), parsePlaceCommand("When I get back to work, remind me to clock in."))
        assertEquals(PlaceCommand("home", false, "call Mum"), parsePlaceCommand("Remind me when I get home to call Mum"))
        assertEquals(PlaceCommand("home", false, "call Mum"), parsePlaceCommand("Remind me to call Mum when I get back home"))
    }
    @Test fun normalChat() {
        for (text in listOf("This is my idea", "I'm at work", "Remind me to leave at 6", "Remind me when I get a chance", "This is great", "How do I save here as home?", "Remind me to drink water at work tomorrow")) {
            assertNull(text, parsePlaceCommand(text))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlacesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val p = Point(18.1, 73.2)

    @Before fun setup() {
        AppContainer.init(app)
    }

    @Test fun approximatePermissionAllowsViewingButNotPrecisePinning() {
        val coarse = android.Manifest.permission.ACCESS_COARSE_LOCATION
        val fine = android.Manifest.permission.ACCESS_FINE_LOCATION
        shadowOf(app).denyPermissions(coarse, fine)
        assertFalse(app.canLocate())
        shadowOf(app).grantPermissions(coarse)
        assertTrue(app.canLocate())
        assertFalse(app.fineLocation())
        shadowOf(app).grantPermissions(fine)
        assertTrue(app.fineLocation())
    }

    @Test fun locationPinRejectsStaleOrUnreliableFixes() {
        val now = 60_000_000_000L
        val fix = android.location.Location("fused").apply {
            latitude = p.lat
            longitude = p.lng
            elapsedRealtimeNanos = now
        }
        assertNull(fix.usablePin(now))
        fix.accuracy = 101f
        assertNull(fix.usablePin(now))
        fix.accuracy = 8f
        assertEquals(p, fix.usablePin(now))
        assertNull(fix.usablePin(now + 31_000_000_000L))
        assertNull(fix.usablePin(now - 1))
        fix.latitude = Double.NaN
        assertNull(fix.usablePin(now))
    }

    @Test fun radiusAndPrivacy() {
        val places = seed(false)
        val rule = places.rules().single()
        assertEquals(100f, rule.radius)
        val old = org.json.JSONObject(rule.encode()).apply { remove("radius"); remove("after") }
        assertEquals(150f, Rule.decode("old", old.toString()).radius)
        val info = places.summary().getJSONArray("reminders").getJSONObject(0)
        assertEquals(100, info.getInt("radius_m"))
        assertFalse(info.has("lat") || info.has("lng") || info.has("point"))
    }
    @Test fun timeGateChecksArrivalBeforeDwell() {
        shadowOf(manager).setNotificationsEnabled(true)
        val rule = Rule("arrival", PlaceCommand("home", false, "Call", after = "19:00"), p)
        app.getSharedPreferences("local_places", 0).edit().putString("rule:arrival", rule.encode()).commit()
        val t = java.time.LocalDate.now().atTime(19, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val places = Places(app)
        places.deliver("arrival", Geofence.GEOFENCE_TRANSITION_ENTER, t - 60000)
        places.deliver("arrival", Geofence.GEOFENCE_TRANSITION_DWELL, t + 60000)
        assertTrue(manager.activeNotifications.isEmpty())
        places.deliver("arrival", Geofence.GEOFENCE_TRANSITION_ENTER, t + 3600000)
        places.deliver("arrival", Geofence.GEOFENCE_TRANSITION_DWELL, t + 3720000)
        assertEquals(1, manager.activeNotifications.size)
    }
    @Test fun saveAndForget() {
        assertTrue(Places(app).save("home", p))
        assertEquals(p, Places(app).point("home"))
        Places(app).forget("home")
        assertNull(Places(app).point("home"))
    }

    private fun seed(repeat: Boolean): Places {
        shadowOf(manager).setNotificationsEnabled(true)
        val rule = Rule("test", PlaceCommand("home", false, "Call Mum", repeat), p)
        app.getSharedPreferences("local_places", 0).edit().putString("rule:test", rule.encode()).commit()
        return Places(app).also { assertEquals(rule, it.rules().single()) }
    }

    @Test fun mutedChatDoesNotMuteUrgentArrival() {
        val places = seed(false)
        val chat = ChatSound.channel(app)
        manager.createNotificationChannel(android.app.NotificationChannel(chat, "Chat", NotificationManager.IMPORTANCE_NONE))
        places.deliver("test", Geofence.GEOFENCE_TRANSITION_DWELL, 123)
        assertTrue(manager.activeNotifications.isEmpty())
        val rule = places.rules().single()
        val urgent = rule.copy(command = rule.command.copy(urgent = true))
        app.getSharedPreferences("local_places", 0).edit().putString("rule:test", urgent.encode()).commit()
        val now = System.currentTimeMillis()
        places.deliver("test", Geofence.GEOFENCE_TRANSITION_DWELL, now)
        assertTrue(app.getSharedPreferences("menaka_alarms", 0).contains("ring:test-$now"))
    }

    @Test fun arrivalOnlyOnce() {
        AppContainer.agents.theme.setPalette(DotPalettes.fromId("#275FD3"))
        val places = seed(false)
        places.deliver("test", Geofence.GEOFENCE_TRANSITION_EXIT, 123)
        assertEquals(0, manager.activeNotifications.size)
        places.deliver("test", Geofence.GEOFENCE_TRANSITION_DWELL, 124)
        assertEquals(1, manager.activeNotifications.size)
        assertEquals(0xFF275FD3.toInt(), manager.activeNotifications.single().notification.color)
        assertTrue(places.rules().isEmpty())
        manager.cancelAll()
        places.deliver("test", Geofence.GEOFENCE_TRANSITION_DWELL, 125)
        assertEquals(0, manager.activeNotifications.size)
    }
    @Test fun nextArrivalWaitsForAFreshEntryAndKeepsTheCheckinThroughRestart() {
        shadowOf(manager).setNotificationsEnabled(true)
        val prompt = """{"question":"Ready?","options":["Yes","Later"]}"""
        val command = PlaceCommand("home", task = "Collect parcel", description = "At the desk", checkin = prompt)
        val rule = Rule("arrival", command, p, registered = 200L)
        val prefs = app.getSharedPreferences("local_places", 0)
        prefs.edit().putString("rule:arrival", rule.encode()).commit()
        val places = Places(app)
        places.deliver("arrival", Geofence.GEOFENCE_TRANSITION_DWELL, 201)
        places.deliver("arrival", Geofence.GEOFENCE_TRANSITION_ENTER, 202, crossing = 150)
        places.deliver("arrival", Geofence.GEOFENCE_TRANSITION_DWELL, 120_202)
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(rule, places.rules().single())
        places.deliver("arrival", Geofence.GEOFENCE_TRANSITION_ENTER, 130_000)
        Places(app).deliver("arrival", Geofence.GEOFENCE_TRANSITION_DWELL, 250_000)
        val notification = manager.activeNotifications.single().notification
        val reminder = shadowOf(notification.contentIntent).savedIntent.dueReminder()
        assertEquals("Collect parcel\nAt the desk\nReady?", reminder.body)
        assertEquals(prompt, reminder.checkin)
        assertEquals("Arriving at Home", reminder.place)
        assertEquals(ChatSound.channel(app), notification.channelId)
        assertTrue(places.rules().isEmpty())
        assertFalse(prefs.contains("entered:arrival"))
    }

    @Test fun failedArrivalDoesNotReplaceTheSourceOrAMessageMonitor() {
        shadowOf(app).denyPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION)
        val command = PlaceCommand("home", task = "Collect parcel")
        val source = Rule("original", command.copy(leave = true, repeat = true), p)
        val monitor = Rule("message", command, p, monitor = "demo", registered = System.currentTimeMillis())
        app.getSharedPreferences("local_places", 0).edit().putString("rule:original", source.encode())
            .putString("rule:message", monitor.encode()).commit()
        val places = Places(app)
        var result: Boolean? = null
        places.add(command, p, nextArrival = true) { result = it }
        assertEquals(false, result)
        assertEquals(setOf(source, monitor), places.rules().toSet())
    }
    @Test fun temporaryExitDoesNotSaveAPlaceOrFireOnArrival() {
        shadowOf(manager).setNotificationsEnabled(true)
        val rule = Rule("tmp", PlaceCommand("here", true, "Pick up keys"), p)
        app.getSharedPreferences("local_places", 0).edit().putString("rule:tmp", rule.encode()).commit()
        Places(app).deliver("tmp", Geofence.GEOFENCE_TRANSITION_DWELL, 100)
        assertTrue(manager.activeNotifications.isEmpty())
        Places(app).deliver("tmp", Geofence.GEOFENCE_TRANSITION_EXIT, 200)
        assertEquals("Pick up keys", manager.activeNotifications.single().notification.extras.getString("android.text"))
        assertTrue(Places(app).names().isEmpty())
        assertTrue(Places(app).rules().isEmpty())
    }
    @Test fun restoreAfterRestartPreservesRulesWhenPermissionMissing() {
        val original = seed(false).rules()
        val restarted = Places(app)
        var result: Boolean? = null
        restarted.register(restarted.rules()) { result = it }
        assertEquals(false, result)
        assertEquals(original, restarted.rules())
    }
    @Test fun recurringAlertsDeduplicate() {
        val places = seed(true)
        places.deliver("test", Geofence.GEOFENCE_TRANSITION_DWELL, 123)
        manager.cancelAll()
        places.deliver("test", Geofence.GEOFENCE_TRANSITION_DWELL, 133)
        assertEquals(0, manager.activeNotifications.size)
        places.deliver("test", Geofence.GEOFENCE_TRANSITION_DWELL, 400000)
        assertEquals(1, manager.activeNotifications.size)
        assertEquals(1, places.rules().size)
    }
    @Test fun missingAccessCannotArm() {
        var result: Boolean? = null
        Places(app).add(PlaceCommand("here", true, "Leave"), p) { result = it }
        assertEquals(false, result)
        assertTrue(Places(app).rules().isEmpty())
    }
}
