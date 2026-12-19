package app.dotshermes.push

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatSoundTest {
    @Test fun systemTonesReuseChannelsAndCanBeReplaced() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        val tone = android.net.Uri.parse("content://media/internal/audio/media/17")
        ChatSound.selectSystem(app, tone)
        val channel = ChatSound.channel(app)
        assertEquals(tone, manager.getNotificationChannel(channel).sound)
        assertEquals(null, ChatSound.current(app))
        ChatSound.selectSystem(app, android.provider.Settings.System.DEFAULT_NOTIFICATION_URI)
        assertEquals(android.provider.Settings.System.DEFAULT_NOTIFICATION_URI,
            manager.getNotificationChannel(ChatSound.channel(app)).sound)
        ChatSound.selectSystem(app, tone)
        assertEquals(channel, ChatSound.channel(app))
        ChatSound.Kathak.select(app)
        assertEquals(null, ChatSound.systemUri(app))
        assertEquals("hermes_messages_kathak", ChatSound.channel(app))
    }

    @Test fun kathakIsDefaultUnlessAToneWasChosen() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals("hermes_messages_kathak", ChatSound.channel(app))
        ChatSound.Jhumka.register(app)
        assertEquals(ChatSound.Kathak, ChatSound.current(app))
        for (tone in listOf(ChatSound.Chutki, ChatSound.Khatak, ChatSound.Jhumka)) {
            tone.select(app)
            assertEquals(tone, ChatSound.current(app))
        }
    }
}
