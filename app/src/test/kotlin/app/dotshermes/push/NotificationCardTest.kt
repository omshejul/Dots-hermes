package app.dotshermes.push

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import app.dotshermes.AppContainer
import app.dotshermes.data.AgentStore
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.update.UpdateNotifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NotificationCardTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val agent = AgentStore.PRIMARY_ID
    private val current get() = manager.activeNotifications.single().notification
    private val card = "~~~html-preview\n<!doctype html><title>Inbox</title><p>" + "x".repeat(3800) + "</p>\n~~~"
    private val image get() = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888)
    private fun attach(seq: Long) = Notifications.showCardPicture(app, agent, MAIN_CHAT, seq, image)
    private fun lines() = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(current)!!
        .messages.map { it.text.toString() }

    @Before fun setup() {
        AppContainer.init(app)
        AppContainer.inForeground = false
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
    }

    @Test fun alertsUseTheSendingAgentsCustomShadeAndUpdatesUseTheAppShade() {
        val local = DotPalettes.fromId("#1356EB")
        val other = DotPalettes.fromId("#58C1A6")
        AppContainer.agents.appearance(agent).setPalette(local)
        AppContainer.agents.appearance("other").setPalette(other)
        Notifications.showAgentMessage(app, "other", "message", card, seq = 11)
        assertEquals(other.base.toArgb(), current.color)
        assertTrue(Notifications.showCardPicture(app, "other", MAIN_CHAT, 11, image))
        assertEquals(other.base.toArgb(), current.color)
        Notifications.showOwnReply(app, "other", "Okay", true)
        assertEquals(other.base.toArgb(), current.color)
        manager.cancelAll()
        Notifications.showApproval(app, "other", "req", "Test")
        assertEquals(other.base.toArgb(), current.color)
        assertEquals(other.base.toArgb(), Alarms.notification(app, Ring("alarm", "other", "Wake", "", 123L)).color)
        manager.cancelAll()
        UpdateNotifications.createChannel(app)
        UpdateNotifications.showUpdated(app, "test")
        assertEquals(local.base.toArgb(), current.color)
        AppContainer.agents.appearance(agent).setPalette(DotPalettes.fromId("#FFFFFF"))
        UpdateNotifications.showUpdated(app, "test")
        assertEquals(android.graphics.Color.WHITE, current.color)
    }

    @Test fun oneAlertWithReadableCaptionThenPictureKeepsReplyAndOpenTargets() {
        val html = Notifications.showAgentMessage(app, agent, "message", card, count = 1, seq = 2)
        assertTrue(html!!.endsWith("</p>"))
        assertEquals(listOf("Inbox"), lines())
        val open = current.contentIntent
        val reply = current.actions.single().actionIntent
        assertTrue(Notifications.awaitingCard(app, agent, MAIN_CHAT, 2))
        assertTrue(attach(2))
        assertFalse(attach(2))
        assertNotNull(current.extras.get(Notification.EXTRA_PICTURE))
        assertEquals("Inbox", current.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PRIVATE, current.visibility)
        assertTrue(current.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(open, current.contentIntent)
        assertEquals(reply, current.actions.single().actionIntent)
        assertEquals("reply_text", current.actions.single().remoteInputs.single().resultKey)
        assertEquals(1, current.number)
        Notifications.showOwnReply(app, agent, "Okay", true)
        assertEquals(listOf("Inbox", "Okay"), lines())
        assertFalse(attach(2))
    }

    @Test fun deletionAndPartialReadPreserveOnlyRemainingMessages() {
        // Provide the bitmap explicitly, without running a Chromium process.
        val inbox = ChatReceipts(app, agent, CoroutineScope(Dispatchers.Main).apply { cancel() })
        inbox.incoming(MAIN_CHAT, 7, "Before")
        inbox.incoming(MAIN_CHAT, 8, "Middle")
        inbox.incoming(MAIN_CHAT, 9, card)
        inbox.incoming(MAIN_CHAT, 9, "duplicate")
        assertTrue(attach(9))
        assertEquals(3, current.number)
        inbox.readThrough(MAIN_CHAT, 7)
        assertNotNull(current.extras.get(Notification.EXTRA_PICTURE))
        assertEquals(2, current.number)
        inbox.deleteForMe(MAIN_CHAT, 9)
        assertNull(current.extras.get(Notification.EXTRA_PICTURE))
        assertEquals(listOf("Middle"), lines())
        assertFalse(attach(9))
        inbox.readThrough(MAIN_CHAT, 9)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun latePictureNeverReplacesNewerConversationOrRevivesDismissedNotification() {
        val inbox = ChatReceipts(app, agent, CoroutineScope(Dispatchers.Main).apply { cancel() })
        inbox.incoming(MAIN_CHAT, 30, card)
        inbox.incoming(MAIN_CHAT, 31, "Next")
        assertFalse(attach(30))
        assertEquals(listOf("Inbox", "Next"), lines())
        inbox.incoming(MAIN_CHAT, 32, card)
        manager.cancelAll()
        assertFalse(attach(32))
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun legacyTruncationShowsOnlyCleanText() {
        Notifications.showAgentMessage(app, agent, "message", "html-preview\n<!doctype html>\n<title>Inbox</title><style>...")
        assertEquals(listOf("Inbox"), lines())
    }
}
