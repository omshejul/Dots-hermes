package app.dotshermes.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import app.dotshermes.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date

/** Heure courte (« 18:05 » ou « 6:05 PM ») : langue du téléphone et son réglage 12 / 24 h. */
@Composable
fun formatTime(at: Instant): String {
    LocalConfiguration.current // relit le format si la langue change
    return DateFormat.getTimeFormat(LocalContext.current).format(Date.from(at))
}

/**
 * Date selon un squelette ICU (« dMMMjmm », « EEEEdMMMM ») : Android en tire l'ordre, la
 * ponctuation et l'horloge propres à la langue (« 3 nov. 18:05 », « Nov 3, 6:05 PM »).
 */
@Composable
fun formatDate(at: Instant, skeleton: String, zone: ZoneId = ZoneId.systemDefault()): String {
    val locale = LocalConfiguration.current.locales[0]
    return DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale).format(at.atZone(zone))
}

/** Refresh relative labels at midnight and on returning from the background. */
@Composable
internal fun rememberToday(): LocalDate {
    val context = LocalContext.current
    var today by remember { mutableStateOf(LocalDate.now()) }
    LifecycleStartEffect(context) {
        today = LocalDate.now()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { today = LocalDate.now() }
        }
        val changes = IntentFilter(Intent.ACTION_DATE_CHANGED).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, changes, ContextCompat.RECEIVER_NOT_EXPORTED)
        onStopOrDispose { context.unregisterReceiver(receiver) }
    }
    return today
}

@Composable
internal fun dayLabel(day: LocalDate, today: LocalDate): String = when (day) {
    today -> stringResource(R.string.day_today)
    today.minusDays(1) -> stringResource(R.string.day_yesterday)
    else -> calendarDate(day, today)
}

@Composable
internal fun calendarDate(day: LocalDate, today: LocalDate): String {
    val locale = LocalConfiguration.current.locales[0]
    val skeleton = if (day.year == today.year) "EEEdMMM" else "yMMMd"
    return remember(day, locale, skeleton) {
        val pattern = DateFormat.getBestDateTimePattern(locale, skeleton)
        day.format(DateTimeFormatter.ofPattern(pattern, locale)).replaceFirstChar { it.titlecase(locale) }
    }
}
