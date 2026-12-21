package app.dotshermes.data.gateway

import android.content.SharedPreferences
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

internal data class LinkMetadata(
    val title: String = "",
    val description: String = "",
    val image: String = "",
    val loading: Boolean = false,
    val expires: Long = 0,
    val resolvedUrl: String = "",
    val mapImage: String = "",
) {
    val empty get() = title.isBlank() && description.isBlank() && image.isEmpty() && resolvedUrl.isBlank() && mapImage.isEmpty()
}

/** A small private cache per pairing. Only the chat UI can activate visible message cards. */
internal class LinkPreviews(
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val send: (String) -> Boolean,
) {
    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", true))
    val enabled = _enabled.asStateFlow()
    private val _entries = MutableStateFlow<Map<String, LinkMetadata>>(emptyMap())
    val entries = _entries.asStateFlow()
    private val _activeIds = MutableStateFlow<Set<String>>(emptySet())
    val activeIds = _activeIds.asStateFlow()
    private val pending = mutableMapOf<String, String>()

    @Synchronized
    fun setActiveIds(ids: Set<String>) {
        _activeIds.value = if (enabled.value) ids else emptySet()
    }

    @Synchronized
    fun enable(value: Boolean) {
        prefs.edit().putBoolean("enabled", value).apply()
        _enabled.value = value
        if (!value) reset()
    }

    @Synchronized
    fun reset() {
        _activeIds.value = emptySet()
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

    // Waiting belongs to the card's LaunchedEffect. Leaving the viewport cancels it.
    suspend fun requestVisible(messageId: String, link: PreviewLink, retry: Boolean = false) {
        entries.first { submit(link, retry, messageId) }
    }

    fun request(link: PreviewLink, retry: Boolean = false) {
        submit(link, retry, null)
    }

    // Only saturation requires waiting for another entry change. A failure is cached, never looped.
    @Synchronized
    private fun submit(link: PreviewLink, retry: Boolean, messageId: String?): Boolean {
        val url = link.lookup
        if (!enabled.value || link.isThreadLink || url in pending.values) return true
        if (messageId != null && messageId !in activeIds.value) return true
        val map = isMapsLink(link)
        if (map && messageId == null) return true
        val old = entries.value[url]
        if (!retry && old != null && old.expires > SystemClock.elapsedRealtime()) return true
        if (pending.size >= 4) return false
        val ref = UUID.randomUUID().toString()
        pending[ref] = url
        put(url, LinkMetadata(loading = true))
        val frame = JSONObject().put("type", "link_preview").put("ref", ref).put("url", url)
            .put("large_image", true)
        if (map) frame.put("include_map", true)
        if (retry) frame.put("retry", true)
        if (!send(frame.toString())) finish(ref, url, null)
        else scope.launch {
            delay(10_000)
            finish(ref, url, null)
        }
        return true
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
        fun image(name: String) = (frame.opt(name) as? String)?.takeIf {
            it.length <= 66_000 && it.startsWith("data:image/jpeg;base64,")
        }.orEmpty()
        val resolved = (frame.opt("resolved_url") as? String)?.takeIf { it.length <= 2048 }
            ?.substringBefore('#').orEmpty()
        put(url, LinkMetadata(field("title", 360), field("description", 640), image("image"),
            expires = now + 3_600_000, resolvedUrl = resolved, mapImage = image("map_image")))
    }

    private fun put(url: String, value: LinkMetadata) {
        val next = _entries.value.toMutableMap()
        next.remove(url)
        next[url] = value
        if (next.size > 32) next.remove(next.keys.first { it !in pending.values })
        _entries.value = next
    }
}
