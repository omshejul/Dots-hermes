package app.dotshermes.update

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.dotshermes.AppContainer
import java.util.concurrent.TimeUnit

class UpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val updater = AppContainer.updater
        if (AppContainer.inForeground) return Result.retry()
        val release = updater.check(force = true)
            ?: return if (updater.state.value is UpdateState.Failed && runAttemptCount < 3) Result.retry() else Result.success()
        if (updater.canInstall()) {
            updater.install(release, background = true)
            if (updater.state.value is UpdateState.Installing) return Result.success()
            if (runAttemptCount < 3) return Result.retry()
        }
        if (!AppContainer.inForeground && updater.markNotified(release)) {
            UpdateNotifications.showAvailable(applicationContext, release)
        }
        return Result.success()
    }

    companion object {
        private const val NAME = "update-check"

        /** Idempotent : garde la planification existante, à appeler à chaque démarrage. */
        fun schedule(context: Context) {
            if (!AppContainer.updater.enabled) return
            val request = PeriodicWorkRequestBuilder<UpdateWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
