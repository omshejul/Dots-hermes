package app.dotshermes.device

import android.app.Application
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatConsentTest {
    private val question = "Send “hello” via WhatsApp instead of SMS when you get home?"
    private val review = ChatConsent("ref", question)
    private fun decision(yes: Boolean = true) = JSONObject().put("ref", "ref").put("client_id", "typed").put("yes", yes)

    @Test fun directVisibleReplyOnlyAndBoundToOneUserMessage() = runBlocking {
        review.typed("old", question, "yes", "typed")
        review.typed(review.id, "edited", "yes", "typed")
        for (text in listOf("> question\nyes", "yes later", "she said yes", "👍")) {
            review.typed(review.id, question, text, "typed")
        }
        review.accept(decision(), "typed")
        assertFalse(review.result.isCompleted)
        review.typed(review.id, question, "Yes!", "typed")
        assertEquals(review.id, review.marker("typed"))
        assertNull(review.marker("other"))
        review.accept(decision(false), "typed")
        review.accept(decision().put("ref", "old"), "typed")
        review.accept(decision().put("client_id", "other"), "typed")
        review.accept(decision(), "other")
        assertFalse(review.result.isCompleted)
        review.accept(decision(), "typed")
        assertTrue(review.result.await())
        assertNull(review.marker("typed"))
    }

    @Test fun declineCannotBecomeApproval() = runBlocking {
        review.typed(review.id, question, "No", "typed")
        review.typed(review.id, question, "yes", "typed")
        review.accept(decision(), "typed")
        assertFalse(review.result.isCompleted)
        review.accept(decision(false), "typed")
        assertFalse(review.result.await())
    }

    @Test fun delayedResponseCannotApprove() {
        review.typed(review.id, question, "yes", "typed")
        SystemClock.sleep(71_000)
        review.accept(decision(), "typed")
        assertNull(review.marker("typed"))
        assertFalse(review.result.isCompleted)
    }
}
