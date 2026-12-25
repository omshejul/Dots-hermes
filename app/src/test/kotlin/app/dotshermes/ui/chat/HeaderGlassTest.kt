package app.dotshermes.ui.chat

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color.red
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.dotshermes.AppContainer
import app.dotshermes.LauncherIcon
import app.dotshermes.data.model.*
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.components.ProfilePortrait
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.dot.HairStyle
import app.dotshermes.ui.dot.LocalHairStyle
import app.dotshermes.ui.dot.PaperFace
import app.dotshermes.ui.dot.PaperPose
import androidx.compose.runtime.CompositionLocalProvider
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import java.io.File
import java.time.Instant
import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeaderGlassTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun chatAndSettingsMatchBaseArtWithoutHairStyling() = comparePortraits(null)

    @Test fun chatAndSettingsMatchTheEnabledLauncherAcrossAccentChanges() =
        comparePortraits(HairStyle.HighLoop, launcher = true)

    @Test fun chatAndSettingsShowTheSameHairAcrossAccentChanges() = comparePortraits(HairStyle.Jasmine)

    private fun comparePortraits(style: HairStyle?, launcher: Boolean = false) {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        var look by mutableStateOf(DotAppearance())
        rule.setContent {
            DotsTheme(look.palette, dark = look.zenMode) {
                CompositionLocalProvider(LocalHairStyle provides style) {
                    Box(Modifier.fillMaxSize()) {
                        ChatScreen(ChatUiState(), ConnectionState.Connected("test", 31), look, {}, {_,_->}, {_,_->},
                            {_,_->}, {}, VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, {_,_->}))
                        ProfilePortrait("Menaka", look, 72.dp, Modifier.align(Alignment.Center).width(72.dp).testTag("profile"))
                    }
                }
            }
        }
        val custom = listOf("#00CCCC", "#000000", "#330000").map(DotPalettes::fromId)
        for ((index, palette) in (DotPalettes.all + custom).withIndex()) {
            rule.runOnIdle { look = look.copy(palette = palette, zenMode = index % 2 == 0) }
            val enabledIcon = if (launcher) {
                LauncherIcon.sync(app, palette.id, requireNotNull(style))
                val entry = app.packageManager.queryIntentActivities(intent, 0).single().activityInfo
                requireNotNull(app.getDrawable(entry.icon))
            } else null
            val screen = snapshot("portrait-${palette.id}")
            fun compare(node: SemanticsNodeInteraction) {
                val bounds = node.fetchSemanticsNode().boundsInWindow
                val size = bounds.width.toInt()
                val icon = when {
                    enabledIcon != null -> enabledIcon.toBitmap(size, size)
                    style == null -> LauncherIcon.drawable(app, palette.id).toBitmap(size, size)
                    else -> Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
                        val portrait = requireNotNull(PaperFace.create(app, palette.id, size, style))
                        portrait.draw(android.graphics.Canvas(this), PaperPose.Rest)
                    }
                }
                // Ignore anti-aliased edges, the shadow and the overlapping name pill.
                val radius = size / 2.0
                var samples = 0
                var totalError = 0
                var outliers = 0
                for (y in 0 until size - 10) for (x in 0 until size) {
                    val distance = hypot(x + 0.5 - radius, y + 0.5 - radius)
                    val actual = screen.getPixel(bounds.left.toInt() + x, bounds.top.toInt() + y)
                    if (distance < radius - 1) {
                        val expected = icon.getPixel(x, y)
                        if (style == null) assertEquals("${palette.id} at ($x,$y)", expected, actual)
                        else {
                            // HWUI can round the shader's filtered texture differently from a bitmap canvas.
                            val error = listOf(0, 8, 16).maxOf { shift ->
                                kotlin.math.abs(((actual shr shift) and 255) - ((expected shr shift) and 255))
                            }
                            samples++
                            totalError += error
                            if (error > 16) outliers++
                        }
                    } else if (distance > radius + 2) {
                        assertNotEquals("Square corner at ($x,$y)", icon.getPixel(x, y), actual)
                    }
                }
                if (style != null) {
                    val detail = "${palette.id} $size samples=$samples accumulated error=$totalError outliers=$outliers"
                    // The launcher downsamples a 336px raster, while Compose draws eyes and lips
                    // at the final size. CustomPortraitTest also verifies the source pixels exactly.
                    if (launcher) assertTrue(detail, samples > 0 && totalError < 6 * samples && outliers * 12 < samples)
                    else assertTrue(detail, samples > 0 && totalError < 3 * samples && outliers * 50 < samples)
                }
            }
            compare(rule.onNodeWithContentDescription("Menaka"))
            compare(rule.onNodeWithTag("profile"))
        }
    }

    @Test fun messagesSoftenAboveEyesAndBelowPillCenterWithoutDarkening() {
        rule.setContent {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Canvas(Modifier.fillMaxSize().chatGlass(43.dp, 154.dp, rememberGraphicsLayer()) { 750 }) {
                    for (x in 0 until size.width.toInt() step 4) {
                        drawRect(Color.White, Offset(x.toFloat(), 0f), Size(2f, size.height))
                    }
                }
            }
        }
        val bitmap = snapshot("header-stripes")
        fun intensity(x: Int, y: Int) = red(bitmap.getPixel(x, y))
        assertEquals(0, intensity(80, 12))
        assertTrue("Blur should reach the space between stripes", intensity(82, 55) > 10)
        assertTrue(intensity(80, 55) < intensity(80, 77))
        assertTrue(intensity(82, 760) in 5 until intensity(82, 780))
        assertTrue(intensity(82, 790) > 100)
        for (y in listOf(760, 780, 790)) {
            assertTrue(intensity(80, y) + intensity(82, y) in 248..262)
        }
        for (y in listOf(81, 82, 100, 130, 500, 749)) {
            assertEquals(255, intensity(80, y))
            assertEquals(0, intensity(82, y))
        }
    }

    @Test fun floatingProfileKeepsItsActionsWhileScrolling() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        var zen by mutableStateOf(true)
        var profile = 0
        var switch = 0
        val messages = (1..40).map {
            ChatMessage("id$it", if (it % 2 == 0) Sender.User else Sender.Agent,
                MessageContent.Text("A message passing under the header $it"), Instant.now())
        }
        rule.setContent {
            val look = DotAppearance(zenMode = zen)
            DotsTheme(look.palette, dark = zen) {
                val state = ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle, zenMode = zen),
                    messageCount = messages.size)
                ChatScreen(state, ConnectionState.Connected("test", 31), look, {}, {_,_->}, {_,_->}, {_,_->},
                    { profile++ }, VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, {_,_->}),
                    onOpenAgents = { switch++ })
            }
        }
        val title = rule.onNodeWithText("Menaka")
        rule.onNodeWithText("Online").assertDoesNotExist()
        title.performClick()
        assertEquals(1, profile)
        val bounds = title.getUnclippedBoundsInRoot()
        snapshot("header-dark")
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(16)
        assertEquals(bounds, title.getUnclippedBoundsInRoot())
        rule.runOnIdle { zen = false }
        title.performClick()
        assertEquals(1, switch)
        assertEquals(1, profile)
        rule.onNodeWithContentDescription("Menaka").performClick()
        assertEquals(2, profile)
        snapshot("header-light")
    }

    private fun snapshot(label: String): Bitmap {
        // PixelCopy exercises the RenderEffect path that a software Canvas skips.
        val image = rule.runOnIdle {
            val window = rule.activity.window
            val view = window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(window, bitmap, { assertEquals(PixelCopy.SUCCESS, it) }, Handler(Looper.getMainLooper()))
            bitmap
        }
        rule.waitForIdle()
        File("build/zen-previews").apply { mkdirs() }.resolve("$label.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        return image
    }
}
