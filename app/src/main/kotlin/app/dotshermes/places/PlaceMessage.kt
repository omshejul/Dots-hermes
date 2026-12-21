package app.dotshermes.places

import android.content.Context
import androidx.work.*
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.push.QuickReply
import org.json.JSONObject

// Android notifies locally. A retry adds the same message to chat without a second push.
class PlaceMessage(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val agent = inputData.getString("agent") ?: return Result.failure()
        val link = AppContainer.agents.store.get(agent) ?: return Result.success()
        if (link.url != BuildConfig.DEFAULT_GATEWAY_URL || link.remoteId != inputData.getString("remote")) return Result.success()
        val frame = JSONObject().put("type", "place_message").put("id", id.toString())
            .put("text", inputData.getString("text")).put("ts", inputData.getLong("ts", 0))
        if (inputData.getBoolean("reminder", false)) {
            frame.put("reminder", true).put("urgent", inputData.getBoolean("urgent", false))
                .put("checkin", inputData.getString("checkin"))
        }
        val reply = QuickReply.request(agent, frame, 15000)
        return if (reply?.optBoolean("ok") == true) Result.success()
            else if (runAttemptCount < 6) Result.retry() else Result.failure()
    }

    companion object {
        fun send(context: Context, text: String, now: Long, occurrence: java.util.UUID? = null,
                 checkin: String = "", urgent: Boolean = false) {
            val link = AppContainer.agents.store.agents.value.singleOrNull { it.url == BuildConfig.DEFAULT_GATEWAY_URL } ?: return
            val work = OneTimeWorkRequestBuilder<PlaceMessage>()
                .apply { if (occurrence != null) setId(occurrence) }
                .setInputData(workDataOf("agent" to link.id, "remote" to link.remoteId, "text" to text, "ts" to now,
                    "reminder" to (occurrence != null), "checkin" to checkin, "urgent" to urgent))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueue(work)
        }
    }
}
