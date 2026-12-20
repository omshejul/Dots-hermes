package app.dotshermes.device

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.compose.ui.test.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
class DraftReviewTest {
    @get:Rule val rule = createComposeRule()
    private val number = "+12025550101"
    private val text = "OK & ?bcc=other@example.org\n100% ✓"
    private val sms = MessageDraft(Channel.sms, number, text, "")

    @Test fun explicitSingleRecipientComposers() {
        val smsIntent = sms.composer(number)
        assertEquals(Intent.ACTION_SENDTO, smsIntent.action)
        assertEquals("smsto", smsIntent.data!!.scheme)
        assertEquals(number, smsIntent.data!!.schemeSpecificPart)
        assertEquals(text, smsIntent.getStringExtra("sms_body"))
        val wa = sms.copy(channel = Channel.whatsapp)
        assertEquals(Intent.ACTION_PICK, wa.picker().action)
        assertEquals(Phone.CONTENT_TYPE, wa.picker().type)
        val chat = wa.composer(number)
        assertEquals("com.whatsapp", chat.`package`)
        assertEquals("wa.me", chat.data!!.host)
        assertEquals("/12025550101", chat.data!!.path)
        assertEquals(text, chat.data!!.getQueryParameter("text"))
        val mail = sms.copy(channel = Channel.email, subject = "Re: A & B")
        assertEquals(Email.CONTENT_TYPE, mail.picker().type)
        val intent = mail.composer("person+test@example.org")
        assertEquals(Intent.ACTION_SENDTO, intent.action)
        assertEquals("mailto:person%2Btest@example.org?subject=Re%3A%20A%20%26%20B&body=" +
            android.net.Uri.encode(text), intent.dataString)
        assertFalse(intent.dataString!!.contains("&bcc="))
    }

    @Test fun rejectsExtraRecipientsAndSpoofedHeaders() {
        for (to in listOf("a@example.org,b@example.org", "a@b.org?bcc=c@d.com", "+12025550101;1234", "*123#",
            "555\n+1555", "wa.me/1234", "555%3B678", "123@lid")) {
            for (channel in Channel.entries) assertNull(sms.copy(channel = channel).address(to, "IN"))
        }
        val args = JSONObject().put("channel", "email").put("recipient", "").put("body", text).put("subject", "One")
        assertNotNull(MessageDraft.parse(args))
        assertNull(MessageDraft.parse(args.put("subject", "One\r\nBcc: other")))
        assertNull(MessageDraft.parse(args.put("subject", "").put("body", "a\u202eb")))
        assertNull(MessageDraft.parse(args.put("body", "")))
        assertNull(MessageDraft.parse(args.put("body", text).put("channel", "auto")))
    }

    @Test fun doubleTapAndConcurrentReviewOnlyOpenOnce() = runBlocking {
        val review = DraftReview("agent", sms) { true }
        val outcome = async(start = CoroutineStart.UNDISPATCHED) { review.ask() }
        assertEquals("busy", DraftReview("agent", sms) { true }.ask().getString("error"))
        val opened = mutableListOf<Intent>()
        repeat(2) { review.openOnce(number) { opened.add(it) } }
        assertEquals(1, opened.size)
        assertEquals("opened", outcome.await().getString("status"))
        assertNull(DraftReview.pending.value)
    }

    @Test fun cancelledDisconnectedAndStaleRequestsDoNothing() = runBlocking {
        for (reason in listOf("cancel", "disconnect", "expire", "invalid", "missing")) {
            val review = DraftReview("agent", sms) { reason != "disconnect" }
            val outcome = async(start = CoroutineStart.UNDISPATCHED) { review.ask() }
            if (reason == "cancel") review.cancel()
            if (reason == "expire") SystemClock.sleep(71_000)
            review.openOnce(if (reason == "invalid") "555,123" else number) {
                if (reason == "missing") throw android.content.ActivityNotFoundException()
                fail("Unexpected launch")
            }
            review.openOnce(number) { fail("Reused") }
            assertTrue(outcome.await().has("error"))
        }
    }

    @Test fun confirmedDraftOpensOneSmsComposerAndNeverReportsSent() {
        val review = DraftReview("agent", sms) { true }
        val job = CoroutineScope(Dispatchers.Unconfined).async { review.ask() }
        val app = org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication())
        try {
            rule.setContent { DotsTheme(DotPalettes.Sky, dark = true) { DraftPrompt(review) } }
            rule.onNodeWithText("To $number").assertIsDisplayed()
            rule.onNodeWithText(text).assertIsDisplayed()
            rule.onNodeWithText("Open draft").assertIsEnabled().performClick()
            assertEquals("opened", runBlocking { job.await().getString("status") })
            val target = app.nextStartedActivity
            assertEquals("smsto:$number", target.dataString)
            assertEquals(text, target.getStringExtra("sms_body"))
            rule.onNodeWithText("Open draft").performClick()
            assertNull(app.nextStartedActivity)
        } finally { review.cancel() }
    }

    @Test fun reviewNeedsAddressAndCancelNeverOpensAnything() {
        val review = DraftReview("agent", sms.copy(recipient = "")) { true }
        val job = CoroutineScope(Dispatchers.Unconfined).async { review.ask() }
        try {
            rule.setContent { DotsTheme(DotPalettes.Sky, dark = true) { Box(Modifier.fillMaxSize()) { DraftPrompt(review) } } }
            rule.onNodeWithText(text).assertIsDisplayed()
            rule.onNodeWithText("Choose a contact").assertExists()
            rule.onNodeWithText("Open draft").assertIsNotEnabled()
            rule.onNodeWithText("Cancel").performClick()
            assertEquals("cancelled", runBlocking { job.await().getString("error") })
            review.openOnce(number) { fail("Opened after cancellation") }
        } finally { review.cancel() }
    }

    @Test fun sendsOnlyAfterTheExactReviewAndCannotApproveTwice() {
        val review = DraftReview("agent", sms.copy(channel = Channel.whatsapp, delivery = "now")) { true }
        val job = CoroutineScope(Dispatchers.Unconfined).async { review.ask() }
        try {
            rule.setContent { DotsTheme(DotPalettes.Sky, dark = false) { DraftPrompt(review) } }
            rule.onNodeWithText("To $number").assertIsDisplayed()
            rule.onNodeWithText(text).assertIsDisplayed()
            assertFalse(job.isCompleted)
            rule.onNodeWithText("Send now").assertIsEnabled().performClick()
            rule.onNodeWithText("Send now").performClick()
            assertEquals("approved", runBlocking { job.await().getString("status") })
            assertNull(DraftReview.pending.value)
        } finally { review.cancel() }
    }

    @Test fun scheduledInputNeverShowsAnApprovalDialogOrGrantsConsent() {
        val review = DraftReview("agent", sms.copy(channel = Channel.whatsapp, delivery = "arrive", place = "home")) { true }
        val job = CoroutineScope(Dispatchers.Unconfined).async { review.ask() }
        try {
            rule.setContent { DotsTheme(DotPalettes.Sky, dark = true) { DraftPrompt(review) } }
            rule.onNodeWithText("Approve once").assertDoesNotExist()
            rule.onNodeWithText("Send now").assertDoesNotExist()
            rule.onNodeWithText("Review WhatsApp").assertDoesNotExist()
            val input = runBlocking { job.await() }
            assertEquals(number, input.getString("recipient"))
            assertFalse(input.has("status"))
        } finally { review.cancel() }
    }
}
