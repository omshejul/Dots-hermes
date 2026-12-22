package app.dotshermes.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.dotshermes.data.AgentLink
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal fun callRequest(agent: AgentLink): Request = Request.Builder().url(agent.url.trim())
    .header("Authorization", "Bearer ${agent.token.trim()}")
    .header("X-Menaka-Voice", "1")
    .header("X-Menaka-Agent", requireNotNull(agent.remoteId))
    .build()

internal fun callStart(reminder: String?, style: String? = null) = JSONObject().put("type", "start").put("style", style)
    .put("reminder", reminder?.takeIf { it.isNotBlank() }).toString()

@Suppress("DEPRECATION")
internal class VoiceCall(context: Context, private val reminder: String?, val status: (String?) -> Unit) : WebSocketListener() {
    private val style = context.getSharedPreferences("voice", 0).getString("style", "warm")
    private val manager = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attrs).setOnAudioFocusChangeListener { if (it < 0) fail() }.build()
    private var oldMode: Int? = null
    private var oldSpeaker = false
    private var socket: WebSocket? = null
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var echo: AcousticEchoCanceler? = null
    private var writer: Thread? = null
    private val queue = ArrayBlockingQueue<Pair<Long, ByteString>>(128)
    private val gate = Any()
    @Volatile private var epoch = 0L
    @Volatile private var closed = false
    @Volatile var muted = false
    private val timeout = Runnable { if (recorder == null) fail() }

    fun start(agent: AgentLink) {
        runCatching {
            check(manager.mode == AudioManager.MODE_NORMAL)
            check(manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            oldMode = manager.mode
            oldSpeaker = manager.isSpeakerphoneOn
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            socket = client.newWebSocket(callRequest(agent), this)
            main.postDelayed(timeout, 20_000)
        }.onFailure { fail() }
    }

    fun speaker(on: Boolean): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 31) {
            if (on) manager.setCommunicationDevice(manager.availableCommunicationDevices.first {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }) else {
                manager.clearCommunicationDevice()
                true
            }
        } else {
            manager.isSpeakerphoneOn = on
            true
        }
    }.getOrDefault(false)

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (!webSocket.send(callStart(reminder, style))) fail()
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        when (runCatching { JSONObject(text).getString("type") }.getOrNull()) {
            "ready" -> main.post {
                if (!closed && recorder == null) runCatching { openAudio(webSocket) }.onFailure { fail() }
            }
            "interrupt" -> synchronized(gate) {
                epoch++
                queue.clear()
                if (!closed) runCatching { player?.apply { pause(); flush(); play() } }.onFailure { fail() }
            }
            "error", null -> fail()
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (bytes.size > BYTES_PER_SECOND * 4 || bytes.size % 2 != 0 || !queue.offer(epoch to bytes)) fail()
    }

    @SuppressLint("MissingPermission")
    private fun openAudio(ws: WebSocket) {
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val input = AudioFormat.CHANNEL_IN_MONO
        val output = AudioFormat.CHANNEL_OUT_MONO
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE, input, pcm,
            maxOf(4800, AudioRecord.getMinBufferSize(SAMPLE_RATE, input, pcm) * 2))
        recorder = mic
        if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(mic.audioSessionId)?.apply { enabled = true }
        val track = AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE).setChannelMask(output).setEncoding(pcm).build())
            .setBufferSizeInBytes(maxOf(4800, AudioTrack.getMinBufferSize(SAMPLE_RATE, output, pcm))).build()
        player = track
        track.play()
        mic.startRecording()
        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        status(null)
        writer = thread(name = "Menaka playback") {
            runCatching {
                while (!closed) {
                    val (version, packet) = queue.take()
                    val data = packet.toByteArray()
                    var offset = 0
                    while (!closed && version == epoch && offset < data.size) {
                        val n = synchronized(gate) {
                            if (version != epoch || closed) 0 else
                                track.write(data, offset, data.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        }
                        check(n >= 0)
                        if (n == 0) Thread.sleep(5)
                        offset += n
                    }
                }
            }.onFailure { if (!closed) fail() }
        }
        thread(name = "Menaka microphone") {
            runCatching {
                val data = ByteArray(960)
                while (!closed) {
                    val n = mic.read(data, 0, data.size)
                    check(n > 0 && ws.queueSize() < BYTES_PER_SECOND * 2)
                    if (muted) data.fill(0)
                    if (!closed) check(ws.send(data.toByteString(0, n)))
                }
            }.onFailure { if (!closed) fail() }
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail()
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail()

    private fun fail() {
        main.post {
            if (!closed) {
                close()
                status(if (recorder == null) "Couldn’t connect" else "Call ended")
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(timeout)
        socket?.cancel()
        writer?.interrupt()
        runCatching { recorder?.stop() }
        echo?.release()
        recorder?.release()
        synchronized(gate) { player?.release() }
        oldMode?.let {
            runCatching {
                if (Build.VERSION.SDK_INT >= 31) manager.clearCommunicationDevice() else manager.isSpeakerphoneOn = oldSpeaker
                if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = it
            }
            manager.abandonAudioFocusRequest(focus)
        }
    }

    companion object {
        private val client = OkHttpClient.Builder().followRedirects(false).pingInterval(15, TimeUnit.SECONDS).build()
    }
}
