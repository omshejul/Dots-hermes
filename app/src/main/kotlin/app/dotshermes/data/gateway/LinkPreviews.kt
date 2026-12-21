package app.dotshermes.data.gateway

import android.content.SharedPreferences
import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class LinkMetadata(
    val title: String = "",
    val description: String = "",
    val image: Bitmap? = null,
    val resolvedUrl: String = "",
    val mapImage: Bitmap? = null,
)

internal class LinkPreviews(
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val fetch: (PreviewLink) -> LinkMetadata,
) {
    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", true))
    val enabled = _enabled.asStateFlow()
    private val _entries = MutableStateFlow<Map<String, LinkMetadata>>(emptyMap())
    val entries = _entries.asStateFlow()
    private val io = Dispatchers.IO.limitedParallelism(4)
    private val pending = mutableMapOf<String, Job>()

    @Synchronized
    fun enable(value: Boolean) {
        prefs.edit().putBoolean("enabled", value).apply()
        _enabled.value = value
        if (!value) reset()
    }

    @Synchronized
    fun reset() {
        pending.values.forEach { it.cancel() }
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

    @Synchronized
    fun request(link: PreviewLink) {
        val url = link.lookup
        if (!enabled.value || link.isThreadLink || url in pending || url in entries.value) return
        pending[url] = scope.launch(io) {
            val result = try { fetch(link.copy(url = url)) } catch (_: Exception) { null }
            synchronized(this@LinkPreviews) {
                if (!isActive) return@launch
                pending.remove(url)
                if (result == null || result == LinkMetadata()) return@launch
                val next = entries.value.toMutableMap()
                next[url] = result
                if (next.size > 16) next.remove(next.keys.first())
                _entries.value = next
            }
        }
    }
}
