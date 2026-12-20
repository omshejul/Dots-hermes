package app.dotshermes.widget

import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.widget.RemoteViewsCompat.RemoteCollectionItems
import app.dotshermes.R
import org.json.JSONArray
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class Task(val key: String, val title: String, val date: LocalDate?)

internal fun tasks(json: JSONArray): List<Task> = List(json.length()) { index ->
    val item = json.getJSONObject(index)
    val key = item.getString("key")
    require(key.length == 64 && key.all { it in '0'..'9' || it in 'a'..'f' })
    Task(key, item.getString("title"),
        item.optString("due").takeIf { it.isNotBlank() }?.let(LocalDate::parse))
}.sortedBy { it.date ?: LocalDate.MAX }

// Adapted from Tasks.org TasksWidgetBuilder. See assets/widget-notices.txt.
// Keep each collection below Android's parcel limit, including on a large task list.
internal class TasksWidgetBuilder(
    private val context: Context,
    private val accent: Int,
    private val today: LocalDate = LocalDate.now(ZoneId.of("Asia/Kolkata"))
) {
    private val format = DateTimeFormatter.ofPattern("EEE, d MMM")
    internal fun header(date: LocalDate?): String = when {
        date == null -> context.getString(R.string.widget_undated)
        date < today -> context.getString(R.string.widget_overdue)
        date == today -> context.getString(R.string.widget_today)
        date == today.plusDays(1) -> context.getString(R.string.widget_tomorrow)
        date.year != today.year -> date.format(DateTimeFormatter.ofPattern("d MMM yyyy"))
        else -> date.format(format)
    }

    private fun buildHeader(label: String, page: Int? = null) =
        RemoteViews(context.packageName, R.layout.widget_header).apply {
            setTextViewText(R.id.header, label)
            setTextColor(R.id.header, accent)
            setOnClickFillInIntent(R.id.header, Intent().apply { if (page != null) putExtra("page", page) })
        }

    internal fun buildUpdate(task: Task, pending: Boolean) =
        RemoteViews(context.packageName, R.layout.widget_row).apply {
            setTextViewText(R.id.widget_text, task.title)
            setTextColor(R.id.widget_text, if (pending) 0xFF98989F.toInt() else 0xFFF2F2F7.toInt())
            setImageViewResource(R.id.widget_complete_box,
                if (pending) R.drawable.widget_ic_check_circle else R.drawable.widget_ic_circle)
            setInt(R.id.widget_complete_box, "setColorFilter", accent)
            setContentDescription(R.id.widget_complete_box, context.getString(
                if (pending) R.string.widget_pending else R.string.widget_complete, task.title))
            setOnClickFillInIntent(R.id.widget_complete_box, Intent().apply {
                if (!pending) putExtra("complete", task.key)
            })
        }

    fun buildItems(rows: List<Task>, offset: Int, failed: Boolean, pending: (String) -> Boolean): RemoteCollectionItems {
        val builder = RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(2)
        val start = offset.coerceIn(0, maxOf(rows.lastIndex, 0)) / PAGE * PAGE
        if (failed && rows.isNotEmpty()) builder.addItem(-1, buildHeader(context.getString(R.string.widget_refresh)))
        if (start > 0) builder.addItem(-2, buildHeader(context.getString(R.string.widget_previous), start - PAGE))
        var group: String? = null
        rows.drop(start).take(PAGE).forEach { task ->
            val label = header(task.date)
            if (label != group) {
                group = label
                builder.addItem(label.hashCode().toLong() shl 32, buildHeader(label))
            }
            builder.addItem(task.key.take(15).toLong(16), buildUpdate(task, pending(task.key)))
        }
        if (start + PAGE < rows.size)
            builder.addItem(-3, buildHeader(context.getString(R.string.widget_next), start + PAGE))
        return builder.build()
    }

    private companion object { const val PAGE = 40 }
}
