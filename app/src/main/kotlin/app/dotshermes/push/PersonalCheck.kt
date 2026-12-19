package app.dotshermes.push

import android.app.NotificationManager
import android.content.Context
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.ZonedDateTime
import java.time.ZoneId

internal object PersonalCheck {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pending: Job? = null
    fun enabled(prefs: android.content.SharedPreferences) = prefs.getBoolean("personal", true)
    fun cancel() = pending?.cancel()

    fun unlocked(c: Context) {
        cancel()
        val prefs = c.getSharedPreferences("reminders", 0)
        if (!enabled(prefs) || !PresenceService.enabled(c)) return
        val agent = AppContainer.agents.store.agents.value.singleOrNull { it.url == BuildConfig.DEFAULT_GATEWAY_URL } ?: return
        fun hour() = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).hour
        val now = System.currentTimeMillis()
        val wait = careDelay(hour(), now - prefs.getLong("lastCare", 0)) ?: return
        fun ready() = enabled(prefs) && PresenceService.enabled(c) &&
            c.inUse() && !AppContainer.inForeground && c.reminderAlertsEnabled() &&
            c.getSystemService(NotificationManager::class.java).currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL &&
            careDelay(hour(), Long.MAX_VALUE) == wait
        pending = scope.launch {
            delay(wait)
            if (!ready()) return@launch
            prefs.edit().putLong("lastCare", System.currentTimeMillis()).apply()
            try {
                val request = JSONObject().put("type", "personal_check").put("night", hour() < 4)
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
