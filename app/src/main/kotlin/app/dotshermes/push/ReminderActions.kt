package app.dotshermes.push

import android.content.*
import androidx.core.content.ContextCompat
import androidx.work.*
import app.dotshermes.AppContainer
import app.dotshermes.data.model.MessageContent
import app.dotshermes.device.RoutineLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object ReminderHints {
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    fun cancel() = handler.removeCallbacksAndMessages(null)

    fun schedule(context: Context, grace: Long = 0) {
        val app = context.applicationContext
        handler.post {
            cancel()
            if (!PresenceService.enabled(app) || !app.inUse() || !app.reminderAlertsEnabled()) return@post
            val now = System.currentTimeMillis()
            val store = app.getSharedPreferences("reminders", 0)
            val delay = AppContainer.agents.store.agents.value.mapNotNull { agent ->
                val remote = agent.remoteId ?: return@mapNotNull null
                nextCheck(store.getLong(remote, 0), store.getLong("last-$remote", 0), now)
            }.minOrNull() ?: return@post
            handler.postDelayed({
                if (PresenceService.enabled(app) && app.inUse()) check(app)
            }, maxOf(grace, delay))
        }
    }

    fun sync(context: Context, remote: String, next: Long) {
        if (remote.isNotBlank()) context.getSharedPreferences("reminders", 0).edit().putLong(remote, next).apply()
        schedule(context)
    }

    fun register(context: Context) {
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        cancel()
                        PersonalCheck.cancel()
                        RoutineLog.phone(c, false)
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        if (c.inUse()) RoutineLog.phone(c, true)
                        schedule(c, 10_000)
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        RoutineLog.phone(c, true)
                        app.dotshermes.widget.TaskWidget.hide(c)
                        if (PresenceService.enabled(c)) AppContainer.agents.store.agents.value
                            .filter { it.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL }
                            .forEach { app.dotshermes.device.DeviceAccess(c, it.id).observedUnlock() }
                        schedule(c, 10_000)
                        PersonalCheck.unlocked(c.applicationContext)
                    }
                    Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                        RoutineLog.resetSession()
                        schedule(c)
                    }
                    Intent.ACTION_BATTERY_LOW -> RoutineLog.record(c, "low_battery")
                    Intent.ACTION_BATTERY_CHANGED -> if (RoutineLog.enabled(c)) {
                        AppContainer.agents.activeRepo.value.batteryChanged(i)
                    }
                    android.os.BatteryManager.ACTION_CHARGING -> RoutineLog.record(c, "charging_start")
                    android.os.BatteryManager.ACTION_DISCHARGING -> RoutineLog.record(c, "charging_end")
                }
            }
        }, IntentFilter(Intent.ACTION_USER_PRESENT).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(android.os.BatteryManager.ACTION_CHARGING)
            addAction(android.os.BatteryManager.ACTION_DISCHARGING)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    @Synchronized
    fun check(context: Context) {
        val store = context.getSharedPreferences("reminders", 0)
        val now = System.currentTimeMillis()
        for (agent in AppContainer.agents.store.agents.value) {
            val remote = agent.remoteId ?: continue
            if (nextCheck(store.getLong(remote, 0), store.getLong("last-$remote", 0), now) != 0L) continue
            store.edit().putLong("last-$remote", now).apply()
            ReminderWorker.enqueue(context, agent.id, "", "")
        }
        schedule(context)
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("batch") ?: return
        val agent = intent.getStringExtra("agent") ?: return
        ReminderWorker.enqueue(context, agent, id, intent.action ?: return)
        if (RoutineLog.enabled(context) && app.dotshermes.widget.TaskWidget.owner()?.id == agent) {
            when (intent.action) {
                "done" -> RoutineLog.record(context, "reminder_done")
                "later", "tomorrow" -> RoutineLog.record(context, "reminder_later")
            }
        }
        context.getSystemService(android.app.NotificationManager::class.java).cancel("$agent/$id", 4)
    }
}

// A reply is a private chat message, including when another room is selected.
// Keep the quote for Menaka even if a location event is still syncing.
internal fun quotePrompt(prompt: String, text: String): String =
    prompt.lineSequence().joinToString("\n") { "> $it" } + "\n\n" + text.trim()

internal fun DueReminder.quotedReply(text: String): String {
    val question = parseCheckin(checkin)?.first
    val quote = if (question == null || body.contains(question, true)) body else "$body\n$question"
    return quotePrompt(quote, text)
}

internal suspend fun DueReminder.reply(text: String): Boolean {
    if (group || text.isBlank() || id.isBlank()) return false
    val link = AppContainer.agents.store.get(agent) ?: return false
    val saved = CompletableDeferred<Boolean>()
    AppContainer.agents.repo(agent).sendShared(link.config, MessageContent.Text(quotedReply(text)), replyTo = id) {
        saved.complete(it)
    }
    return saved.await()
}

internal suspend fun DueReminder.snooze(context: Context, until: Long, label: String): Boolean {
    val link = AppContainer.agents.store.get(agent) ?: return false
    if (group || id.isBlank() || until <= System.currentTimeMillis() || label.isBlank()) return false
    val app = context.applicationContext
    // A retry must use the original absolute deadline, never add another delay.
    withContext(Dispatchers.IO) {
        ReminderWorker.enqueue(app, agent, id, "snooze", until, label, link.remoteId).result.get()
    }
    val time = android.text.format.DateFormat.getTimeFormat(app).format(java.util.Date(until))
    android.widget.Toast.makeText(app, "Snooze queued for $time", android.widget.Toast.LENGTH_SHORT).show()
    return true
}

internal fun Data.reminderFrame(batch: String): JSONObject {
    val action = getString("action")
    val frame = JSONObject().put("type", if (batch.isEmpty()) "reminder_check" else "reminder_action")
        .put("batch", batch).put("action", action)
    if (action == "snooze") frame.put("until", getLong("until", 0)).put("label", getString("label"))
    return frame
}

class ReminderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val agent = inputData.getString("agent") ?: return Result.failure()
        val batch = inputData.getString("batch").orEmpty()
        if (batch.isEmpty()) {
            val context = applicationContext
            val remote = AppContainer.agents.store.get(agent)?.remoteId ?: return Result.success()
            val due = context.getSharedPreferences("reminders", 0).getLong(remote, 0)
            val allowed = PresenceService.enabled(context) && context.reminderAlertsEnabled()
            if (!canRunCheck(due, System.currentTimeMillis(), context.inUse(), AppContainer.inForeground, allowed)) {
                return Result.success()
            }
        }
        val link = AppContainer.agents.store.get(agent) ?: return Result.success()
        if (inputData.getString("action") == "snooze" && link.remoteId != inputData.getString("remote"))
            return Result.success()
        val result = QuickReply.request(agent, inputData.reminderFrame(batch), 15000, expected = link.config)
        if ((result == null || result.optBoolean("retry")) && batch.isNotEmpty() && runAttemptCount < 4) return Result.retry()
        if (batch.isNotEmpty() && result?.optBoolean("ok") != true) Notifications.showAgentMessage(applicationContext, agent,
            "message", "I couldn’t update that reminder. Please check it in chat.")
        return Result.success()
    }

    companion object {
        fun enqueue(context: Context, agent: String, batch: String, action: String,
                    until: Long = 0, label: String = "", remote: String? = null): Operation {
            val work = OneTimeWorkRequestBuilder<ReminderWorker>()
                .setInputData(workDataOf("agent" to agent, "batch" to batch, "action" to action,
                    "until" to until, "label" to label, "remote" to remote))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            return WorkManager.getInstance(context).enqueueUniqueWork("reminder-$agent-$batch", ExistingWorkPolicy.KEEP, work)
        }
    }
}
