package app.dotshermes.capture

import android.content.Context
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import app.dotshermes.attach.SHARE_TEXT_LIMIT
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.MessageContent
import java.io.File
import java.util.UUID

internal class CaptureDraft(val owner: AgentLink?) : ViewModel() {
    var text by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    var sending by mutableStateOf(false)
        private set
    var finished by mutableStateOf(false)
        private set
    private var recorder by mutableStateOf<MediaRecorder?>(null)
    private var audio by mutableStateOf<File?>(null)
    var started by mutableLongStateOf(0L)
        private set
    val recording get() = recorder != null
    val hasAudio get() = audio != null
    val empty get() = text.isBlank() && !hasAudio
    val invalid get() = text.length > SHARE_TEXT_LIMIT || '\u0000' in text
    val canSend get() = owner != null && !empty && !invalid && !recording && !sending && !finished

    // Live dictation would transmit audio before Send. Keep the recording private instead.
    @Suppress("DEPRECATION")
    fun record(context: Context) {
        if (owner == null || hasAudio || sending || finished) return
        error = null
        try {
            val file = File.createTempFile("note", ".m4a", context.cacheDir)
            audio = file
            val mic = MediaRecorder()
            recorder = mic
            mic.setAudioSource(MediaRecorder.AudioSource.MIC)
            mic.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mic.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mic.setAudioEncodingBitRate(64000)
            mic.setOutputFile(file.path)
            mic.setOnErrorListener { source, _, _ ->
                if (source === recorder) recordingFailed()
            }
            mic.prepare()
            mic.start()
            started = SystemClock.elapsedRealtime()
        } catch (_: Exception) {
            recordingFailed()
        }
    }

    private fun recordingFailed() {
        removeAudio()
        error = "Couldn’t record. Try again or type your note."
    }

    fun stop() {
        val mic = recorder ?: return
        recorder = null
        try {
            mic.stop()
        } catch (_: RuntimeException) {
            recordingFailed()
        } finally {
            mic.release()
        }
    }

    fun removeAudio() {
        if (sending || finished) return
        recorder?.release()
        recorder = null
        audio?.delete()
        audio = null
    }

    fun send(current: AgentLink?, filesDir: File, queue: (MessageContent, (Boolean) -> Unit) -> Unit) {
        if (!canSend) return
        if (current != owner) {
            error = "The chat changed. Switch back before sending."
            return
        }
        val note = audio
        val body = if (note == null) MessageContent.Text(text.trim()) else {
            val target = File(filesDir, "attachments/${UUID.randomUUID()}/Voice note.m4a")
            if (note.length() == 0L || !target.parentFile!!.mkdirs() || !note.renameTo(target)) {
                target.parentFile!!.delete()
                error = "Couldn’t save the recording. Try again or remove it."
                return
            }
            audio = target
            MessageContent.File(target.name, "audio/mp4", target.length(), target.path, text.trim())
        }
        sending = true
        error = null
        queue(body) { saved ->
            finished = saved
            sending = false
            if (saved) {
                audio = null
                text = ""
            } else {
                error = "Couldn’t queue your note. Try again."
                if (cleared) removeAudio()
            }
        }
    }

    private var cleared = false
    override fun onCleared() {
        cleared = true
        removeAudio()
    }
}
