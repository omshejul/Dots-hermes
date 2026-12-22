package app.dotshermes.ui.agent

import android.content.SharedPreferences
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.compose.material3.*
import app.dotshermes.places.*
import app.dotshermes.push.QuickReply
import kotlinx.coroutines.launch
import java.util.Calendar
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccessTime
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.data.gateway.ScheduledReminder
import app.dotshermes.places.Places
import app.dotshermes.places.label
import app.dotshermes.ui.chat.rememberChatTick
import app.dotshermes.ui.components.GroupedCard
import app.dotshermes.ui.components.Hairline
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette

@Composable
internal fun ProfileReminders(agentId: String, scheduled: List<ScheduledReminder>?, online: Boolean) {
    val context = LocalContext.current
    val places = remember { Places(context.applicationContext) }
    var rules by remember { mutableStateOf(places.rules()) }
    DisposableEffect(places) {
        val prefs = context.getSharedPreferences("local_places", 0)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key.startsWith("rule:")) rules = places.rules()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val timed = scheduled.orEmpty()
    val total = timed.size + rules.size
    var expanded by remember { mutableStateOf(false) }
    val canExpand = total > 2
    var editing by remember(agentId) { mutableStateOf<ScheduledReminder?>(null) }
    var location by remember(agentId) { mutableStateOf<Rule?>(null) }
    LaunchedEffect(canExpand) { if (!canExpand) expanded = false }
    editing?.let { EditTime(agentId, it, online && it in timed) { editing = null } }
    location?.let { rule ->
        if (rule.monitor == null) PlaceDialog(rule.command, editId = rule.id) { location = null }
        else {
            val scope = rememberCoroutineScope()
            var error by remember { mutableStateOf(false) }
            AlertDialog(onDismissRequest = { location = null }, title = { Text("Cancel this message?") },
                text = { Text(if (error) "Couldn’t confirm cancellation. Check your connection." else rule.command.place) },
                confirmButton = { TextButton(onClick = { scope.launch {
                    if (places.cancelMonitor(rule)) location = null else error = true
                } }) { Text("Cancel message") } },
                dismissButton = { TextButton(onClick = { location = null }) { Text("Keep") } })
        }
    }
    val accent = LocalDotPalette.current.deep
    GroupedCard() {
        val limit = if (expanded) total else 2
        val times = timed.take(if (rules.isNotEmpty() && !expanded) 1 else limit)
        for ((index, item) in times.withIndex()) {
            if (index > 0) Hairline()
            val whenText = DateUtils.formatDateTime(context, item.nextMs,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
            val repeat = when (item.period) { 1 -> "Daily · "; 7 -> "Weekly · "; else -> "" }
            val detail = when {
                item.voiceCall -> "Audio call · $whenText"
                item.urgent -> "${repeat}Alarm · $whenText"
                else -> "${repeat}Around $whenText"
            }
            ReminderRow(item.title, detail, false, expanded || !canExpand) { editing = item }
        }
        for ((index, rule) in rules.take(limit - times.size).withIndex()) {
            if (times.isNotEmpty() || index > 0) Hairline()
            val command = rule.command
            val detail = if (rule.monitor != null) command.place else listOfNotNull(command.label(), if (command.repeat) "Every time" else "Once",
                command.after.takeIf { it.isNotBlank() }?.let { "After $it" }).joinToString(" · ")
            ReminderRow(command.task.orEmpty(), detail, true, expanded || !canExpand) { location = rule }
        }
        val status = when {
            !online && scheduled == null -> "Offline · Scheduled reminders unavailable"
            !online -> "Offline · Last synced schedule"
            scheduled == null -> "Loading scheduled reminders…"
            total == 0 -> "No upcoming reminders"
            else -> null
        }
        if (status != null) Text(status, Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = Ink.Secondary)
        if (canExpand) {
            Hairline()
            Text(if (expanded) "Show less" else "View all ($total)",
                Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 13.dp),
                color = accent, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ReminderRow(title: String, detail: String, place: Boolean, expanded: Boolean, edit: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = edit).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (place) Icons.Outlined.LocationOn else Icons.Outlined.AccessTime, null,
            Modifier.size(20.dp), tint = LocalDotPalette.current.deep)
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = Ink.Primary, style = MaterialTheme.typography.bodyLarge,
                maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
            Text(detail, color = Ink.Secondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditTime(agent: String, item: ScheduledReminder, available: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tick = rememberChatTick()
    var urgent by remember { mutableStateOf(item.urgent) }
    var period by remember { mutableIntStateOf(item.period) }
    var description by remember { mutableStateOf(item.description) }
    var title by remember { mutableStateOf(item.title) }
    var time by remember { mutableStateOf(item.nextMs) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val changed = time != item.nextMs || title.trim() != item.title || description != item.description ||
        urgent != item.urgent || period != item.period
    val past = (time != item.nextMs || urgent || period > 0) && time <= System.currentTimeMillis()
    fun calendar() = Calendar.getInstance().apply { timeInMillis = time }
    ReminderEditor(onDismissRequest = { if (!busy) close() }, title = { Text("Edit reminder") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(title, { title = it.take(120) }, enabled = !busy, label = { Text("Title") })
            OutlinedTextField(description,{ description=it.take(500) }, enabled=!busy,label={ Text("Description") },maxLines=3)
            if (!item.voiceCall) {
                Row(Modifier.toggleable(urgent, enabled = !busy, role = Role.Switch) { tick(); urgent = it },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Urgent alarm", Modifier.weight(1f))
                    Switch(urgent, onCheckedChange = null, enabled = !busy)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for ((days, label) in listOf(0 to "Once", 1 to "Daily", 7 to "Weekly")) {
                        FilterChip(selected = period == days, onClick = { if (period != days) tick(); period = days }, enabled = !busy, label = { Text(label) })
                    }
                }
            }
            FlowRow {
                TextButton(enabled = !busy, onClick = {
                    val c = calendar()
                    DatePickerDialog(context, { _, y, m, d ->
                        c.set(y, m, d)
                        time = c.timeInMillis
                    }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH))
                        .apply { datePicker.minDate = System.currentTimeMillis() }.show()
                }) { Text(DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR)) }
                TextButton(enabled = !busy, onClick = {
                    val c = calendar()
                    TimePickerDialog(context, { _, h, m ->
                        c.set(Calendar.HOUR_OF_DAY, h)
                        c.set(Calendar.MINUTE, m)
                        c.set(Calendar.SECOND, 0)
                        c.set(Calendar.MILLISECOND, 0)
                        time = c.timeInMillis
                    }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), DateFormat.is24HourFormat(context)).show()
                }) { Text(DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_TIME)) }
            }
            Text(when {
                item.voiceCall -> "One-time audio call."
                urgent && period == 0 -> "Rings until you stop it or snooze for 9 minutes."
                urgent -> "Repeats in India time. Snooze or Stop affects only this occurrence."
                period != 0 -> "Repeats in India time. A single chime and a full-screen reminder each time."
                else -> "The time is flexible. Menaka spaces reminders out and gives you a few minutes after waking up."
            }, style = MaterialTheme.typography.bodySmall)
            Text("Also remind me once", style = MaterialTheme.typography.labelLarge)
            ArrivalActions(item.title, item.description, item.checkin,
                enabled = !busy && !changed && available && item.id.isNotEmpty(), onSaved = close)
            val problem = when {
                !available || item.id.isEmpty() -> "Schedule unavailable or changed. Reopen the reminder when online."
                past -> "Choose a future time."
                else -> error
            }
            if (problem.isNotEmpty() && !busy) Text(problem, color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        TextButton(enabled = available && !busy && !past && item.id.isNotEmpty() && title.isNotBlank() && changed, onClick = {
            tick()
            busy = true
            val frame = item.edit(title, description, urgent, period, time)
            scope.launch {
                val saved = runCatching { QuickReply.request(agent, frame, 15000)?.optBoolean("ok") }.getOrNull()
                busy = false
                if (saved == true) close() else error = "Couldn’t confirm the change. Check the reminder before trying again."
            }
        }) { Text(if (busy) "Saving…" else "Save") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cancel") } })
}
