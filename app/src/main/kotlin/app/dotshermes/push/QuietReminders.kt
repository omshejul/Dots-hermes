package app.dotshermes.push

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import app.dotshermes.AppContainer
import app.dotshermes.data.AgentStore
import app.dotshermes.device.DeviceAccess
import app.dotshermes.device.MotionSignals
import app.dotshermes.device.liveCall
import app.dotshermes.widget.TaskWidget
import org.json.JSONObject

// Hold only ordinary phone alerts. Chat history, ringing alarms and the original
// schedule stay intact. Use the same occurrence key for FCM and live socket delivery.
internal object QuietReminders {
    private fun owner(c: Context) = TaskWidget.owner(AgentStore(c).agents.value)?.id
    private fun prefs(c: Context, agent: String) = c.getSharedPreferences("held-reminders-$agent", 0)
    fun clear(c: Context, agent: String) = prefs(c, agent).edit().clear().apply()

    fun busy(c: Context, agent: String) =
        DeviceAccess(c, agent).enabled("call_state") && c.liveCall() == "busy"

    fun asleep(c: Context, agent: String): Boolean {
        if (!DeviceAccess(c, agent).enabled("sleep") || (AppContainer.inForeground && c.inUse())) return false
        val now = System.currentTimeMillis()
        if (now - prefs(c, agent).getLong("awake", 0) in 0L..1_200_000L) return false
        return MotionSignals.snapshot(c, agent, "sleep").optString("state") == "asleep"
    }

    fun awake(c: Context, agent: String) {
        prefs(c, agent).edit().putLong("awake", System.currentTimeMillis()).apply()
        recheck(c)
    }

    // No recurring job. Only arm a fallback while something is held. Some VoIP
    // clients never send a phone-state broadcast, and sleep estimates can expire.
    private fun retry(c: Context, delay: Long) {
        val alarm = c.getSystemService(AlarmManager::class.java)
        val intent = PendingIntent.getBroadcast(c, 0, Intent(c, QuietReminderReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        alarm.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay, intent)
    }

    private fun waitMs(c: Context, agent: String, at: Long): Long {
        if (agent.isEmpty() || owner(c) != agent) return 0L
        val now = System.currentTimeMillis()
        val planned = Alarms.wakeDelay(c, agent, now)
        return when {
            planned > 0 -> planned
            busy(c, agent) -> 60_000L
            now - at in -60_000L..43_200_000L && asleep(c, agent) -> 300_000L
            else -> 0L
        }
    }

    // Timed follow-ups use chat receipts. Hold only the latest sequence and
    // recheck unread status instead of saving a second copy of the message.
    fun holdCheck(c: Context, agent: String, seq: Long): Boolean {
        val delay = waitMs(c, agent, System.currentTimeMillis())
        if (delay == 0L) return false
        val store = prefs(c, agent)
        if (seq > store.getLong("check", 0L)) {
            store.edit().putLong("check", seq).putLong("at", System.currentTimeMillis()).apply()
        }
        retry(c, delay)
        return true
    }

    // Called with the DueReminders lock held, including when draining after a restart.
    fun hold(c: Context, item: DueReminder): Boolean {
        val delay = waitMs(c, item.agent, item.at)
        if (delay == 0L) return false
        val store = prefs(c, item.agent)
        val key = "due:" + item.id
        if (!store.contains(key)) {
            val value = JSONObject().put("id", item.id).put("body", item.body).put("group", item.group)
                .put("place", item.place).put("at", item.at).put("checkin", item.checkin)
            if (!store.edit().putString(key, value.toString()).commit()) return false
        }
        retry(c, delay)
        return true
    }

    fun recheck(c: Context, receipts: (String) -> ChatReceipts = { AppContainer.agents.repo(it).receipts }) {
        val agent = owner(c) ?: return
        val store = prefs(c, agent)
        val seq = store.getLong("check", 0L)
        if (seq > 0) {
            val delay = waitMs(c, agent, store.getLong("at", 0))
            if (delay > 0) retry(c, delay) else {
                store.edit().remove("check").remove("at").apply()
                receipts(agent).resumeCheck(seq)
            }
        }
        for ((key, value) in store.all) {
            if (!key.startsWith("due:") || value !is String) continue
            val item = runCatching {
                val data = JSONObject(value)
                DueReminder(data.getString("id"), data.getString("body"), agent, data.optBoolean("group"),
                    data.optString("place"), data.getLong("at"), data.optString("checkin"))
            }.getOrNull()
            if (item != null && owner(c) == agent) DueReminders.deliver(c, item)
            else store.edit().remove(key).apply()
        }
    }

    fun released(c: Context, item: DueReminder) {
        val store = prefs(c, item.agent)
        if (store.contains("due:" + item.id)) store.edit().remove("due:" + item.id).apply()
    }
}

class QuietReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = QuietReminders.recheck(context)
}
