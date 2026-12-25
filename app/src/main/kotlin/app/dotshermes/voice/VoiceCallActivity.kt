package app.dotshermes.voice

import android.Manifest
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.material3.*
import androidx.compose.foundation.layout.Column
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
import app.dotshermes.LauncherIcon
import kotlinx.coroutines.delay

internal const val CALL_CONNECTING = "Connecting…"

class VoiceCallActivity : ComponentActivity() {
    companion object {
        fun intent(context: Context, reminder: String? = null, agentId: String? = AppContainer.agents.activeId.value) =
            Intent(context, VoiceCallActivity::class.java).putExtra("agent", agentId).putExtra("reminder", reminder)
    }

    private var call by mutableStateOf<VoiceCall?>(null)
    private var leaving = false
    private val guide = CallGuide()
    private lateinit var overlay: GuideOverlay
    private lateinit var projection: ScreenProjection
    private var explain by mutableStateOf(false)
    private var inCall = true
    private var choosing = false
    private var ending = false
    private var permissionOffered by mutableStateOf(false)
    private val overlayPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        choosing = false
        permissionOffered = true
        if (state == null && !isFinishing) explain = true
    }
    private val capturePermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        choosing = false
        val grant = it.data
        if (it.resultCode == RESULT_OK && grant != null && !isFinishing && state == null &&
            guide.available && !getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            projection.start(grant)
        } else projection.stop()
    }
    // Locking after a proximity stop need not trigger another onStop.
    private val sleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (call != null && !context.getSystemService(PowerManager::class.java).isInteractive) {
                endCall()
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
        LauncherIcon.callOpened()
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
        overlay = GuideOverlay(this, look) {
            if (guide.sharing && !isFinishing) {
                startActivity(Intent(this, VoiceCallActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        }
        projection = ScreenProjection(this, guide::frame, guide::clearFrame, ::sharingStopped) {
            guide.sharing = true
            guide.send("""{"type":"capture_state","state":"started"}""")
            guide.error = null
            guide.showChat = true
            if (!inCall) showSharedApp()
            else if (!moveTaskToBack(true)) guide.error = "Switch to the app you want help with."
        }
        projection.overlayMask = { overlay.mask }
        guide.mapTarget = ::mapTarget
        guide.redraw = ::updateOverlay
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
                onEnd = ::endCall, onSelect = { call?.selectOutput(it) == true },
                guide = guide, onShare = { if (!projection.isActive) explain = true },
                onStopShare = { projection.stop() },
                onBackToScreen = { moveTaskToBack(true) })
            if (explain && state == null) {
                val offer = !permissionOffered && !Settings.canDrawOverlays(this)
                MaterialTheme(colorScheme = darkColorScheme()) {
                    AlertDialog(
                        onDismissRequest = { explain = false },
                        title = { Text("Share your screen?") },
                        text = {
                            Column {
                                Text("When your screen changes, Menaka sends a snapshot to her server and OpenAI for guidance. " +
                                    "Choose one app if offered. Avoid private details.\n\n" +
                                    "Return to the call to pause or stop sharing. Stopping from another app ends the call.")
                                if (offer) TextButton(onClick = { launchChooser(true) }) {
                                    Text("Allow the floating portrait and doodles")
                                }
                            }
                        },
                        confirmButton = { TextButton(onClick = { launchChooser(false) }) { Text("Choose screen") } },
                        dismissButton = {
                            TextButton(onClick = { explain = false }) { Text("Cancel") }
                        })
                }
            }
        }
    }

    private fun launchChooser(permission: Boolean) {
        explain = false
        if (state != null || choosing || projection.isActive) return
        choosing = true
        try {
            if (permission) overlayPermission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
            else projection.prepare {
                if (!inCall || isFinishing || state != null) projection.stop()
                else capturePermission.launch(projection.requestIntent())
            }
        } catch (_: Exception) {
            choosing = false
            guide.error = "Couldn’t open sharing settings."
        }
    }

    @Suppress("DEPRECATION")
    private fun mapTarget(target: RectF): RectF? {
        val content = projection.contentBounds ?: return null
        val full = if (Build.VERSION.SDK_INT >= 30) windowManager.maximumWindowMetrics.bounds else {
            val point = Point()
            windowManager.defaultDisplay.getRealSize(point)
            Rect(0, 0, point.x, point.y)
        }
        return displayTarget(target, content, full)
    }

    private fun updateOverlay() {
        if (!guide.sharing || inCall || ending || !projection.isActive) return
        projection.updateStatus(guide.visibility)
        if (!overlay.show(guide.hint, guide.captions, guide.visibility)) {
            guide.error = "Use the sharing notification to return. Allow display over other apps for doodles."
        }
    }

    private fun showSharedApp() {
        projection.setInCall(false)
        updateOverlay()
    }

    private fun sharingStopped(reason: String?) {
        choosing = false
        overlay.hide()
        guide.sharing = false
        guide.error = reason
        if (!inCall && !ending) endCall()
    }

    private fun endCall() {
        if (ending) return
        ending = true
        if (::projection.isInitialized) projection.stop()
        call?.close()
        finish()
    }

    override fun onStart() {
        super.onStart()
        inCall = true
        if (::projection.isInitialized) {
            overlay.hide()
            projection.setInCall(true)
            if (guide.sharing) projection.updateStatus("Screen sharing paused")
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
        call = VoiceCall(this, intent.getStringExtra("reminder"), batch, guide) { status ->
            state = status
            if (status != null) {
                muted = false
                projection.stop()
                if (!inCall) endCall()
            }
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
        inCall = false
        if (!isFinishing && state == null) {
            if (choosing) return
            if (::projection.isInitialized && projection.isActive) {
                if (guide.sharing) showSharedApp()
                return
            }
        }
        // A proximity wake lock can blank the display without the user leaving the call.
        if (call == null || keepCallOnStop(leaving, isFinishing, call?.proximityActive == true)) return
        endCall()
    }

    override fun onDestroy() {
        ending = true
        if (::projection.isInitialized) projection.stop()
        if (::overlay.isInitialized) overlay.hide()
        unregisterReceiver(sleepReceiver)
        call?.close()
        LauncherIcon.callClosed()
        super.onDestroy()
    }
}

internal fun keepCallOnStop(leaving: Boolean, finishing: Boolean, proximityActive: Boolean) =
    proximityActive && !leaving && !finishing


// Android may share just the selected app, excluding the status and navigation bars.
internal fun displayTarget(box: RectF, content: Rect, full: Rect): RectF? {
    if (full.isEmpty || content.isEmpty || !full.contains(content)) return null
    fun x(t: Float) = (content.left - full.left + t * content.width()) / full.width()
    fun y(t: Float) = (content.top - full.top + t * content.height()) / full.height()
    return RectF(x(box.left), y(box.top), x(box.right), y(box.bottom))
}
