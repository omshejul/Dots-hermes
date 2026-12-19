package app.dotshermes.ui.agent

import android.content.SharedPreferences
import android.text.format.DateUtils
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.data.gateway.ScheduledReminder
import app.dotshermes.places.Places
import app.dotshermes.places.label
import app.dotshermes.ui.components.GroupedCard
import app.dotshermes.ui.components.Hairline
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette

@Composable
internal fun ProfileReminders(scheduled: List<ScheduledReminder>?, online: Boolean) {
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
    val canExpand = total > 2 || timed.any { it.title.length > 60 } || rules.any { it.command.task.orEmpty().length > 60 }
    val accent = LocalDotPalette.current.deep
    GroupedCard(Modifier.animateContentSize()) {
        val limit = if (expanded) total else 2
        val times = timed.take(if (rules.isNotEmpty() && !expanded) 1 else limit)
        for ((index, item) in times.withIndex()) {
            if (index > 0) Hairline()
            val whenText = DateUtils.formatDateTime(context, item.nextMs,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
            ReminderRow(item.title, if (item.exact) whenText else "From $whenText", false, expanded || !canExpand)
        }
        for ((index, rule) in rules.take(limit - times.size).withIndex()) {
            if (times.isNotEmpty() || index > 0) Hairline()
            val command = rule.command
            val detail = listOfNotNull(command.label(), if (command.repeat) "Every time" else "Once",
                command.after.takeIf { it.isNotBlank() }?.let { "After $it" }).joinToString(" · ")
            ReminderRow(command.task.orEmpty(), detail, true, expanded || !canExpand)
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
private fun ReminderRow(title: String, detail: String, place: Boolean, expanded: Boolean) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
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
