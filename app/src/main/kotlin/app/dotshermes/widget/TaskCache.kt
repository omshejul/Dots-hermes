package app.dotshermes.widget

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter

internal const val KEEP_MS = 5 * 60_000L

// The key identifies a version of a Google task. A reopened or edited task gets a new key.
internal data class Task(
    val key: String, val title: String, val date: LocalDate?,
    val checkedAt: Long = 0, val queued: Boolean = false, val hidden: Boolean = false
) {
    val checked get() = checkedAt != 0L
    fun visible(now: Long) = !checked || (!hidden && now - checkedAt < KEEP_MS)
    val dueLabel get() = date?.format(DateTimeFormatter.ofPattern("d MMM yyyy"))
    val messageId get() = "widget-$key-$checkedAt"
    fun reminderQuote(): String {
        val label = dueLabel?.let { "Reminder · Due $it" } ?: "Reminder"
        return "$label\n${title.lineSequence().joinToString(" ")}"
    }
    fun message() = "I’ve finished the task ${JSONObject.quote(title)}" +
        (dueLabel?.let { " (due $it)" } ?: "") + "."
}

internal fun tasks(json: JSONArray, local: Boolean = false): List<Task> = List(json.length()) { index ->
    val item = json.getJSONObject(index)
    val key = item.getString("key")
    require(key.length == 64 && key.all { it in '0'..'9' || it in 'a'..'f' })
    Task(key, item.getString("title"), item.optString("due").takeIf { it.isNotBlank() }?.let(LocalDate::parse),
        if (local) item.optLong("checkedAt") else 0L, local && item.optBoolean("queued"), local && item.optBoolean("hidden"))
}.sortedBy { it.date ?: LocalDate.MAX }

internal fun SharedPreferences.cachedTasks(): List<Task> = runCatching {
    tasks(JSONArray(getString("items", "[]")), local = true)
}.getOrDefault(emptyList())

internal fun SharedPreferences.Editor.saveTasks(rows: List<Task>) = putString("items", JSONArray(rows.map {
    JSONObject().put("key", it.key).put("title", it.title).put("due", it.date?.toString()).apply {
        if (it.checked) put("checkedAt", it.checkedAt).put("queued", it.queued).put("hidden", it.hidden)
    }
}).toString())

// Keep a local check in its original slot even when Google stops returning that row.
// If the agent couldn't finish a task, a later authoritative sync must let it reappear.
internal fun mergeTasks(previous: List<Task>, fresh: List<Task>, now: Long): List<Task> {
    val rows = fresh.toMutableList()
    previous.forEachIndexed { index, task ->
        if (!task.checked) return@forEachIndexed
        val stillOpen = rows.any { it.key == task.key }
        if (task.queued || task.visible(now) || (stillOpen && now - task.checkedAt < 30 * 60_000L)) {
            if (stillOpen) rows.removeAll { it.key == task.key }
            rows.add(index.coerceAtMost(rows.size), task)
        }
    }
    return rows
}
