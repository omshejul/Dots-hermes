package app.dotshermes.device

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.dotshermes.places.RoutinePlaces
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private val observationNames = mapOf(
    "first_use" to "First phone use",
    "last_use" to "Last phone use",
    "use_minutes" to "Time on phone",
    "low_battery" to "Low battery",
    "charging_start" to "Started charging",
    "charging_end" to "Stopped charging",
    "arrive_home" to "Arrived home",
    "leave_home" to "Left home",
    "arrive_work" to "Arrived at work",
    "leave_work" to "Left work",
    "reminder_done" to "Marked done",
    "reminder_later" to "Put off a reminder",
    "reminder_snoozed" to "Snoozed a reminder",
    "reminder_closed" to "Closed a reminder",
    "suggestion_replied" to "Replied to a suggestion",
    "suggestion_dismissed" to "Dismissed a suggestion",
    "suggestion_unanswered" to "Unanswered suggestion",
    "suggestion_appreciated" to "Liked a suggestion",
    "commitment_done" to "Completed a commitment",
)

@Composable
internal fun RoutineLogDialog(sharingChanged: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(RoutineLog.enabled(context)) }
    var days by remember { mutableStateOf(RoutineLog.days(context)) }
    var turnOffOnErase by remember { mutableStateOf<Boolean?>(null) }
    val dateFormat = remember { DateTimeFormatter.ofPattern("EEE, d MMM yyyy") }

    fun setEnabled(value: Boolean) {
        RoutineLog.enable(context, value)
        enabled = RoutineLog.enabled(context)
        days = RoutineLog.days(context)
        sharingChanged()
        RoutinePlaces.refresh(context)
    }

    AlertDialog(onDismissRequest = close, title = { Text("Private routine log") },
        textContentColor = MaterialTheme.colorScheme.onSurface,
        text = {
            LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text("This phone keeps up to 30 days of observations. Only a summary goes to Menaka.",
                        color = MaterialTheme.colorScheme.onSurface)
                    Text("The log includes low battery, charging, reminder actions, completed commitments and responses to suggestions. With unlock detection on, it counts phone use lasting at least two minutes.",
                        Modifier.padding(top = 8.dp))
                    Text("With background location access, it records arrivals and departures at your saved Home and Work. It never stores routes or message text.",
                        Modifier.padding(top = 8.dp))
                    Row(Modifier.fillMaxWidth().toggleable(enabled, role = Role.Switch) {
                        if (it) setEnabled(true) else turnOffOnErase = true
                    }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Keep a routine log", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface)
                        Switch(enabled, onCheckedChange = null)
                    }
                    if (enabled) Text(if (days.isEmpty()) "No observations yet."
                        else "Times are grouped in 15-minute intervals. Remove incorrect observations or mark unusual days to summarize them separately.")
                }
                items(days, key = { it.date }) { day ->
                    Column {
                        HorizontalDivider()
                        Text(LocalDate.parse(day.date).format(dateFormat), Modifier.padding(top = 12.dp),
                            color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)
                        if (day.exceptional) Text("Summarized separately")
                        TextButton(onClick = {
                            RoutineLog.exceptional(context, day.date, !day.exceptional)
                            days = RoutineLog.days(context)
                        }) { Text(if (day.exceptional) "Restore day" else "Mark day exceptional") }
                        day.entries.forEach { (kind, value) ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(observationNames[kind] ?: kind.replace('_', ' '),
                                        color = MaterialTheme.colorScheme.onSurface)
                                    Text(value, style = MaterialTheme.typography.bodySmall)
                                }
                                TextButton(onClick = {
                                    RoutineLog.remove(context, day.date, kind)
                                    days = RoutineLog.days(context)
                                }) { Text("Remove") }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (enabled) TextButton(onClick = { turnOffOnErase = false }) {
                Text("Erase log", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Done") } })

    val turnOff = turnOffOnErase ?: return
    val label = if (turnOff) "Turn off and erase" else "Erase all observations"
    AlertDialog(onDismissRequest = { turnOffOnErase = null }, title = { Text("$label?") },
        text = {
            val effect = if (turnOff) "Logging will stop." else "Logging will stay on."
            Text("This deletes all routine observations on this phone. $effect It won’t delete summaries already shared.")
        },
        dismissButton = { TextButton(onClick = { turnOffOnErase = null }) { Text("Cancel") } },
        confirmButton = {
            TextButton(onClick = {
                turnOffOnErase = null
                if (turnOff) setEnabled(false) else {
                    RoutineLog.erase(context)
                    days = RoutineLog.days(context)
                    sharingChanged()
                }
            }) { Text(label, color = MaterialTheme.colorScheme.error) }
        })
}
