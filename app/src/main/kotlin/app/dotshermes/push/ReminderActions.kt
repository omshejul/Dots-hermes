package app.dotshermes.push

import android.content.*
import androidx.core.content.ContextCompat
import androidx.work.*
import app.dotshermes.AppContainer
import org.json.JSONObject

object ReminderHints {
    fun sync(context: Context, remote: String, next: Long) {
        if (remote.isNotBlank()) context.getSharedPreferences("reminders", 0).edit().putLong(remote, next).apply()
    }

    fun register(context: Context) {
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = check(c)
        }, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun check(context: Context) {
        val store = context.getSharedPreferences("reminders", 0)
        val now = System.currentTimeMillis()
        for (agent in AppContainer.agents.store.agents.value) {
            val remote = agent.remoteId ?: continue
            if (store.getLong(remote, 0) !in 1L..now || now - store.getLong("last-$remote", 0) < 120000) continue
            store.edit().putLong("last-$remote", now).apply()
            ReminderWorker.enqueue(context, agent.id, "", "")
        }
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
        val frame = JSONObject().put("type", if (batch.isEmpty()) "reminder_check" else "reminder_action")
            .put("batch", batch).put("action", inputData.getString("action"))
        val result = QuickReply.request(agent, frame, 15000)
        if (result == null && batch.isNotEmpty() && runAttemptCount < 4) return Result.retry()
        if (result == null && batch.isNotEmpty()) Notifications.showAgentMessage(applicationContext, agent,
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
