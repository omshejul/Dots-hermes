package app.dotshermes.push

import android.app.*
import android.content.*
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.AppContainer
import app.dotshermes.R
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

internal data class Ring(val id: String, val agent: String, val title: String, val description: String, val at: Long,
                         val local: Boolean = false, val snoozed: Boolean = false, val checkin: String = "", val period: Int = 0,
                         val wakeUp: Boolean = false, val wakeReleased: Boolean = false, val sleepMs: Long = 0L) {
    fun encode() = JSONObject().put("id",id).put("agent",agent).put("title",title).put("description",description)
        .put("at",at).put("local",local).put("snoozed",snoozed).put("checkin",checkin).put("period",period)
        .put("wake_up",wakeUp).put("wake_released",wakeReleased).put("sleep_ms",sleepMs).toString()
    // The occurrence ID keeps the original IST slot even after local snoozes.
    fun following(now: Long): Ring? {
        if (period != 1 && period != 7 || local || !id.startsWith("alarm-")) return null
        val base = (id.substringAfterLast('-').toLongOrNull() ?: return null) * 1000L
        val step = period * 86400000L
        val next = base + maxOf(1L,(now - base) / step + 1) * step
        return copy(id=id.substringBeforeLast('-')+"-"+next/1000,at=next,snoozed=false,wakeReleased=false)
    }
    companion object {
        fun decode(raw: String) = JSONObject(raw).run {
            Ring(getString("id"), getString("agent"), getString("title"), optString("description"), getLong("at"),
                optBoolean("local"), optBoolean("snoozed"),optString("checkin"),optInt("period"),
                optBoolean("wake_up"),optBoolean("wake_released"),optLong("sleep_ms"))
        }
    }
}

internal object Alarms {
    const val SNOOZE = 540000L
    const val CHANNEL = "menaka_alarm"
    const val ID = 6236
    val stopped = MutableStateFlow<List<Ring>>(emptyList())
    val current = MutableStateFlow<Ring?>(null)
    val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private fun prefs(c: Context) = c.getSharedPreferences("menaka_alarms", 0)
    fun sound(c: Context) = ChatSound.entries.find { it.name == prefs(c).getString("sound", "") } ?: ChatSound.Veena
    fun sound(c: Context, tone: ChatSound) = prefs(c).edit().putString("sound",tone.name).apply()
    fun exact(c: Context) = Build.VERSION.SDK_INT < 31 || c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    private fun all(c: Context) = prefs(c).all.filterKeys { it.startsWith("ring:") }.values
        .mapNotNull { runCatching { Ring.decode(it as String) }.getOrNull() }.sortedBy { it.at }
    // A place alert can fire offline. Keep the planned interval alongside its alarm.
    fun wakeDelay(c: Context, agent: String, now: Long): Long = all(c).maxOfOrNull {
        val until = it.at - now
        when {
            it.agent != agent || !it.wakeUp || it.wakeReleased -> 0L
            until in -1_800_000L..0L -> 60_000L
            until > 0 && (it.snoozed || until <= it.sleepMs.coerceIn(0L, 43_200_000L)) -> until
            else -> 0L
        }
    } ?: 0L
    private fun intent(c: Context, r: Ring, action: String) = PendingIntent.getBroadcast(c, 0,
        Intent(c, AlarmReceiver::class.java).setAction(action).setData(Uri.parse("menaka://alarm/${Uri.encode(r.id)}/${r.at}"))
            .putExtra("id", r.id).putExtra("at", r.at), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun schedule(c: Context, r: Ring) {
        val manager = c.getSystemService(AlarmManager::class.java)
        val fire = intent(c,r,"ring")
        if (exact(c)) try {
            manager.setAlarmClock(AlarmManager.AlarmClockInfo(r.at, null),fire)
            return
        } catch (_: SecurityException) { /* permission changed */ }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,r.at,fire)
    }
    private fun remove(c: Context, r: Ring) {
        c.getSystemService(AlarmManager::class.java).cancel(intent(c,r,"ring"))
        val store = prefs(c)
        val edit = store.edit().remove("ring:"+r.id).putLong("done:"+r.id,System.currentTimeMillis())
        store.all.forEach { (k,v) -> if (k.startsWith("done:") && v is Long && v < System.currentTimeMillis()-86400000) edit.remove(k) }
        edit.commit()
    }
    @Synchronized fun sync(c: Context, agent: String, rings: List<Ring>) {
        val now = System.currentTimeMillis()
        val expected = rings.flatMap { r ->
            if (r.at <= now) listOfNotNull(r, r.following(now)) else listOf(r)
        }
        val existing = all(c).filter { !it.local && it.agent == agent }
        existing.filter { old -> expected.none { it.id == old.id } }.forEach { remove(c,it) }
        expected.forEach { r ->
            val old = existing.find { it.id == r.id }
            if (old != r && old?.snoozed != true) {
                if (old == null && r.at > System.currentTimeMillis()) prefs(c).edit().remove("done:"+r.id).apply()
                save(c,r)
            }
        }
        refresh(c)
        // A release, edit or cancellation can bring a held reminder forward.
        if (existing.any { it.wakeUp && it !in expected }) {
            if (expected.any { r -> r.wakeReleased && existing.any { it.id == r.id && !it.wakeReleased } })
                QuietReminders.awake(c, agent)
            else QuietReminders.recheck(c)
        }
    }
    private fun save(c: Context, r: Ring) {
        if (prefs(c).contains("done:"+r.id) || r.title.isBlank() || r.id.isBlank()) return
        prefs(c).edit().putString("ring:"+r.id,r.encode()).commit()
        if (r.at > System.currentTimeMillis()) schedule(c,r)
    }
    @Synchronized fun deliver(c: Context, r: Ring) {
        if (!prefs(c).contains("ring:"+r.id)) save(c,r)
        refresh(c)
    }
    private fun armNext(c: Context, r: Ring, now: Long) {
        val next = r.following(now) ?: return
        if (!prefs(c).contains("ring:"+next.id)) save(c,next)
    }
    @Synchronized fun restore(c: Context) {
        all(c).forEach { schedule(c,it) }
    }
    @Synchronized fun action(c: Context, id: String, at: Long, action: String) {
        val r = all(c).find { it.id == id && it.at == at } ?: return
        if (r.at <= System.currentTimeMillis()) armNext(c,r,System.currentTimeMillis())
        when (action) {
            "stop" -> {
                stopped.value += r
                if (!r.local) ReminderWorker.enqueue(c,r.agent,r.id,"done")
                remove(c,r)
                if (prefs(c).contains("done:" + r.id))
                    app.dotshermes.device.PhoneHistory.save(c, "alarm_stop", if (r.local) "Location alarm" else r.title, r.agent)
            }
            "snooze" -> {
                val later = r.copy(at = System.currentTimeMillis() + SNOOZE, snoozed = true)
                save(c, later)
                if (later in all(c)) app.dotshermes.device.PhoneHistory.save(c, "alarm_snooze", if (r.local) "Location alarm" else r.title, r.agent)
            }
            "ring" -> if (r.at > System.currentTimeMillis()) schedule(c,r)
        }
        refresh(c)
        if (r.wakeUp && !r.wakeReleased && action == "stop") QuietReminders.awake(c, r.agent)
    }
    @Synchronized fun refresh(c: Context) {
        val now = System.currentTimeMillis()
        // After a long shutdown recover only the newest slot within the two-hour grace period.
        all(c).filter { it.period > 0 && now - it.at >= 7200000L }.forEach { old ->
            val recent = old.following(now - 7200000L) ?: return@forEach
            if (recent.at <= now && !prefs(c).contains("ring:"+recent.id)) save(c, recent)
        }
        val due = all(c).filter { it.at <= now }
        due.forEach { armNext(c,it,now) }
        // Don't replay a backlog after the phone has been powered off.
        val stale = due.filter { it.period > 0 && now - it.at >= 7200000L }
        stale.forEach { remove(c,it) }
        val next = due.firstOrNull { it !in stale }
        val previous = current.value
        current.value = next
        if (next == null) {
            if (previous != null) {
                c.stopService(Intent(c, AlarmPlayer::class.java))
                c.getSystemService(NotificationManager::class.java).cancel(ID)
            }
            return
        }
        if (previous == next && AlarmPlayer.running) return
        try {
            ContextCompat.startForegroundService(c, Intent(c, AlarmPlayer::class.java))
        } catch (_: RuntimeException) {
            val fallback = notification(c,next, true)
            fallback.flags = fallback.flags or Notification.FLAG_INSISTENT
            c.getSystemService(NotificationManager::class.java).notify(ID, fallback)
        }
        if (AppContainer.inForeground && previous == null) runCatching { c.startActivity(screen(c)) }
    }
    fun screen(c: Context) = Intent(c, AlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    fun notification(c: Context, r: Ring, fallback: Boolean = false): Notification {
        val nm = c.getSystemService(NotificationManager::class.java)
        val channel = if (fallback) CHANNEL + "_" + sound(c).name else CHANNEL
        nm.createNotificationChannel(NotificationChannel(channel,"Urgent alarms",NotificationManager.IMPORTANCE_HIGH).apply {
            if (fallback) setSound(sound(c).uri(c),audio) else setSound(null,null)
            setShowBadge(false)
        })
        val open = PendingIntent.getActivity(c, ID, screen(c), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getActivity(c, ID, screen(c).setAction("stop")
            .setData(Uri.parse("menaka://stop/${Uri.encode(r.id)}/${r.at}"))
            .putExtra("id",r.id).putExtra("at",r.at), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(c,channel).setSmallIcon(R.drawable.ic_stat_hermes)
            .setColor(Notifications.accent(r.agent))
            .setContentTitle(r.title).setContentText(r.description.ifBlank { "Menaka alarm" })
            .setCategory(NotificationCompat.CATEGORY_ALARM).setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(open).setFullScreenIntent(open,true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE).setOngoing(true)
            .addAction(0,"Snooze 9 min",intent(c,r,"snooze")).addAction(0,"Stop",stop).build()
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val id = i.getStringExtra("id")
        if (id == null) Alarms.restore(c) else Alarms.action(c,id,i.getLongExtra("at",0),i.action.orEmpty())
    }
}

class AlarmPlayer : Service() {
    companion object { @Volatile var running = false }
    private var player: MediaPlayer? = null
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val r = Alarms.current.value
        if (r == null) {
            Alarms.restore(this)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(Alarms.ID,Alarms.notification(this,r))
        running = true
        if (player == null) {
            player = runCatching { MediaPlayer.create(this,Alarms.sound(this).resource,Alarms.audio,0) }.getOrNull()
                ?: MediaPlayer.create(this,R.raw.menaka_jhumka,Alarms.audio,0)
            player?.apply {
                setWakeMode(this@AlarmPlayer,PowerManager.PARTIAL_WAKE_LOCK)
                isLooping = true
                start()
            }
        }
        return START_STICKY
    }
    override fun onDestroy() {
        running = false
        player?.release()
        super.onDestroy()
    }
}

class AlarmActivity : ComponentActivity() {
    private fun handle(i: Intent) {
        if (i.action == "stop") Alarms.action(this,i.getStringExtra("id").orEmpty(),i.getLongExtra("at",0),"stop")
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        enableEdgeToEdge()
        handle(intent)
        if (!AlarmPlayer.running) Alarms.refresh(this)
        setContent {
            val r = Alarms.current.collectAsStateWithLifecycle().value
            val pending = Alarms.stopped.collectAsStateWithLifecycle().value.firstOrNull()
            val agent = (r ?: pending)?.agent
            val appearance = if (agent.isNullOrEmpty()) AppContainer.agents.activeAppearance
                else AppContainer.agents.appearance(agent).state
            val palette = appearance.collectAsStateWithLifecycle().value.palette
            when {
                r != null -> androidx.compose.runtime.key(r.id,r.at) {
                    AlarmFace(r, palette) { Alarms.action(this,r.id,r.at,it) }
                }
                pending != null -> androidx.compose.runtime.key(pending.id,pending.at) {
                    AlarmReply(pending, palette) { Alarms.stopped.value -= pending }
                }
                else -> androidx.compose.runtime.LaunchedEffect(Unit) { finish() }
            }
        }
    }
}
