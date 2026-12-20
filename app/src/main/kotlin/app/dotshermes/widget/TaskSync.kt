package app.dotshermes.widget

import android.content.Context
import android.content.SharedPreferences
import androidx.work.*
import app.dotshermes.push.QuickReply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

class TaskSync(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = serial.withLock {
        val context = applicationContext
        val owner = TaskWidget.owner() ?: return Result.success()
        val prefs = TaskWidget.prefs(context)
        val complete = inputData.getString("complete")
        if (complete == null && TaskWidget.ids(context).isEmpty()) return Result.success()
        if (complete != null && !prefs.contains(complete)) return Result.success()

        val response = try {
            val frame = JSONObject().put("type", "widget_tasks").put("complete", complete)
            QuickReply.request(owner.id, frame)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { null }
        val retry = synchronized(TaskWidget) {
            if (TaskWidget.owner()?.config != owner.config) return Result.success()
            if (TaskWidget.ids(context).isEmpty()) {
                if (complete != null) prefs.edit().remove(complete).apply()
                return Result.success()
            }
            applySync(prefs, response, complete, runAttemptCount)
        }
        TaskWidget.render(context)
        if (retry) Result.retry() else Result.success()
    }

    companion object {
        // A slower list request must never overwrite an acknowledged completion.
        private val serial = Mutex()
        internal fun enqueue(context: Context, complete: String? = null) {
            val request = OneTimeWorkRequestBuilder<TaskSync>()
                .setInputData(workDataOf("complete" to complete))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "widget-${complete ?: "sync"}", if (complete == null) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
        }
    }
}


// Never replace cached rows with a failed, partial or malformed response.
internal fun applySync(prefs: SharedPreferences, result: JSONObject?, complete: String?, attempt: Int): Boolean {
    val rows = runCatching {
        result?.takeIf { it.optBoolean("ok") }?.getJSONArray("items")?.also { tasks(it) }
    }.getOrNull()
    val retry = rows == null && attempt < 3
    val edit = prefs.edit().putBoolean("failed", rows == null)
    if (rows != null) edit.putString("items", rows.toString())
    if (!retry && complete != null) edit.remove(complete)
    edit.apply()
    return retry
}
