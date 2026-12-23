package app.dotshermes.capture

import android.Manifest
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import app.dotshermes.AppContainer
import app.dotshermes.places.ReminderEditor
import app.dotshermes.push.inUse
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.displayName
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.ui.theme.ThemeMode
import app.dotshermes.voice.MAX_VOICE_MS
import kotlinx.coroutines.delay

class CaptureActivity : ComponentActivity() {
    private val agents get() = AppContainer.agents
    private fun pairing() = agents.activeId.value?.let(agents.store::get)
    private val draft by viewModels<CaptureDraft> { androidx.lifecycle.viewmodel.viewModelFactory {
        addInitializer(CaptureDraft::class) { CaptureDraft(pairing()) }
    } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!captureEnabled() || !inUse()) return finish()
        setContent {
            val look = remember { draft.owner?.let { agents.appearance(it.id).state.value } ?: DotAppearance() }
            val dark = when (agents.theme.state.value.theme) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            DotsTheme(look.palette, dark) { Editor(look.displayName) }
            LaunchedEffect(draft.finished) {
                if (draft.finished) {
                    Toast.makeText(applicationContext, "Queued for ${look.displayName}", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!captureEnabled() || !inUse()) finish()
    }

    override fun onPause() {
        draft.stop()
        super.onPause()
    }

    private fun available() = captureEnabled() && inUse() && lifecycle.currentState == Lifecycle.State.RESUMED

    @Composable
    private fun Editor(name: String) {
        var discard by remember { mutableStateOf(false) }
        var granted by remember { mutableStateOf(false) }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) granted = true else draft.error = "Allow microphone access for voice notes, or type instead."
        }
        val lifecycleState by lifecycle.currentStateFlow.collectAsState()
        LaunchedEffect(granted, lifecycleState) {
            if (granted && available()) {
                granted = false
                draft.record(applicationContext)
            }
        }
        fun close() {
            if (draft.sending) return
            draft.stop()
            if (draft.empty) finish() else discard = true
        }
        ReminderEditor(
            securePolicy = SecureFlagPolicy.SecureOn,
            onDismissRequest = { if (discard) discard = false else close() },
            title = { Text(if (discard) "Discard this note?" else "Send to $name") },
            text = {
                if (discard) Text("Your draft will be deleted.")
                else if (draft.owner == null) Text("Connect Menaka to a chat before capturing a note.")
                else Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val focus = remember { FocusRequester() }
                    OutlinedTextField(
                        draft.text, { draft.text = it }, Modifier.fillMaxWidth().focusRequester(focus),
                        enabled = !draft.sending, minLines = 2, maxLines = 5,
                        placeholder = { Text(if (draft.hasAudio) "Add a caption" else "A thought or reminder…") },
                        isError = draft.invalid,
                    )
                    LaunchedEffect(Unit) { focus.requestFocus() }
                    if (draft.invalid) Text("Use up to 16,000 characters without null characters.")
                    when {
                        draft.recording -> {
                            var seconds by remember { mutableLongStateOf(0) }
                            LaunchedEffect(Unit) {
                                while (draft.recording) {
                                    seconds = (SystemClock.elapsedRealtime() - draft.started) / 1000
                                    if (seconds * 1000 >= MAX_VOICE_MS) draft.stop()
                                    delay(250)
                                }
                            }
                            TextButton(onClick = draft::stop) { Text("Stop recording · %d:%02d".format(seconds / 60, seconds % 60)) }
                        }
                        draft.hasAudio -> TextButton(onClick = draft::removeAudio, enabled = !draft.sending) {
                            Text("Remove voice note")
                        }
                        else -> TextButton(enabled = !draft.sending, onClick = {
                            if (available()) permission.launch(Manifest.permission.RECORD_AUDIO)
                        }) { Text("Record voice note") }
                    }
                    draft.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            dismissButton = {
                TextButton(enabled = !draft.sending, onClick = { if (discard) discard = false else close() }) {
                    Text(if (discard) "Keep editing" else "Cancel")
                }
            },
            confirmButton = {
                if (discard) Button(onClick = { finish() }) { Text("Discard") }
                else if (draft.owner != null) Button(enabled = draft.canSend, onClick = {
                    if (available()) draft.send(pairing(), filesDir) { body, saved ->
                        agents.repo(draft.owner!!.id).sendShared(draft.owner!!.config, body, saved = saved)
                    }
                }) { Text(if (draft.sending) "Queuing…" else "Send") }
            },
        )
    }
}
