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

    private fun gradient(id: String) =
        (LauncherIcon.drawable(app, id) as AdaptiveIconDrawable).background as GradientDrawable

    @Test fun typedColorsKeepTheirExactCenterAndPresetHexesMatchTheirSwatches() {
        for (id in listOf("#000000", "#ffffff", "#0cbdab", "#0cbdac", "#ff003b")) {
            val base = Color.parseColor(id)
            val background = gradient(id)
            assertEquals(GradientDrawable.Orientation.TOP_BOTTOM, background.orientation)
            assertArrayEquals(intArrayOf(
                ColorUtils.blendARGB(base, Color.WHITE, .84f), base, ColorUtils.blendARGB(base, Color.BLACK, .20f),
            ), background.colors)
        }
        for (preset in DotPalettes.all) {
            val expected = intArrayOf(preset.light.toArgb(), preset.base.toArgb(), preset.deep.toArgb())
            assertArrayEquals(expected, gradient(preset.id).colors)
            assertArrayEquals(expected, gradient(preset.base.hex()).colors)
        }
    }

    @Test fun staticAndAnimatedPortraitsHaveCircularCustomBackings() {
        val side = 192
        for (id in listOf("#00CCA7", "#D82B44")) {
            val portrait = LauncherIcon.portrait(app, id, side)
            val face = requireNotNull(PaperFace.create(app, id, side, HairStyle.SideKnot))
            val animated = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            face.draw(Canvas(animated), PaperPose(blink = 1f))
            for (image in listOf(portrait, animated)) {
                assertEquals(Color.TRANSPARENT, image.getPixel(0, 0))
                // At the midpoint, the exposed strip beside the artwork is the center stop.
                val pixel = image.getPixel(4, side / 2)
                val base = Color.parseColor(id)
                assertEquals(255, Color.alpha(pixel))
                for (shift in listOf(0, 8, 16)) {
                    assertTrue("Expected $id, got ${pixel.toUInt().toString(16)}",
                        abs((pixel shr shift and 255) - (base shr shift and 255)) <= 3)
                }
            }
        }
    }
}
