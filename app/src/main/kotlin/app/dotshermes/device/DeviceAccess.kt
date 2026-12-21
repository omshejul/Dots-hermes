package app.dotshermes.device

import android.content.Context
import app.dotshermes.places.Places
import app.dotshermes.places.summary
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

internal fun issue(reason: String) = JSONObject().put("error", reason)

internal class DeviceAccess(context: Context, private val agent: String) {
    private val prefs = context.getSharedPreferences("device-access-$agent", Context.MODE_PRIVATE)
    // A saved false is a choice too. On upgrade offer just the new permission.
    fun setupOptions() = when {
        options.none { prefs.contains(it) } -> options
        !prefs.contains("calls") -> setOf("calls")
        else -> emptySet()
    }
    fun needsSetup() = setupOptions().isNotEmpty()

    fun finishSetup(selected: Set<String>) {
        val pending = setupOptions()
        if (pending.isEmpty()) return
        val allowBackground = selected.any { it in backgroundSections }
        prefs.edit().apply {
            for (key in pending) putBoolean(key, key in selected && (key != "background" || allowBackground))
        }.apply()
    }

    fun enabled(key: String) = prefs.getBoolean(key, false)
    fun lastShared(key: String) = prefs.getLong("last-$key", 0L)
    fun set(key: String, enabled: Boolean) {
        prefs.edit().putBoolean(key, enabled).apply()
        if (!enabled) {
            if (key == "status") unlocks.remove(agent)
            if (key == "screen") cancelPrompt()
            if (backgroundSections.none(::enabled)) prefs.edit().remove("background").apply()
        }
    }

    fun clear() {
        prefs.edit().clear().apply()
        unlocks.remove(agent)
        cancelPrompt()
    }

    private fun cancelPrompt() {
        ScreenRequest.pending.value?.takeIf { it.agent == agent }?.answer?.complete(null)
    }

    fun observedUnlock() {
        if (enabled("status")) unlocks[agent] = Instant.now()
    }

    fun blocked(key: String, foreground: Boolean): String? = when {
        key !in sections -> "unknown_section"
        !enabled(key) -> "sharing_off"
        foreground -> null
        key in backgroundSections && enabled("background") -> null
        else -> "open_menaka"
    }

    suspend fun snapshot(
        app: Context, requested: Set<String>, foreground: () -> Boolean, connected: () -> Boolean,
        args: JSONObject? = null,
    ): JSONObject {
        val out = JSONObject()
        // Routine learning has its own opt-in. It never grants another device section.
        if ("routines" in requested) {
            val focus = args?.optString("focus", "all") ?: "all"
            if (requested.size != 1 || focus !in routineFocus) return issue("invalid_sections")
            if (!connected()) return issue("session_changed")
            if (!RoutineLog.enabled(app)) return issue("sharing_off")
            val summary = safely { RoutineLog.summary(app, focus) }
            if (focus in setOf("all", "battery") && blocked("status", foreground()) == null) {
                val battery = safely { app.battery() }
                if (battery.has("percent") && blocked("status", foreground()) == null) {
                    summary.put("battery_now", JSONObject(battery, arrayOf("percent", "charging")))
                    prefs.edit().putLong("last-status", System.currentTimeMillis()).apply()
                }
            }
            if (!connected() || !RoutineLog.enabled(app)) return issue("session_changed")
            return out.put("routines", summary)
        }
        // A picker can take time. Read the other values after the user returns.
        val image = if ("screen" in requested && connected() && blocked("screen", foreground()) == null)
            ScreenRequest(agent).ask() else null
        val location = if ("location" in requested && connected() && blocked("location", foreground()) == null)
            safely { withTimeoutOrNull(14_000) { app.locationSnapshot() } ?: issue("location_timeout") } else null
        if (!connected()) return issue("session_changed")
        for (section in requested) {
            val blocked = blocked(section, foreground())
            val value = if (blocked != null) issue(blocked) else safely {
                when (section) {
                    "status" -> app.deviceStatus().apply {
                        unlocks[agent]?.let { put("last_observed_unlock", it.toString()) }
                    }
                    "usage" -> app.usageSnapshot()
                    "calls" -> app.callSnapshot(args)
                    "location" -> location ?: issue("retry_in_foreground")
                    "places" -> Places(app).summary()
                    "screen" -> if (image == null) issue("not_shared") else JSONObject().put("source", "user_selected_image")
                    else -> issue("unknown_section")
                }
            }
            out.put(section, value)
        }
        if (!connected()) return issue("session_changed")
        for (section in requested) {
            val denied = blocked(section, foreground())
            if (denied != null) out.put(section, issue(denied))
            else if (section == "location" && !app.hasLocation()) out.put(section, issue("android_permission_required"))
            else if (section == "usage" && !app.hasUsageAccess()) out.put(section, issue("android_usage_access_required"))
            else if (section == "calls" && !app.hasCallAccess()) out.put(section, issue("android_permission_required"))
            if (section == "calls" && out.getJSONObject(section).has("error")) {
                out.getJSONObject(section).put("status", "unknown")
            }
            if (!out.getJSONObject(section).has("error")) {
                if (section == "screen" && image != null) out.put("screenshot_jpeg", image)
                prefs.edit().putLong("last-$section", System.currentTimeMillis()).apply()
            }
        }
        if (requested.any { out.getJSONObject(it).optString("error") == "sharing_off" })
            out.put("settings", "Menaka > Settings > Device access")
        return out.put("checked_at", Instant.now().toString())
    }

    private suspend fun safely(block: suspend () -> JSONObject): JSONObject = try {
        block()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        issue("unavailable")
    } catch (_: SecurityException) {
        issue("android_permission_required")
    } catch (_: Exception) {
        issue("unavailable")
    }

    companion object {
        val sections = setOf("status", "usage", "calls", "location", "places", "screen")
        val requestSections = sections + "routines"
        private val routineFocus = setOf("all", "places", "phone", "battery", "reminders", "responses")
        val backgroundSections = setOf("status", "usage", "calls")
        val options = sections + "background"
        private val unlocks = ConcurrentHashMap<String, Instant>()
    }
}

internal class ScreenRequest(val agent: String) {
    val answer = CompletableDeferred<String?>()
    suspend fun ask(): String? {
        if (!pending.compareAndSet(null, this)) return null
        return try {
            withTimeoutOrNull(58_000) { answer.await() }
        } finally {
            pending.compareAndSet(this, null)
            answer.cancel()
        }
    }

    companion object {
        val pending = MutableStateFlow<ScreenRequest?>(null)
    }
}
