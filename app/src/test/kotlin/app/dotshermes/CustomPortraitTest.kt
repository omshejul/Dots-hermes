package app.dotshermes

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.GradientDrawable
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import app.dotshermes.ui.dot.HairStyle
import app.dotshermes.ui.dot.PaperFace
import app.dotshermes.ui.dot.PaperPose
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.hex
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CustomPortraitTest {
    private val app get() = RuntimeEnvironment.getApplication()

    // Regenerate the transparent launcher layers after editing the paper portrait.
    @Test fun renderLauncherHair() {
        val dir = java.io.File("build/launcher-hair").apply { mkdirs() }
        val side = 336
        val mismatches = mutableListOf<HairStyle>()
        for (style in HairStyle.entries) {
            val face = checkNotNull(PaperFace.create(app, "sky", side, style))
            val image = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            canvas.scale(side / 1254f, side / 1254f)
            face.drawForeground(canvas, PaperPose.Rest)
            dir.resolve("hair_${style.name.lowercase()}.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            LauncherIcon.sync(app, "sky", style)
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
            val entry = app.packageManager.queryIntentActivities(intent, 0).single().activityInfo
            val icon = app.getDrawable(entry.icon) as AdaptiveIconDrawable
            val inset = icon.foreground as android.graphics.drawable.InsetDrawable
            val packaged = (inset.drawable as android.graphics.drawable.BitmapDrawable).bitmap
            if (!image.sameAs(packaged)) mismatches += style
        }
        assertTrue("Refresh app/art/launcher-hair from build/launcher-hair for $mismatches", mismatches.isEmpty())
    }

    @Test fun instagramRampMatchesThePortraitBackground() {
        for (id in listOf("bubblegum", "grape", "#0cbdab")) {
            val ramp = LauncherIcon.portraitRamp(app, id)
            assertEquals(336 * 3, ramp.size)
            val face = requireNotNull(PaperFace.create(app, id, 336, HairStyle.SideKnot))
            val bitmap = Bitmap.createBitmap(336, 336, Bitmap.Config.ARGB_8888)
            face.draw(Canvas(bitmap), PaperPose.Rest)
            val pixel = bitmap.getPixel(168, 12)
            assertEquals(Color.red(pixel), ramp[36].toInt() and 255)
            assertEquals(Color.green(pixel), ramp[37].toInt() and 255)
            assertEquals(Color.blue(pixel), ramp[38].toInt() and 255)
            assertNotEquals(Color.BLACK, pixel)
        }
    }

    private fun gradient(id: String) =
        (LauncherIcon.drawable(app, id) as AdaptiveIconDrawable).background as GradientDrawable

    @Test fun brightColorsKeepTheirExactCenterAndPresetHexesMatchTheirSwatches() {
        for (id in listOf("#ffffff", "#0cbdab", "#0cbdac", "#ff003b")) {
            val base = Color.parseColor(id)
            val background = gradient(id)
            assertEquals(GradientDrawable.Orientation.TOP_BOTTOM, background.orientation)
            assertArrayEquals(intArrayOf(
                ColorUtils.blendARGB(base, Color.WHITE, .84f), base, ColorUtils.blendARGB(base, Color.BLACK, .20f),
            ), background.colors)
        }
        for (preset in DotPalettes.all) {
            val expected = if (preset == DotPalettes.Bubblegum) {
                intArrayOf(0xfffa7daf.toInt(), 0xffc42b70.toInt(), 0xffa51b57.toInt())
            } else intArrayOf(preset.light.toArgb(), preset.base.toArgb(), preset.deep.toArgb())
            assertArrayEquals(expected, gradient(preset.id).colors)
            assertArrayEquals(expected, gradient(preset.base.hex()).colors)
        }
    }

    @Test fun darkPortraitsLightTheHairWithoutChangingTheSelectedAccent() {
        for (id in listOf("#000000", "#121212", "#08042B", "#330000", "#003333", "#330033")) {
            val base = Color.parseColor(id)
            val (top, middle, bottom) = gradient(id).colors!!
            assertEquals(base, DotPalettes.fromId(id).base.toArgb())
            assertTrue(ColorUtils.calculateLuminance(top) > ColorUtils.calculateLuminance(middle))
            assertTrue(ColorUtils.calculateLuminance(middle) > ColorUtils.calculateLuminance(base))
            for (shift in listOf(0, 8, 16)) {
                assertTrue(abs((bottom shr shift and 255) - (base shr shift and 255)) <= 5)
            }
        }
        val (top, middle, bottom) = gradient("#000000").colors!!
        assertTrue(Color.red(top) in 120..145)
        assertTrue(Color.red(middle) in 85..105)
        assertEquals(Color.BLACK, bottom)
        assertTrue(Color.red(gradient("#330000").colors!![1]) > Color.green(gradient("#330000").colors!![1]))
    }

    @Test fun staticAndAnimatedPortraitsHaveCircularCustomBackings() {
        val side = 192
        for (id in listOf("#00CCA7", "#D82B44", "#000000", "#000033")) {
            val portrait = LauncherIcon.portrait(app, id, side)
            val face = requireNotNull(PaperFace.create(app, id, side, HairStyle.SideKnot))
            val animated = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            face.draw(Canvas(animated), PaperPose(blink = 1f))
            for (image in listOf(portrait, animated)) {
                assertEquals(Color.TRANSPARENT, image.getPixel(0, 0))
                // At the midpoint, the exposed strip beside the artwork is the center stop.
                val pixel = image.getPixel(4, side / 2)
                val base = gradient(id).colors!![1]
                assertEquals(255, Color.alpha(pixel))
                for (shift in listOf(0, 8, 16)) {
                    assertTrue("Expected $id, got ${pixel.toUInt().toString(16)}",
                        abs((pixel shr shift and 255) - (base shr shift and 255)) <= 3)
                }
            }
        }
    }
}
