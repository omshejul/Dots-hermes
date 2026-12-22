package app.dotshermes.voice
import app.dotshermes.ui.displayName

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import app.dotshermes.ui.DotAppearance
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.AppContainer
import app.dotshermes.ui.dot.ClayDot
import app.dotshermes.ui.dot.DotMood
import kotlinx.coroutines.delay

class VoiceCallActivity : ComponentActivity() {
    companion object {
        fun intent(context: Context, reminder: String? = null, agentId: String? = AppContainer.agents.activeId.value) =
            Intent(context, VoiceCallActivity::class.java).putExtra("agent", agentId).putExtra("reminder", reminder)
    }

    private var call: VoiceCall? = null
    private var state by mutableStateOf<String?>("Connecting…")
    private var requested = false
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (!it) state = "Microphone permission needed" else connect()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("agent") ?: return finish()
        if (savedInstanceState != null) return finish()
        if (getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        val look = AppContainer.agents.appearance(id).state.value
        setContent {
            var speaker by remember { mutableStateOf(false) }
            var muted by remember { mutableStateOf(false) }
            var elapsed by remember { mutableLongStateOf(0L) }
            LaunchedEffect(state) {
                if (state == null) {
                    val start = SystemClock.elapsedRealtime()
                    while (true) {
                        delay(1000)
                        elapsed = (SystemClock.elapsedRealtime() - start) / 1000
                    }
                }
            }
            CallSurface(look, state ?: "%02d:%02d".format(elapsed / 60, elapsed % 60),
                connected = state == null) {
                CallControl(if (muted) "Unmute" else "Mute", if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                    muted, state == null) { muted = !muted; call?.muted = muted }
                CallControl("End", Icons.Rounded.CallEnd, danger = true) { call?.close(); finish() }
                CallControl("Speaker", Icons.Rounded.VolumeUp, speaker, state == null) {
                    if (call?.speaker(!speaker) == true) speaker = !speaker
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (requested || isFinishing) return
        requested = true
        val lock = getSystemService(KeyguardManager::class.java)
        if (lock.isDeviceLocked) {
            lock.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = permission()
                override fun onDismissCancelled() = finish()
                override fun onDismissError() = finish()
            })
        } else permission()
    }

    private fun permission() {
        if (isFinishing || isDestroyed) return
        @Suppress("DEPRECATION")
        window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) connect()
        else microphone.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun connect() {
        if (isFinishing || isDestroyed || call != null || getSystemService(KeyguardManager::class.java).isDeviceLocked) return
        val agent = intent.getStringExtra("agent")?.let { AppContainer.agents.store.get(it) }
        if (agent?.remoteId == null) {
            state = "Open the chat to reconnect"
            return
        }
        call = VoiceCall(this, intent.getStringExtra("reminder")) { status ->
            state = status
            if (status == null) intent.getStringExtra("batch")?.let { batch ->
                app.dotshermes.push.ReminderWorker.enqueue(this, agent.id, batch, "answered")
            }
        }.also { it.start(agent) }
    }

    override fun onStop() {
        call?.close()
        super.onStop()
        if (call != null) finish()
    }
}

@Composable
internal fun CallSurface(
    look: DotAppearance, status: String, incoming: Boolean = false, connected: Boolean = false,
    controls: @Composable RowScope.() -> Unit,
) {
    val accent = look.palette.base
    val dark = Color(0xFF100E14)
    val muted = Color.White.copy(alpha = .78f)
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
        accent.copy(alpha = .19f).compositeOver(dark), dark
    ))).safeDrawingPadding().padding(horizontal = 12.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center) {
        val compact = maxHeight < 480.dp
        val contentHeight = (maxHeight - 140.dp).coerceAtLeast(0.dp)
        val diameter = minOf(maxWidth, maxHeight * .49f, 320.dp)
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .heightIn(min = contentHeight),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(look.displayName, color = Color.White, fontSize = if (compact) 26.sp else 34.sp,
                    lineHeight = 39.sp, textAlign = TextAlign.Center)
                Text(status, Modifier.padding(top = 5.dp), color = muted, fontSize = 17.sp,
                    textAlign = TextAlign.Center)
                Box(Modifier.padding(vertical = if (compact) 4.dp else 16.dp).size(diameter)
                    .background(Brush.radialGradient(listOf(accent.copy(alpha = .24f), Color.Transparent))),
                    contentAlignment = Alignment.Center) {
                    for (fraction in listOf(.98f, .86f, .75f)) {
                        Box(Modifier.fillMaxSize(fraction).background(Color.White.copy(alpha = .034f), CircleShape))
                    }
                    ClayDot(look.palette, Modifier.fillMaxSize(.65f),
                        if (connected) DotMood.Listening else DotMood.Idle, look.accessory,
                        species = look.species, animatePortrait = android.animation.ValueAnimator.areAnimatorsEnabled())
                }
                if (incoming) Text("Reminder", color = muted, fontSize = 16.sp)
            }
            val dock = RoundedCornerShape(38.dp)
            Row(Modifier.fillMaxWidth().background(Color.White.copy(alpha = .065f), dock)
                .border(1.dp, Color.White.copy(alpha = .1f), dock).padding(vertical = 12.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.Top, content = controls)
        }
    }
}

@Composable
internal fun RowScope.CallControl(label: String, icon: ImageVector, active: Boolean = false, enabled: Boolean = true,
                                  danger: Boolean = false, answer: Boolean = false, press: () -> Unit) {
    Column(Modifier.weight(1f).clickable(enabled = enabled, role = Role.Button, onClick = press)
        .semantics { if (active) selected = true }, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(62.dp).background(when {
            danger -> Color(0xFFD93449)
            answer -> Color(0xFF10875A)
            active -> Color.White
            else -> Color(0x24FFFFFF)
        }, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(28.dp), tint = when {
                !enabled -> Color.LightGray
                active -> Color.Black
                else -> Color.White
            })
        }
        Text(label, Modifier.padding(top = 8.dp), color = Color.White, textAlign = TextAlign.Center,
            fontSize = 14.sp, lineHeight = 18.sp)
    }
}
