package app.dotshermes.places

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.dotshermes.push.reminderAlertsEnabled
import app.dotshermes.ui.chat.rememberChatTick
import com.google.android.gms.location.*
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.launch

internal fun PlaceCommand.label(): String {
    val location = if (place == "here") "here" else place.replaceFirstChar { it.uppercase() }
    return when {
        task == null -> "Save this spot as $location?"
        leave -> "Leaving $location"
        else -> "Arriving at $location"
    }
}

@SuppressLint("MissingPermission")
@Composable
internal fun PlaceDialog(
    command: PlaceCommand, editId: String = "", onSaved: (() -> Unit)? = null,
    chatPoint: Point? = null, quickArrival: Boolean = false, close: () -> Unit,
) {
    val context = LocalContext.current
    val tick = rememberChatTick()
    val app = context.applicationContext
    val places = remember { Places(app) }
    val named = command.place != "here"
    var chosenName by remember { mutableStateOf(command.place) }
    val profileEdit = editId.isNotEmpty() && onSaved == null
    val originalPin = remember(editId) {
        if (profileEdit) places.rules().find { it.id == editId && it.monitor == null }?.point else chatPoint
    }
    var pin by remember(editId) { mutableStateOf(originalPin) }
    val saved = pin ?: if (editId.isNotEmpty() && !named) places.rules().find { it.id == editId }?.point else places.point(chosenName)
    var leave by remember { mutableStateOf(command.leave) }
    var urgent by remember { mutableStateOf(command.urgent) }
    var description by remember { mutableStateOf(command.description) }
    var repeat by remember { mutableStateOf(command.repeat) }
    var after by remember { mutableStateOf(command.after) }
    val updated = command.copy(urgent=urgent,description=description,leave = leave, repeat = repeat, after = after)
    var choosing by remember { mutableStateOf(false) }
    val reminder = command.task != null
    var task by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(command.task.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var asked by remember { mutableStateOf(false) }
    var backgroundAsked by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val cancel = remember { CancellationTokenSource() }
    DisposableEffect(Unit) { onDispose { cancel.cancel() } }
    LifecycleResumeEffect(Unit) { revision++; onPauseOrDispose {} }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        asked = !app.fineLocation()
        revision++
    }
    val step = remember(revision, asked, urgent) {
        when {
            !app.fineLocation() -> if (asked) "Open settings" else "Allow precise location"
            reminder && !app.backgroundLocation() -> "Allow all the time"
            reminder && !app.reminderAlertsEnabled(urgent) -> "Enable notifications"
            !LocationManagerCompat.isLocationEnabled(app.getSystemService(android.location.LocationManager::class.java)) -> "Turn on location"
            else -> null
        }
    }
    fun settings(intent: Intent) {
        try { context.startActivity(intent) } catch (_: android.content.ActivityNotFoundException) { error = "Open Menaka in Android settings." }
    }
    fun applyPoint(point: Point) {
        if (named && (saved == null || !reminder) && !places.save(chosenName, point)) {
            busy = false
            error = "Couldn’t save the place. Try again."
            return
        }
        fun finish(ok: Boolean) {
            busy = false
            if (!ok) {
                error = "Reminder wasn’t set. Check location access and Google Play services."
                return
            }
            Toast.makeText(app, if (reminder) "Reminder set · ${updated.label()}" else "Saved ${command.place}", Toast.LENGTH_LONG).show()
            (onSaved ?: close)()
        }
        if (reminder) places.add(updated.copy(place = chosenName, task = task.trim()), point, editId,
            nextArrival = quickArrival, done = ::finish) else finish(true)
    }
    fun submit() {
        if (busy) return
        error = ""
        when (step) {
            "Allow precise location" -> permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            "Allow all the time" -> if (Build.VERSION.SDK_INT == 29 && !backgroundAsked) {
                backgroundAsked = true
                permission.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
            } else settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}")))
            "Open settings" -> settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}")))
            "Enable notifications" -> settings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
            "Turn on location" -> settings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            else -> {
                busy = true
                if (reminder && saved != null) return applyPoint(saved)
                val request = CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                    .setMaxUpdateAgeMillis(15000).setDurationMillis(20000).build()
                try {
                    LocationServices.getFusedLocationProviderClient(app).getCurrentLocation(request, cancel.token)
                        .addOnCompleteListener { result ->
                            if (cancel.token.isCancellationRequested) return@addOnCompleteListener
                            val location = if (result.isSuccessful) result.result else null
                            if (location == null || !location.hasAccuracy() || location.accuracy > 100f) {
                                busy = false
                                error = "Can’t get a precise fix. Try again near a window or outside."
                            } else applyPoint(Point(location.latitude, location.longitude))
                        }
                } catch (_: RuntimeException) {
                    busy = false
                    error = "Check precise location access and try again."
                }
            }
        }
    }
    // Saved and permitted places take one tap. Keep the parent action blocked until the
    // geofence is registered. On error leave the normal setup and retry controls available.
    if (quickArrival && saved != null && step == null && error.isEmpty()) {
        LaunchedEffect(Unit) { submit() }
        androidx.compose.ui.window.Dialog(onDismissRequest = {}) { CircularProgressIndicator() }
        return
    }
    if (profileEdit && choosing) {
        MapPicker(command.place, pin, { choosing = false }) { _, point ->
            pin = point
            choosing = false
        }
        return
    }
    if (named && saved == null && reminder && !choosing) {
        val question = when (command.place) {
            "a location" -> "Which location?"
            "work" -> "Where do you work?"
            "home" -> "Where’s home?"
            else -> "Where’s ${command.place}?"
        }
        AlertDialog(onDismissRequest = close, title = { Text(question) },
            text = { Text("Search for the address or drop a pin. I’ll remember it for next time.") },
            confirmButton = { TextButton(onClick = { choosing = true }) { Text("Choose on map") } },
            dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
        return
    }
    if (choosing) {
        MapPicker(if (command.place == "a location") "" else command.place, close = { choosing = false }) { name, point ->
            tick()
            chosenName = name
            choosing = false
            if (reminder && step != null) {
                if (!places.save(chosenName, point)) error = "Couldn’t save this place."
                revision++
            } else {
                busy = true
                applyPoint(point)
            }
        }
        return
    }
    ReminderEditor(onDismissRequest = { if (!busy) close() },
        title = { Text(updated.label()) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (profileEdit || command.task == "") {
                    OutlinedTextField(task, { task = it.take(500) }, label = { Text("Remind me to…") }, enabled = !busy)
                } else command.task?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                if (quickArrival) {
                    if (description.isNotBlank()) Text(description)
                } else if (reminder) {
                    OutlinedTextField(description,{description=it.take(500)},enabled=!busy,label={Text("Description")},maxLines=3)
                    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                        Text("Urgent alarm",Modifier.weight(1f))
                        Switch(urgent,{urgent=it},enabled=!busy)
                    }
                }
                if (profileEdit) {
                    OutlinedButton(enabled = !busy, onClick = { choosing = true }) { Text("View or move pin · 100 m") }
                    Text("Moving this pin changes only this reminder.", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!leave, { leave = false }, { Text("Arrive") }, enabled = !busy)
                        FilterChip(leave, { leave = true }, { Text("Leave") }, enabled = !busy)
                    }
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("Every time", Modifier.weight(1f))
                        Switch(repeat, { repeat = it }, enabled = !busy)
                    }
                    Row {
                        TextButton(enabled = !busy, onClick = {
                            val parts = after.split(":")
                            android.app.TimePickerDialog(context, { _, h, m ->
                                after = String.format(java.util.Locale.ROOT, "%02d:%02d", h, m)
                            }, parts.first().toIntOrNull() ?: 9, parts.last().toIntOrNull() ?: 0, true).show()
                        }) { Text(if (after.isEmpty()) "Any time" else "After $after") }
                        if (after.isNotEmpty()) TextButton(enabled = !busy, onClick = { after = "" }) { Text("Clear") }
                    }
                    if (originalPin != null) {
                        Text("Also remind me once", style = MaterialTheme.typography.labelLarge)
                        ArrivalActions(task, description, command.checkin,
                            enabled = !busy && updated == command && task == command.task && pin == originalPin,
                            onSaved = close)
                    }
                } else if (reminder) {
                    Text((if (command.repeat) "Every time" else "Once") +
                        if (command.leave) " you move beyond ${RADIUS.toInt()} m." else " you arrive and stay for about 2 minutes.")
                    if (command.after.isNotBlank()) Text("Only after ${command.after} local time")

                } else if (saved != null) Text("This replaces the saved spot. Existing reminders keep their original location.")
                Text(if (reminder) "Menaka uses background location for this reminder, even when closed. Coordinates stay on this phone."
                    else "Menaka saves your current location on this phone.")
                if (named && !reminder) TextButton(enabled = !busy, onClick = { choosing = true }) { Text("Choose on map") }
                if (step == "Allow all the time" && Build.VERSION.SDK_INT >= 30) Text("In Settings, choose Permissions → Location → Allow all the time.")
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = !busy && (!reminder || task.isNotBlank()), onClick = { tick(); submit() }) {
            Text(when {
                busy -> "Setting up…"
                step != null -> step
                profileEdit -> "Save changes"
                !reminder -> "Save here"
                named && saved == null -> "Save here and remind me"
                else -> "Set reminder"
            })
        } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cancel") } })
}

@Composable
internal fun PlacesDialog(close: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val places = remember { Places(app) }
    val cancelScope = rememberCoroutineScope()
    var rules by remember { mutableStateOf(places.rules()) }
    var names by remember { mutableStateOf(places.names()) }
    var status by remember { mutableStateOf("") }
    var mapName by remember { mutableStateOf<String?>(null) }
    mapName?.let { initial ->
        MapPicker(initial, close = { mapName = null }) { name, point ->
            if (places.save(name, point)) {
                names = places.names()
                mapName = null
            } else Toast.makeText(app, "Couldn’t save this place", Toast.LENGTH_SHORT).show()
        }
        return
    }
    var selected by remember { mutableStateOf<PlaceCommand?>(null) }
    selected?.let { command ->
        PlaceDialog(command) { selected = null; names = places.names() }
        return
    }
    AlertDialog(onDismissRequest = close, title = { Text("Places") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Say “This is my home” or “Remind me to call Mum when I leave here”.")
            TextButton(onClick = { mapName = "" }) { Text("Add place on map") }
            for (name in (listOf("home", "work") + names).distinct()) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(name.replaceFirstChar { it.uppercase() }, Modifier.weight(1f))
                    TextButton(onClick = { mapName = name }) { Text("Map") }
                    if (name in names) {
                        TextButton(enabled = rules.none { it.command.place == name }, onClick = {
                            places.forget(name)
                            names = places.names()
                        }) { Text("Forget") }
                    } else TextButton(onClick = { selected = PlaceCommand(name) }) { Text("Save here") }
                }
            }
            if (rules.isNotEmpty()) {
                HorizontalDivider()
                Text("Location reminders", style = MaterialTheme.typography.titleSmall)
                for (rule in rules) {
                    Text(rule.command.task.orEmpty())
                    if (rule.monitor != null) Text(rule.command.place) else Text(rule.command.label() + " · ${rule.radius.toInt()} m" + (if (rule.command.repeat) " · Every time" else " · Once") + rule.command.after.let { if (it.isBlank()) "" else " · After $it" })
                    TextButton(onClick = { cancelScope.launch {
                        if (places.cancelMonitor(rule)) rules = places.rules() else status = "Couldn’t confirm cancellation."
                    } }) { Text(if (rule.monitor == null) "Cancel reminder" else "Cancel message") }
                }
                TextButton(onClick = {
                    places.register(rules) { status = if (it) "Monitoring restored." else "Check precise and background location access." }
                }) { Text("Restore monitoring") }
                if (status.isNotEmpty()) Text(status)
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Done") } })
}
