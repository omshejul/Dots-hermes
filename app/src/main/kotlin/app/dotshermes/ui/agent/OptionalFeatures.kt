package app.dotshermes.ui.agent

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.ui.theme.Ink

@Composable
internal fun OptionalFeatures() {
    var open by rememberSaveable { mutableStateOf(false) }
    SettingsRow(Icons.Outlined.Tune, "Optional features", expanded = open) { open = !open }
    if (!open) return
    FeatureSwitch("voice_haptics", "Feel her voice", "Light taps as Menaka speaks on calls, on supported phones.")
    FeatureSwitch("goodbye", "Goodbye gesture")
    FeatureSwitch("ask_menaka", "Ask Menaka", component = "app.dotshermes.attach.AskMenakaActivity")
    FeatureSwitch("quick_capture", "Quick capture", component = "app.dotshermes.capture.QuickCaptureTile") {
        app.dotshermes.capture.AddCaptureTile()
    }
    FeatureSwitch("doodle_motion", "Doodle motion")
}

@Composable
private fun FeatureSwitch(key: String, label: String, hint: String? = null, component: String? = null,
                          whenEnabled: (@Composable () -> Unit)? = null) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("optional_features", Context.MODE_PRIVATE) }
    var enabled by remember(key) { mutableStateOf(prefs.getBoolean(key, true)) }
    Row(Modifier.fillMaxWidth().toggleable(enabled, role = Role.Switch) { next ->
        if (component != null) {
            val state = if (next) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            runCatching {
                context.packageManager.setComponentEnabledSetting(
                    ComponentName(context, component), state, PackageManager.DONT_KILL_APP)
            }.onFailure {
                Toast.makeText(context, "Couldn’t change $label", Toast.LENGTH_SHORT).show()
                return@toggleable
            }
        }
        prefs.edit().putBoolean(key, next).apply()
        enabled = next
    }.padding(start = 49.dp, end = 15.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(label, color = Ink.Primary, fontSize = 16.sp, lineHeight = 20.sp)
            if (hint != null) Text(hint, color = Ink.Secondary, fontSize = 13.sp, lineHeight = 17.sp)
        }
        Switch(enabled, onCheckedChange = null)
    }
    if (enabled) whenEnabled?.invoke()
}
