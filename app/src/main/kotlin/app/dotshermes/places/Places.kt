package app.dotshermes.places

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import app.dotshermes.AppContainer
import app.dotshermes.push.DueReminder
import app.dotshermes.push.DueReminders
import app.dotshermes.R
import app.dotshermes.push.ChatSound
import app.dotshermes.push.reminderAlertsEnabled
import com.google.android.gms.location.*
import org.json.JSONObject
import java.util.UUID
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun Context.fineLocation() = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
internal fun Context.backgroundLocation() = Build.VERSION.SDK_INT < 29 ||
    checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

internal data class Point(val lat: Double, val lng: Double)
internal data class Rule(val id: String, val command: PlaceCommand, val point: Point, val radius: Float = RADIUS) {
    fun encode() = JSONObject().put("radius", radius.toDouble()).put("place", command.place).put("leave", command.leave)
        .put("urgent",command.urgent).put("description",command.description).put("checkin",command.checkin).put("after", command.after).put("task", command.task).put("repeat", command.repeat).put("lat", point.lat).put("lng", point.lng).toString()
    companion object {
        fun decode(id: String, data: String) = JSONObject(data).run {
            Rule(id, PlaceCommand(getString("place"), getBoolean("leave"), getString("task"), getBoolean("repeat"), optString("after"),optBoolean("urgent"),optString("description"),optString("checkin")),
                Point(getDouble("lat"), getDouble("lng")), optDouble("radius", 150.0).toFloat())
        }
    }
}

internal class Places(private val context: Context) {
    private val store = context.getSharedPreferences("local_places", 0)
    fun names() = store.all.keys.filter { it.startsWith("name:") }.map { it.substringAfter(':') }.sorted()
    fun point(name: String) = store.getString("name:$name", null)?.split(",")?.let { Point(it[0].toDouble(), it[1].toDouble()) }
    fun save(name: String, point: Point) = store.edit().putString("name:$name", "${point.lat},${point.lng}").commit()
    fun forget(name: String) = store.edit().remove("name:$name").commit()
    fun rules() = store.all.mapNotNull { (key, data) ->
        if (key.startsWith("rule:")) Rule.decode(key.substringAfter(':'), data as String) else null
    }
    private fun pending() = PendingIntent.getBroadcast(context, 412,
        Intent(context, PlaceReceiver::class.java).setAction("app.dotshermes.PLACE"),
        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)

    fun remove(id: String) {
        store.edit().remove("rule:$id").remove("entered:$id").remove("fired:$id").commit()
        runCatching { LocationServices.getGeofencingClient(context).removeGeofences(listOf(id)) }
    }

    fun add(c: PlaceCommand, point: Point, editId: String = "", done: (Boolean) -> Unit) {
        val rule = if (editId.isNotEmpty()) {
            if (rules().none { it.id == editId }) return done(false)
            Rule(editId, c, point)
        } else rules().firstOrNull { it.command == c && (c.place != "here" || it.point == point) }
            ?: Rule(UUID.randomUUID().toString(), c, point)
        register(listOf(rule)) { ok ->
            val saved = ok && store.edit().putString("rule:${rule.id}", rule.encode()).commit()
            if (ok && !saved) remove(rule.id)
            done(saved)
        }
    }

    @SuppressLint("MissingPermission")
    fun register(rules: List<Rule>, done: (Boolean) -> Unit) {
        if (rules.isEmpty()) return done(true)
        if (!context.fineLocation() || !context.backgroundLocation()) return done(false)
        val request = GeofencingRequest.Builder().setInitialTrigger(0)
        for ((id, c, p, radius) in rules) {
            val fence = Geofence.Builder().setRequestId(id).setCircularRegion(p.lat, p.lng, radius)
                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                .setTransitionTypes(if (c.leave) Geofence.GEOFENCE_TRANSITION_EXIT else Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_DWELL)
                .setLoiteringDelay(120000)
            request.addGeofence(fence.build())
        }
        try {
            LocationServices.getGeofencingClient(context).addGeofences(request.build(), pending())
                .addOnCompleteListener { done(it.isSuccessful) }
        } catch (_: RuntimeException) { done(false) }
    }

    @SuppressLint("MissingPermission")
    fun deliver(id: String, transition: Int, now: Long, crossing: Long = now) {
        val rule = store.getString("rule:$id", null)?.let { Rule.decode(id, it) } ?: return
        val c = rule.command
        if (!c.leave && transition == Geofence.GEOFENCE_TRANSITION_ENTER) {
            store.edit().putLong("entered:$id", crossing).apply()
            return
        }
        if (transition != (if (c.leave) Geofence.GEOFENCE_TRANSITION_EXIT else Geofence.GEOFENCE_TRANSITION_DWELL)) return
        if (!context.reminderAlertsEnabled(c.urgent)) return
        if (c.after.isNotEmpty()) {
            val time = if (c.leave) crossing else store.getLong("entered:$id", crossing)
            val local = java.time.Instant.ofEpochMilli(time).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
            if (local < java.time.LocalTime.parse(c.after)) return
        }
        val last = store.getLong("fired:$id", 0L)
        if (last > 0 && now - last in 0..300000L) return
        val isMenaka = context.applicationContext is app.dotshermes.HermesApplication
        val agent = if (isMenaka) AppContainer.agents.store.agents.value.singleOrNull {
            it.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL
        }?.id.orEmpty() else ""
        val due = DueReminder("$id-$now", c.task.orEmpty(), agent, place = c.label(), at = now)
        if (c.urgent) {
            app.dotshermes.push.Alarms.deliver(context,app.dotshermes.push.Ring(due.id,agent,due.body,
                c.description.ifBlank { c.label() },now,local=true,checkin=c.checkin))
        } else {
        val open = due.open(context)
        val notification = NotificationCompat.Builder(context, ChatSound.channel(context))
            .setSmallIcon(R.drawable.ic_stat_hermes).setContentTitle("Menaka")
            .setContentText(c.task).setStyle(NotificationCompat.BigTextStyle().bigText(c.task))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true).setContentIntent(open).build()
        if (isMenaka && AppContainer.inForeground) DueReminders.show(due)
        else context.getSystemService(NotificationManager::class.java).notify(id, 412, notification)
        }
        if (context.applicationContext is app.dotshermes.HermesApplication) {
            runCatching { PlaceMessage.send(context, c.task.orEmpty(), now) }
                .onFailure { android.util.Log.w("Menaka", "Could not queue location message", it) }
        }
        if (c.repeat) store.edit().putLong("fired:$id", now).commit() else remove(id)
    }
}

class PlaceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val places = Places(context.applicationContext)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            RestorePlaces.enqueue(context)
            return
        }
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) {
            if (event.errorCode == GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE) RestorePlaces.enqueue(context)
            return
        }
        val now = System.currentTimeMillis()
        val crossing = event.triggeringLocation?.time?.takeIf { it in 1..now } ?: now
        event.triggeringGeofences?.forEach { places.deliver(it.requestId, event.geofenceTransition, now, crossing) }
    }
}

// Play services can still be starting when Android sends BOOT_COMPLETED.
class RestorePlaces(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val places = Places(applicationContext)
        val complete = CountDownLatch(1)
        var restored = false
        places.register(places.rules()) {
            restored = it
            complete.countDown()
        }
        if (complete.await(30, TimeUnit.SECONDS) && restored) return Result.success()
        return if (runAttemptCount < 5) Result.retry() else Result.failure()
    }

    companion object {
        fun enqueue(context: Context) {
            if (Places(context).rules().isEmpty()) return
            WorkManager.getInstance(context).enqueueUniqueWork("restore-places", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<RestorePlaces>().build())
        }
    }
}
