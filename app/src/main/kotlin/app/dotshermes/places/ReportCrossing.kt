package app.dotshermes.places

import android.content.Context
import androidx.work.*
import app.dotshermes.AppContainer
import app.dotshermes.device.PhoneSend
import app.dotshermes.push.Notifications

class ReportCrossing(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("rule") ?: return Result.failure()
        val event = inputData.getString("event") ?: return Result.failure()
        val at = inputData.getLong("at", 0)
        val context = applicationContext
        val places = Places(context)
        val agent = places.rules().singleOrNull { it.id == id }?.monitor ?: return Result.success()
        val status = runCatching { PhoneSend.report(context, agent, id, event, at) }.getOrNull()
        if (status == "waiting") return Result.success()
        if ((status == null || status == "unknown") && event == "enter") return Result.success()
        // Lost confirmation is never authority to retry a send.
        places.remove(id)
        if (AppContainer.agents.store.get(agent) == null || status == "closed") return Result.success()
        val text = when (status) {
            "submitted" -> "Your message was submitted."
            "rejected" -> "Your message wasn’t sent. Check SMS access and the default SIM."
            else -> "I couldn’t confirm your message. Check the conversation before sending again."
        }
        PlaceMessage.send(context, text, System.currentTimeMillis())
        if (!AppContainer.inForeground) Notifications.showAgentMessage(context, agent, "message", text)
        return Result.success()
    }

    companion object {
        fun enqueue(context: Context, id: String, event: String, crossing: Long) {
            val request = OneTimeWorkRequestBuilder<ReportCrossing>()
                .setInputData(workDataOf("rule" to id, "event" to event, "at" to crossing))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            if (android.os.Build.VERSION.SDK_INT >= 31) request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(context).enqueueUniqueWork("report-$id", ExistingWorkPolicy.APPEND_OR_REPLACE, request.build())
        }
    }
}
