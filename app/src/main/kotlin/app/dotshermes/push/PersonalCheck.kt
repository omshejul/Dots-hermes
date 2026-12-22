package app.dotshermes.push

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.device.DeviceAccess
import app.dotshermes.device.battery
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.ZonedDateTime
import java.time.ZoneId

// Keep one latch per owner across socket reconnects. Brief cable changes do not rearm it.
internal class BatteryCare {
    private var sent = false

    @Synchronized fun update(c: Context, agent: String, foreground: Boolean, change: Intent?, send: (String) -> Boolean) {
        if (!PresenceService.enabled(c) || !PersonalCheck.enabled(c.getSharedPreferences("reminders", 0)) ||
            DeviceAccess(c, agent).blocked("status", foreground) != null) return
        val reading = runCatching { c.battery(routine = true, change = change) }.getOrNull() ?: return
        val percent = reading.optInt("percent", -1)
        if (percent >= 15) sent = false
        if (!sent && percent in 0..14 && reading.optBoolean("unplugged") && !reading.optBoolean("charging", true)) {
            sent = send("""{"type":"care_battery"}""")
        }
    }
}

internal object PersonalCheck {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pending: Job? = null
    fun enabled(prefs: android.content.SharedPreferences) = prefs.getBoolean("personal", true)
    fun cancel() = pending?.cancel()

    fun hint(c: Context, remote: String, until: Long) {
        if (remote.isNotBlank()) c.getSharedPreferences("reminders", 0).edit()
            .putLong("followup-$remote", until).apply()
    }

    fun unlocked(c: Context) {
        cancel()
        val prefs = c.getSharedPreferences("reminders", 0)
        if (!enabled(prefs) || !PresenceService.enabled(c)) return
        val agent = AppContainer.agents.store.agents.value.singleOrNull { it.url == BuildConfig.DEFAULT_GATEWAY_URL } ?: return
        fun hour() = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).hour
        val now = System.currentTimeMillis()
        val remote = agent.remoteId
        fun until() = prefs.getLong("followup-$remote", 0)
        val planned = remote != null && pendingFollowup(hour(), now, until(), prefs.getLong("checked-$remote", 0))
        val wait = if (planned) 90_000L else careDelay(hour(), now - prefs.getLong("lastCare", 0)) ?: return
        fun ready() = enabled(prefs) && PresenceService.enabled(c) &&
            c.inUse() && !AppContainer.inForeground && c.reminderAlertsEnabled() &&
            !QuietReminders.busy(c, agent.id) && !QuietReminders.asleep(c, agent.id) &&
            c.getSystemService(NotificationManager::class.java).currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL &&
            (if (planned) hour() in 8..21 && until() > System.currentTimeMillis()
            else careDelay(hour(), Long.MAX_VALUE) == wait)
        pending = scope.launch {
            delay(wait)
            if (!ready()) return@launch
            prefs.edit().putLong(if (planned) "checked-$remote" else "lastCare", System.currentTimeMillis()).apply()
            try {
                val request = JSONObject().put("type", "personal_check").put("night", hour() < 4)
                    .put("followup_only", planned)
                val token = QuickReply.request(agent.id, request, 45000)?.optString("ticket").orEmpty()
                // Recheck after inference. Never queue or replay a stale check-in.
                if (token.isNotEmpty() && ready()) {
                    QuickReply.request(agent.id, JSONObject().put("type", "personal_send").put("ticket", token), 5000)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                android.util.Log.w("Menaka", "Skipped personal check-in")
            }
        }
    }
}
