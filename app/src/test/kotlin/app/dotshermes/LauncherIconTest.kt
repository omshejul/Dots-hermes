package app.dotshermes

import android.app.Application
import android.content.Intent
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.GradientDrawable
import androidx.compose.ui.graphics.toArgb
import app.dotshermes.ui.AppearanceStore
import app.dotshermes.ui.dot.HairStyle
import java.time.LocalDateTime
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
    @Test fun launcherWaitsUntilTheLastCallActivityCloses() {
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        fun active() = app.packageManager.queryIntentActivities(intent, 0).single().activityInfo.name
        val previous = active()
        val style = HairStyle.entries.first()
        LauncherIcon.callOpened()
        try {
            LauncherIcon.callOpened()
            LauncherIcon.callClosed()
            LauncherIcon.sync(app, "sky", style)
            assertEquals(previous, active())
        } finally {
            LauncherIcon.callClosed()
        }
        LauncherIcon.sync(app, "sky", style)
        assertEquals("app.dotshermes.Launcher_sky_${style.name.lowercase()}", active())
    }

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
            assertEquals("app.dotshermes.Launcher_${palette.id}_${HairStyle.current().name.lowercase()}", entry.name)
            val icon = app.getDrawable(entry.icon) as AdaptiveIconDrawable
            val gradient = icon.background as GradientDrawable
            assertEquals(GradientDrawable.Orientation.TOP_BOTTOM, gradient.orientation)
            val stops = if (palette == DotPalettes.Bubblegum) {
                intArrayOf(0xfffa7daf.toInt(), 0xffc42b70.toInt(), 0xffa51b57.toInt())
            } else intArrayOf(palette.light.toArgb(), palette.base.toArgb(), palette.deep.toArgb())
            assertArrayEquals(stops, gradient.colors)
        }
    }

    @Test fun weeklyHairReplacesTheLegacyIconAndKeepsOneLauncher() {
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        fun active() = app.packageManager.queryIntentActivities(intent, 0).single().activityInfo
        assertEquals("app.dotshermes.Launcher_sky", active().name)
        val six = LocalDateTime.parse("2026-03-09T06:00")
        val icons = HairStyle.entries.indices.map { index ->
            val start = six.plusWeeks(index.toLong())
            val style = HairStyle.current(start)
            assertEquals(HairStyle.on(start.toLocalDate().minusDays(1)), HairStyle.current(start.minusNanos(1)))
            LauncherIcon.sync(app, "sky", style)
            val entry = active()
            assertEquals("app.dotshermes.Launcher_sky_${style.name.lowercase()}", entry.name)
            val icon = app.getDrawable(entry.icon) as AdaptiveIconDrawable
            val inset = icon.foreground as android.graphics.drawable.InsetDrawable
            val bitmap = inset.drawable as android.graphics.drawable.BitmapDrawable
            assertEquals(336, bitmap.bitmap.width)
            entry.icon
        }
        assertEquals(HairStyle.entries.size, icons.distinct().size)
    }

    @Test fun customColorsSwitchTheExistingIconAndSplashTogether() {
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        val prefs = AppearanceStore(app)
        for (id in listOf("#000000", "#1A1A1A", "#000033", "#330000", "#003333", "#FFFFFF",
            "#FF0000", "#00FF00", "#0066CC", "#0CBDAB", "#0CBDAC", "#C42B70", "sky")) {
            val expected = DotPalettes.iconFor(id)
            if (id in launcherShades) assertEquals(id, expected.id)
            if (id.startsWith("#0CBD")) org.junit.Assert.assertTrue(expected.custom)
            prefs.setPalette(DotPalettes.fromId(id))
            val stored = AppearanceStore(app).state.value.palette.id
            assertEquals(id, stored)
            repeat(2) { LauncherIcon.sync(app, stored) }
            val entry = app.packageManager.queryIntentActivities(intent, 0).single().activityInfo
            val icon = app.getDrawable(entry.icon) as AdaptiveIconDrawable
            val colors = (icon.background as GradientDrawable).colors!!
            val portrait = LauncherIcon.drawable(app, expected.id) as AdaptiveIconDrawable
            assertArrayEquals((portrait.background as GradientDrawable).colors, colors)
            if (id == "#000000") assertEquals(android.graphics.Color.BLACK, colors.last())
            val launch = android.view.ContextThemeWrapper(app, LauncherIcon.splashTheme(stored))
            val attr = android.util.TypedValue()
            org.junit.Assert.assertTrue(launch.theme.resolveAttribute(android.R.attr.windowSplashScreenAnimatedIcon, attr, true))
            val layers = launch.getDrawable(attr.resourceId) as android.graphics.drawable.LayerDrawable
            val background = layers.getDrawable(0) as android.graphics.drawable.InsetDrawable
            val splash = background.drawable as GradientDrawable
            assertEquals(GradientDrawable.OVAL, splash.shape)
            if (expected.id == DotPalettes.Bubblegum.id) {
                // The splash has no extra launcher parallax area.
                assertArrayEquals(intArrayOf(0xffe96499.toInt(), 0xffc42b70.toInt(), 0xffb02160.toInt()), splash.colors)
            } else assertArrayEquals(colors, splash.colors)
        }
    }
}
