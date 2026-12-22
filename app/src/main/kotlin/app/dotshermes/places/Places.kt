package app.dotshermes.places

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import app.dotshermes.AppContainer
import app.dotshermes.device.PhoneHistory
import app.dotshermes.device.PhoneSend
import app.dotshermes.device.MessageDraft
import kotlinx.coroutines.CompletableDeferred
import app.dotshermes.push.DueReminder
import app.dotshermes.push.DueReminders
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
internal data class Rule(val id: String, val command: PlaceCommand, val point: Point, val radius: Float = RADIUS, val monitor: String? = null, val registered: Long = 0L) {
    fun encode() = JSONObject().put("monitor", monitor).put("registered", registered).put("radius", radius.toDouble()).put("place", command.place).put("leave", command.leave)
        .put("urgent",command.urgent).put("description",command.description).put("checkin",command.checkin).put("after", command.after).put("task", command.task).put("repeat", command.repeat).put("lat", point.lat).put("lng", point.lng).toString()
    companion object {
        fun decode(id: String, data: String) = JSONObject(data).run {
            Rule(id, PlaceCommand(getString("place"), getBoolean("leave"), getString("task"), getBoolean("repeat"), optString("after"),optBoolean("urgent"),optString("description"),optString("checkin")),
                Point(getDouble("lat"), getDouble("lng")), optDouble("radius", 150.0).toFloat(), opt("monitor") as? String, optLong("registered"))
        }
    }
}

internal data class PlaceTarget(val point: Point, val replace: Rule?)

internal class Places(private val context: Context) {
    private val store = context.getSharedPreferences("local_places", 0)
    fun names() = store.all.keys.filter { it.startsWith("name:") }.map { it.substringAfter(':') }.sorted()
    fun point(name: String) = store.getString("name:$name", null)?.split(",")?.let { Point(it[0].toDouble(), it[1].toDouble()) }
    fun save(name: String, point: Point): Boolean {
        val before = this.point(name)
        val ok = store.edit().putString("name:$name", "${point.lat},${point.lng}").commit()
        if (ok && before != point) {
            PhoneHistory.save(context, "place_save", name)
            RoutinePlaces.changed(context, name)
        }
        return ok
    }
    fun forget(name: String): Boolean {
        val exists = store.contains("name:$name")
        val ok = store.edit().remove("name:$name").commit()
        if (ok && exists) {
            PhoneHistory.save(context, "place_remove", name)
            RoutinePlaces.changed(context, name)
        }
        return ok
    }
    fun rules() = store.all.mapNotNull { (key, data) ->
        if (key.startsWith("rule:")) Rule.decode(key.substringAfter(':'), data as String) else null
    }
    fun accessProblem(): String? = when {
        !context.fineLocation() || !context.backgroundLocation() -> "location_permission"
        !androidx.core.location.LocationManagerCompat.isLocationEnabled(
            context.getSystemService(android.location.LocationManager::class.java)) -> "location_disabled"
        else -> null
    }

    fun target(draft: MessageDraft, resolved: Point? = null): PlaceTarget? {
        if (!draft.scheduled) return null
        if (draft.replaceId.isEmpty()) {
            val saved = point(draft.place)
            if (resolved != null && saved != null && resolved != saved) return null
            return PlaceTarget(saved ?: resolved ?: return null, null)
        }
        val replace = rules().singleOrNull {
            it.id == draft.replaceId && !it.command.repeat && it.command.place == draft.place &&
                (it.monitor != null || it.command.leave == (draft.delivery == "leave")) && it.command.after.isEmpty()
        } ?: return null
        // Keep the identical fence. A conflicting saved pin needs a new request.
        if (point(draft.place)?.let { it != replace.point } == true) return null
        return PlaceTarget(replace.point, replace)
    }

    // A monitor reports both directions at a saved point. No recipient, approval, message
    // or choice of transition is persisted here or put in a WorkManager job.
    suspend fun watch(id: String, draft: MessageDraft, agent: String, target: PlaceTarget): Boolean {
        if (target.replace?.monitor != null || target(draft, target.point) != target || accessProblem() != null) return false
        val rule = Rule(id, PlaceCommand(draft.place, task = "Pending message"), target.point,
            monitor = agent, registered = System.currentTimeMillis())
        val registered = CompletableDeferred<Boolean>()
        register(listOf(rule)) { ok ->
            val saved = ok && target(draft, target.point) == target && store.edit().putString("rule:$id", rule.encode()).commit()
            if (ok && !saved) remove(id)
            registered.complete(saved)
        }
        return registered.await()
    }

    fun completeWatch(id: String, target: PlaceTarget): Boolean = synchronized(store) {
        if (rules().none { it.id == id && it.monitor != null }) return false
        val old = target.replace ?: return true
        if (rules().none { it == old && it.monitor == null }) return false
        return remove(old.id)
    }

    suspend fun cancelMonitor(rule: Rule): Boolean {
        if (rule !in rules()) return false
        val agent = rule.monitor
        if (agent != null && !PhoneSend.cancel(context, agent, rule.id)) return false
        if (!remove(rule.id)) return false
        if (agent != null) PhoneHistory.save(context, "monitor_removed", rule.command.place, agent)
        else PhoneHistory.save(context, "place_cancel", rule.command.task.orEmpty())
        return true
    }

    fun clearMonitors(agent: String) {
        context.getSharedPreferences("messaging_identity", 0).edit().remove(agent).apply()
        rules().filter { it.monitor == agent }.forEach { remove(it.id) }
    }

    private fun pending() = PendingIntent.getBroadcast(context, 412,
        Intent(context, PlaceReceiver::class.java).setAction("app.dotshermes.PLACE"),
        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)

    fun remove(id: String): Boolean = synchronized(store) {
        val removed = store.edit().remove("rule:$id").remove("entered:$id").remove("fired:$id").commit()
        unregister(id)
        removed
    }

    internal fun unregister(id: String) {
        runCatching { LocationServices.getGeofencingClient(context).removeGeofences(listOf(id)) }
    }

    fun add(c: PlaceCommand, point: Point, editId: String = "", nextArrival: Boolean = false, done: (Boolean) -> Unit) {
        val rule = if (editId.isNotEmpty()) {
            val old = rules().firstOrNull { it.id == editId && it.monitor == null } ?: return done(false)
            // Keep the next-arrival guard across edits. A new pin needs its own entry.
            old.copy(command = c, point = point, registered = if (old.registered > 0 && old.point != point)
                System.currentTimeMillis() else old.registered)
        } else rules().firstOrNull { it.monitor == null && it.command == c && it.point == point }
            ?: Rule(UUID.randomUUID().toString(), c, point, registered = if (nextArrival) System.currentTimeMillis() else 0L)
        val changed = rule !in rules()
        register(listOf(rule)) { ok ->
            val saved = ok && store.edit().putString("rule:${rule.id}", rule.encode()).commit()
            if (ok && !saved) remove(rule.id)
            if (saved && changed) {
                val code = if (editId.isEmpty()) "place_add" else "place_edit"
                PhoneHistory.save(context, code, listOfNotNull(c.task, c.label(), c.after.takeIf { it.isNotBlank() },
                    if (c.repeat) "Repeats" else null).joinToString(" · "))
            }
            done(saved)
        }
    }

    @SuppressLint("MissingPermission")
    fun register(rules: List<Rule>, done: (Boolean) -> Unit) {
        if (rules.isEmpty()) return done(true)
        if (!context.fineLocation() || !context.backgroundLocation()) return done(false)
        val request = GeofencingRequest.Builder().setInitialTrigger(0)
        var count = 0
        for ((id, c, p, radius, monitor, registered) in rules) {
            val remaining = monitor?.let { registered + 25 * 3600_000L - System.currentTimeMillis() }
            if (remaining != null && remaining <= 0) {
                remove(id)
                continue
            }
            count++
            val fence = Geofence.Builder().setRequestId(id).setCircularRegion(p.lat, p.lng, radius)
                .setExpirationDuration(remaining ?: Geofence.NEVER_EXPIRE)
                .setTransitionTypes(when {
                    monitor != null || id.startsWith(RoutinePlaces.PREFIX) ->
                        Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_DWELL or Geofence.GEOFENCE_TRANSITION_EXIT
                    c.leave -> Geofence.GEOFENCE_TRANSITION_EXIT
                    else -> Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_DWELL
                })
                .setLoiteringDelay(120000)
            request.addGeofence(fence.build())
        }
        if (count == 0) return done(true)
        try {
            LocationServices.getGeofencingClient(context).addGeofences(request.build(), pending())
                .addOnCompleteListener { done(it.isSuccessful) }
        } catch (_: RuntimeException) { done(false) }
    }

    @SuppressLint("MissingPermission")
    fun deliver(id: String, transition: Int, now: Long, crossing: Long = now,
                trusted: Boolean = true, enqueue: (String, String, Long) -> Unit = { ref, event, at -> ReportCrossing.enqueue(context, ref, event, at) }) {
        if (id.startsWith(RoutinePlaces.PREFIX)) {
            if (trusted) RoutinePlaces.observe(context, id, transition, crossing)
            return
        }
        val rule = store.getString("rule:$id", null)?.let { Rule.decode(id, it) } ?: return
        val c = rule.command
        if (rule.monitor != null) {
            if (!trusted) return
            val event = when (transition) {
                Geofence.GEOFENCE_TRANSITION_ENTER -> "enter"
                Geofence.GEOFENCE_TRANSITION_DWELL -> "dwell"
                Geofence.GEOFENCE_TRANSITION_EXIT -> "leave"
                else -> return
            }
            enqueue(id, event, crossing)
            return
        }
        if (!c.leave && transition == Geofence.GEOFENCE_TRANSITION_ENTER) {
            store.edit().putLong("entered:$id", crossing).apply()
            return
        }
        if (transition != (if (c.leave) Geofence.GEOFENCE_TRANSITION_EXIT else Geofence.GEOFENCE_TRANSITION_DWELL)) return
        // A dwell while already home must not consume a newly requested next arrival.
        if (!c.leave && rule.registered > 0 && store.getLong("entered:$id", 0L) < rule.registered) return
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
        // A repeated arrival has its own ID. Retrying the chat echo reuses that ID.
        val occurrence = UUID.randomUUID()
        val text = c.task.orEmpty()
        val question = app.dotshermes.push.parseCheckin(c.checkin)?.first
        val details = if (c.description.isBlank()) text else "$text\n${c.description}"
        val body = if (question == null || details.contains(question, ignoreCase = true)) details else "$details\n$question"
        if (c.urgent) {
            app.dotshermes.push.Alarms.deliver(context, app.dotshermes.push.Ring("$id-$now", agent, text,
                c.description.ifBlank { c.label() }, now, local = true, checkin = c.checkin))
        } else {
            DueReminders.deliver(context, DueReminder("place-" + occurrence.toString().replace("-", ""),
                body, agent, place = c.label(), at = now, checkin = c.checkin))
        }
        if (isMenaka) {
            runCatching { PlaceMessage.send(context, text, now, occurrence, c.checkin, c.urgent) }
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
        event.triggeringGeofences?.forEach { places.deliver(it.requestId, event.geofenceTransition, now, crossing,
            event.triggeringLocation?.let { location ->
                location.time in 1..now && !androidx.core.location.LocationCompat.isMock(location)
            } == true) }
    }
}

// Play services can still be starting when Android sends BOOT_COMPLETED.
class RestorePlaces(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val places = Places(applicationContext)
        val complete = CountDownLatch(1)
        var restored = false
        RoutinePlaces.refresh(applicationContext, force = true)
        places.register(places.rules()) {
            restored = it
            complete.countDown()
        }
        if (complete.await(30, TimeUnit.SECONDS) && restored) return Result.success()
        return if (runAttemptCount < 5) Result.retry() else Result.failure()
    }

    companion object {
        fun enqueue(context: Context) {
            if (Places(context).rules().isEmpty() && !app.dotshermes.device.RoutineLog.enabled(context)) return
            WorkManager.getInstance(context).enqueueUniqueWork("restore-places", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<RestorePlaces>().build())
        }
    }
}
