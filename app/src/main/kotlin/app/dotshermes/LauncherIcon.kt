package app.dotshermes

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.graphics.drawable.toBitmap
import app.dotshermes.ui.dot.HairStyle
import app.dotshermes.ui.theme.DotPalettes

internal object LauncherIcon {
    // Keep the launcher's gradient and foreground insets even when the device uses a square mask.
    internal fun drawable(context: Context, palette: String): android.graphics.drawable.Drawable {
        val selected = DotPalettes.fromId(palette)
        // A typed preset hex should look identical to its swatch.
        val preset = DotPalettes.all.firstOrNull { it.base == selected.base }
        if (preset == null) {
            val stops = PortraitGradient.colors(selected.base.toArgb())
            return AdaptiveIconDrawable(
                GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, stops),
                requireNotNull(context.getDrawable(R.drawable.ic_launcher_foreground)),
            )
        }
        val icon = when (preset.id) {
            DotPalettes.Bubblegum.id -> R.mipmap.ic_launcher_bubblegum
            DotPalettes.Tangerine.id -> R.mipmap.ic_launcher_tangerine
            DotPalettes.Grape.id -> R.mipmap.ic_launcher_grape
            DotPalettes.Lime.id -> R.mipmap.ic_launcher_lime
            DotPalettes.Sun.id -> R.mipmap.ic_launcher_sun
            else -> R.mipmap.ic_launcher
        }
        return requireNotNull(context.getDrawable(icon))
    }

    // Send only the visible gradient, never a screenshot or a user-supplied image.
    fun portraitRamp(context: Context, palette: String): ByteArray {
        val icon = drawable(context, palette) as AdaptiveIconDrawable
        icon.setBounds(0, 0, 336, 336)
        val strip = Bitmap.createBitmap(1, 336, Bitmap.Config.ARGB_8888)
        icon.background.draw(android.graphics.Canvas(strip).apply { translate(-168f, 0f) })
        return ByteArray(336 * 3) { i ->
            (strip.getPixel(0, i / 3) ushr (16 - 8 * (i % 3))).toByte()
        }
    }

    fun portrait(context: Context, palette: String, size: Int): Bitmap {
        val bitmap = drawable(context, palette).toBitmap(size, size)
        return RoundedBitmapDrawableFactory.create(context.resources, bitmap).apply {
            isCircular = true
        }.toBitmap(size, size)
    }

    fun splashTheme(palette: String): Int = when (val shade = DotPalettes.iconFor(palette).id) {
        "sky" -> R.style.LaunchSky
        "bubblegum" -> R.style.LaunchBubblegum
        "grape" -> R.style.LaunchGrape
        "lime" -> R.style.LaunchLime
        "sun" -> R.style.LaunchSun
        "tangerine" -> R.style.LaunchTangerine
        else -> launcherShades.getValue(shade)
    }

    private const val PREFIX = "app.dotshermes.Launcher_"

    // Disabling the launching alias can remove the task on Android 16. A call
    // is still in use behind another app while the user shares their screen.
    private var callActivities = 0
    @Synchronized fun callOpened() { callActivities++ }
    @Synchronized fun callClosed() { callActivities-- }

    // Some launchers close a visible activity if its alias changes.
    fun refreshInBackground(context: Context) {
        if (AppContainer.inForeground) return
        try {
            sync(context, AppContainer.agents.activeAppearance.value.palette.id)
        } catch (e: RuntimeException) {
            android.util.Log.w("Menaka", "Launcher update deferred", e)
        }
    }

    @Synchronized fun sync(context: Context, palette: String, style: HairStyle = HairStyle.current()) {
        if (callActivities > 0) return
        val pm = context.packageManager
        val shade = DotPalettes.iconFor(palette)
        val suffix = if (shade.custom) "rgb_" + shade.id.drop(1).lowercase() else shade.id
        val target = ComponentName(context, PREFIX + suffix + "_" + style.name.lowercase())
        // Query only enabled launchers. This also heals an interrupted pre-33 switch.
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        val active = pm.queryIntentActivities(intent, 0).mapNotNull {
            val name = it.activityInfo.name
            if (name.startsWith(PREFIX)) ComponentName(context, name) else null
        }.toSet()
        val changes = buildList {
            if (target !in active) add(target to PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
            for (old in active - target) add(old to PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
        }
        if (changes.isEmpty()) return
        val flags = PackageManager.DONT_KILL_APP
        if (Build.VERSION.SDK_INT >= 33) {
            pm.setComponentEnabledSettings(changes.map { (component, state) ->
                PackageManager.ComponentEnabledSetting(component, state, flags)
            })
        } else {
            // The replacement always comes first, so a launch target remains available.
            changes.forEach { (component, state) -> pm.setComponentEnabledSetting(component, state, flags) }
        }
    }
}
