package app.dotshermes.widget

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import app.dotshermes.R
import androidx.work.*
import app.dotshermes.push.QuickReply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class TaskSync(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val owner = TaskWidget.owner() ?: return Result.success()
        val prefs = TaskWidget.prefs(context)
        if (inputData.getBoolean("expire", false)) {
            TaskWidget.render(context)
            return Result.success()
        }
        val key = inputData.getString("complete")
        if (key != null) {
            val task = prefs.cachedTasks().singleOrNull { it.key == key && it.queued } ?: return Result.success()
            val delivery = TaskWidget.delivery?.takeIf { it.clientId == task.messageId }
            if (runAttemptCount == 0) delivery?.awaitChat()
            if (TaskWidget.owner()?.config != owner.config) return Result.success()
            val sent = request {
                QuickReply.sendToOwner(owner.id, task.message(), task.messageId) { remoteId ->
                    delivery?.remoteId?.value = remoteId
                }
            } == true
            if (!sent && runAttemptCount < 3) return Result.retry()
            synchronized(TaskWidget) {
                if (TaskWidget.owner()?.config != owner.config) return Result.success()
                finishDelivery(prefs, task, sent)
                if (!sent) TaskWidget.render(context)
            }
            if (!sent) withContext(Dispatchers.Main) {
                delivery?.remoteId?.value = ""
                Toast.makeText(context, R.string.widget_unsent, Toast.LENGTH_SHORT).show()
            }
            return Result.success()
        }
        if (TaskWidget.ids(context).isEmpty()) return Result.success()
        val response = request { QuickReply.request(owner.id, JSONObject().put("type", "widget_tasks")) }
        synchronized(TaskWidget) {
            if (TaskWidget.owner()?.config != owner.config || TaskWidget.ids(context).isEmpty()) return Result.success()
            val before = TaskWidget.snapshot(context)
            val failed = prefs.getBoolean("failed", false)
            val loading = !prefs.contains("items")
            val retry = applySync(prefs, response, runAttemptCount)
            if (before != TaskWidget.snapshot(context) || failed != prefs.getBoolean("failed", false) ||
                loading) TaskWidget.render(context)
            return if (retry) Result.retry() else Result.success()
        }
    }

    private suspend fun <T> request(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) { null }

    companion object {
        internal fun enqueue(context: Context, complete: String? = null) {
            val work = WorkManager.getInstance(context)
            val request = OneTimeWorkRequestBuilder<TaskSync>()
                .setInputData(workDataOf("complete" to complete))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            work.enqueueUniqueWork("widget-${complete ?: "sync"}", ExistingWorkPolicy.KEEP, request)
            if (complete != null) work.enqueue(OneTimeWorkRequestBuilder<TaskSync>()
                .setInputData(workDataOf("expire" to true))
                .setInitialDelay(KEEP_MS, TimeUnit.MILLISECONDS).build())
        }
    }
}

internal fun finishDelivery(prefs: SharedPreferences, task: Task, sent: Boolean) {
    val rows = prefs.cachedTasks().map {
        if (it.key != task.key || it.checkedAt != task.checkedAt || !it.queued) it
        else if (sent) it.copy(queued = false)
        else it.copy(checkedAt = 0, queued = false, hidden = false)
    }
    prefs.edit().saveTasks(rows).apply()
}

// A bad or partial sync never replaces the cache or the offline queue.
internal fun applySync(prefs: SharedPreferences, result: JSONObject?, attempt: Int): Boolean {
    val rows = runCatching {
        result?.takeIf { it.optBoolean("ok") }?.getJSONArray("items")?.let { tasks(it) }
    }.getOrNull()
    val edit = prefs.edit().putBoolean("failed", rows == null)
    if (rows != null) edit.saveTasks(mergeTasks(prefs.cachedTasks(), rows, System.currentTimeMillis()))
    edit.apply()
    return rows == null && attempt < 3
}
