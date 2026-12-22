package app.dotshermes.data.gateway

import app.dotshermes.data.model.ScreenInput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Base64

/** A remote page, never an Android tab, chat message, or approval. */
internal data class BrowserPage(val session: String, val host: String)

internal data class BrowserView(
    val page: BrowserPage,
    val epoch: Long,
    val desktop: Boolean,
    val control: Boolean = false,
    val releasing: Boolean = false,
    val jpeg: ByteArray? = null,
    val timestamp: Long = 0,
)

/** One client per authenticated connection. Frames and input never enter the chat database or outbox. */
internal class LiveBrowserClient(
    private val enabled: () -> Boolean = { true },
    private val send: (String) -> Boolean,
) {
    private val _page = MutableStateFlow<BrowserPage?>(null)
    val page = _page.asStateFlow()
    private val _view = MutableStateFlow<BrowserView?>(null)
    val view = _view.asStateFlow()
    private var watching = false
    private var requested = false
    private var sequence = 0L

    @Synchronized fun receive(message: JSONObject) {
        val active = message.optString("type") == "browser_active"
        if (!active && (message.optString("type") != "browser_frame" || !watching)) return
        val id = message.optString("session")
        if (id.isBlank()) {
            if (active) reset()
            return
        }
        val epoch = message.optLong("epoch", -1)
        if (epoch < 0 || id.length > 160) return
        val old = _view.value?.takeIf { it.page.session == id }
        if (old == null) {
            if (!active) return
            watching = false
            requested = false
        } else if (epoch < old.epoch) return
        val page = BrowserPage(id, message.optString("host", old?.page?.host.orEmpty()).take(253))
        val desktop = message.optBoolean("desktop", old?.desktop ?: false)
        val serverControl = message.optBoolean("control", false)
        val control = serverControl && watching && requested
        if (!serverControl && old?.control == true) requested = false
        val releasing = old?.releasing == true && serverControl
        // Status arrives before pixels. Even a same-host navigation must invalidate the old page.
        val sameView = old != null && old.epoch == epoch && old.control == control &&
            old.desktop == desktop && old.page.host == page.host
        val ts = message.optLong("ts", 0)
        val encoded = message.optString("data")
        val bytes = if (!active && encoded.length in 1..262_144 && ts > (old?.timestamp ?: 0)) {
            runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
        } else null
        _view.value = BrowserView(page, epoch, desktop, control, releasing,
            bytes ?: old?.jpeg?.takeIf { watching && sameView },
            if (bytes != null) ts else old?.timestamp ?: 0)
        _page.value = page
    }

    @Synchronized fun reset() {
        watching = false
        requested = false
        _page.value = null
        _view.value = null
    }

    private fun request(current: BrowserView, on: Boolean, takeover: Boolean): Boolean =
        send(JSONObject().put("type", "browser_watch").put("session", current.page.session)
            .put("epoch", current.epoch).put("on", on).put("takeover", takeover).toString())

    @Synchronized fun watch(session: String) {
        val current = _view.value ?: return
        if (current.page.session != session || watching || !enabled()) return
        watching = request(current, on = true, takeover = false)
    }

    // Always allow ending our own watch, including after the visible agent changes.
    @Synchronized fun stop(session: String? = null) {
        val current = _view.value ?: return
        if (!watching || session != null && session != current.page.session) return
        request(current, on = false, takeover = false)
        requested = false
        watching = false
        _view.value = current.copy(control = false, releasing = false, jpeg = null, timestamp = 0)
    }

    private fun sameLease(target: BrowserView) = _view.value?.takeIf {
        enabled() && watching && it.page == target.page && it.epoch == target.epoch && it.desktop == target.desktop && !it.releasing
    }

    @Synchronized fun control(target: BrowserView, take: Boolean) {
        val current = sameLease(target) ?: return
        if (current.control == take || !request(current, on = true, takeover = take)) return
        requested = take
        if (!take) _view.value = current.copy(releasing = true)
    }

    @Synchronized fun input(target: BrowserView, input: ScreenInput): Boolean {
        val current = sameLease(target) ?: return false
        if (!current.control || !target.control || !requested || current.jpeg == null || target.jpeg == null) return false
        if (input is ScreenInput.Type && (input.text.isEmpty() || !ScreenInput.Type.fits(input.text))) return false
        val message = JSONObject(GatewayProtocol.screenInput(input)).put("type", "browser_input")
            .put("session", current.page.session).put("epoch", current.epoch).put("seq", ++sequence)
        return send(message.toString())
    }
}
