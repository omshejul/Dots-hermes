package app.dotshermes.attach

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.text.SpannableString
import app.dotshermes.push.Notifications
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class IncomingShareTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val photo = Uri.parse("content://gallery/one")
    private val pdf = Uri.parse("content://documents/two")
    private fun single(type: String = "text/plain") = Intent(Intent.ACTION_SEND).setType(type)
    private fun multi() = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
    private fun parse(intent: Intent) = incomingShare(intent, app.packageName)

    @Test fun systemSharesheetResolvesSingleAndMultipleTypesToDedicatedActivity() {
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            for (mime in listOf("text/plain", "image/png", "video/mp4", "audio/mpeg", "application/pdf", "*/*")) {
                val intent = Intent(action).setType(mime).setPackage(app.packageName)
                val targets = app.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                val activity = targets.single().activityInfo
                assertTrue(activity.exported)
                assertEquals(ShareActivity::class.java.name, activity.name)
            }
        }
    }

    @Test fun linkKeepsExactTextAndIgnoresThumbnailAndRoutingOrReviewExtras() {
        val url = "  https://example.org/a_(b)?q=two&lang=hi  "
        val share = single().putExtra(Intent.EXTRA_TEXT, SpannableString(url))
            .putExtra(Notifications.EXTRA_AGENT, "other").putExtra(Notifications.EXTRA_CHAT, "elsewhere")
            .putExtra("review_id", "review-bad").putExtra("approved", true)
        share.clipData = ClipData.newRawUri("browser preview", photo)
        assertEquals(IncomingShare(url, emptyList()), parse(share))
        assertEquals(IncomingShare("yes", emptyList()), parse(share.putExtra(Intent.EXTRA_TEXT, "yes")))
    }

    @Test fun readsSingleOrMultipleStreamsWithoutMirroringClipDataTwice() {
        assertEquals(IncomingShare("Look", listOf(photo)), parse(single("image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, photo).putExtra(Intent.EXTRA_TEXT, "Look")))
        val share = multi().putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(photo, pdf, photo))
            .putCharSequenceArrayListExtra(Intent.EXTRA_TEXT, arrayListOf("one", "two"))
        share.clipData = ClipData.newRawUri("", photo).apply { addItem(ClipData.Item(pdf)) }
        assertEquals(IncomingShare("one\ntwo", listOf(photo, pdf)), parse(share))
    }

    @Test fun clipOnlySupportsFilesLinksAndPlainTextWithoutResolvingIntents() {
        val share = multi()
        share.clipData = ClipData.newRawUri("", photo).apply {
            addItem(ClipData.Item(pdf))
            addItem(ClipData.Item("Here"))
            addItem(ClipData.Item(Uri.parse("https://example.org")))
        }
        assertEquals(IncomingShare("Here\nhttps://example.org", listOf(photo, pdf)), parse(share))
        share.clipData = ClipData.newIntent("", Intent(Intent.ACTION_VIEW))
        assertNull(parse(share))
    }

    @Test fun rejectsMalformedOrExcessiveDataAsAWhole() {
        assertNull(parse(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_TEXT, "do this")))
        assertNull(parse(single().putExtra(Intent.EXTRA_TEXT, " ")))
        assertNull(parse(single().putExtra(Intent.EXTRA_TEXT, "hi\u0000there")))
        assertNull(parse(single().putExtra(Intent.EXTRA_TEXT, "x".repeat(16_001))))
        assertNotNull(parse(single().putExtra(Intent.EXTRA_TEXT, "x".repeat(16_000))))
        assertNull(parse(single().putExtra(Intent.EXTRA_STREAM, "content://gallery/one")))
        assertNull(parse(multi().putExtra(Intent.EXTRA_STREAM, photo)))
        assertNull(parse(multi().putParcelableArrayListExtra(Intent.EXTRA_STREAM,
            ArrayList(List(11) { Uri.parse("content://gallery/$it") }))))
        for (unsafe in listOf("file:///private", "content:/missing", "https://example.org",
                "content://${app.packageName}.files/camera/path", "content://0@${app.packageName}.files/voice/x")) {
            assertNull(parse(multi().putExtra(Intent.EXTRA_TEXT, "caption")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(photo, Uri.parse(unsafe)))))
        }
    }
}
