package app.dotshermes.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

internal fun callRequest(agent: AgentLink): Request = Request.Builder().url(agent.url.trim())
    .header("Authorization", "Bearer ${agent.token.trim()}")
    .header("X-Menaka-Voice", "1")
    .header("X-Menaka-Agent", requireNotNull(agent.remoteId))
    .build()

internal fun callStart(reminder: String?, style: String? = null, batch: String? = null, guide: Boolean = false) =
    JSONObject().put("type", "start").put("build", BuildConfig.VERSION_CODE.takeIf { guide }).put("style", style).put("guide", true.takeIf { guide })
    .put("batch", batch?.takeIf { !reminder.isNullOrBlank() && it.isNotBlank() })
    .put("reminder", reminder?.takeIf { it.isNotBlank() }).toString()

@Suppress("DEPRECATION")
internal class VoiceCall(
    context: Context, private val reminder: String?, private val batch: String?,
    private val guide: CallGuide = CallGuide(), val status: (String?) -> Unit,
) : WebSocketListener() {
    var serverAcknowledgesBatch = false
        private set
    private val style = context.getSharedPreferences("voice", 0).getString("style", "warm")
    private val manager = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val audio = CallAudio(context, manager, main)
    private val haptics = VoiceHaptics(context)
    val routes get() = audio.routes
    val proximityActive get() = audio.proximityActive
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attrs).setOnAudioFocusChangeListener { if (it < 0) fail() }.build()
    private var oldMode: Int? = null
    private var oldSpeaker = false
    private var oldSco = false
    private var socket: WebSocket? = null
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var echo: AcousticEchoCanceler? = null
    private var writer: Thread? = null
    private data class Packet(val version: Long, val bytes: ByteString, val cue: JSONObject?)
    private val queue = ArrayBlockingQueue<Packet>(128)
    private var cue: JSONObject? = null // ordered socket callbacks only
    private val feedback = CallFeedback(context)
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
            if (Build.VERSION.SDK_INT < 31) {
                oldSpeaker = manager.isSpeakerphoneOn
                oldSco = manager.isBluetoothScoOn
            }
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            audio.prepare()
            if (reminder.isNullOrBlank() && batch.isNullOrBlank()) feedback.connecting()
            socket = client.newWebSocket(callRequest(agent), this)
            main.postDelayed(timeout, 20_000)
        }.onFailure { fail() }
    }

    fun selectOutput(id: Int) = audio.selectOutput(id)

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (!webSocket.send(callStart(reminder, style, batch, guide = true))) fail()
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        val event = runCatching { JSONObject(text) }.getOrNull()
        when (event?.opt("type")) {
            "ready" -> main.post {
                if (!closed && recorder == null) runCatching {
                    serverAcknowledgesBatch = event.opt("acknowledges_batch") == true
                    guide.available = event.opt("guide") == true
                    guide.send = { payload ->
                        // Never let a second frame build up behind a slow upload.
                        !closed && (payload.length < 8192 || webSocket.queueSize() < 24000) && webSocket.send(payload)
                    }
                    openAudio(webSocket)
                }.onFailure { fail() }
            }
            "guide", "guide_error" -> {
                cue = event.takeIf { it.optString("type") == "guide" && it.optBoolean("speak", true) }
                main.post { if (!closed) guide.awaitSpeech(event, main) }
            }
            "transcript", "screen_status" -> main.post { if (!closed) guide.receive(event) }
            "interrupt" -> synchronized(gate) {
                cue = null
                epoch++
                queue.clear()
                haptics.flush()
                if (!closed) runCatching { player?.apply { pause(); flush(); play() } }.onFailure { fail() }
            }
            "error", null -> fail()
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (bytes.size > BYTES_PER_SECOND * 4 || bytes.size % 2 != 0 || !queue.offer(Packet(epoch, bytes, cue))) fail()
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
        audio.start(track)
        // On older devices the playback route may only be reported after a write.
        if (Build.VERSION.SDK_INT < 31 && routes.value.pending != null) {
            val silence = ByteArray(960)
            val primed = track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
            if (primed > 0) haptics.written(track, silence, 0, primed)
        }
        feedback.connected()
        status(null)
        writer = thread(name = "Menaka playback") {
            runCatching {
                runBlocking { audio.awaitInitialOutput() }
                val timing = GuideTiming()
                while (!closed) {
                    val (version, packet, marker) = queue.take()
                    val data = packet.toByteArray()
                    var onset = timing.onset(marker, data, SystemClock.elapsedRealtime())
                    var offset = 0
                    while (!closed && version == epoch && offset < data.size) {
                        if (marker != null && offset == onset) {
                            onset = -1 // a nonblocking write may return zero
                            val queued = synchronized(gate) {
                                if (closed || version != epoch) null else haptics.bufferedMs(track)
                            } ?: break
                            val skip = CountDownLatch(1)
                            main.postDelayed({
                                if (closed || version != epoch || !guide.reveal(marker)) skip.countDown()
                            }, (queued - 250L).coerceAtLeast(0))
                            // Queued audio drains during this wait. Never hold the audio lock or UI thread.
                            if (queued < 250) skip.await(250, TimeUnit.MILLISECONDS)
                        }
                        val end = if (onset > offset) onset else data.size
                        val n = synchronized(gate) {
                            if (version != epoch || closed) 0 else
                                track.write(data, offset, end - offset, AudioTrack.WRITE_NON_BLOCKING).also { n ->
                                    if (n > 0) runCatching { haptics.written(track, data, offset, n) }
                                }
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
                    val startedMuted = muted
                    val n = mic.read(data, 0, data.size)
                    check(n > 0)
                    // Drop stale speech under backpressure. Socket failure still ends the call.
                    if (ws.queueSize() >= MAX_SCREEN_BYTES * 4 / 3 + BYTES_PER_SECOND) continue
                    // A read spanning Unmute may still contain speech from before the tap.
                    if (startedMuted || muted) data.fill(0)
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
        feedback.close()
        guide.close()
        main.removeCallbacks(timeout)
        socket?.cancel()
        writer?.interrupt()
        audio.close()
        runCatching { recorder?.stop() }
        echo?.release()
        recorder?.release()
        synchronized(gate) { haptics.close(); player?.release() }
        oldMode?.let {
            if (Build.VERSION.SDK_INT >= 31) {
                runCatching { manager.clearCommunicationDevice() }
            } else {
                runCatching { manager.isSpeakerphoneOn = oldSpeaker }
                runCatching { if (manager.isBluetoothScoOn != oldSco) manager.isBluetoothScoOn = oldSco }
            }
            runCatching {
                if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = it
            }
            manager.abandonAudioFocusRequest(focus)
        }
    }

    companion object {
        private val client = OkHttpClient.Builder().followRedirects(false).pingInterval(15, TimeUnit.SECONDS).build()
    }
}

// Only audio received after a guide can release it. Ignore silence and speech already underway.
internal class GuideTiming {
    private var detector = PhraseDetector()
    private var lastEnd = 0L
    private var consumed: JSONObject? = null

    fun onset(cue: JSONObject?, data: ByteArray, now: Long): Int {
        if (now - lastEnd >= 120) detector = PhraseDetector()
        lastEnd = now + data.size * 1000L / BYTES_PER_SECOND
        var start = -1
        for (i in 0 until data.size - 1 step 2) {
            if (detector.sample((data[i].toInt() and 255) or (data[i + 1].toInt() shl 8)) &&
                cue != null && cue !== consumed) {
                consumed = cue
                start = (i + 2 - BYTES_PER_SECOND / 100).coerceAtLeast(0)
            }
        }
        return start
    }
}
