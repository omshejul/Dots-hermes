package app.dotshermes.ui.chat

import android.app.Activity
import app.dotshermes.data.gateway.GatewayProtocol
import org.json.JSONObject
import org.robolectric.Shadows.shadowOf
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import app.dotshermes.AppContainer
import app.dotshermes.data.model.*
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentExportTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val source get() = File(app.cacheDir, "voice/test.pdf")
    private val document = MessageContent.File("sample.pdf", "application/pdf", 4)
    private var request = -1
    private var launched: Intent? = null
    private val registry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                    input: I, options: ActivityOptionsCompat?) {
            request = requestCode
            launched = contract.createIntent(app, input)
        }
    }

    private fun chat(content: MessageContent, load: suspend (String) -> File? = { source }) {
        AppContainer.init(app)
        app.contentResolver.acquireContentProviderClient("${app.packageName}.files")!!.close()
        source.parentFile!!.mkdirs()
        source.writeBytes(byteArrayOf(1, 2, 3, 4))
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        val message = ChatMessage("test", Sender.Agent, content, Instant.EPOCH)
        val state = ChatUiState(rows = listOf(ChatRow.Bubble(message, false, false, true, false)), messageCount = 1)
        ui.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                DotsTheme(DotAppearance().palette, dark = true) {
                    ChatScreen(state, ConnectionState.Connected("test", 0), DotAppearance(zenMode = true),
                        { error("Unexpected send") }, { _, _ -> }, { _, _ -> }, { _, _ -> }, {},
                        VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, { _, _ -> }),
                        attachments = AttachmentControls(load, { _, _ -> error("Unexpected open") }))
                }
            }
        }
    }

    private fun assertHidden() {
        ui.onNodeWithText("Save").assertDoesNotExist()
        ui.onNodeWithText("Share").assertDoesNotExist()
    }

    private fun hold(node: SemanticsNodeInteraction = ui.onNodeWithText("sample.pdf")) {
        assertHidden()
        node.performTouchInput { longClick() }
        ui.onNodeWithText("Reply").assertExists()
        ui.onNodeWithText("Save").assertIsDisplayed().assertHasClickAction()
        ui.onNodeWithText("Share").assertIsDisplayed().assertHasClickAction()
    }

    @Test fun receivedDocumentOnlyOffersActionsOnHold() {
        chat(document)
        hold()
        assertNull(launched)
    }

    @Test fun receivedVoiceOnlyOffersActionsOnHold() {
        chat(MessageContent.Voice(1500, emptyList()))
        hold(ui.onNodeWithContentDescription("Play"))
        tap("Share")
        val chooser = shadowOf(app).nextStartedActivity
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals("audio/mp4", send.type)
        assertHidden()
    }

    private fun tap(label: String) {
        ui.onNodeWithText(label).performClick()
        ui.waitForIdle()
    }

    @Test fun savePicksDestinationAndCopiesOnlyOriginalBytes() {
        chat(document.copy(name = "../sample.pdf", caption = "caption"))
        hold(ui.onNodeWithText("../sample.pdf"))
        tap("Save")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launched?.action)
        assertEquals("application/pdf", launched?.type)
        assertEquals("sample.pdf", launched?.getStringExtra(Intent.EXTRA_TITLE))
        val uri = Uri.parse("content://documents.test/result")
        val bytes = java.io.ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(uri, bytes)
        ui.runOnIdle { registry.dispatchResult(request, Activity.RESULT_OK, Intent().setData(uri)) }
        ui.waitUntil(5000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast() != null
        }
        assertEquals("Saved", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        assertArrayEquals(source.readBytes(), bytes.toByteArray())
    }

    @Test fun cancelLeavesSourceAloneAndAllowsAnotherAction() {
        chat(document)
        hold()
        tap("Save")
        ui.runOnIdle { registry.dispatchResult(request, Activity.RESULT_CANCELED, null) }
        launched = null
        hold()
        tap("Save")
        assertTrue(source.isFile)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launched?.action)
    }

    @Test fun shareUsesOneReadableStreamAndNoText() {
        val photo = File(source.parentFile, "sample-photo.jpg")
        photo.parentFile!!.mkdirs()
        photo.outputStream().use {
            android.graphics.Bitmap.createBitmap(120, 80, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it)
        }
        chat(document.copy(name = "photo.jpg", mime = "image/jpeg", caption = "caption")) { photo }
        ui.waitUntil(5000) { ui.onAllNodesWithContentDescription("photo.jpg").fetchSemanticsNodes().isNotEmpty() }
        hold(ui.onNodeWithContentDescription("photo.jpg"))
        tap("Share")
        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/jpeg", send.type)
        assertFalse(send.hasExtra(Intent.EXTRA_TEXT))
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        val uri = requireNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals("content", uri.scheme)
        assertEquals("image/jpeg", app.contentResolver.getType(uri))
        assertEquals(uri, send.clipData!!.getItemAt(0).uri)
        assertEquals("photo.jpg", uri.getQueryParameter("displayName"))
        assertArrayEquals(photo.readBytes(), app.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
    }

    @Test fun voiceUsesReceivedFormatInsteadOfAssumingM4a() {
        val message = requireNotNull(GatewayProtocol.toMessage(JSONObject()
            .put("id", "sample").put("type", "message").put("kind", "voice")
            .put("name", "sample.ogg").put("mime", "audio/ogg")))
        chat(message.content)
        hold(ui.onNodeWithContentDescription("Play"))
        tap("Save")
        assertEquals("audio/ogg", launched?.type)
        assertEquals("sample.ogg", launched?.getStringExtra(Intent.EXTRA_TITLE))
    }

    @Test fun failedDownloadNeverOpensPickerOrChooser() {
        chat(document) { null }
        hold()
        tap("Save")
        hold()
        tap("Share")
        assertNull(launched)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun previewKeepsOpenWithAndHidesExportActions() {
        chat(document.copy(name = "sample.bin", mime = "application/octet-stream"))
        assertHidden()
        tap("sample.bin")
        ui.onNodeWithText("Open with").assertIsDisplayed()
        assertHidden()
        tap("Close")
        hold(ui.onNodeWithText("sample.bin"))
    }
}
