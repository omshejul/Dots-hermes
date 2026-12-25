package app.dotshermes.voice

import android.app.Application
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import android.graphics.RectF
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CallGuideTest {
    private val sent = mutableListOf<JSONObject>()
    private val guide = CallGuide().apply {
        send = { sent.add(JSONObject(it)) }
        mapTarget = { displayTarget(it, Rect(0, 100, 1000, 900), Rect(0, 0, 1000, 1000)) }
    }

    private fun hint(id: Int, target: String = "[0.25,0.0,0.75,0.5]") = JSONObject(
        """{"type":"guide","id":$id,"title":"Tap Display","detail":"Below Notifications","target":$target}""")

    @Test fun screenStepWaitsForSpeechAndExpiresWithoutAudio() {
        val main = Handler(Looper.getMainLooper())
        guide.available = true
        guide.sharing = true
        guide.frame(byteArrayOf(1))
        val step = hint(1)
        guide.awaitSpeech(step, main)
        shadowOf(main.looper).idleFor(Duration.ofSeconds(2))
        assertNull(guide.hint)
        assertTrue(guide.messages.isEmpty())
        assertFalse(guide.reveal(hint(1)))
        assertTrue(guide.reveal(step))
        assertNotNull(guide.hint?.target)
        assertTrue(guide.messages.single().instruction)
        guide.clearFrame()
        guide.frame(byteArrayOf(2))
        guide.awaitSpeech(hint(2).put("title", "Tap Sound"), main)
        shadowOf(main.looper).idleFor(Duration.ofSeconds(4))
        assertEquals("Tap Sound", guide.hint?.title)
        assertEquals(2, guide.messages.size)
    }

    @Test fun pendingStepsCannotSurviveScreenChangesOrHangup() {
        val main = Handler(Looper.getMainLooper())
        guide.available = true
        guide.sharing = true
        guide.frame(byteArrayOf(1))
        val step = hint(1)
        guide.awaitSpeech(step, main)
        guide.clearFrame()
        assertFalse(guide.reveal(step))
        guide.frame(byteArrayOf(2))
        guide.awaitSpeech(hint(2), main)
        guide.close()
        shadowOf(main.looper).idleFor(Duration.ofSeconds(5))
        assertNull(guide.hint)
        assertTrue(guide.messages.isEmpty())
    }

    @Test fun motionRetiresOldTargetsWithoutStoppingTheShare() {
        guide.available = true
        guide.sharing = true
        guide.frame(byteArrayOf(1))
        guide.receive(hint(1))
        assertNotNull(guide.hint)
        repeat(5) { guide.clearFrame(CaptureState.Changing) }
        assertNull(guide.hint)
        assertEquals("Updating screen…", guide.visibility)
        assertEquals(listOf("screen", "screen_changing"), sent.map { it.getString("type") })
        assertEquals(1L, sent.last().getLong("id"))
        guide.receive(hint(1))
        guide.receive(JSONObject("""{"type":"screen_status","id":1,"state":"visible"}"""))
        assertNull(guide.hint)
        assertEquals("Updating screen…", guide.visibility)
        guide.frame(byteArrayOf(2))
        guide.receive(hint(2))
        assertNotNull(guide.hint)
        guide.clearFrame(CaptureState.Changing)
        guide.clearFrame(CaptureState.Blank)
        assertEquals("screen_stop", sent.last().getString("type"))
        assertEquals("Blank", sent.last().getString("state"))
        assertEquals("Blank or protected screen", guide.visibility)
        guide.clearFrame(CaptureState.Hidden)
        assertEquals("Hidden", sent.last().getString("state"))
        assertEquals("Open the shared app", guide.visibility)
        assertEquals(1, sent.count { it.getString("type") == "screen_stop" })
    }

    @Test fun receiptIsNotVisibilityAndLateAcknowledgmentsAreIgnored() {
        guide.available = true
        guide.sharing = true
        fun status(id: Int, state: String) = guide.receive(JSONObject().put("type", "screen_status")
            .put("id", id).put("state", state))
        guide.frame(byteArrayOf(1))
        assertEquals("Sending screen…", guide.visibility)
        status(1, "received")
        assertEquals("Reading screen…", guide.visibility)
        status(1, "visible")
        assertEquals("Screen visible", guide.visibility)
        guide.clearFrame()
        status(1, "visible")
        assertEquals("Waiting for screen…", guide.visibility)
        guide.frame(byteArrayOf(2))
        status(2, "waiting")
        status(1, "visible")
        assertTrue(guide.visibility.contains("Say what you need"))
        guide.awaitSpeech(hint(2).put("speak", false), Handler(Looper.getMainLooper()))
        assertNotNull(guide.hint)
        guide.receive(JSONObject("""{"type":"guide_error","id":2}"""))
        assertEquals("Can’t read screen", guide.visibility)
    }

    @Test fun stalledUploadExpiresButLateReceiptCanRecover() {
        guide.available = true
        guide.sharing = true
        guide.frame(byteArrayOf(1))
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofSeconds(6))
        assertEquals("Screen delivery unconfirmed", guide.visibility)
        assertEquals(1, sent.count { it.getString("type") == "screen" })
        guide.receive(JSONObject("""{"type":"screen_status","id":1,"state":"visible"}"""))
        clock.idleFor(Duration.ofSeconds(6))
        assertEquals("Screen visible", guide.visibility)
        guide.frame(byteArrayOf(2))
        guide.clearFrame(CaptureState.Hidden)
        clock.idleFor(Duration.ofSeconds(6))
        assertEquals("Open the shared app", guide.visibility)
    }

    @Test fun timingSkipsOngoingSpeechAndLocatesFirstNewPhraseOnce() {
        val timing = GuideTiming()
        val voice = ByteArray(BYTES_PER_SECOND / 10) { 10 }
        val silence = ByteArray(BYTES_PER_SECOND / 5)
        val step = hint(1)
        assertEquals(-1, timing.onset(null, voice, 0))
        assertEquals(-1, timing.onset(step, voice, 100))
        assertEquals(silence.size, timing.onset(step, silence + voice, 200))
        assertEquals(-1, timing.onset(step, voice, 2000))
        assertEquals(0, timing.onset(hint(2), voice, 4000))
    }

    @Test fun onlyNegotiatedAndActivelySharedFramesLeaveThePhone() {
        assertFalse(JSONObject(callStart(null)).has("guide"))
        assertTrue(JSONObject(callStart(null, guide = true)).getBoolean("guide"))
        val jpeg = ByteArray(110)
        guide.frame(jpeg)
        assertFalse(guide.sendText("Can you see it?"))
        guide.available = true
        guide.frame(jpeg)
        guide.sharing = true
        guide.frame(ByteArray(MAX_SCREEN_BYTES + 1))
        guide.frame(jpeg)
        assertEquals("screen", sent.single().getString("type"))
        guide.receive(hint(1))
        assertEquals(RectF(.25f, .1f, .75f, .5f), guide.hint!!.target)
        guide.toggleCaptions()
        assertFalse(guide.captions)
        assertNotNull(guide.hint!!.target)
        guide.clearFrame()
        guide.clearFrame()
        assertEquals("screen_stop", sent[1].getString("type"))
        assertEquals(2, sent.size)
        assertNull(guide.hint)
        assertTrue(guide.messages.single().instruction)
        guide.frame(jpeg)
        guide.receive(hint(1))
        assertNull(guide.hint)
        guide.receive(hint(2))
        assertNotNull(guide.hint)
        assertEquals(1, guide.messages.size)
        guide.close()
        guide.receive(hint(2))
        assertNull(guide.hint)
        assertTrue(guide.messages.isEmpty())
    }

    @Test fun badCoordinatesNeverDrawAndFailureDoesNotEndChat() {
        guide.available = true
        guide.sharing = true
        guide.frame(byteArrayOf(1))
        for (target in listOf("[0,0,2,1]", "[0.3,0,0.1,0.9]", "[null,0,1,1]", "[0,0,1]", "null")) {
            guide.receive(hint(1, target))
            assertNull(guide.hint!!.target)
        }
        guide.receive(JSONObject("""{"type":"guide_error","id":1}"""))
        assertNull(guide.hint)
        assertNotNull(guide.error)
        assertTrue(guide.sendText("Where is it?"))
        assertEquals("say", sent.last().getString("type"))
        assertEquals("Where is it?", sent.last().getString("text"))
        assertFalse(guide.sendText(" ".repeat(10)))
        assertFalse(guide.sendText("a".repeat(1201)))
        assertNull(displayTarget(RectF(0f,0f,1f,1f), Rect(-10,0,10,100), Rect(0,0,10,100)))
    }

    @Test fun transcriptsJoinInOrderAndStayBounded() {
        guide.available = true
        fun word(who:String, delta:String) = guide.receive(JSONObject().put("type","transcript")
            .put("speaker",who).put("delta",delta))
        word("caller","Dark")
        word("caller"," mode")
        word("Menaka","Sure")
        word("Menaka","!")
        word("system","ignored")
        assertEquals(listOf(CallLine(true,"Dark mode"),CallLine(false,"Sure!")), guide.messages)
        repeat(130) { word(if (it % 2 == 0) "caller" else "Menaka","a") }
        assertEquals(60,guide.messages.size)
        guide.close()
        word("Menaka","late")
        assertTrue(guide.messages.isEmpty())
    }
}
