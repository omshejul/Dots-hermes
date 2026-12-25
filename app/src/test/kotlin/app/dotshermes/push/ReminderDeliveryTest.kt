package app.dotshermes.push

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.os.PowerManager
import androidx.work.workDataOf
import app.dotshermes.AppContainer
import app.dotshermes.data.AgentStore
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReminderDeliveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val due = DueReminder("a".repeat(32), "Call the office\nThey close soon.", AgentStore.PRIMARY_ID,
        checkin = """{"question":"Can you call now?", "options":["I’ll do it","Already called"]}""")

    @Before fun setup() {
        AppContainer.init(app)
        AppContainer.inForeground = false
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
    }

    @Test fun voiceCallIsPrivateAndExpiresWithoutOpeningTheMicrophone() {
        val item = due.copy(checkin = "voice_call", at = System.currentTimeMillis())
        assertTrue(item.intent(app).dueReminder().voiceCall)
        assertFalse(item.copy(group = true).voiceCall)
        assertEquals(0L, item.copy(at = item.at - 36_000).ringRemaining())
        assertTrue(item.ringRemaining() in 1L..35_000L)
        Notifications.reminder(app, item)
        val call = manager.activeNotifications.single { it.tag == item.tag }.notification
        assertEquals(Notification.CATEGORY_CALL, call.category)
        assertEquals(Notification.VISIBILITY_PRIVATE, call.visibility)
        assertFalse(call.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("office"))
    }

    @Test fun permittedUnlockedDeliveryOpensOnceAndCarriesContext() {
        ShadowSettings.setCanDrawOverlays(true)
        DueReminders.deliver(app, due)
        assertEquals(due, shadowOf(app).nextStartedActivity.dueReminder())
        assertEquals(due, shadowOf(manager.activeNotifications.single().notification.contentIntent).savedIntent.dueReminder())
        due.act(app, "close")
        DueReminders.deliver(app, due.copy(body = "Retry"))
        assertNull(shadowOf(app).nextStartedActivity)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun deniedOrLockedKeepsAPrivateNotificationWithoutTaskMutations() {
        ShadowSettings.setCanDrawOverlays(false)
        DueReminders.deliver(app, due)
        ShadowSettings.setCanDrawOverlays(true)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        DueReminders.deliver(app, due.copy(id = "other", place = "Arriving at work"))
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(2, manager.activeNotifications.size)
        manager.activeNotifications.forEach {
            assertEquals(Notification.VISIBILITY_PRIVATE, it.notification.visibility)
            assertNull(it.notification.fullScreenIntent)
            assertTrue(it.notification.actions.isNullOrEmpty())
        }
    }

    @Test fun snoozeRetainsItsDeadlineAndTextOnRetry() {
        val data = workDataOf("action" to "snooze", "until" to 500000L, "label" to "Remind me in 5 minutes.")
        val frame = data.reminderFrame(due.id)
        assertEquals("reminder_action", frame.getString("type"))
        assertEquals(due.id, frame.getString("batch"))
        assertEquals(500000L, frame.getLong("until"))
        assertEquals("Remind me in 5 minutes.", frame.getString("label"))
        assertEquals(frame.toString(), data.reminderFrame(due.id).toString())
    }

    @Test fun replyQuotesEveryLineAndIncludesTheQuestionOnlyOnce() {
        val instructions = "A".repeat(300) + " Wait until noon."
        val full = due.copy(body = "Call the office\n\n$instructions")
        val expected = "> Call the office\n> \n> $instructions\n> Can you call now?\n\nNot yet"
        assertEquals(expected, full.quotedReply("Not yet"))
        assertEquals(expected, full.copy(body = full.body + "\nCan you call now?").quotedReply("Not yet"))
    }
}
