package app.dotshermes.push

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import app.dotshermes.AppContainer
import app.dotshermes.MainActivity
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal data class DueReminder(
    val id: String, val body: String, val agent: String, val group: Boolean = false,
    val place: String = "", val at: Long = System.currentTimeMillis(), val checkin: String = ""
) {
    val voiceCall get() = checkin == "voice_call" && !group && place.isEmpty()
    fun ringRemaining() = (at + 35_000 - System.currentTimeMillis()).coerceIn(0, 35_000)
    val tag get() = "$agent/$id"

    fun intent(context: Context) = Intent(context, ReminderActivity::class.java)
        .setData(Uri.Builder().scheme("menaka").authority("due").appendPath(agent).appendPath(id).build())
        .putExtra("id", id).putExtra("body", body).putExtra("agent", agent)
        .putExtra("group", group).putExtra("place", place).putExtra("at", at).putExtra("checkin", checkin)

    fun open(context: Context): PendingIntent = PendingIntent.getActivity(context, 0, intent(context),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun act(context: Context, action: String) {
        DueReminders.clear(this)
        context.getSystemService(NotificationManager::class.java).cancel(tag, 4)
        if (voiceCall) {
            if (ringRemaining() == 0L) return
            if (action == "answer") {
                context.startActivity(app.dotshermes.voice.VoiceCallActivity.intent(context, body, agent).putExtra("batch", id))
            } else if (action == "decline") ReminderWorker.enqueue(context, agent, id, "declined")
            return
        }
        if (action == "chat") {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(Notifications.EXTRA_AGENT, agent).putExtra(Notifications.EXTRA_CHAT, MAIN_CHAT))
        } else if (place.isEmpty() && action in listOf("done", "later", "tomorrow")) {
            ReminderWorker.enqueue(context, agent, id, action)
        }
    }
}

// Only live deliveries enter this list. History sync must never re-open old reminders.
internal object DueReminders {
    private val pending = MutableStateFlow<List<DueReminder>>(emptyList())

    // The socket and push can arrive in either order, even across a process restart.
    // Keep only occurrence identifiers here, never reminder text.
    @Synchronized fun deliver(context: Context, item: DueReminder, retryAt: Long? = null) {
        if (item.body.isBlank() || item.id.isBlank()) return
        val seen = context.getSharedPreferences("reminder-delivery", Context.MODE_PRIVATE)
        if (seen.contains(item.tag)) {
            QuietReminders.released(context, item)
            return
        }
        if (item.voiceCall && (item.ringRemaining() == 0L || Alarms.current.value != null ||
            context.getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL)) return
        if (QuietReminders.hold(context, item, retryAt)) return
        val old = seen.all
        seen.edit().apply {
            if (old.size >= 128) old.minByOrNull { it.value as Long }?.let { remove(it.key) }
            putLong(item.tag, System.currentTimeMillis())
        }.apply()
        QuietReminders.released(context, item)
        // The ordinary channel handles sound, mute, and the fallback if Android blocks a launch.
        Notifications.reminder(context, item)
        if (item.agent.isBlank() || !context.inUse() || Alarms.current.value != null) return
        if (AppContainer.inForeground) {
            pending.update { it + item }
        } else if (Settings.canDrawOverlays(context) && context.reminderAlertsEnabled() &&
            context.getSystemService(AudioManager::class.java).mode == AudioManager.MODE_NORMAL) {
            runCatching { context.startActivity(item.intent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    fun clear(item: DueReminder) = pending.update { queue -> queue.filterNot { it.tag == item.tag } }

    @Composable fun Present(look: DotAppearance) {
        val queue by pending.collectAsStateWithLifecycle()
        val item = queue.firstOrNull() ?: return
        val context = LocalContext.current
        key(item.tag) {
            // Opening Android permissions or Settings pauses the host. Keep this
            // reminder's draft and place setup alive, but defer any new dialog.
            var opened by remember { mutableStateOf(false) }
            if (!opened) {
                val state by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateAsState()
                if (!state.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@key
                SideEffect { opened = true }
            }
            Dialog({ item.act(context, "close") }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
                ReminderScreen(item, look) { action -> item.act(context, action) }
            }
        }
    }
}

internal fun Intent.dueReminder() = DueReminder(getStringExtra("id").orEmpty(), getStringExtra("body").orEmpty(),
    getStringExtra("agent").orEmpty(), getBooleanExtra("group", false),
    getStringExtra("place").orEmpty(), getLongExtra("at", System.currentTimeMillis()), getStringExtra("checkin").orEmpty())

// Private entry point for unlocked delivery and notification taps, including a cold start.
class ReminderActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val item = intent.dueReminder()
        if (item.id.isBlank() || item.body.isBlank() ||
            (item.agent.isNotEmpty() && AppContainer.agents.store.get(item.agent) == null)) {
            finish()
            return
        }
        DueReminders.clear(item)
        val look = if (item.agent.isEmpty()) AppContainer.agents.activeAppearance.value
            else AppContainer.agents.appearance(item.agent).state.value
        setContent {
            val dark = when (look.theme) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            DotsTheme(look.palette, dark) {
                DueReminders.Present(look)
                ReminderScreen(item, look) { action ->
                    if (!isFinishing) {
                        item.act(this, action)
                        finish()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        getSystemService(NotificationManager::class.java).cancel(intent.dueReminder().tag, 4)
    }
}
