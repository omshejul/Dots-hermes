package app.dotshermes.ui.chat

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.exifinterface.media.ExifInterface
import app.dotshermes.AppContainer
import app.dotshermes.attach.Attachments
import app.dotshermes.attach.MAX_ATTACHMENT_BYTES
import app.dotshermes.attach.decodePreview
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CameraCaptureTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val sent = mutableListOf<Pair<Uri, String>>()
    private val ticks = mutableListOf<HapticFeedbackType>()
    private var request = -1
    private var unavailable = false
    private var grantOnRequest = false
    private lateinit var uri: Uri
    private val output get() = File(app.cacheDir, "camera/${uri.lastPathSegment}")
    private val registry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                     input: I, options: ActivityOptionsCompat?) {
            if (contract is ActivityResultContracts.RequestPermission) {
                assertEquals(Manifest.permission.CAMERA, input)
                dispatchResult(requestCode, grantOnRequest)
                return
            }
            val intent = contract.createIntent(app, input)
            assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, intent.action)
            uri = requireNotNull(intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java))
            assertEquals("content", uri.scheme)
            assertEquals("camera", uri.pathSegments.first())
            request = requestCode
            if (unavailable) throw ActivityNotFoundException()
        }
    }

    private fun chat(granted: Boolean = true, zen: Boolean = true): StateRestorationTester {
        AppContainer.init(app)
        // Each Robolectric application uses a different cache root under the same authority.
        app.contentResolver.acquireContentProviderClient("${app.packageName}.files")!!.close()
        if (granted) shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        else shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        val restoration = StateRestorationTester(rule)
        val haptics = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { ticks += hapticFeedbackType }
        }
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner, LocalHapticFeedback provides haptics) {
                DotsTheme(DotAppearance().palette, dark = true) {
                    ChatScreen(ChatUiState(), ConnectionState.Connected("test", 0), DotAppearance(zenMode = zen),
                        { error("Sent as text") }, { _, _ -> }, { _, _ -> }, { _, _ -> }, {},
                        VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, { _, _ -> }),
                        onSendFile = { file, caption, _, _, _, saved -> sent += file to caption; saved(true) })
                }
            }
        }
        return restoration
    }

    private fun launch(label: String = "Attachments and settings") {
        rule.onNodeWithContentDescription(label).performClick()
        rule.onNodeWithText("Camera").assertIsDisplayed().performClick()
        rule.waitForIdle()
    }

    private fun result(ok: Boolean, write: Boolean = ok) {
        if (write) {
            val picture = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            app.contentResolver.openOutputStream(uri)!!.use {
                assertTrue(picture.compress(Bitmap.CompressFormat.JPEG, 90, it))
            }
            ExifInterface(output).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
        }
        rule.runOnIdle {
            assertTrue(registry.dispatchResult(request, if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED, null))
        }
        if (ok && write) rule.waitUntil(5000) {
            rule.onAllNodesWithContentDescription("Send").fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()
    }

    @Test fun fullPhotoSurvivesRecreationAndUsesExistingCaptionAndImport() {
        val restore = chat()
        rule.onNode(hasSetTextAction()).performTextInput("Look")
        launch()
        assertTrue(output.isFile)
        ticks.clear()
        restore.emulateSavedInstanceStateRestore()
        result(true)
        rule.onNodeWithText("Photo").assertIsDisplayed()
        rule.onNode(hasSetTextAction()).assertTextEquals("Look").performTextInput(" here")
        assertTrue(sent.isEmpty())
        assertTrue(ticks.isEmpty())
        val size = output.length()
        rule.onNodeWithContentDescription("Send").performClick()
        assertEquals(listOf(HapticFeedbackType.TextHandleMove), ticks)
        assertEquals(uri to "Look here", sent.single())
        rule.onNode(hasSetTextAction()).assertTextEquals("")
        val imported = runBlocking { Attachments(app).import(uri) { fail() } }!!
        assertEquals("image/jpeg", imported.mime)
        assertEquals(size, imported.file.length())
        assertFalse(output.exists())
        val preview = decodePreview(imported.file)!!
        assertEquals(480, preview.width)
        assertEquals(640, preview.height)
    }

    @Test fun sendWithoutCaptionFromRegularMode() {
        chat(zen = false)
        launch("Suggestions")
        result(true)
        rule.onNodeWithText("Add a caption").assertIsDisplayed()
        rule.onNodeWithContentDescription("Send").performClick()
        assertEquals(uri to "", sent.single())
    }

    @Test fun cancellingEitherStepKeepsTextAndDeletesOutput() {
        chat()
        rule.onNode(hasSetTextAction()).performTextInput("Keep me")
        launch()
        result(false)
        assertFalse(output.exists())
        launch()
        result(true)
        rule.onNodeWithText("Close").performClick()
        rule.onNode(hasSetTextAction()).assertTextEquals("Keep me")
        assertFalse(output.exists())
        assertTrue(sent.isEmpty())
    }

    @Test fun deniedAccessKeepsDraftAndOffersSettings() {
        chat(granted = false)
        rule.onNode(hasSetTextAction()).performTextInput("Draft")
        launch()
        rule.onNodeWithText("Open settings").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNode(hasSetTextAction()).assertTextEquals("Draft")
        assertEquals(-1, request)
        assertTrue(sent.isEmpty())
    }

    @Test fun unavailableOrEmptyCameraNeverSends() {
        chat()
        unavailable = true
        launch()
        assertFalse(output.exists())
        unavailable = false
        launch()
        result(true, write = false)
        assertFalse(output.exists())
        rule.onNodeWithContentDescription("Send").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun permissionGrantOpensCameraAndOversizedShotKeepsDraft() {
        chat(granted = false)
        grantOnRequest = true
        rule.onNode(hasSetTextAction()).performTextInput("Keep this")
        launch()
        java.io.RandomAccessFile(output, "rw").use { it.setLength(MAX_ATTACHMENT_BYTES + 1) }
        result(true, write = false)
        rule.onNode(hasSetTextAction()).assertTextEquals("Keep this")
        assertFalse(output.exists())
        assertTrue(sent.isEmpty())
    }
}
