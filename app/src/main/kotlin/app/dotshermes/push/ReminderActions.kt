package app.dotshermes.push

import android.content.*
import androidx.core.content.ContextCompat
import androidx.work.*
import app.dotshermes.AppContainer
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
                    Intent.ACTION_SCREEN_OFF -> { cancel(); PersonalCheck.cancel() }
                    Intent.ACTION_USER_PRESENT -> {
                        app.dotshermes.widget.TaskWidget.hide(c)
                        if (PresenceService.enabled(c)) AppContainer.agents.store.agents.value
                            .filter { it.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL }
                            .forEach { app.dotshermes.device.DeviceAccess(c, it.id).observedUnlock() }
                        schedule(c, 10_000)
                        PersonalCheck.unlocked(c.applicationContext)
                    }
                    Intent.ACTION_TIME_CHANGED -> schedule(c)
                    else -> schedule(c, 10_000)
                }
            }
        }, IntentFilter(Intent.ACTION_USER_PRESENT).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_TIME_CHANGED)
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
        context.getSystemService(android.app.NotificationManager::class.java).cancel(id, 4)
    }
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
        val frame = JSONObject().put("type", if (batch.isEmpty()) "reminder_check" else "reminder_action")
            .put("batch", batch).put("action", inputData.getString("action"))
        val result = QuickReply.request(agent, frame, 15000)
        if (result == null && batch.isNotEmpty() && runAttemptCount < 4) return Result.retry()
        if (batch.isNotEmpty() && result?.optBoolean("ok") != true) Notifications.showAgentMessage(applicationContext, agent,
            "message", "I couldn’t update that reminder. Please check it in chat.")
        return Result.success()
    }

    companion object {
        fun enqueue(context: Context, agent: String, batch: String, action: String) {
            val work = OneTimeWorkRequestBuilder<ReminderWorker>()
                .setInputData(workDataOf("agent" to agent, "batch" to batch, "action" to action))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("reminder-$agent-$batch", ExistingWorkPolicy.KEEP, work)
        }
    }
}
