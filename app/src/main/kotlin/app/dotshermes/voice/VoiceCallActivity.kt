package app.dotshermes.voice

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import app.dotshermes.AppContainer
import kotlinx.coroutines.delay

internal const val CALL_CONNECTING = "Connecting…"

class VoiceCallActivity : ComponentActivity() {
    companion object {
        fun intent(context: Context, reminder: String? = null, agentId: String? = AppContainer.agents.activeId.value) =
            Intent(context, VoiceCallActivity::class.java).putExtra("agent", agentId).putExtra("reminder", reminder)
    }

    private var call by mutableStateOf<VoiceCall?>(null)
    private var leaving = false
    // Locking after a proximity stop need not trigger another onStop.
    private val sleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (call != null && !context.getSystemService(PowerManager::class.java).isInteractive) {
                call?.close()
                finish()
            }
        }
    }
    private var state by mutableStateOf<String?>(CALL_CONNECTING)
    private var muted by mutableStateOf(false)
    private var requested = false
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (!it) state = "Microphone permission needed" else connect()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextCompat.registerReceiver(this, sleepReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        val id = intent.getStringExtra("agent") ?: return finish()
        if (savedInstanceState != null) return finish()
        if (getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val look = AppContainer.agents.appearance(id).state.value
        setContent {
            var elapsed by remember { mutableLongStateOf(0L) }
            LaunchedEffect(state) {
                if (state == null) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val start = SystemClock.elapsedRealtime()
                    while (true) {
                        delay(1000)
                        elapsed = (SystemClock.elapsedRealtime() - start) / 1000
                    }
                } else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            val routes = call?.routes?.collectAsState()?.value ?: CallRoutes()
            ActiveCallScreen(look, state, elapsed, muted, routes,
                onMute = { muted = !muted; call?.muted = muted },
                onEnd = { call?.close(); finish() },
                onSelect = { call?.selectOutput(it) == true })
        }
    }

    override fun onUserLeaveHint() {
        leaving = true
        super.onUserLeaveHint()
    }

    override fun onResume() {
        super.onResume()
        leaving = false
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
        val batch = intent.getStringExtra("batch")
        call = VoiceCall(this, intent.getStringExtra("reminder"), batch) { status ->
            state = status
            if (status != null) muted = false
            // Older gateways rely on the separate worker. New ones acknowledge the first PCM packet.
            if (status == null && batch != null && call?.serverAcknowledgesBatch == false) {
                app.dotshermes.push.ReminderWorker.enqueue(this, agent.id, batch, "answered")
            }
        }.also {
            it.muted = muted
            it.start(agent)
        }
    }

    override fun onStop() {
        super.onStop()
        // A proximity wake lock can blank the display without the user leaving the call.
        if (call == null || keepCallOnStop(leaving, isFinishing, call?.proximityActive == true)) return
        call?.close()
        finish()
    }

    override fun onDestroy() {
        unregisterReceiver(sleepReceiver)
        call?.close()
        super.onDestroy()
    }
}

internal fun keepCallOnStop(leaving: Boolean, finishing: Boolean, proximityActive: Boolean) =
    proximityActive && !leaving && !finishing
