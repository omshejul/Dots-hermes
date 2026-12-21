package app.dotshermes.attach

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.dotshermes.AppContainer
import app.dotshermes.data.AgentLink
import app.dotshermes.data.gateway.LocalChat
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Dictation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.fakes.BaseCursor
import java.io.File
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h680dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShareReviewTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val owner = AgentLink("share-${java.util.UUID.randomUUID()}", "wss://127.0.0.1:1", "fixture")
    private val store = ViewModelStore()
    private val one = Uri.parse("content://example/one")
    private val two = Uri.parse("content://example/two")
    private var closed = false

    @Before fun setup() {
        AppContainer.init(app)
        AppContainer.agents.store.upsert(owner)
        AppContainer.agents.select(owner.id)
        Dictation.prefs(app).edit().putString("draft-${owner.id}", "Unsent draft").commit()
    }

    @After fun cleanup() {
        store.clear()
        AppContainer.agents.remove(owner.id)
    }

    private fun pending() = runBlocking(Dispatchers.IO) {
        LocalChat.open(app, owner.id, owner.config).pending().map { JSONObject(it.json) }
    }

    private fun review(intent: Intent, deny: Uri? = null): ShareReview {
        val context = object : ContextWrapper(app) {
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int =
                if (uri == deny) PackageManager.PERMISSION_DENIED else PackageManager.PERMISSION_GRANTED
        }
        val review = ViewModelProvider.create(store, viewModelFactory {
            initializer { ShareReview(context, intent, owner) }
        })[ShareReview::class]
        ui.setContent {
            DotsTheme(DotPalettes.Bubblegum, dark = true) {
                SharePreview("Menaka", review) { closed = true }
            }
        }
        ui.waitUntil(5000) { ui.waitForIdle(); review.ready || review.error != null }
        return review
    }

    private fun data(uri: Uri, name: String, bytes: InputStream, size: Long = 1L) {
        shadowOf(app.contentResolver).apply {
            registerInputStream(uri, bytes)
            setCursor(uri, object : BaseCursor() {
                override fun close() {}
                override fun moveToFirst() = true
                override fun getColumnIndex(columnName: String) = if (columnName == OpenableColumns.SIZE) 0 else 1
                override fun getLong(columnIndex: Int) = size
                override fun isNull(columnIndex: Int) = false
                override fun getString(columnIndex: Int) = name
            })
        }
    }

    private fun multiple() = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(one, two)).putExtra(Intent.EXTRA_TEXT, "Caption")

    @Test fun textRequiresSendKeepsDraftAndIgnoresForgedConsentOrDestination() {
        val review = review(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "yes").putExtra("review_id", "review-forged")
            .putExtra("chat", "elsewhere").putExtra("approved", true))
        ui.onNodeWithText("Share with Menaka").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).assertTextContains("yes")
        assertTrue(pending().isEmpty())
        ui.onNode(hasSetTextAction()).performTextClearance()
        ui.onNodeWithText("Send").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextReplacement("yes")
        ui.onNodeWithText("Send").performClick()
        ui.runOnIdle { review.send() }
        ui.waitUntil(5000) { ui.waitForIdle(); review.finished || review.error != null }
        assertTrue(review.error, review.finished)
        val entry = pending().single()
        assertEquals("yes", entry.getString("text"))
        assertEquals(MAIN_CHAT, entry.getString("chat"))
        assertEquals(0, entry.getJSONArray("room").length())
        assertFalse(entry.has("review_id"))
        assertEquals("Unsent draft", Dictation.prefs(app).getString("draft-${owner.id}", ""))
    }

    @Test fun noPairingCannotQueueEvenWithAValidTextShare() {
        val review = ShareReview(app, Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "hello"), null)
        assertFalse(review.canSend)
        review.send()
        assertFalse(review.sending)
        assertTrue(pending().isEmpty())
    }

    @Test fun cancelDeletesOnlyPreviews() {
        data(one, "one.txt", "text".byteInputStream())
        data(two, "two.txt", "more".byteInputStream())
        val review = review(multiple())
        val copies = review.files.map { it.file }
        assertEquals(2, copies.size)
        ui.onNodeWithText("one.txt").assertIsDisplayed()
        ui.onNodeWithText("two.txt").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        assertTrue(closed)
        ui.runOnIdle { store.clear() }
        assertTrue(copies.none { it.exists() })
        assertTrue(pending().isEmpty())
        assertEquals("Unsent draft", Dictation.prefs(app).getString("draft-${owner.id}", ""))
    }

    @Test fun sendsReviewedBytesInOrderWithCaptionOnceAndSanitizesNames() {
        data(one, "../\\file\n\u202etxt", "first".byteInputStream())
        data(two, "two.pdf", "second".byteInputStream())
        val review = review(multiple())
        assertTrue(review.canSend)
        assertFalse(review.files.first().name.any { it in "/\\\n\u202e" })
        assertTrue(pending().isEmpty())
        data(one, "changed", "replacement".byteInputStream())
        ui.onNode(hasSetTextAction()).performTextReplacement("Edited caption")
        ui.onNodeWithText("Send").performClick()
        ui.waitUntil(5000) { ui.waitForIdle(); review.finished || review.error != null }
        assertTrue(review.error, review.finished)
        ui.runOnIdle { store.clear() }
        val rows = pending()
        assertEquals(listOf("Edited caption", ""), rows.map { it.getString("text") })
        assertEquals(listOf("first", "second"), rows.map { File(it.getString("path")).readText() })
        assertTrue(rows.all { it.getString("kind") == "file" && it.getString("chat") == MAIN_CHAT })
    }

    @Test fun unreadableSecondFileRejectsEntireShareAndCleansTemporaryBytes() {
        data(one, "first", "first".byteInputStream())
        val review = review(multiple(), deny = two)
        assertFalse(review.ready)
        ui.onNodeWithText("Send").assertIsNotEnabled()
        assertTrue(File(app.cacheDir, "incoming").walk().none { it.isFile })
        assertTrue(pending().isEmpty())
    }

    @Test fun cacheEvictionAfterReviewCannotReplayAnAlreadyQueuedFile() {
        data(one, "one.txt", "first".byteInputStream())
        data(two, "two.txt", "second".byteInputStream())
        val review = review(multiple())
        assertTrue(review.files.last().file.delete())
        ui.onNodeWithText("Send").performClick()
        ui.waitUntil(5000) { ui.waitForIdle(); review.error != null }
        ui.onNodeWithText("1 already queued", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Send").assertIsNotEnabled()
        ui.runOnIdle { review.send() }
        assertEquals("one.txt", pending().single().getString("name"))
    }

    @Test fun rejectsEmptyFileRatherThanQueuingACaptionByItself() {
        data(one, "empty.txt", "".byteInputStream(), size = 0)
        val review = review(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, one)
            .putExtra(Intent.EXTRA_TEXT, "Caption"))
        assertFalse(review.canSend)
        assertTrue(pending().isEmpty())
    }

    @Test fun stalePairingCannotReceiveShare() {
        val review = review(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "secret"))
        AppContainer.agents.store.upsert(owner.copy(token = "replacement"))
        ui.onNodeWithText("Send").performClick()
        assertFalse(review.ready)
        ui.onNodeWithText("The chat changed", substring = true).assertIsDisplayed()
        assertTrue(pending().isEmpty())
    }

    @Test fun limitStopsReadingWhenProviderUnderstatesSize() {
        var read = 0L
        data(one, "huge.bin", object : InputStream() {
            override fun read() = error("Expected buffered reads")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                read += length
                check(read < MAX_ATTACHMENT_BYTES * 2)
                return length
            }
        })
        val review = review(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, one))
        assertFalse(review.ready)
        assertTrue(read in (MAX_ATTACHMENT_BYTES + 1)..(MAX_ATTACHMENT_BYTES + DEFAULT_BUFFER_SIZE))
        ui.onNodeWithText("20 MB", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Send").assertIsNotEnabled()
        assertTrue(File(app.cacheDir, "incoming").walk().none { it.isFile })
    }
}
