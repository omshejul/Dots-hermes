package app.dotshermes

import android.app.Application
import android.content.Intent
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.GradientDrawable
import androidx.compose.ui.graphics.toArgb
import app.dotshermes.ui.AppearanceStore
import app.dotshermes.ui.theme.DotPalettes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32, 35], application = Application::class)
class LauncherIconTest {
    @Test fun launchUsesCircularBackgroundForEveryPalette() {
        val app = RuntimeEnvironment.getApplication()
        for (theme in listOf(R.style.LaunchSky, R.style.LaunchBubblegum, R.style.LaunchGrape,
            R.style.LaunchLime, R.style.LaunchSun, R.style.LaunchTangerine)) {
            val launch = android.view.ContextThemeWrapper(app, theme)
            val attr = android.util.TypedValue()
            org.junit.Assert.assertTrue(launch.theme.resolveAttribute(android.R.attr.windowSplashScreenAnimatedIcon, attr, true))
            val layers = launch.getDrawable(attr.resourceId) as android.graphics.drawable.LayerDrawable
            val background = layers.getDrawable(0) as android.graphics.drawable.InsetDrawable
            assertEquals(GradientDrawable.OVAL, (background.drawable as GradientDrawable).shape)
        }
    }

    @Test fun oneMatchingIconAfterEachChange() {
        val app = RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        val prefs = AppearanceStore(app)
        assertEquals(DotPalettes.Sky, prefs.state.value.palette)
        for (palette in listOf(DotPalettes.Sky) + DotPalettes.all + DotPalettes.Sky) {
            prefs.setPalette(palette)
            repeat(2) { LauncherIcon.sync(app, AppearanceStore(app).state.value.palette.id) }
            val entry = pm.queryIntentActivities(intent, 0).single().activityInfo
            assertEquals("app.dotshermes.Launcher_${palette.id}", entry.name)
            val icon = app.getDrawable(entry.icon) as AdaptiveIconDrawable
            val gradient = icon.background as GradientDrawable
            assertEquals(GradientDrawable.Orientation.TOP_BOTTOM, gradient.orientation)
            assertArrayEquals(intArrayOf(palette.light.toArgb(), palette.base.toArgb(), palette.deep.toArgb()), gradient.colors)
        }
    }
}
