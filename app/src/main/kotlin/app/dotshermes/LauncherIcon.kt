package app.dotshermes

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import app.dotshermes.ui.theme.DotPalettes

internal object LauncherIcon {
    fun sync(context: Context, palette: String) {
        val pm = context.packageManager
        val target = DotPalettes.all.find { it.id == palette } ?: DotPalettes.Sky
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
