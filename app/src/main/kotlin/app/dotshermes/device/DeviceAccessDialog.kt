package app.dotshermes.device

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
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
internal fun DeviceAccessDialog(agent: String, setup: Boolean = false, close: () -> Unit) {
    val context = LocalContext.current
    val access = remember(agent) { DeviceAccess(context, agent) }
    val callsOnly = remember(agent, setup) { setup && access.setupOptions() == setOf("calls") }
    var revision by remember { mutableIntStateOf(0) }
    var selected by rememberSaveable(agent) {
        mutableStateOf(if (callsOnly) listOf("calls") else DeviceAccess.options.toList() - "calls")
    }
    var requesting by rememberSaveable(agent) { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun set(key: String, value: Boolean) {
        access.set(key, value)
        PhoneHistory.observe(context, agent)
        revision++
    }

    fun finishSetup() {
        val granted = selected.toMutableSet()
        val missing = mutableListOf<String>()
        if ("location" in granted && !context.hasLocation()) {
            granted.remove("location")
            missing.add("Location")
        }
        if ("usage" in granted && !context.hasUsageAccess()) {
            granted.remove("usage")
            missing.add("App usage")
        }
        if ("calls" in granted && !context.hasCallAccess()) {
            granted.remove("calls")
            missing.add("Call checks")
        }
        access.finishSetup(granted)
        PhoneHistory.observe(context, agent)
        if (missing.isNotEmpty()) {
            Toast.makeText(context, missing.joinToString(" and ") +
                " stayed off. You can change this in Settings > Device access.", Toast.LENGTH_LONG).show()
        }
        close()
    }

    // Android's Usage access screen can return RESULT_CANCELED even after a grant.
    val usageSettings = rememberLauncherForActivityResult(StartActivityForResult()) {
        requesting = false
        if (setup) finishSetup() else {
            val allowed = context.hasUsageAccess()
            set("usage", allowed)
            if (!allowed) error = "Usage access is off. Select Menaka and allow usage access to enable it."
        }
    }
    fun requestUsage() {
        requesting = true
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:" + context.packageName))
        runCatching { usageSettings.launch(intent) }.recoverCatching {
            usageSettings.launch(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }.onFailure {
            requesting = false
            if (setup) finishSetup() else error = "Open Android settings and allow Usage access for Menaka."
        }
    }
    fun afterPermissions() {
        if ("usage" in selected && !context.hasUsageAccess()) requestUsage() else finishSetup()
    }
    fun callsResult() {
        requesting = false
        if (setup) afterPermissions() else {
            val allowed = context.hasCallAccess()
            set("calls", allowed)
            if (!allowed) error = "Call checks are off. Android may restrict call log access on this phone."
        }
    }
    val callsPermission = rememberLauncherForActivityResult(RequestPermission()) { callsResult() }
    fun requestCalls() {
        requesting = true
        runCatching { callsPermission.launch(Manifest.permission.READ_CALL_LOG) }.onFailure { callsResult() }
    }
    fun afterLocation() {
        if ("calls" in selected && !context.hasCallAccess()) requestCalls() else afterPermissions()
    }
    val permissions = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        requesting = false
        if (setup) afterLocation() else {
            val allowed = context.hasLocation()
            set("location", allowed)
            if (!allowed) error = "Location is off. You can allow it in Android settings."
        }
    }
    fun requestLocation() {
        requesting = true
        permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
    LifecycleResumeEffect(agent) {
        revision++
        onPauseOrDispose {}
    }
    val enabled = if (setup) selected else remember(revision, agent) { DeviceAccess.options.filter(access::enabled) }
    fun change(key: String, value: Boolean) {
        error = null
        when {
            setup -> {
                selected = if (value) selected + key else selected - key
                if (selected.none { it in DeviceAccess.backgroundSections }) selected = selected - "background"
            }
            !value -> set(key, false)
            key == "location" && !context.hasLocation() -> requestLocation()
            key == "usage" && !context.hasUsageAccess() -> requestUsage()
            key == "calls" && !context.hasCallAccess() -> requestCalls()
            else -> set(key, true)
        }
    }
    fun dismiss() {
        if (requesting) return
        if (setup) access.finishSetup(emptySet())
        close()
    }

    val callInfo = "For call reminders, Menaka can check your call log on this phone for an outgoing call to the known number in the last 24 hours. Only the result is shared with her server and AI model."
    if (callsOnly) {
        AlertDialog(onDismissRequest = ::dismiss, title = { Text("Allow call checks?") },
            text = { Text(callInfo + if (access.enabled("background"))
                " Your background setting allows checks even when locked." else " Checks run only while Menaka is open.") },
            dismissButton = { TextButton(enabled = !requesting, onClick = ::dismiss) { Text("Keep off") } },
            confirmButton = { Button(enabled = !requesting, onClick = ::afterLocation) { Text("Allow") } })
        return
    }
    AlertDialog(onDismissRequest = ::dismiss, title = { Text("Device access") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Choose what Menaka can request. Shared details go to her server and AI model and may stay in chat history.",
                    color = MaterialTheme.colorScheme.onSurface)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
                if (error != null) TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + context.packageName))) }
                }) { Text("Open Android settings") }
                Spacer(Modifier.height(8.dp))
                @Composable fun option(key: String, title: String, detail: String) {
                    val checked = key in enabled
                    val last = access.lastShared(key)
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !requesting, role = Role.Switch) { change(key, it) }
                        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleSmall)
                            Text(detail, style = MaterialTheme.typography.bodySmall)
                            if (!setup && checked && ((key == "usage" && !context.hasUsageAccess()) ||
                                    (key == "calls" && !context.hasCallAccess()) ||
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
                option("status", "Phone status", "Battery, network, sound, lock, last unlock, device and reminder settings.")
                option("usage", "App usage", "Current and recent apps and screen time per app. Allow Menaka in Usage access.")
                option("calls", "Call checks", callInfo)
                if (enabled.any { it in DeviceAccess.backgroundSections }) {
                    option("background", "While using other apps", "Allow selected status, app usage and call checks in the background, even when locked.")
                }
                option("location", "Current location", "Approximate or precise, only while Menaka is open.")
                option("places", "Saved places", "Saved place names and details of location reminders.")
                option("screen", "Screenshot requests", "You pick and approve each image. Menaka can’t watch your screen.")
            }
        },
        dismissButton = {
            if (setup) {
                TextButton(onClick = ::dismiss, enabled = !requesting) { Text("Keep off") }
            } else if (enabled.isNotEmpty()) TextButton(onClick = {
                DeviceAccess.options.forEach { set(it, false) }
                error = null
            }) { Text("Turn all off") }
        },
        confirmButton = {
            if (setup) Button(enabled = !requesting && enabled.isNotEmpty(), onClick = {
                if ("location" in selected && !context.hasLocation()) requestLocation() else afterLocation()
            }) { Text("Allow selected") }
            else TextButton(onClick = close) { Text("Done") }
        })
}
