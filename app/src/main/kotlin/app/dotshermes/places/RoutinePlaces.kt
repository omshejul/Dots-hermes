package app.dotshermes.places

import android.content.Context
import app.dotshermes.device.RoutineLog
import com.google.android.gms.location.Geofence
import java.util.UUID

/** Reuse saved pins and the existing geofence receiver. These are never reminder or send rules. */
internal object RoutinePlaces {
    const val PREFIX = "routine-"
    private val labels = listOf("home", "work")

    fun changed(context: Context, name: String) {
        if (placeKey(name) in labels) refresh(context, force = true)
    }

    @Synchronized fun refresh(context: Context, force: Boolean = false) {
        val c = context.applicationContext
        val prefs = c.getSharedPreferences("local_places", 0)
        val places = Places(c)
        val allowed = RoutineLog.enabled(c) && places.accessProblem() == null
        for (label in labels) {
            val key = PREFIX + label
            val previous = prefs.getString(key, null)
            val point = if (allowed) places.names().singleOrNull { placeKey(it) == label }?.let(places::point) else null
            if (previous != null) {
                if (point != null && !force) continue
                prefs.edit().remove(key).apply()
                places.unregister(previous)
            }
            if (point == null) continue
            val id = "$key-${UUID.randomUUID()}"
            prefs.edit().putString(key, id).apply()
            places.register(listOf(Rule(id, PlaceCommand(label), point))) { ok ->
                synchronized(this) {
                    if (prefs.getString(key, null) != id) {
                        if (ok) places.unregister(id)
                    } else if (!ok) prefs.edit().remove(key).apply()
                }
            }
        }
    }

    @Synchronized fun observe(c: Context, id: String, transition: Int, time: Long) {
        if (!RoutineLog.enabled(c) || !c.fineLocation() || !c.backgroundLocation()) return
        val prefs = c.getSharedPreferences("local_places", 0)
        val place = labels.singleOrNull { prefs.getString(PREFIX + it, null) == id } ?: return
        val kind = when (transition) {
            Geofence.GEOFENCE_TRANSITION_DWELL -> "arrive"
            Geofence.GEOFENCE_TRANSITION_EXIT -> "leave"
            else -> return
        }
        RoutineLog.record(c, "${kind}_$place", time)
    }
}
