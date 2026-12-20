package app.dotshermes.device

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.text.DateFormat
import java.util.Date

@Composable
internal fun DeviceAccessDialog(agent: String, close: () -> Unit) {
    val context = LocalContext.current
    val access = remember(agent) { DeviceAccess(context, agent) }
    var revision by remember { mutableIntStateOf(0) }
    var requestingUsage by rememberSaveable(agent) { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun set(key: String, value: Boolean) {
        access.set(key, value)
        revision++
    }
    val permissions = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        set("location", context.hasLocation())
        if (!context.hasLocation()) error = "Location is off. You can allow it in Android settings."
    }
    LifecycleResumeEffect(agent) {
        if (requestingUsage) {
            set("usage", context.hasUsageAccess())
            requestingUsage = false
            if (!context.hasUsageAccess()) error = "Usage access is off. Select Menaka and allow usage access to enable it."
        }
        revision++
        onPauseOrDispose {}
    }
    val enabled = remember(revision, agent) {
        (DeviceAccess.sections + "background").filter { access.enabled(it) }.toSet()
    }
    fun change(key: String, value: Boolean) {
        error = null
        when {
            !value -> set(key, false)
            key == "location" && !context.hasLocation() ->
                permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            key == "usage" && !context.hasUsageAccess() -> {
                requestingUsage = true
                val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:" + context.packageName))
                runCatching { context.startActivity(intent) }.recoverCatching {
                    context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                }.onFailure {
                    requestingUsage = false
                    error = "Open Android settings and allow Usage access for Menaka."
                }
            }
            else -> set(key, true)
        }
    }

    AlertDialog(onDismissRequest = close, title = { Text("Device access") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Choose what Menaka can request. Shared details go to her server and AI model and may stay in conversation history.",
                    color = MaterialTheme.colorScheme.onSurface)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
                if (error != null) TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + context.packageName))) }
                }) { Text("Open Android settings") }
                @Composable fun option(key: String, title: String, detail: String) {
                    val checked = key in enabled
                    val last = access.lastShared(key)
                    HorizontalDivider(Modifier.padding(top = 8.dp))
                    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch) { change(key, it) }
                        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleSmall)
                            Text(detail, style = MaterialTheme.typography.bodySmall)
                            if (checked && ((key == "usage" && !context.hasUsageAccess()) ||
                                    (key == "location" && !context.hasLocation()))) {
                                Text("Android access missing. Switch off and back on to request it.",
                                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                            if (last > 0) Text("Last shared " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                .format(Date(last)), style = MaterialTheme.typography.labelSmall)
                        }
                        Switch(checked, onCheckedChange = null)
                    }
                }
                option("status", "Phone status", "Battery, network, sound, screen lock, last observed unlock, device and reminder settings.")
                option("usage", "App usage", "Current and recent apps, today’s screen time and time per app. Requires Android Usage access.")
                if (enabled.any { it in DeviceAccess.backgroundSections }) {
                    option("background", "While using other apps", "Allow enabled status and usage checks even when Menaka is in the background or the phone is locked.")
                }
                option("location", "Current location", "Share a fresh location while Menaka is open. Choose approximate or precise in Android.")
                option("places", "Saved places", "Include saved names and reminder details in device requests. Your existing location reminders keep working.")
                option("screen", "Screenshot requests", "Choose and approve one image each time. Menaka can’t watch your screen.")
            }
        },
        dismissButton = {
            if (enabled.isNotEmpty()) TextButton(onClick = {
                (DeviceAccess.sections + "background").forEach { set(it, false) }
                requestingUsage = false
                error = null
            }) { Text("Turn all off") }
        },
        confirmButton = { TextButton(onClick = close) { Text("Done") } })
}
