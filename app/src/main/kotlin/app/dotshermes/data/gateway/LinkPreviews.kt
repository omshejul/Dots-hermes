package app.dotshermes.data.gateway

import android.content.SharedPreferences
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

internal data class LinkMetadata(
    val title: String = "",
    val description: String = "",
    val image: String = "",
    val loading: Boolean = false,
    val expires: Long = 0,
) {
    val empty get() = title.isBlank() && description.isBlank() && image.isEmpty()
}

/** A small private cache per pairing. Reading a conversation can only read the cache. */
internal class LinkPreviews(
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val send: (String) -> Boolean,
) {
    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", true))
    val enabled = _enabled.asStateFlow()
    private val _entries = MutableStateFlow<Map<String, LinkMetadata>>(emptyMap())
    val entries = _entries.asStateFlow()
    private val pending = mutableMapOf<String, String>()

    @Synchronized
    fun enable(value: Boolean) {
        prefs.edit().putBoolean("enabled", value).apply()
        _enabled.value = value
        if (!value) reset()
    }

    @Synchronized
    fun reset() {
        pending.clear()
        _entries.value = emptyMap()
    }

    fun forget() {
        reset()
        prefs.edit().clear().apply()
    }

    // Only opaque outbox ids are persisted. Identical text sent again gets its own choice.
    fun dismiss(client: String) = prefs.edit().putBoolean("dismissed-$client", true).apply()
    fun dismissed(client: String) = prefs.getBoolean("dismissed-$client", false)

    // A failed draft lookup (including a lost connection) must not suppress the send.
    @Synchronized
    fun onSend(link: PreviewLink) = request(link, retry = entries.value[link.lookup]?.empty == true)

    @Synchronized
    fun request(link: PreviewLink, retry: Boolean = false) {
        val url = link.lookup
        if (!enabled.value || pending.size >= 4 || url in pending.values) return
        val old = entries.value[url]
        if (!retry && old != null && old.expires > SystemClock.elapsedRealtime()) return
        val ref = UUID.randomUUID().toString()
        pending[ref] = url
        put(url, LinkMetadata(loading = true))
        val frame = JSONObject().put("type", "link_preview").put("ref", ref).put("url", url)
        if (!send(frame.toString())) {
            finish(ref, url, null)
            return
        }
        scope.launch {
            delay(10_000)
            finish(ref, url, null)
        }
    }

    fun receive(frame: JSONObject) = finish(frame.optString("ref"), frame.optString("url"), frame)

    @Synchronized
    private fun finish(ref: String, url: String, frame: JSONObject?) {
        if (pending[ref] != url) return
        pending.remove(ref)
        val now = SystemClock.elapsedRealtime()
        if (frame == null || frame.has("error")) {
            put(url, LinkMetadata(expires = now + 30_000))
            return
        }
        fun field(name: String, limit: Int) = (frame.opt(name) as? String).orEmpty().take(limit)
        val image = (frame.opt("image") as? String)?.takeIf {
            it.length <= 66_000 && it.startsWith("data:image/jpeg;base64,")
        }.orEmpty()
        put(url, LinkMetadata(field("title", 360), field("description", 640), image, expires = now + 3_600_000))
    }

    private fun put(url: String, value: LinkMetadata) {
        val next = _entries.value.toMutableMap()
        next.remove(url)
        next[url] = value
        if (next.size > 32) next.remove(next.keys.first { it !in pending.values })
        _entries.value = next
    }
}
