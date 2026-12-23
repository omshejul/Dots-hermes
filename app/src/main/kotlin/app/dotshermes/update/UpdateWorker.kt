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
import app.dotshermes.LauncherIcon
import java.util.concurrent.TimeUnit

class UpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Catch a new portrait day while the app is closed, without another alarm or job.
        LauncherIcon.refreshInBackground(applicationContext)
        val updater = AppContainer.updater
        val release = updater.check()
            ?: return if (updater.state.value is UpdateState.Failed && runAttemptCount < 3) Result.retry() else Result.success()
        if (!AppContainer.inForeground && updater.markNotified(release)) {
            UpdateNotifications.showAvailable(applicationContext, release)
        }
        return Result.success()
    }

    companion object {
        private const val NAME = "update-check"

        /** Update the existing 12-hour schedule in place. */
        fun schedule(context: Context) {
            if (!AppContainer.updater.enabled) return
            val request = PeriodicWorkRequestBuilder<UpdateWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
