package app.dotshermes.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationManagerCompat
import androidx.work.*
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.places.backgroundLocation
import app.dotshermes.push.Alarms
import app.dotshermes.push.QuickReply
import org.json.JSONObject
import java.security.MessageDigest

/** A retry can only record an outcome. It never performs the original action. */
class PhoneHistory(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val agent = inputData.getString("agent") ?: return Result.failure()
        val link = AppContainer.agents.store.get(agent) ?: return Result.success()
        if (link.url != BuildConfig.DEFAULT_GATEWAY_URL || fingerprint(link) != inputData.getString("pair"))
            return Result.success()
        val code = inputData.getString("code") ?: return Result.failure()
        val item = inputData.getString("item") ?: return Result.failure()
        val name = displayItem(code, item, DeviceAccess(applicationContext, agent).enabled("places"))
        val frame = JSONObject().put("type", "phone_action").put("id", id.toString())
            .put("code", code).put("item", name)
            .put("ts", inputData.getLong("ts", 0))
        val reply = try {
            QuickReply.request(agent, frame, 15000, expected = link.config)
        } catch (_: java.io.IOException) {
            null
        }
        return when {
            reply?.optBoolean("ok") == true -> Result.success()
            reply == null && runAttemptCount < 8 -> Result.retry()
            else -> Result.failure()
        }
    }

    companion object {
        private fun fingerprint(link: AgentLink) = android.util.Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(link.token.toByteArray()), android.util.Base64.NO_WRAP)

        fun save(context: Context, code: String, item: String, agent: String? = null) {
            // A storage/scheduling failure must never interrupt an alarm or undo a setting.
            try {
                enqueue(context, code, item, agent)
            } catch (_: RuntimeException) {
                android.util.Log.w("Menaka", "Could not queue action history")
            }
        }

        private fun enqueue(context: Context, code: String, item: String, agent: String?) {
            if (context.applicationContext !is app.dotshermes.HermesApplication) return
            val link = AppContainer.agents.store.agents.value.singleOrNull {
                it.url == BuildConfig.DEFAULT_GATEWAY_URL && (agent == null || it.id == agent)
            } ?: return
            val name = displayItem(code, item, DeviceAccess(context, link.id).enabled("places"))
            val work = OneTimeWorkRequestBuilder<PhoneHistory>()
                .setInputData(workDataOf("agent" to link.id, "pair" to fingerprint(link), "code" to code,
                    "item" to name.take(200), "ts" to System.currentTimeMillis()))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueue(work)
        }

        // Check both at capture and transmission. A delayed job must respect revoked access.
        internal fun displayItem(code: String, item: String, places: Boolean): String = when {
            !places && code in setOf("place_save", "place_remove") -> "Saved places on this phone"
            !places && (code.startsWith("place_") || code == "monitor_removed") -> "On this phone"
            else -> item
        }

        // Compare effective access. Initial pairing, ordinary resumes and unchanged settings are silent.
        @Synchronized
        fun observe(context: Context, agent: String) {
            if (context.applicationContext !is app.dotshermes.HermesApplication) return
            val link = AppContainer.agents.store.get(agent)?.takeIf { it.url == BuildConfig.DEFAULT_GATEWAY_URL } ?: return
            val prefs = context.getSharedPreferences("access-history-$agent", Context.MODE_PRIVATE)
            val access = DeviceAccess(context, agent)
            val keys = buildSet {
                if (context.hasLocation()) {
                    add("location")
                    if (context.backgroundLocation()) add("always")
                }
                if (context.hasUsageAccess()) add("usage")
                if (context.smsAllowed()) add("sms")
                if (Alarms.exact(context)) add("alarms")
                if (NotificationManagerCompat.from(context).areNotificationsEnabled()) add("notifications")
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) add("mic")
                for (key in DeviceAccess.options + DeviceAccess.extraSections) if (access.enabled(key) && access.granted(key)) add("share_$key")
            }
            val pair = fingerprint(link)
            val prior = prefs.getStringSet("enabled", null)?.takeIf { prefs.getString("pair", null) == pair }
            if (prior == keys) return
            prefs.edit().putString("pair", pair).putStringSet("enabled", keys).apply()
            if (prior != null) save(context, "permissions", changes(prior, keys), agent)
        }

        internal fun changes(old: Set<String>, current: Set<String>) =
            ((current - old).map { "+$it" } + (old - current).map { "-$it" }).joinToString(",")
    }
}
