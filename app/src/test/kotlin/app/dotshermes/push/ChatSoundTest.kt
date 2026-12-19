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
