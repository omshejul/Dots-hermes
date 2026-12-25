package app.dotshermes.voice

import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

internal enum class CaptureState(val label: String) {
    Waiting("Waiting for screen…"),
    Changing("Updating screen…"),
    Hidden("Open the shared app"),
    Blank("Blank or protected screen"),
    Paused("Screen sharing paused"),
}

internal data class CallLine(val mine: Boolean, val text: String, val instruction: Boolean = false)
internal data class GuideHint(val title: String, val detail: String, val target: RectF?)

// All state belongs to a single call. Frame data goes straight to the authenticated
// voice socket, never into Compose, the chat database, or an offline queue.
internal class CallGuide {
    var available by mutableStateOf(false)
    var visibility by mutableStateOf(CaptureState.Waiting.label)
        private set
    var sharing by mutableStateOf(false)
    var captions by mutableStateOf(true)
    var messages by mutableStateOf(emptyList<CallLine>())
    var hint by mutableStateOf<GuideHint?>(null)
    var error by mutableStateOf<String?>(null)
    var showChat by mutableStateOf(false)
    var draft by mutableStateOf("")
    var send: (String) -> Boolean = { false }
    var redraw: () -> Unit = {}
    var mapTarget: (RectF) -> RectF? = { null }
    private val delivery = Handler(Looper.getMainLooper())
    private var sequence = 0L
    private var current = 0L
    private var hasRemoteFrame = false
    private var speaker: String? = null
    private var lastStep = ""

    fun toggleCaptions() {
        captions = !captions
        redraw()
    }

    fun sendText(text: String): Boolean {
        val value = text.trim()
        if (!available || value.length !in 1..1200) return false
        if (!send(JSONObject().put("type", "say").put("text", value).toString())) {
            error = "Couldn’t send. Try again."
            return false
        }
        error = null
        line(true, value)
        return true
    }

    fun frame(bytes: ByteArray) {
        if (!sharing || !available || bytes.size !in 1..MAX_SCREEN_BYTES) return
        delivery.removeCallbacksAndMessages(null)
        val next = ++sequence
        val jpeg = Base64.encodeToString(bytes, Base64.NO_WRAP)
        // Base64 needs no JSON escaping. Retry only if the socket refused to queue it.
        if (send("""{"type":"screen","id":$next,"jpeg":"$jpeg"}""")) {
            hasRemoteFrame = true
            current = next
            visibility = "Sending screen…"
            delivery.postDelayed({
                visibility = "Screen delivery unconfirmed"
                report("no_receipt")
                redraw()
            }, 5000)
        } else {
            current = 0L
            if (visibility != "Retrying screen upload…") report("retry")
            visibility = "Retrying screen upload…"
            delivery.postDelayed({ frame(bytes) }, 1000)
        }
        redraw()
    }

    private fun report(state: String) {
        if (available && sharing) send(JSONObject().put("type", "capture_state").put("state", state).toString())
    }

    private var pending: JSONObject? = null

    fun awaitSpeech(event: JSONObject, main: Handler) {
        if (!available || !sharing || current == 0L || event.optLong("id", -1L) != current) return
        pending = null
        if (event.optString("type") == "guide_error" || !event.optBoolean("speak", true) || event.optString("title") == hint?.title) {
            receive(event)
            return
        }
        pending = event
        // A silent or interrupted voice response must not hide the step indefinitely.
        main.postDelayed({ reveal(event, fallback = true) }, 4000)
    }

    fun reveal(event: JSONObject, fallback: Boolean = false): Boolean {
        if (pending !== event) return false
        pending = null
        if (!available || !sharing || current == 0L || event.optLong("id", -1L) != current) return false
        receive(event)
        report(if (fallback) "fallback" else "speech")
        return true
    }

    fun clearFrame(state: CaptureState = CaptureState.Waiting) {
        delivery.removeCallbacksAndMessages(null)
        pending = null
        // Retire the target immediately. Keep the last snapshot available to vision
        // during motion, but revoke it on blank content and all lifecycle changes.
        if (state == CaptureState.Changing) {
            if (current != 0L) send(JSONObject().put("type", "screen_changing").put("id", current).toString())
        } else if (hasRemoteFrame) {
            send(JSONObject().put("type", "screen_stop").put("state", state.name).toString())
            hasRemoteFrame = false
        } else if (visibility != state.label) {
            report(state.name)
        }
        current = 0L
        if (hint != null || visibility != state.label) {
            visibility = state.label
            hint = null
            redraw()
        }
    }

    fun receive(event: JSONObject) {
        if (!available) return
        when (event.optString("type")) {
            "screen_status" -> {
                if (!sharing || current == 0L || event.optLong("id", -1L) != current) return
                visibility = when (event.optString("state")) {
                    "received" -> "Reading screen…"
                    "visible" -> "Screen visible"
                    "waiting" -> "Screen received · Say what you need"
                    else -> return
                }
                delivery.removeCallbacksAndMessages(null)
                redraw()
            }
            "transcript" -> {
                val who = event.opt("speaker") as? String ?: return
                if (who != "caller" && who != "Menaka") return
                val delta = event.opt("delta") as? String ?: return
                if (delta.isNotEmpty()) line(who == "caller", delta, who)
            }
            "guide", "guide_error" -> {
                if (!sharing || current == 0L || event.optLong("id", -1L) != current) return
                delivery.removeCallbacksAndMessages(null)
                if (event.optString("type") == "guide_error") {
                    visibility = "Can’t read screen"
                    error = "I couldn’t read this screen."
                    hint = null
                } else {
                    val title = (event.opt("title") as? String)?.trim()?.take(140) ?: return
                    val detail = (event.opt("detail") as? String).orEmpty().trim().take(800)
                    error = null
                    hint = if (title.isBlank()) null else GuideHint(title, detail,
                        event.optJSONArray("target")?.let(::safeTarget)?.let(mapTarget))
                    val step = listOf(title, detail).filter { it.isNotEmpty() }.joinToString("\n")
                    if (title.isNotBlank() && lastStep != step) line(false, step, instruction = true)
                    lastStep = step
                }
                redraw()
            }
        }
    }

    private fun line(mine: Boolean, text: String, stream: String? = null, instruction: Boolean = false) {
        val append = stream != null && stream == speaker && messages.isNotEmpty()
        val content = if (append) messages.last().text + text else text
        val lines = if (append) messages.dropLast(1) else messages
        messages = lines.takeLast(59) + CallLine(mine, content.takeLast(2400), instruction)
        speaker = stream
    }

    fun close() {
        delivery.removeCallbacksAndMessages(null)
        pending = null
        available = false
        hasRemoteFrame = false
        sharing = false
        current = 0L
        hint = null
        draft = ""
        messages = emptyList()
        lastStep = ""
        speaker = null
        send = { false }
        redraw = {}
        mapTarget = { null }
    }
}

private fun safeTarget(coords: JSONArray): RectF? {
    if (coords.length() != 4) return null
    val values = (0..3).map {
        val n = (coords.opt(it) as? Number)?.toFloat() ?: return null
        if (n !in 0f..1f) return null
        n
    }
    return RectF(values[0], values[1], values[2], values[3]).takeUnless { it.isEmpty }
}
