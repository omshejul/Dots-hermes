package app.dotshermes.push

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import app.dotshermes.AppContainer
import app.dotshermes.MainActivity
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.chat.ChatDoodles
import app.dotshermes.ui.components.ProfilePortrait
import app.dotshermes.ui.displayName
import app.dotshermes.ui.theme.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.Date

internal data class DueReminder(
    val id: String, val body: String, val agent: String, val group: Boolean = false,
    val place: String = "", val at: Long = System.currentTimeMillis()
) {
    fun open(context: Context): PendingIntent {
        val intent = Intent(context, ReminderActivity::class.java)
            .setData(Uri.Builder().scheme("menaka").authority("due").appendPath(agent).appendPath(id).build())
            .putExtra("id", id).putExtra("body", body).putExtra("agent", agent)
            .putExtra("group", group).putExtra("place", place).putExtra("at", at)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun act(context: Context, action: String) {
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
    private val seen = linkedSetOf<Pair<String, String>>()
    private val pending = MutableStateFlow<List<DueReminder>>(emptyList())

    @Synchronized fun show(item: DueReminder) {
        if (item.body.isBlank() || item.id.isBlank() || !seen.add(item.agent to item.id)) return
        if (seen.size > 128) seen.remove(seen.first())
        pending.update { it + item }
    }

    @Composable fun Present(look: DotAppearance) {
        val queue by pending.collectAsStateWithLifecycle()
        val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
        val state by lifecycle.currentStateAsState()
        if (!state.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val item = queue.firstOrNull() ?: return
        val context = LocalContext.current
        fun close() = pending.update { it - item }
        key(item.id) {
            Dialog(::close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
                ReminderScreen(item, look) { action -> close(); item.act(context, action) }
            }
        }
    }
}

// Private entry point for notification taps, including a cold start.
class ReminderActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val item = DueReminder(intent.getStringExtra("id").orEmpty(), intent.getStringExtra("body").orEmpty(),
            intent.getStringExtra("agent").orEmpty(), intent.getBooleanExtra("group", false),
            intent.getStringExtra("place").orEmpty(), intent.getLongExtra("at", System.currentTimeMillis()))
        if (item.id.isBlank() || item.body.isBlank() ||
            (item.agent.isNotEmpty() && AppContainer.agents.store.get(item.agent) == null)) {
            finish()
            return
        }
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
}

@Composable
internal fun ReminderScreen(item: DueReminder, look: DotAppearance, action: (String) -> Unit) {
    val timed = item.place.isEmpty()
    val appear = remember(item.id) { Animatable(0f) }
    LaunchedEffect(appear) { appear.animateTo(1f, tween(260)) }
    val paper = if (Ink.dark) Color(0xFF191319) else Color(0xFFFFF8F0)
    val warm = if (Ink.dark) Color(0xFF482631) else Color(0xFFFFD9B9)
    val accent = if (Ink.dark) Color(0xFFFFCBA6) else Color(0xFF843546)
    val time = DateFormat.getTimeFormat(LocalContext.current).format(Date(item.at))
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(warm, paper, paper)))) {
        val actionHeight = minOf(240.dp, maxHeight * .46f)
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = .46f }) { ChatDoodles(look.doodles) }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 22.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (timed) Icons.Outlined.AccessTime else Icons.Outlined.LocationOn, null, tint = accent)
                Spacer(Modifier.width(8.dp))
                Text(if (timed) "Reminder" else "Location reminder", Modifier.weight(1f),
                    color = accent, style = MaterialTheme.typography.titleMedium)
                IconButton(onClick = { action("close") }) { Icon(Icons.Outlined.Close, "Close", tint = Ink.Primary) }
            }
            Column(Modifier.weight(1f).widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .graphicsLayer { alpha = appear.value; translationY = (1 - appear.value) * 18.dp.toPx() }
                .padding(vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                ProfilePortrait(look.displayName, look, 88.dp)
                Spacer(Modifier.height(28.dp))
                Text(if (timed) time else "${item.place} · $time", color = accent, textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(10.dp))
                Text(item.body, color = Ink.Primary, textAlign = TextAlign.Center, fontWeight = FontWeight.Medium,
                    fontSize = if (item.body.length > 130) 21.sp else 29.sp,
                    lineHeight = if (item.body.length > 130) 29.sp else 37.sp)
            }
            Column(Modifier.widthIn(max = 460.dp).fillMaxWidth().heightIn(max = actionHeight)
                .verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Button(onClick = { action(if (timed) "done" else "close") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = paper)) {
                    Icon(Icons.Outlined.Check, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (!timed) "Got it" else if (item.group) "Mark all done" else "Mark as done")
                }
                if (timed) {
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((id, label) in listOf("later" to "In 2 hours", "tomorrow" to "Tomorrow")) {
                            OutlinedButton(onClick = { action(id) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                Text(label, color = Ink.Primary, textAlign = TextAlign.Center)
                            }
                        }
                    }
                    if (item.group) Text("Applies to all reminders shown", color = Ink.Primary, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { action("chat") }) { Text("Open chat", color = accent) }
            }
        }
    }
}
