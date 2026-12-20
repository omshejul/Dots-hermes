package app.dotshermes.voice

import android.app.Application
import app.dotshermes.data.AgentLink
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VoiceRecorderTest {
    @Test fun noSocketStillRecordsEveryBlockAndRetainsAudioUntilSaved() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val link = AgentLink("owner", "invalid", "test", "isolated")
        val recorder = VoiceRecorder()
        val file = File(app.filesDir, "recording.pcm")
        val audio = ByteArray(BYTES_PER_SECOND + 132) { (it % 251).toByte() }
        var offset = 0
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(buffer: ByteArray, start: Int, size: Int, blocking: Boolean): Int {
                    val n = minOf(size, audio.size - offset)
                    audio.copyInto(buffer, start, offset, offset + n)
                    offset += n
                    if (offset == audio.size) recorder.stop()
                    return n
                }
            }
        }
        try {
            assertNull(recorder.record(link, file))
            val state = requireNotNull(recorder.state.value)
            assertTrue(state.offline && state.finishing)
            assertEquals("owner", state.owner)
            assertEquals(11, state.levels.size)
            assertArrayEquals(audio, file.readBytes())
            val prefs = Dictation.prefs(app)
            prefs.edit().putString("audio-owner", file.name).putString("draft-owner", "Please").apply()
            Dictation.complete(app, "owner", File(app.filesDir, "old.pcm"), "stale text")
            Dictation.complete(app, "owner", file, " ")
            assertTrue(prefs.getBoolean("failed-owner", false))
            assertTrue(file.exists())
            assertEquals("Please", Dictation.takeDraft(app, "owner", "Please"))
            Dictation.complete(app, "owner", file, "call Mum.")
            assertFalse(file.exists())
            val draft = Dictation.takeDraft(app, "owner", "Please")
            assertEquals("Please call Mum.", draft)
            assertEquals(draft, Dictation.takeDraft(app, "owner", draft))
            Dictation.discard(app, "owner")
            assertEquals(draft, prefs.getString("draft-owner", null))
        } finally {
            recorder.reset()
            ShadowAudioRecord.clearSource()
        }
    }
}
