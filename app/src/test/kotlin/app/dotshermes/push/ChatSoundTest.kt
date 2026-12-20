package app.dotshermes.push

import android.app.Application
import app.dotshermes.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatSoundTest {
    @Test fun builtInTonesHaveDistinctChannelsAndPlayableResources() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        val channels = mutableSetOf<String>()
        val sounds = mutableSetOf<android.net.Uri>()
        for (tone in ChatSound.entries) {
            tone.select(app)
            val id = ChatSound.channel(app)
            val channel = manager.getNotificationChannel(id)
            assertEquals(tone, ChatSound.current(app))
            val sound = requireNotNull(channel.sound)
            assertEquals(tone.uri(app), sound)
            assertEquals(app.getString(R.string.notif_channel_name) + " · " + tone.label, channel.name.toString())
            app.contentResolver.openInputStream(sound)!!.use {
                val header = ByteArray(12)
                java.io.DataInputStream(it).readFully(header)
                assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
                assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
            }
            channels.add(id)
            sounds.add(sound)
        }
        assertEquals(ChatSound.entries.size, channels.size)
        assertEquals(ChatSound.entries.size, sounds.size)
        ChatSound.SlackBoosted.select(app)
        assertEquals("hermes_messages_slackboosted", ChatSound.channel(app))
        assertEquals("android.resource://${app.packageName}/raw/menaka_slack_boosted", ChatSound.SlackBoosted.uri(app).toString())
    }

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
