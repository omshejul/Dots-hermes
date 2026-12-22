package app.dotshermes.device

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject

// Keep the binding only. Never build a notification history or forward posted events.
class DeviceNotificationListener : NotificationListenerService() {
    companion object {
        @Volatile internal var connected: DeviceNotificationListener? = null
            private set
    }

    override fun onListenerConnected() { connected = this }
    override fun onListenerDisconnected() { if (connected === this) connected = null }
    override fun onDestroy() {
        onListenerDisconnected()
        super.onDestroy()
    }
}

internal fun Context.hasNotificationAccess(): Boolean = if (Build.VERSION.SDK_INT >= 27) {
    getSystemService(NotificationManager::class.java)
        .isNotificationListenerAccessGranted(ComponentName(this, DeviceNotificationListener::class.java))
} else packageName in NotificationManagerCompat.getEnabledListenerPackages(this)

internal fun Context.notificationSnapshot(): JSONObject {
    if (!hasNotificationAccess()) return issue("android_notification_access_required")
    val listener = DeviceNotificationListener.connected ?: return issue("notification_listener_unavailable")
    val rows = listener.activeNotifications ?: return issue("notification_listener_unavailable")
    val rankings = listener.currentRanking
    val rank = NotificationListenerService.Ranking()
    val result = activeNotices(rows, packageName, System.currentTimeMillis()) {
        rankings?.getRanking(it.key, rank) == true && rank.importance >= NotificationManager.IMPORTANCE_HIGH
    }
    return if (listener === DeviceNotificationListener.connected && hasNotificationAccess()) result
        else issue("notification_listener_unavailable")
}

private val credential = Regex("""\b(otp|pin|passcode|password|code|one.time|2fa)\b|ओटीपी""")
private val missedCall = Regex("""\bmissed (?:voice |video )?calls?\b|मिस्ड कॉल""")
private val ride = Regex("""\b(driver|ride|cab|taxi|uber|ola|rapido)\b|ड्राइवर|कैब""")
private val arrived = Regex("""\b(arrived|waiting|is here|at (?:the |your )?pickup)\b|पहुंच|पहुँच|आ गई""")
private val delivery = Regex("""\b(delivery|delivered|parcel|shipment|order is on (?:its|the) way)\b|डिलीवरी|पार्सल""")
private val payment = Regex("""\b(payment|upi|debited|credited|refund|money (?:sent|received))\b|भुगतान|डेबिट|क्रेडिट""")

// Classify bounded snippets locally. Even a high-priority notice is only a hint.
private fun Notification.hint(important: Boolean): String? {
    val text = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT).joinToString(" ") {
        extras?.getCharSequence(it)?.take(240)?.toString().orEmpty()
    }.lowercase()
    return when {
        credential.containsMatchIn(text) -> null
        category == Notification.CATEGORY_MISSED_CALL || missedCall.containsMatchIn(text) -> "missed_call"
        ride.containsMatchIn(text) && arrived.containsMatchIn(text) -> "cab_arrival"
        delivery.containsMatchIn(text) -> "delivery"
        payment.containsMatchIn(text) -> "payment"
        important && flags and Notification.FLAG_ONGOING_EVENT == 0 -> "important"
        else -> null
    }
}

internal fun activeNotices(
    rows: Array<StatusBarNotification>, ownPackage: String, now: Long,
    important: (StatusBarNotification) -> Boolean,
): JSONObject {
    val active = JSONArray()
    val seen = mutableSetOf<Pair<String, String>>()
    for (row in rows.sortedByDescending { it.postTime }) {
        val n = row.notification
        val age = now - row.postTime
        if (row.user != Process.myUserHandle() || row.packageName == ownPackage || age !in 0L..7_200_000L ||
            n.visibility == Notification.VISIBILITY_SECRET || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) continue
        val kind = try { n.hint(important(row)) } catch (_: RuntimeException) { null } ?: continue
        if (kind == "cab_arrival" && age > 1_800_000L) continue
        if (!seen.add(row.packageName to kind)) continue
        active.put(JSONObject().put("kind", kind).put("package", row.packageName.take(120))
            .put("age_minutes", age / 60_000))
        if (active.length() == 8) break
    }
    return JSONObject().put("active", active)
}
