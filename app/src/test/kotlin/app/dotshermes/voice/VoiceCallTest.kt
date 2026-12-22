package app.dotshermes.voice

import app.dotshermes.data.AgentLink
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class VoiceCallTest {
    @Test fun outgoingHasNoReminder() {
        assertEquals("""{"type":"start"}""", callStart(null))
        assertFalse(JSONObject(callStart(" ")).has("reminder"))
    }

    @Test fun reminderIsEncodedAsData() {
        val reminder = "Call \"Sam\"\nTomorrow"
        val start = JSONObject(callStart(reminder))
        assertEquals(reminder, start.getString("reminder"))
        assertEquals("start", start.getString("type"))
    }

    @Test fun separateAuthenticatedChannel() {
        val request = callRequest(AgentLink("local", "wss://example.org/dots/ws", "auth", "remote"))
        assertEquals("remote", request.header("X-Menaka-Agent"))
        assertEquals("Bearer auth", request.header("Authorization"))
        assertEquals("1", request.header("X-Menaka-Voice"))
        assertNull(request.header("X-Menaka-Dictation"))
        assertFalse(request.url.toString().contains("auth"))
    }
}
