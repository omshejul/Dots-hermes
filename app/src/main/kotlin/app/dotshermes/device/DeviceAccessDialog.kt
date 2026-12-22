package app.dotshermes.device

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.dotshermes.AppContainer
import app.dotshermes.places.RoutinePlaces
import app.dotshermes.places.backgroundLocation
import app.dotshermes.places.fineLocation
import app.dotshermes.push.Alarms
import app.dotshermes.push.PresenceService
import app.dotshermes.push.reminderAlertsEnabled
import app.dotshermes.widget.TaskWidget
import java.text.DateFormat
import java.util.Date

@Composable
internal fun DeviceAccessDialog(agent: String, setup: Boolean = false, review: Boolean = false, close: () -> Unit) {
    val context = LocalContext.current
    val access = remember(agent) { DeviceAccess(context, agent) }
    val callsOnly = remember(agent, setup) { setup && access.setupOptions() == setOf("calls") }
    val owner = TaskWidget.owner()?.id == agent
    var routineOpen by rememberSaveable(agent) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var selected by rememberSaveable(agent) {
        mutableStateOf(access.setupOptions().toList() + if (owner && !callsOnly) listOf("routines") else emptyList())
    }
    var requesting by rememberSaveable(agent) { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun set(key: String, value: Boolean) {
        access.set(key, value)
        PhoneHistory.observe(context, agent)
        if (owner && (key in DeviceAccess.timingSections || key == "background")) {
            AppContainer.agents.repo(agent).routineSharingChanged()
            app.dotshermes.push.QuietReminders.recheck(context)
        }
        revision++
    }

    fun routineChanged() {
        AppContainer.agents.repo(agent).routineSharingChanged()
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
        if ("routines" in granted && TaskWidget.owner()?.id == agent && !RoutineLog.enabled(context)) {
            RoutineLog.enable(context, true)
            RoutinePlaces.refresh(context)
            routineChanged()
        }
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
    val enabled = if (setup) selected else remember(revision, agent) { (DeviceAccess.options + DeviceAccess.extraSections).filter(access::enabled) }
    // Android grants movement and sleep together. Share only the selected switch.
    var pendingKey by rememberSaveable(agent) { mutableStateOf<String?>(null) }
    fun finishRequest() {
        requesting = false
        val key = pendingKey ?: return
        pendingKey = null
        val granted = access.granted(key)
        set(key, granted)
        if (!granted) error = "Access stayed off. You can allow it in Android settings."
    }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { finishRequest() }
    val listener = rememberLauncherForActivityResult(StartActivityForResult()) { finishRequest() }
    fun requestExtra(key: String) {
        if (access.granted(key)) return set(key, true)
        requesting = true
        pendingKey = key
        runCatching {
            when (key) {
                "call_state" -> permission.launch(Manifest.permission.READ_PHONE_STATE)
                "bluetooth" -> permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                "notifications" -> listener.launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                else -> permission.launch(Manifest.permission.ACTIVITY_RECOGNITION)
            }
        }.onFailure { finishRequest() }
    }
    fun change(key: String, value: Boolean) {
        error = null
        when {
            setup -> {
                selected = if (value) selected + key else selected - key
                if (selected.none { it in DeviceAccess.backgroundSections }) selected = selected - "background"
            }
            !value -> set(key, false)
            key in DeviceAccess.extraSections -> requestExtra(key)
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

    val callInfo = "Your phone checks calls to the reminder’s number in the last 24 hours. Only the result is shared."
    val routineReason = "Time reminders around your routine."
    if (callsOnly) {
        AlertDialog(onDismissRequest = ::dismiss, title = { Text("Allow call checks?") },
            text = { Text(callInfo + if (access.enabled("background"))
                " Your background setting allows checks even when locked." else " Checks run only while Menaka is open.") },
            dismissButton = { TextButton(enabled = !requesting, onClick = ::dismiss) { Text("Keep off") } },
            confirmButton = { Button(enabled = !requesting, onClick = ::afterLocation) { Text("Allow") } })
        return
    }
    AlertDialog(onDismissRequest = ::dismiss, title = { Text(if (review) "Optional phone access" else "Device access") },
        containerColor = MaterialTheme.colorScheme.surface,
        textContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .76f),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (!setup && !review) key(revision) {
                    PhonePermissions()
                    if (owner) PermissionRow("Routine log", routineReason, if (RoutineLog.enabled(context)) "On" else "Off") {
                        routineOpen = true
                    }
                    Text("Your phone loads public previews automatically. Sites can see your IP address. Maps use OpenStreetMap.",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 12.dp))
                }
                Text("Choose what Menaka can request. Shared details go to her server and AI model and may stay in chat history." +
                    if (owner && !setup) " Check-ins can use call, movement and sleep estimates. You can change these in Device access." else "",
                    color = MaterialTheme.colorScheme.onSurface)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
                if (error != null) TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + context.packageName))) }
                }) { Text("Open Android settings") }
                Spacer(Modifier.height(8.dp))
                @Composable fun option(key: String, title: String, detail: String) {
                    val granted = if (setup) null else remember(revision, key) {
                        when (key) {
                            "usage" -> context.hasUsageAccess()
                            "calls" -> context.hasCallAccess()
                            "location" -> context.hasLocation()
                            in DeviceAccess.extraSections -> access.granted(key)
                            else -> null
                        }
                    }
                    val checked = key in enabled && granted != false
                    val last = access.lastShared(key)
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !requesting, role = Role.Switch) { change(key, it) }
                        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleSmall)
                            Text(detail, style = MaterialTheme.typography.bodySmall)
                            if (granted != null) Text(if (granted) "Allowed by Android" else "Android permission needed",
                                color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.labelSmall)
                            if (last > 0) Text("Last shared " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                .format(Date(last)), style = MaterialTheme.typography.labelSmall)
                        }
                        Switch(checked, onCheckedChange = null)
                    }
                }
                if (!review) {
                    option("status", "Phone status", "Check your battery and alert settings.")
                    option("usage", "App usage", "See how long you spend in each app.")
                    option("calls", "Call checks", "Check if you’ve made a planned call.")
                }
                if (owner && !setup) {
                    option("call_state", "Live call status", "Hold reminders during calls and show them afterward. No caller details.")
                    option("sleep", "Sleep estimates", "Use phone motion and light to delay ordinary reminders while you seem asleep. Alarms still ring.")
                    option("activity", "Movement", "Use walking, running, cycling, riding or staying still to time check-ins.")
                    option("notifications", "Notification hints", "While open, share the app, type and age of important alerts. Android grants full notification access. Text and codes stay on your phone.")
                    option("bluetooth", "Bluetooth connections", "While open, check for connected headphones, car audio or watches. Hide names and addresses.")
                }
                if (enabled.any { it in DeviceAccess.backgroundSections }) {
                    option("background", "While using other apps", "Allow selected phone, usage, call, movement and sleep checks even when locked.")
                }
                if (!review) {
                    option("location", "Current location", "Find nearby places while Menaka is open.")
                    option("places", "Saved places", "Use places like Home for reminders.")
                    option("screen", "Screenshot requests", "Get help with a screenshot you choose.")
                }
                if (setup && owner) option("routines", "Routine log", routineReason)
                if (setup && "calls" in enabled) Text(callInfo, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall)
                if (setup && owner && "routines" in enabled) Text(
                    "This phone logs use, charging, reminders and Home and Work visits for 30 days. Only summaries are shared.",
                    Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
            }
        },
        dismissButton = {
            if (setup) {
                TextButton(onClick = ::dismiss, enabled = !requesting) { Text("Keep off") }
            } else if (!review && enabled.isNotEmpty()) TextButton(onClick = {
                (DeviceAccess.options + DeviceAccess.extraSections).forEach { set(it, false) }
                error = null
            }) { Text("Turn off requests") }
        },
        confirmButton = {
            if (setup) Button(enabled = !requesting && enabled.isNotEmpty(), onClick = {
                if ("location" in selected && !context.hasLocation()) requestLocation() else afterLocation()
            }) { Text("Allow selected") }
            else TextButton(enabled = !requesting, onClick = close) { Text("Done") }
        })
    if (routineOpen && owner) RoutineLogDialog(sharingChanged = ::routineChanged, close = { routineOpen = false })
}

@Composable
private fun PermissionRow(title: String, reason: String, status: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).padding(end = 8.dp), style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface)
            Text(status, style = MaterialTheme.typography.bodySmall)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp))
        }
        Text(reason, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun PhonePermissions() {
    val context = LocalContext.current
    val pkg = Uri.parse("package:" + context.packageName)
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
    val notifications = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    fun open(intent: Intent) {
        runCatching { context.startActivity(intent) }.recoverCatching { context.startActivity(details) }
            .onFailure { Toast.makeText(context, "Open Menaka in Android settings", Toast.LENGTH_SHORT).show() }
    }
    fun has(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    @Composable fun permission(title: String, reason: String, allowed: Boolean, intent: Intent = details) {
        PermissionRow(title, reason, if (allowed) "Allowed" else "Off") { open(intent) }
    }
    val alerts = context.reminderAlertsEnabled()
    val alarmAlerts = context.reminderAlertsEnabled(urgent = true)
    PermissionRow("Notifications", "Alert you to messages and reminders.", when {
        alerts && alarmAlerts -> "Allowed"
        alerts || alarmAlerts -> "Some off"
        else -> "Off"
    }) { open(notifications) }
    permission("Full-screen reminders", "Show reminders over other apps.", Settings.canDrawOverlays(context), Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg))
    if (Build.VERSION.SDK_INT >= 31) permission("Exact alarms", "Ring at the time you set.", Alarms.exact(context), Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg))
    if (Build.VERSION.SDK_INT >= 34) permission("Full-screen alarms", "Show alarms on your lock screen.", context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent(),
        Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg))
    permission("Unrestricted battery", "Keep reminders running in the background.", context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    var unlock by remember { mutableStateOf(PresenceService.enabled(context)) }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(unlock && alerts, role = Role.Switch) {
        if (it && !alerts) open(notifications) else {
            PresenceService.enable(context, it)
            unlock = it
            if (it) PresenceService.ensure(context)
        }
    }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text("Remind on unlock", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Text("Check what’s due when you unlock.", style = MaterialTheme.typography.bodySmall)
        }
        Switch(unlock && alerts, onCheckedChange = null)
    }
    permission("Location reminders", "Remind you when you arrive or leave.", context.fineLocation() && context.backgroundLocation())
    permission("Microphone", "Turn your speech into a message.", has(Manifest.permission.RECORD_AUDIO))
    permission("Camera", "Take photos to send in chat.", has(Manifest.permission.CAMERA))
    permission("Send SMS", "Send texts you approve from this phone.", context.smsAllowed())
    permission("Install updates", "Install new versions of Menaka.", context.packageManager.canRequestPackageInstalls(), Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg))
}
