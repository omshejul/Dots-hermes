package app.dotshermes.push

import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.dotshermes.AppContainer
import app.dotshermes.ui.chat.notificationCardText
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Only IDs enter the work queue. Ask the paired gateway for the full card, never a clipped push. */
class NotificationCardWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val agent = inputData.getString("agent") ?: return Result.failure()
        val chat = inputData.getString("chat") ?: return Result.failure()
        val id = inputData.getString("id") ?: return Result.failure()
        val seq = inputData.getLong("seq", 0)
        val agents = AppContainer.agents
        val config = agents.store.get(agent)?.config ?: return Result.success()
        val inbox = agents.repo(agent).receipts
        if (inbox.unread.value[chat]?.maxOrNull() != seq ||
            !Notifications.awaitingCard(applicationContext, agent, chat, seq)) return Result.success()
        try {
            val request = JSONObject().put("type", "notification_card").put("id", id)
                .put("chat", chat).put("seq", seq)
            val answer = QuickReply.request(agent, request, timeout = 6_000, expected = config)
            if (answer?.optBoolean("ok") == true && agents.store.get(agent)?.config == config) {
                notificationCardText(answer.optString("text"))?.html?.let { inbox.renderCard(chat, seq, it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The readable caption is already delivered. Never alert again on a retry.
        }
        return Result.success()
    }

    companion object {
        internal fun schedule(context: Context, agent: String, chat: String, seq: Long, id: String) {
            val work = OneTimeWorkRequestBuilder<NotificationCardWorker>()
                .setInputData(workDataOf("agent" to agent, "chat" to chat, "id" to id, "seq" to seq))
            if (Build.VERSION.SDK_INT >= 31) work.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(context).enqueue(work.build())
        }
    }
}
