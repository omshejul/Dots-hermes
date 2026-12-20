package app.dotshermes.data.gateway

import android.content.Context
import androidx.work.*
import app.dotshermes.AppContainer
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A process restart or Doze may interrupt the live socket. Resume the same sender on connectivity. */
class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString("agent") ?: return@withContext Result.success()
        val registry = AppContainer.agents
        val link = registry.store.get(id) ?: return@withContext Result.success()
        val store = LocalChat.open(applicationContext, id, link.config)
        if (store.first() == null) return@withContext Result.success()
        val repo = registry.repo(id)
        if (registry.store.get(id)?.config != link.config) return@withContext Result.success()
        repo.startSaved(link.config)
        repo.flush()
        val drained = withTimeoutOrNull(40_000) {
            while (store.first() != null && registry.store.get(id)?.config == link.config) delay(500)
            true
        }
        if (drained == true) Result.success() else Result.retry()
    }

    companion object {
        internal fun schedule(context: Context, agent: String, restoring: Boolean) {
            val request = OneTimeWorkRequestBuilder<OutboxWorker>()
                .setInputData(workDataOf("agent" to agent))
                .setInitialDelay(8, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()
            // A worker restoring the queue must never replace itself and reset its backoff.
            val policy = if (restoring) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
            WorkManager.getInstance(context).enqueueUniqueWork("outbox:$agent", policy, request)
        }
    }
}
