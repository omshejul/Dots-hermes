package app.dotshermes.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.net.Uri
import android.provider.Settings
import app.dotshermes.R

enum class ChatSound(val resource: Int, private val displayName: String? = null) {
    Kathak(R.raw.menaka_kathak),
    SlackBoosted(R.raw.menaka_slack_boosted, "Slack Boosted"),
    Sarak(R.raw.menaka_sarak),
    Khidki(R.raw.menaka_khidki),
    Chitthi(R.raw.menaka_chitthi),
    Khatak(R.raw.menaka_khatak),
    Boond(R.raw.menaka_boond),
    Payal2(R.raw.menaka_payal_2, "Payal 2"),
    Chutki(R.raw.menaka_chutki),
    Koyal(R.raw.menaka_koyal),
    Dholki(R.raw.menaka_dholki),
    Misri(R.raw.menaka_misri),
    Tara(R.raw.menaka_tara),
    Gupshup(R.raw.menaka_gupshup),
    Tihai(R.raw.menaka_tihai),
    Ghunghat(R.raw.menaka_ghunghat),
    Khartal(R.raw.menaka_khartal),
    Jhumka(R.raw.menaka_jhumka),
    Bindi(R.raw.menaka_bindi),
    Veena(R.raw.menaka_veena),
    Chandni(R.raw.menaka_chandni),
    Payal(R.raw.menaka_payal);

    val label get() = displayName ?: name

    // Android persists channel sound URIs across upgrades. Resource IDs can change.
    fun uri(context: Context): Uri =
        Uri.parse("android.resource://${context.packageName}/raw/${context.resources.getResourceEntryName(resource)}")

    fun register(context: Context): String {
        val id = "hermes_messages_${name.lowercase()}"
        return registerChannel(context, id, label, uri(context))
    }

    fun select(context: Context) {
        register(context)
        prefs(context).edit().putString("tone", name).apply()
    }

    companion object {
        private fun registerChannel(context: Context, id: String, name: String, uri: Uri): String {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(id) == null) {
                val label = context.getString(R.string.notif_channel_name) + " · " + name
                manager.createNotificationChannel(NotificationChannel(id, label, NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.notif_channel_description)
                    setShowBadge(true)
                    setSound(uri, attributes)
                })
            }
            return id
        }

        private const val LEGACY = "hermes_messages"
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        private fun prefs(context: Context) = context.getSharedPreferences("chat_sound", Context.MODE_PRIVATE)

        fun current(context: Context): ChatSound? {
            val saved = prefs(context).getString("tone", null)
            if (saved == "system") return null
            entries.firstOrNull { it.name == saved }?.let { return it }
            val old = context.getSystemService(NotificationManager::class.java).getNotificationChannel(LEGACY)
            // Keep existing muted, quiet or customized channels until the user chooses a tone.
            if (old != null && (old.importance < NotificationManager.IMPORTANCE_HIGH ||
                    old.sound != Settings.System.DEFAULT_NOTIFICATION_URI)) return null
            // Respect Android overrides on the previous default, including silent or blocked messages.
            val previous = context.getSystemService(NotificationManager::class.java)
                .getNotificationChannel("hermes_messages_jhumka")
            if (previous != null && (previous.importance < NotificationManager.IMPORTANCE_HIGH ||
                    previous.sound != Jhumka.uri(context))) return Jhumka
            return Kathak
        }

        fun systemUri(context: Context): Uri? = prefs(context).run {
            if (getString("tone", null) != "system") null
            else getString("systemUri", null)?.let(Uri::parse) ?: Settings.System.DEFAULT_NOTIFICATION_URI
        }

        fun selectSystem(context: Context, uri: Uri) {
            require(uri.scheme == "content")
            systemChannel(context, uri)
            prefs(context).edit().putString("tone", "system").putString("systemUri", uri.toString()).apply()
        }

        // Android fixes a channel's sound at creation. Reuse the same channel when a tone is reselected.
        private fun systemChannel(context: Context, uri: Uri): String {
            val key = java.util.UUID.nameUUIDFromBytes(uri.toString().toByteArray())
            return registerChannel(context, "hermes_system_$key", "System", uri)
        }

        fun channel(context: Context) = systemUri(context)?.let { systemChannel(context, it) }
            ?: current(context)?.register(context) ?: LEGACY
    }
}
