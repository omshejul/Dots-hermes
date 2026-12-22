package app.dotshermes.push

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioManager
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.AgentStore
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.device.DeviceAccess
import app.dotshermes.device.MotionReading
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
// Seed the owner before the first alert, as on cold start. Isolate the process-wide
// active agent so unrelated notification tests cannot inherit this fixture.
@Config(sdk = [35], application = Application::class,
    instrumentedPackages = ["app.dotshermes.push.QuietRemindersTest"])
class QuietRemindersTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val manager get() = c.getSystemService(NotificationManager::class.java)
    private val audio get() = c.getSystemService(AudioManager::class.java)
    private val store by lazy { AgentStore(c) }
    private val link = AgentLink("quiet", BuildConfig.DEFAULT_GATEWAY_URL, "test")
    private val access get() = DeviceAccess(c, link.id)
    private val held get() = c.getSharedPreferences("held-reminders-quiet", 0)
    private val due get() = DueReminder("test", "Pack the tickets", link.id, checkin = "choices")

    @Before fun setup() {
        AppContainer.init(c)
        AppContainer.inForeground = false
        store.upsert(link)
        assertEquals(link, AgentStore(c).get(link.id))
        shadowOf(c).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.READ_PHONE_STATE)
        shadowOf(manager).setNotificationsEnabled(true)
        ShadowSettings.setCanDrawOverlays(true)
        access.set("call_state", true)
    }

    @After fun finish() {
        audio.mode = AudioManager.MODE_NORMAL
        store.remove(link.id)
    }

    @Test fun internetCallHoldsBothDeliveriesAndRestoresOneAlertPerOccurrence() {
        val first = due
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        DueReminders.deliver(c, first)
        DueReminders.deliver(c, first.copy(body = "duplicate"))
        DueReminders.deliver(c, due.copy(id="second", place="Station"))
        QuietReminders.recheck(c)
        assertEquals(2, held.all.size)
        assertTrue(manager.activeNotifications.isEmpty())
        assertNull(shadowOf(c).nextStartedActivity)
        audio.mode = AudioManager.MODE_NORMAL
        QuietReminderReceiver().onReceive(c, Intent("android.intent.action.PHONE_STATE"))
        QuietReminders.recheck(c)
        assertEquals(2, manager.activeNotifications.size)
        assertTrue(held.all.isEmpty())
        val delivered = manager.activeNotifications.single { it.tag == first.tag }
        assertEquals(first, shadowOf(delivered.notification.contentIntent).savedIntent.dueReminder())
        manager.cancelAll()
        DueReminders.deliver(c, first)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun separateLiveGrantAndNoCallerOrBackgroundLeak() = runBlocking {
        audio.mode = AudioManager.MODE_IN_CALL
        suspend fun check(front: Boolean) =
            access.snapshot(c, setOf("call_state"), { front }, { true }).getJSONObject("call_state")
        assertEquals("open_menaka", check(false).getString("error"))
        assertFalse(access.enabled("calls"))
        assertEquals(setOf("state"), check(true).keys().asSequence().toSet())
        access.set("background", true)
        assertEquals("busy", check(false).getString("state"))
        shadowOf(c).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        assertEquals("android_permission_required", check(true).getString("error"))
        DueReminders.deliver(c, due)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test fun sleepEstimateReleasesAndCannotResurrectWhenOwnerChanges() {
        access.set("sleep", true)
        shadowOf(c).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        val now = System.currentTimeMillis()
        val raw = c.getSharedPreferences("motion-sleep", 0)
        raw.edit().putLong("since", now - 60_000).putString("owner", link.id).apply()
        val reading = MotionReading(raw, "sleep")
        reading.classify(93, now - 100, now)
        DueReminders.deliver(c, due)
        assertTrue(manager.activeNotifications.isEmpty())
        reading.classify(10, now - 50, now)
        QuietReminders.recheck(c)
        assertEquals(1, manager.activeNotifications.size)
        manager.cancelAll()
        audio.mode = AudioManager.MODE_IN_CALL
        DueReminders.deliver(c, due.copy(id = "private"))
        assertTrue(held.contains("due:private"))
        store.upsert(link.copy(token="changed"))
        QuietReminders.recheck(c)
        assertTrue(manager.activeNotifications.isEmpty())
        assertTrue(held.all.isEmpty())
    }

    @Test fun staleSleepAndMissingConsentDoNotSuppressAlerts() {
        audio.mode = AudioManager.MODE_IN_CALL
        access.set("call_state", false)
        access.set("sleep", true)
        shadowOf(c).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        val now = System.currentTimeMillis()
        c.getSharedPreferences("motion-sleep", 0).edit().putLong("since", now - 3_600_000)
            .putString("owner",link.id).putString("state","asleep").putLong("at",now-1_260_000).apply()
        DueReminders.deliver(c, due)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test fun plannedNapHoldsOfflinePlaceAlertUntilEarlyWakeOrCancellation() {
        val now = System.currentTimeMillis()
        val wake = Ring("alarm-nap-" + (now/1000 + 600), link.id, "Get up", "", now + 600_000,
            wakeUp=true, sleepMs=900_000)
        Alarms.sync(c, link.id, listOf(wake))
        assertEquals(0L, Alarms.wakeDelay(c, link.id, now - 310_000))
        assertEquals(600_000L, Alarms.wakeDelay(c, link.id, now))
        DueReminders.deliver(c, due.copy(place="Station"))
        assertTrue(manager.activeNotifications.isEmpty())
        Alarms.sync(c, link.id, listOf(wake.copy(wakeReleased=true)))
        assertEquals(1, manager.activeNotifications.size)
        Alarms.sync(c, link.id, listOf(wake))
        DueReminders.deliver(c, due.copy(id="next"))
        assertTrue(held.contains("due:next"))
        Alarms.sync(c, link.id, emptyList())
        assertEquals(2, manager.activeNotifications.size)
        assertTrue(held.all.keys.none { it.startsWith("due:") })
    }

    @Test fun snoozedWakeHoldsUntilStopAndNextOccurrenceResets() {
        val now = System.currentTimeMillis()
        val wake = Ring("alarm-test-" + now/1000, link.id, "Wake", "", now, local=true, wakeUp=true)
        Alarms.deliver(c, wake)
        Alarms.action(c, wake.id, now, "snooze")
        val later = Ring.decode(c.getSharedPreferences("menaka_alarms", 0).getString("ring:"+wake.id,null)!!)
        assertTrue(later.wakeUp)
        assertTrue(Alarms.wakeDelay(c, link.id, now) > 0L)
        DueReminders.deliver(c, due)
        assertTrue(held.contains("due:test"))
        Alarms.action(c, wake.id, later.at, "stop")
        assertFalse(held.contains("due:test"))
        assertTrue(manager.activeNotifications.any { it.tag == due.tag })
        val next = wake.copy(period=1,local=false,wakeReleased=true).following(now)!!
        assertTrue(next.wakeUp)
        assertFalse(next.wakeReleased)
    }

    @Test fun onlyUnreadFollowUpsReturnAfterACall() {
        fun open() = ChatReceipts(c, link.id, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main))
        val inbox = open()
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        inbox.incoming(MAIN_CHAT, 4, "Private test", personal=true)
        inbox.readThrough(MAIN_CHAT, 4)
        audio.mode = AudioManager.MODE_NORMAL
        QuietReminders.recheck(c) { open() }
        assertTrue(manager.activeNotifications.isEmpty())
        audio.mode = AudioManager.MODE_IN_CALL
        inbox.incoming(MAIN_CHAT, 5, "Another check", personal=true)
        assertTrue(manager.activeNotifications.isEmpty())
        audio.mode = AudioManager.MODE_NORMAL
        QuietReminders.recheck(c) { open() }
        assertEquals(1, manager.activeNotifications.size)
    }
}
