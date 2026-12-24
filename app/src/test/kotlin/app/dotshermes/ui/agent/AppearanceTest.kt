package app.dotshermes.ui.agent

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import app.dotshermes.AppContainer
import app.dotshermes.data.model.AgentProfile
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.ui.AppearanceStore
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.components.PortraitViewer
import app.dotshermes.ui.components.GroupedCard
import app.dotshermes.ui.chat.ChatDoodles
import app.dotshermes.ui.theme.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppearanceTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var view: View

    @Test fun optionalFeaturesDefaultOnAndRememberVoiceChoice() {
        rule.setContent { DotsTheme(DotPalettes.Sky) { Column { OptionalFeatures() } } }
        val header = rule.onNodeWithText("Optional features")
        header.performClick()
        listOf("Feel her voice", "Goodbye gesture", "Ask Menaka", "Quick capture", "Doodle motion")
            .forEach { rule.onNodeWithText(it).assertIsOn() }
        val tile = rule.onNodeWithText("Add to Quick Settings")
        tile.assertExists()
        rule.onNodeWithText("Quick capture").performClick()
        tile.assertDoesNotExist()
        rule.onNodeWithText("Quick capture").performClick()
        tile.assertExists()
        rule.onNodeWithText("Feel her voice").performClick()
        header.performClick()
        rule.onNodeWithText("Feel her voice").assertDoesNotExist()
        header.performClick()
        rule.onNodeWithText("Feel her voice").assertIsOff()
        assertFalse(app.getSharedPreferences("optional_features", 0).getBoolean("voice_haptics", true))
    }

    @Test fun presetsAndCustomColorsSurviveRestartAndInvalidSettingsFallBack() {
        val prefs = app.getSharedPreferences("look", 0)
        prefs.edit().putString("palette", "grape").apply()
        val store = AppearanceStore(app, "look")
        assertEquals(DoodleDensity.Dense, store.state.value.doodles)
        assertEquals(DotPalettes.Grape, store.state.value.palette)
        store.setPalette(DotPalettes.fromId("#0cbdab"))
        store.setDoodles(DoodleDensity.Light)
        val restored = AppearanceStore(app, "look")
        assertEquals("#0CBDAB", restored.state.value.palette.id)
        assertEquals(0xFF0CBDAB.toInt(), restored.state.value.palette.base.toArgb())
        assertEquals(DoodleDensity.Light, restored.state.value.doodles)
        assertEquals(DoodleDensity.Dense, AppearanceStore(app, "other").state.value.doodles)
        restored.forget()
        assertEquals(DotPalettes.Sky, AppearanceStore(app, "look").state.value.palette)
        assertEquals(DoodleDensity.Dense, AppearanceStore(app, "look").state.value.doodles)
        prefs.edit().putString("palette", "#ff335522").putString("doodles", "unknown").apply()
        assertEquals(DotPalettes.Sky, AppearanceStore(app, "look").state.value.palette)
        assertEquals(DoodleDensity.Dense, AppearanceStore(app, "look").state.value.doodles)
    }

    @Test fun readableTextAndConsistentPortraitsForCustomColors() {
        for (hex in listOf("#000000", "#FFFFFF", "#777777", "#F3EEAA", "#001122", "#9B22AC")) {
            val palette = DotPalettes.fromId(hex)
            assertEquals(hex, palette.base.hex())
            assertTrue(ColorUtils.calculateContrast(palette.onBase.toArgb(), palette.base.toArgb()) >= 4.5)
            for (dark in listOf(false, true)) {
                val accent = palette.base.readableAccent(dark)
                val surface = if (dark) 0xFF26262B.toInt() else 0xFFF2F2F6.toInt()
                assertTrue(ColorUtils.calculateContrast(accent.toArgb(), surface) >= 4.5)
            }
        }
        for (preset in DotPalettes.all) assertEquals(preset, DotPalettes.iconFor(preset.base.hex()))
    }

    @Test fun densityReallyChangesTheWallpaper() {
        var current by mutableStateOf(DoodleDensity.Dense)
        rule.setContent {
            view = LocalView.current
            DotsTheme(DotPalettes.Sky) {
                Box(Modifier.fillMaxSize().background(Ink.Surface)) { ChatDoodles(current) }
            }
        }
        val coverage = DoodleDensity.entries.map { choice ->
            rule.runOnIdle { current = choice }
            val image = snapshot("doodles-$choice")
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            pixels.count { it != android.graphics.Color.WHITE }
        }
        assertTrue(coverage[1] > coverage[0] * 1.25)
        assertTrue(coverage[2] > coverage[1] * 1.25)
    }

    @Test fun compactLightPickerAtLargeFont() {
        var palette by mutableStateOf(DotPalettes.fromId("#EF45AD"))
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, 1.3f)) {
                DotsTheme(palette) {
                    Column(Modifier.width(320.dp).background(Ink.Grouped).padding(16.dp)) {
                        GroupedCard {
                            AccentPicker(palette) { palette = it }
                            DoodlePicker(DoodleDensity.Dense) {}
                        }
                    }
                }
            }
        }
        rule.onNodeWithText("Dense").assertIsSelected()
        snapshot("compact-pickers")
        rule.onNodeWithContentDescription("Custom color").performClick()
        rule.onNodeWithText("Apply").assertIsDisplayed()
        snapshot("compact-editor", org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView)
        rule.onNodeWithText("Cancel").performClick()
        assertEquals("#EF45AD", palette.id)
    }

    @Test fun openingThePortraitAnimatesHerExpressionAndReopeningChangesIt() {
        var visit by mutableIntStateOf(0)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            DotsTheme(DotPalettes.Sky) {
                key(visit) { PortraitViewer(DotAppearance(), visit) {} }
            }
        }
        fun face(label: String): Bitmap {
            val window = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!
            val portrait = snapshot(label, window.decorView)
            val side = minOf(portrait.width, portrait.height) - 48 // 24 dp inset on each side at mdpi
            return Bitmap.createBitmap(portrait, portrait.width / 2 - side / 5,
                portrait.height / 2 + side / 5, side / 5, side / 10)
        }
        rule.mainClock.advanceTimeByFrame()
        val initial = face("portrait-rest")
        rule.mainClock.advanceTimeBy(480)
        val smiling = face("portrait-smile")
        assertFalse(initial.sameAs(smiling))
        rule.runOnIdle { visit++ }
        // Let the second dialog attach and draw before advancing its own animation.
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        rule.mainClock.advanceTimeByFrame()
        assertTrue(initial.sameAs(face("portrait-reopened")))
        rule.mainClock.advanceTimeBy(480)
        val playful = face("portrait-playful")
        assertFalse(initial.sameAs(playful))
        assertFalse(smiling.sameAs(playful))
    }

    @Test fun editNameAndCancel() {
        AppContainer.init(app)
        val store = AppearanceStore(app, "edit-profile")
        rule.setContent {
            view = LocalView.current
            val look by store.state.collectAsState()
            DotsTheme(look.palette, dark = true) {
                Box(Modifier.fillMaxSize().background(Ink.Grouped).verticalScroll(rememberScrollState()).padding(16.dp)) {
                    AgentSettings(AgentProfile("Menaka", ""), ConnectionState.Connected("test", 1), look,
                        store::setName, {}, {}, store::setPalette, "1", "Check for updates", {}, {}, store::setDoodles)
                }
            }
        }
        rule.onNodeWithText("Menaka").performClick()
        rule.onNode(hasSetTextAction()).performTextReplacement("Mena")
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Menaka").assertIsDisplayed().performClick()
        rule.onNode(hasSetTextAction()).performTextReplacement("Mena")
        rule.onNodeWithText("Save").performClick()
        rule.onNodeWithText("Mena").assertIsDisplayed()
        assertEquals("Mena", store.state.value.name)
    }

    @Test fun customColorAndDoodleSettings() {
        AppContainer.init(app)
        val store = AppearanceStore(app, "pickers")
        rule.setContent {
            view = LocalView.current
            val look by store.state.collectAsState()
            DotsTheme(look.palette, dark = true) {
                Box(Modifier.fillMaxSize().background(Ink.Grouped).verticalScroll(rememberScrollState()).padding(16.dp)) {
                    AgentSettings(AgentProfile("Menaka", ""), ConnectionState.Connected("test", 1), look,
                        store::setName, {}, {}, store::setPalette, "1", "Check for updates", {}, {}, store::setDoodles)
                }
            }
        }
        rule.onNodeWithContentDescription("View portrait").performClick()
        rule.onNodeWithContentDescription("Menaka portrait").assertIsDisplayed()
            .assertWidthIsEqualTo(312.dp).assertHeightIsEqualTo(312.dp)
        snapshot("full-portrait", org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView)
        rule.onNodeWithContentDescription("Close").performClick()
        rule.onNodeWithContentDescription("Menaka portrait").assertDoesNotExist()
        rule.onNodeWithText("Reminders").performClick()
        rule.onNodeWithText("Loading scheduled reminders…").assertExists()
        rule.onNodeWithText("Done").performClick()
        rule.onNodeWithText("Dense").assertDoesNotExist()
        rule.onNodeWithText("Appearance").performClick()
        rule.onNodeWithText("Dense").performScrollTo().assertIsSelected()
        rule.onNodeWithText("Medium").performClick().assertIsSelected()
        assertEquals(DoodleDensity.Medium, AppearanceStore(app, "pickers").state.value.doodles)
        val edit = rule.onNodeWithContentDescription("Custom color")
        edit.performClick()
        val hex = rule.onNode(hasSetTextAction() and hasText("Hex color"))
        hex.performTextReplacement("#12GG88")
        rule.onNodeWithText("Apply").assertIsNotEnabled()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(DotPalettes.Sky, store.state.value.palette)
        edit.performClick()
        rule.onNodeWithContentDescription("Hue").performSemanticsAction(SemanticsActions.SetProgress) { it(120f) }
        rule.onNodeWithContentDescription("Saturation and brightness").performTouchInput {
            swipe(center, topRight)
        }
        rule.onNodeWithText("Apply").performClick()
        val green = store.state.value.palette.base
        assertTrue(green.green > .95f && green.red < .05f && green.blue < .05f)
        edit.performClick()
        hex.performTextReplacement("#09cbbc")
        rule.waitForIdle()
        snapshot("color-editor", org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView)
        rule.onNodeWithText("Apply").performClick()
        rule.onNodeWithText("#09CBBC").assertIsDisplayed()
        assertEquals("#09CBBC", AppearanceStore(app, "pickers").state.value.palette.id)
        snapshot("custom-accent")
        rule.onNodeWithContentDescription("Grape").performClick().assertIsSelected()
        assertEquals(DotPalettes.Grape, AppearanceStore(app, "pickers").state.value.palette)
    }

    private fun snapshot(label: String, view: View = this.view): Bitmap {
        val image = rule.runOnIdle {
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File("build/zen-previews").apply { mkdirs() }.resolve("$label.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        return image
    }
}
