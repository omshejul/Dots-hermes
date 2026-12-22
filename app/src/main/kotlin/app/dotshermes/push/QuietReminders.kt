package app.dotshermes.push

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
    private const val GAP = 5 * 60_000L
    private fun owner(c: Context) = TaskWidget.owner(AgentStore(c).agents.value)?.id
    private fun prefs(c: Context, agent: String) = c.getSharedPreferences("held-reminders-$agent", 0)
    @Synchronized fun clear(c: Context, agent: String) = prefs(c, agent).edit().clear().apply()

    fun busy(c: Context, agent: String) =
        DeviceAccess(c, agent).enabled("call_state") && c.liveCall() == "busy"

    fun asleep(c: Context, agent: String): Boolean {
        if (!DeviceAccess(c, agent).enabled("sleep") || (AppContainer.inForeground && c.inUse())) return false
        val now = System.currentTimeMillis()
        if (now - prefs(c, agent).getLong("awake", 0) in 0L..1_200_000L) return false
        return MotionSignals.snapshot(c, agent, "sleep").optString("state") == "asleep"
    }

    fun awake(c: Context, agent: String) {
        synchronized(this) {
            val now = System.currentTimeMillis()
            prefs(c, agent).edit().putLong("awake", now).putLong("last", now).remove("sleeping").apply()
        }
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

    // Record an estimated sleep transition once, even when no alert is waiting.
    // A repeated foreground event, phone broadcast or retry must never move the deadline.
    private fun sleepHold(c: Context, agent: String, store: SharedPreferences, now: Long): Boolean {
        val sleeping = asleep(c, agent)
        val observed = store.getLong("sleeping", 0L)
        if (sleeping) {
            store.edit().putLong("sleeping", now).apply()
        } else if (observed != 0L) {
            val edit = store.edit().remove("sleeping")
            if (now - observed in 0L..1_500_000L && DeviceAccess(c, agent).enabled("sleep"))
                edit.putLong("last", now)
            edit.apply()
        }
        return sleeping
    }

    // The two delivery paths already lock their own receipt stores. Only reserve a
    // slot under this shared lock. Never call back into either path while holding it.
    @Synchronized private fun defer(c: Context, agent: String, item: DueReminder?, seq: Long, retryAt: Long?): Boolean {
        if (agent.isEmpty() || owner(c) != agent) return retryAt != null
        val store = prefs(c, agent)
        val now = retryAt ?: System.currentTimeMillis()
        val key = if (item != null) "due:" + item.id else "check"
        val check = store.getLong("check", 0L)
        if (retryAt != null && (!store.contains(key) || item == null && check != seq)) return true
        if (retryAt == null && item == null && seq <= check) return true

        val sleeping = sleepHold(c, agent, store, now)
        val age = now - (item?.at ?: store.getLong("at", now))
        val since = now - store.getLong("last", now - GAP)
        val planned = Alarms.wakeDelay(c, agent, now)
        val delay = when {
            planned > 0L -> planned
            busy(c, agent) -> 60_000L
            sleeping && age in -60_000L..43_200_000L -> GAP
            // A concurrent recheck may have captured its time just before another
            // receiver reserved a slot. It must not release a second alert.
            since in -GAP until GAP -> GAP - since.coerceAtLeast(0L)
            // A new arrival must not jump the queue if Android alarms were delayed.
            retryAt == null && store.all.keys.any { it.startsWith("due:") || it == "check" } -> 1_000L
            else -> 0L
        }
        if (delay == 0L) {
            val edit = store.edit().putLong("last", now)
            if (item == null) edit.remove("check").remove("at")
            edit.apply()
            return false
        }
        if (retryAt == null && (item == null || !store.contains(key))) {
            // Distinguish simultaneous arrivals. Keep the event timestamp intact for actions.
            val order = maxOf(now, store.getLong("order", 0L) + 1L)
            val edit = store.edit().putLong("order", order)
            if (item == null) {
                // One chat notification covers all pending check-ins. Keep only the newest ID.
                edit.putLong("check", seq).putLong("at", order)
            } else {
                val value = JSONObject().put("id", item.id).put("body", item.body).put("group", item.group)
                    .put("place", item.place).put("at", item.at).put("checkin", item.checkin).put("order", order)
                edit.putString(key, value.toString())
            }
            if (!edit.commit()) return false
        }
        retry(c, delay)
        return true
    }

    fun holdCheck(c: Context, agent: String, seq: Long, retryAt: Long?) = defer(c, agent, null, seq, retryAt)
    fun hold(c: Context, item: DueReminder, retryAt: Long?) = defer(c, item.agent, item, 0, retryAt)

    @Synchronized fun discardCheck(c: Context, agent: String, seq: Long) {
        val store = prefs(c, agent)
        if (store.getLong("check", 0L) == seq) store.edit().remove("check").remove("at").apply()
    }

    fun recheck(c: Context, now: Long = System.currentTimeMillis(),
                receipts: (String) -> ChatReceipts = { AppContainer.agents.repo(it).receipts }) {
        val agent = owner(c) ?: return
        val store = prefs(c, agent)
        val snapshot = synchronized(this) {
            sleepHold(c, agent, store, now)
            store.all
        }
        val seq = snapshot["check"] as? Long ?: 0L
        val waiting = mutableListOf<Pair<Long, DueReminder?>>()
        if (seq > 0L) waiting.add((snapshot["at"] as? Long ?: 0L) to null)
        for ((key, value) in snapshot) {
            if (!key.startsWith("due:") || value !is String) continue
            runCatching {
                val data = JSONObject(value)
                val item = DueReminder(data.getString("id"), data.getString("body"), agent, data.optBoolean("group"),
                    data.optString("place"), data.getLong("at"), data.optString("checkin"))
                waiting.add(data.optLong("order", item.at) to item)
            }.onFailure { store.edit().remove(key).apply() }
        }
        for ((_, item) in waiting.sortedBy { it.first }) {
            if (item == null) {
                receipts(agent).resumeCheck(seq, now)
                if (store.getLong("check", 0L) == seq) return
            } else {
                DueReminders.deliver(c, item, now)
                if (store.contains("due:" + item.id)) return
            }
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
