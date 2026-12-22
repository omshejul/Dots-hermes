package app.dotshermes.push

import android.app.*
import android.content.*
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.dotshermes.MainActivity
import app.dotshermes.R

internal fun Context.inUse(): Boolean {
    val lock = getSystemService(KeyguardManager::class.java)
    return getSystemService(PowerManager::class.java).isInteractive &&
        !lock.isKeyguardLocked && !lock.isDeviceLocked
}

internal fun Context.reminderAlertsEnabled(urgent: Boolean = false): Boolean {
    val manager = getSystemService(NotificationManager::class.java)
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(if (urgent) Alarms.CHANNEL else ChatSound.channel(this))?.importance != NotificationManager.IMPORTANCE_NONE
}

class PresenceBoot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            app.dotshermes.device.MotionSignals.refresh(context, force = true)
            QuietReminders.recheck(context)
            PresenceService.ensure(context)
        }
    }
}

class PresenceService : Service() {
    companion object {
        private const val CHANNEL = "menaka_presence"
        fun enabled(c: Context) = c.getSharedPreferences("reminders", 0).getBoolean("presence", false)
        fun enable(c: Context, value: Boolean) {
            c.getSharedPreferences("reminders", 0).edit().putBoolean("presence", value).apply()
            if (!value) {
                app.dotshermes.device.RoutineLog.resetSession()
                c.stopService(Intent(c, PresenceService::class.java))
            }
        }
        fun ensure(c: Context): Boolean {
            if (!enabled(c) || !c.reminderAlertsEnabled()) return false
            return try {
                ContextCompat.startForegroundService(c, Intent(c, PresenceService::class.java))
                true
            } catch (e: RuntimeException) {
                android.util.Log.w("Menaka", "Reminder service start deferred", e)
                false
            }
        }
    }

    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "pause") {
            enable(this, false)
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Unlock detection", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
            setSound(null, null)
        })
        val open = PendingIntent.getActivity(this, 709, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getService(this, 710, Intent(this, PresenceService::class.java).setAction("pause"), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setColor(Notifications.accent())
            .setSmallIcon(R.drawable.ic_stat_hermes).setContentTitle("Menaka reminders")
            .setContentText("Checking for due tasks when you use your phone.")
            .setOngoing(true).setSilent(true).setContentIntent(open)
            .addAction(0, "Pause detection", pause).build()
        startForeground(709, notification)
        if (!enabled(this) || !reminderAlertsEnabled()) {
            stopSelf()
            return START_NOT_STICKY
        }
        ReminderHints.schedule(this)
        return START_STICKY
    }
    override fun onDestroy() {
        ReminderHints.cancel()
        super.onDestroy()
    }
}
