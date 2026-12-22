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
import androidx.compose.foundation.background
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
            Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
                Color(0xFF48182F), Color(0xFF190F19), Color(0xFF100D14)
            ))).safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.weight(1f))
                Text(look.displayName, color = Color.White, fontSize = 34.sp)
                Spacer(Modifier.height(8.dp))
                Text(state ?: "%02d:%02d".format(elapsed / 60, elapsed % 60), color = Color(0xFFEACDDC), fontSize = 17.sp)
                Spacer(Modifier.weight(.65f))
                Box(Modifier.weight(3f).fillMaxWidth().background(Brush.radialGradient(
                    listOf(Color(0x999A245F), Color.Transparent))), contentAlignment = Alignment.Center) {
                    ClayDot(look.palette, Modifier.fillMaxHeight(.74f).sizeIn(maxWidth = 192.dp, maxHeight = 192.dp)
                        .aspectRatio(1f), if (state == null) DotMood.Listening else DotMood.Idle,
                        look.accessory, species = look.species, animatePortrait = true)
                }
                Spacer(Modifier.weight(1f))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Control(if (muted) "Unmute" else "Mute", if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                        muted, state == null) { muted = !muted; call?.muted = muted }
                    Control("End", Icons.Rounded.CallEnd, end = true) { call?.close(); finish() }
                    Control("Speaker", Icons.Rounded.VolumeUp, speaker, state == null) {
                        if (call?.speaker(!speaker) == true) speaker = !speaker
                    }
                }
                Spacer(Modifier.height(32.dp))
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
private fun Control(label: String, icon: ImageVector, active: Boolean = false, enabled: Boolean = true,
                    end: Boolean = false, press: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(press, Modifier.size(64.dp).background(when {
            end -> Color(0xFFEA4053)
            active -> Color.White
            else -> Color(0x30FFFFFF)
        }, CircleShape), enabled) {
            Icon(icon, label, Modifier.size(28.dp), tint = when {
                !enabled -> Color.Gray
                active -> Color.Black
                else -> Color.White
            })
        }
        Spacer(Modifier.height(10.dp))
        Text(label, color = Color.White, fontSize = 14.sp)
    }
}
