package app.dotshermes.capture

import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.MessageContent
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CaptureDraftTest {
    private val owner = AgentLink("a", "wss://example.invalid", "synthetic")
    private val draft = CaptureDraft(owner)
    private val dir = File(".")

    @Test fun rejectsInvalidOrUnpairedDrafts() {
        assertFalse(CaptureDraft(null).apply { text = "test" }.canSend)
        listOf("", "  ", "a\u0000b", "x".repeat(16001)).forEach {
            draft.text = it
            assertFalse(draft.canSend)
        }
    }

    @Test fun changedPairingCannotReceiveTheDraft() {
        draft.text = "private"
        draft.send(owner.copy(token = "changed"), dir) { _, _ -> fail() }
        assertEquals("private", draft.text)
        assertNotNull(draft.error)
    }

    @Test fun failureKeepsDraftAndOnlyExplicitRetryCanQueueIt() {
        draft.text = "  Remind me tomorrow "
        lateinit var complete: (Boolean) -> Unit
        draft.send(owner, dir) { body, callback ->
            assertEquals(MessageContent.Text("Remind me tomorrow"), body)
            complete = callback
        }
        draft.send(owner, dir) { _, _ -> fail() }
        complete(false)
        assertEquals("  Remind me tomorrow ", draft.text)
        assertTrue(draft.canSend)
        draft.send(owner, dir) { _, callback -> callback(true) }
        assertTrue(draft.finished)
        assertTrue(draft.empty)
        draft.send(owner, dir) { _, _ -> fail() }
    }
}
