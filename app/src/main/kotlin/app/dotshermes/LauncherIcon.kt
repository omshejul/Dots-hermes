package app.dotshermes

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.graphics.drawable.toBitmap
import app.dotshermes.ui.theme.DotPalettes

internal object LauncherIcon {
    // Keep the launcher's gradient and foreground insets even when the device uses a square mask.
    internal fun drawable(context: Context, palette: String): android.graphics.drawable.Drawable {
        val icon = when (DotPalettes.iconFor(palette).id) {
            DotPalettes.Bubblegum.id -> R.mipmap.ic_launcher_bubblegum
            DotPalettes.Tangerine.id -> R.mipmap.ic_launcher_tangerine
            DotPalettes.Grape.id -> R.mipmap.ic_launcher_grape
            DotPalettes.Lime.id -> R.mipmap.ic_launcher_lime
            DotPalettes.Sun.id -> R.mipmap.ic_launcher_sun
            else -> R.mipmap.ic_launcher
        }
        return requireNotNull(context.getDrawable(icon))
    }

    fun portrait(context: Context, palette: String, size: Int): Bitmap {
        val bitmap = drawable(context, palette).toBitmap(size, size)
        return RoundedBitmapDrawableFactory.create(context.resources, bitmap).apply {
            isCircular = true
        }.toBitmap(size, size)
    }

    fun sync(context: Context, palette: String) {
        val pm = context.packageManager
        val target = DotPalettes.iconFor(palette)
        val changes = DotPalettes.all.mapNotNull { color ->
            val component = ComponentName(context, "app.dotshermes.Launcher_${color.id}")
            val enabled = when (pm.getComponentEnabledSetting(component)) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> color == DotPalettes.Sky
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                else -> false
            }
            if (enabled == (color == target)) null else component to
                if (color == target) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        if (changes.isEmpty()) return
        val flags = PackageManager.DONT_KILL_APP
        if (Build.VERSION.SDK_INT >= 33) {
            pm.setComponentEnabledSettings(changes.map { (component, state) ->
                PackageManager.ComponentEnabledSetting(component, state, flags)
            })
        } else {
            // Always enable the replacement before disabling the previous launcher.
            changes.sortedBy { it.second != PackageManager.COMPONENT_ENABLED_STATE_ENABLED }
                .forEach { (component, state) -> pm.setComponentEnabledSetting(component, state, flags) }
        }
    }
}
