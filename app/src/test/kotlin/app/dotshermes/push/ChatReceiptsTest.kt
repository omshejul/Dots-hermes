package app.dotshermes.push

import android.app.Application
import android.app.NotificationManager
import app.dotshermes.AppContainer
import app.dotshermes.data.AgentStore
import app.dotshermes.data.model.MAIN_CHAT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
class ChatReceiptsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private fun open() = ChatReceipts(app, AgentStore.PRIMARY_ID, CoroutineScope(Dispatchers.Main))

    @Test fun manualRangeSurvivesRestartWithoutReplayingAlertsOrRewindingReadState() {
        val inbox = open()
        inbox.readThrough(MAIN_CHAT, 41)
        inbox.deleteForMe(MAIN_CHAT, 39)
        inbox.markUnread(MAIN_CHAT, setOf(37, 39, 40, 41))
        val restored = open()
        assertEquals(setOf(37L, 40L, 41L), restored.unread.value[MAIN_CHAT])
        assertEquals(mapOf(MAIN_CHAT to 3), restored.counts.value)
        restored.readThrough(MAIN_CHAT, 37)
        restored.deleteForMe(MAIN_CHAT, 40)
        restored.incoming(MAIN_CHAT, 41, "duplicate")
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(setOf(41L), open().unread.value[MAIN_CHAT])
        restored.incoming(MAIN_CHAT, 45, "New reply")
        assertEquals(1, manager.activeNotifications.single().notification.number)
        assertEquals(2, restored.counts.value[MAIN_CHAT])
        restored.readThrough(MAIN_CHAT, 45)
        assertTrue(open().unread.value.isEmpty())
        restored.forget()
        restored.markUnread(MAIN_CHAT, setOf(37))
        assertTrue(open().unread.value.isEmpty())
    }

    @Test fun deletionSurvivesReplayAndStaysInOneChat() {
        open().deleteForMe(MAIN_CHAT, 41)
        val reopened = open()
        assertEquals(setOf("$MAIN_CHAT:41"), reopened.hidden.value)
        reopened.incoming(MAIN_CHAT, 41, "late push")
        assertTrue(reopened.counts.value.isEmpty())
        assertTrue(ChatReceipts(app, "other", CoroutineScope(Dispatchers.Main)).hidden.value.isEmpty())
    }
    @Before fun setup() {
        AppContainer.init(app)
        AppContainer.inForeground = false
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
    }

    @Test fun duplicatePushRestartAndDelayedDelivery() {
        val inbox = open()
        inbox.incoming(MAIN_CHAT, 8, "First")
        inbox.incoming(MAIN_CHAT, 8, "FCM duplicate")
        inbox.incoming(MAIN_CHAT, 10, "Second")
        assertEquals(2, manager.activeNotifications.single().notification.number)
        assertTrue(manager.getNotificationChannel(ChatSound.channel(app)).canShowBadge())
        val restored = open()
        assertEquals(2, restored.counts.value[MAIN_CHAT])
        restored.readThrough(MAIN_CHAT, 8)
        assertEquals(1, manager.activeNotifications.single().notification.number)
        restored.readThrough(MAIN_CHAT, 10)
        open().incoming(MAIN_CHAT, 10, "Late push")
        assertTrue(manager.activeNotifications.isEmpty())
        assertTrue(open().counts.value.isEmpty())
    }

    @Test fun readingOneChatLeavesOthersAlone() {
        val inbox = open()
        inbox.incoming("other", 9, "Other")
        inbox.incoming(MAIN_CHAT, 10, "Main")
        assertEquals(2, manager.activeNotifications.size)
        inbox.readThrough(MAIN_CHAT, 10)
        assertEquals(mapOf("other" to 1), inbox.counts.value)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test fun noFloodOnInstallAndReconnectRecoversGap() {
        assertEquals(40L, open().checkpoint(40))
        assertEquals(40L, open().checkpoint(45))
        assertEquals(45L, open().checkpoint(42))
        assertEquals(45L, open().checkpoint(46))
    }

    @Test fun seenBeforePushAndOutOfOrderArrivals() {
        val inbox = open()
        inbox.readThrough(MAIN_CHAT, 11)
        inbox.incoming(MAIN_CHAT, 11, "Already read")
        assertTrue(manager.activeNotifications.isEmpty())
        inbox.incoming(MAIN_CHAT, 15, "Newest")
        inbox.incoming(MAIN_CHAT, 13, "Older")
        inbox.readThrough(MAIN_CHAT, 13)
        assertEquals(1, inbox.counts.value[MAIN_CHAT])
        inbox.forget()
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun deletingOneUnreadDoesNotAcknowledgeEarlierReplies() {
        val inbox = open()
        for (seq in 17L..19L) inbox.incoming(MAIN_CHAT,seq,"Reply $seq")
        inbox.deleteForMe(MAIN_CHAT,18)
        inbox.incoming(MAIN_CHAT,18,"duplicate")
        assertEquals(setOf(17L,19L),open().unread.value[MAIN_CHAT])
        assertEquals(2,manager.activeNotifications.single().notification.number)
        inbox.deleteForMe(MAIN_CHAT,17)
        assertEquals(setOf(19L),inbox.unread.value[MAIN_CHAT])
    }

    @Test fun replayRegistersBeforeRenderingButDoesNotRingForAlreadyReadMessages() {
        val inbox = open()
        AppContainer.inForeground = true
        try {
            inbox.incoming(MAIN_CHAT,14,"From a reconnect",replay=true)
            inbox.incoming(MAIN_CHAT,14,"Duplicate")
            inbox.incoming(MAIN_CHAT,15,"Live")
            assertEquals(setOf(14L),inbox.unread.value[MAIN_CHAT])
            assertTrue(manager.activeNotifications.isEmpty())
            inbox.readThrough(MAIN_CHAT,15)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
            assertTrue(manager.activeNotifications.isEmpty())
            assertTrue(inbox.unread.value.isEmpty())
        } finally { AppContainer.inForeground = false }
    }
}
