package app.dotshermes.device

import android.app.Application
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SupportOutboxTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val link = AgentLink("test-agent", BuildConfig.DEFAULT_GATEWAY_URL, "synthetic-token", "demo")
    private val message = ChatMessage("local", Sender.User, MessageContent.Text("Library pin"), Instant.EPOCH, remoteId = "map")
    private val queued = mutableListOf<String>()

    @After fun cleanup() { SupportOutbox.clear(context, link.id) }

    private suspend fun save(target: ChatMessage? = message): String {
        val raw = JSONObject(supportPayload(link, target, "Wrong pin")!!).put("ts", 1000L)
        return SupportOutbox.save(context, link, raw.toString()) { queued.add(it) }!!
    }

    @Test fun retryUsesSameIdAndFreshTimestampUntilConfirmed() = runBlocking {
        val id = save()
        assertEquals(listOf(id), queued)
        val entry = SupportOutbox.entries(context, link).first().single()
        assertEquals(SupportEntry(id, "Library pin", "Wrong pin", null), entry)
        for (status in listOf(null, "unknown", "busy", "unavailable", "sent")) {
            val result = SupportOutbox.deliver(context, link, id) { raw ->
                val payload = JSONObject(raw)
                assertEquals(id, payload.getString("submission_id"))
                assertEquals("map", payload.getString("message_id"))
                assertEquals("Wrong pin", payload.getString("comment"))
                assertTrue(payload.getLong("ts") > 1000L)
                assertFalse(raw.contains(link.token))
                status
            }
            assertEquals(if (status == "sent") "sent" else "queued", result)
        }
        assertTrue(SupportOutbox.entries(context, link).first().isEmpty())
        SupportOutbox.deliver(context, link, id) { error("Unexpected replay") }.let { assertEquals("missing", it) }
    }

    @Test fun canceledAttemptStaysQueuedAndNeverMovesToADifferentPairing() = runBlocking {
        val id = save(null)
        val started = CompletableDeferred<Unit>()
        val attempt = launch {
            SupportOutbox.deliver(context, link, id) { started.complete(Unit); awaitCancellation() }
        }
        started.await()
        assertFalse(SupportOutbox.discard(context, link, id))
        assertEquals("queued", SupportOutbox.deliver(context, link, id) { fail("Concurrent send"); null })
        attempt.cancelAndJoin()
        for (other in listOf(link.copy(remoteId = "other"), link.copy(token = "replacement"), link.copy(id = "new"))) {
            assertTrue(SupportOutbox.entries(context, other).first().isEmpty())
            assertEquals("missing", SupportOutbox.deliver(context, other, id) { fail("Wrong pairing"); null })
        }
        assertNull(SupportOutbox.entries(context, link).first().single().preview)
        assertEquals("queued", SupportOutbox.deliver(context, link, id) { throw IOException() })
        assertTrue(SupportOutbox.discard(context, link, id))
        assertEquals("missing", SupportOutbox.deliver(context, link, id) { fail("Removed"); null })
    }

    @Test fun failureLeavesDraftAndUnpairRemovesIt() = runBlocking {
        val id = save()
        assertEquals("missing_message", SupportOutbox.deliver(context, link, id) { "missing_message" })
        assertEquals("missing_message", SupportOutbox.deliver(context, link, id) { fail("Permanent failure"); null })
        assertEquals("missing_message", SupportOutbox.entries(context, link).first().single().failure)
        cleanup()
        assertTrue(SupportOutbox.entries(context, link).first().isEmpty())
        assertNull(SupportOutbox.save(context, link, supportPayload(link, null, "Try again")!!) { throw IOException() })
        assertTrue(SupportOutbox.entries(context, link).first().isEmpty())
    }
}
