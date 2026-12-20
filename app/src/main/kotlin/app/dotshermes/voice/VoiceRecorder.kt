package app.dotshermes.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import app.dotshermes.data.AgentLink
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

data class RecordingState(
    val elapsedMs: Long = 0,
    val levels: List<Float> = emptyList(),
    val preview: String = "",
    val offline: Boolean = false,
    val finishing: Boolean = false,
    val owner: String? = null,
)

const val WAVEFORM_BARS = 40
const val MAX_VOICE_MS = 30 * 60_000L
private const val BLOCK_BYTES = BYTES_PER_SECOND / 10

/** A single microphone feeds both the durable local copy and the optional live socket. */
class VoiceRecorder {
    private val _state = MutableStateFlow<RecordingState?>(null)
    val state = _state.asStateFlow()
    @Volatile private var activeSession: String? = null
    @Volatile private var stopping = false

    fun stop() { stopping = true }

    @SuppressLint("MissingPermission") // The UI requests RECORD_AUDIO before starting the foreground service.
    suspend fun record(agent: AgentLink, target: File, onFinishing: () -> Unit = {}): String? {
        stopping = false
        _state.value = RecordingState(owner = agent.id)
        val session = target.name
        activeSession = session
        return withContext(Dispatchers.IO) {
            val channel = AudioFormat.CHANNEL_IN_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
            check(minBytes > 0)
            val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, channel,
                encoding, maxOf(minBytes * 2, BLOCK_BYTES * 6))
            var live: LiveDictation? = null
            try {
                try {
                    target.outputStream().use { copy ->
                        mic.startRecording()
                        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                        live = LiveDictation.connect(agent) { text ->
                            _state.update { if (activeSession == session) it?.copy(preview = text ?: it.preview, offline = text == null) else it }
                        }
                        if (live == null) _state.update { it?.copy(offline = true) }
                        val data = ByteArray(BLOCK_BYTES)
                        var written = 0L
                        val limit = MAX_VOICE_MS * BYTES_PER_SECOND / 1000
                        while (isActive && !stopping && written < limit) {
                            val n = mic.read(data, 0, minOf(data.size.toLong(), limit - written).toInt())
                            check(n > 0 && n % 2 == 0)
                            copy.write(data, 0, n)
                            written += n
                            live?.send(data, n)
                            val level = peakLevel(data, n)
                            _state.update { it?.copy(elapsedMs = written * 1000 / BYTES_PER_SECOND,
                                levels = it.levels.takeLast(47) + level) }
                        }
                        copy.fd.sync()
                    }
                } finally {
                    mic.release()
                }
                ensureActive()
                _state.update { it?.copy(finishing = true) }
                onFinishing()
                live?.finish(target.length())
            } finally {
                live?.close()
            }
        }
    }

    fun reset() {
        activeSession = null
        _state.value = null
    }
}

internal fun peakLevel(bytes: ByteArray, count: Int): Float {
    var peak = 0
    for (i in 0 until count step 2) {
        val value = (bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)
        peak = maxOf(peak, abs(value))
    }
    return sqrt(peak / 32768f)
}

/** Moyenne par paquets puis normalisation sur la crête : l'onde garde sa forme quelle que soit la durée. */
internal fun downsample(values: List<Float>, bars: Int): List<Float> {
    if (values.isEmpty()) return List(bars) { 0.08f }
    val out = List(bars) { i ->
        val from = i * values.size / bars
        val to = maxOf(from + 1, (i + 1) * values.size / bars)
        values.subList(from, minOf(to, values.size)).average().toFloat()
    }
    val peak = out.maxOrNull()?.takeIf { it > 0f } ?: 1f
    return out.map { (it / peak).coerceIn(0.08f, 1f) }
}
