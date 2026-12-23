package app.dotshermes.data.gateway

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class MemoryEntry(val name: String, val folder: Boolean)

internal sealed interface MemoryPage {
    class Directory(val entries: List<MemoryEntry>, val next: Int?) : MemoryPage
    class Note(val text: String) : MemoryPage
    enum class Error : MemoryPage { Missing, Busy, TooLarge, Unavailable }
}

private val folderName = Regex("[a-z0-9][a-z0-9_-]{0,47}")
private val topicFile = Regex("[a-z0-9][a-z0-9_-]{0,47}[.]md")
private val indexFile = Regex("index(-[0-9]+)?[.]md")
private val coreFiles = setOf("PROFILE.md", "CONTINUITY.md", "REFLECTION.md", "USER.md", "MEMORY.md")

// Only logical paths returned by the owner browser. No local paths, URIs or arbitrary gateway files.
private fun validPath(path: String, folder: Boolean): Boolean {
    if (folder && path.isEmpty()) return true
    if (!folder && path in coreFiles) return true
    val parts = path.split('/')
    val folders = if (folder) parts else parts.dropLast(1)
    return folders.size in 1..4 && folders.first() == "topics" && folders.all(folderName::matches) &&
        (folder || (topicFile.matches(parts.last()) && !indexFile.matches(parts.last())))
}

/** Transient requests on the paired main socket. Never call the chat outbox, cache or message history. */
internal class MemoryFiles(private val enabled: () -> Boolean, private val send: (String) -> Boolean) {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject?>>()
    private val generation = MutableStateFlow(0)
    val revision = generation.asStateFlow()

    fun reset() {
        generation.value++
        pending.values.forEach { it.complete(null) }
    }

    fun receive(frame: JSONObject) {
        if (frame.optString("type") == "memory_files") pending[frame.optString("ref")]?.complete(frame)
    }

    suspend fun load(path: String, offset: Int): MemoryPage {
        val unavailable = MemoryPage.Error.Unavailable
        val folder = !path.endsWith(".md")
        if (!validPath(path, folder) || offset < 0 || (!folder && offset != 0) || !enabled()) return unavailable
        val version = revision.value
        val ref = UUID.randomUUID().toString()
        val request = JSONObject().put("type", "memory_files").put("ref", ref).put("path", path)
            .put("action", if (folder) "list" else "read")
        if (folder) request.put("offset", offset)
        val pendingReply = CompletableDeferred<JSONObject?>()
        pending[ref] = pendingReply
        try {
            if (!send(request.toString())) return unavailable
            val reply = withTimeoutOrNull(12_000) { pendingReply.await() } ?: return unavailable
            if (version != revision.value || !enabled()) return unavailable
            if (reply.opt("ok") != true) return when (reply.optString("error")) {
                "missing" -> MemoryPage.Error.Missing
                "busy" -> MemoryPage.Error.Busy
                "too_large" -> MemoryPage.Error.TooLarge
                else -> unavailable
            }
            if (!folder) {
                val text = reply.opt("text") as? String ?: return unavailable
                return if (text.length > 47089) MemoryPage.Error.TooLarge else MemoryPage.Note(text)
            }
            val rows = reply.optJSONArray("entries") ?: return unavailable
            if (rows.length() > 50) return unavailable
            val entries = List(rows.length()) {
                val row = rows.optJSONObject(it) ?: return unavailable
                val name = row.opt("name") as? String ?: return unavailable
                val isFolder = when (row.optString("kind")) {
                    "folder" -> true
                    "file" -> false
                    else -> return unavailable
                }
                if ('/' in name || !validPath(if (path.isEmpty()) name else "$path/$name", isFolder)) return unavailable
                MemoryEntry(name, isFolder)
            }
            val next = if (reply.isNull("next_offset")) null else reply.optInt("next_offset", -1)
            if (next != null && (entries.isEmpty() || next <= offset || next != offset + entries.size)) return unavailable
            return MemoryPage.Directory(entries, next)
        } finally {
            pending.remove(ref)
        }
    }
}
