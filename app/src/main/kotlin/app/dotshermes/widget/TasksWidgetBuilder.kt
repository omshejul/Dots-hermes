package app.dotshermes.widget

import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.view.View
import android.widget.RemoteViews
import androidx.core.widget.RemoteViewsCompat.RemoteCollectionItems
import app.dotshermes.R
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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
            val action = when {
                page != null -> Intent().putExtra("page", page)
                label == context.getString(R.string.widget_refresh) -> Intent().putExtra("refresh", true)
                else -> null
            }
            setOnClickFillInIntent(R.id.header, action)
        }

    internal fun buildUpdate(task: Task, checked: Boolean) =
        RemoteViews(context.packageName, R.layout.widget_row).apply {
            setTextViewText(R.id.widget_text, task.title)
            setTextColor(R.id.widget_text, if (checked) 0xFFA9A9B1.toInt() else 0xFFF2F2F7.toInt())
            setInt(R.id.widget_text, "setPaintFlags", Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or
                (if (checked) Paint.STRIKE_THRU_TEXT_FLAG else 0))
            setImageViewResource(R.id.widget_complete_box,
                if (checked) R.drawable.widget_ic_check_circle else R.drawable.widget_ic_circle)
            setInt(R.id.widget_complete_box, "setColorFilter", accent)
            setContentDescription(R.id.widget_complete_box, context.getString(
                if (checked) R.string.widget_checked else R.string.widget_complete, task.title))
            val tap = Intent().putExtra("complete", task.key)
            setOnClickFillInIntent(R.id.widget_row, tap)
            setOnClickFillInIntent(R.id.widget_complete_box, tap)
            setOnClickFillInIntent(R.id.widget_text, tap)
            setViewVisibility(R.id.widget_hide, if (checked) View.VISIBLE else View.INVISIBLE)
            setContentDescription(R.id.widget_hide, context.getString(R.string.widget_hide, task.title))
            setOnClickFillInIntent(R.id.widget_hide, Intent().putExtra("hide", task.key))
        }

    fun buildItems(rows: List<Task>, offset: Int, failed: Boolean): RemoteCollectionItems {
        val builder = RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(2)
        val start = offset.coerceIn(0, maxOf(rows.lastIndex, 0)) / PAGE * PAGE
        if (start > 0) builder.addItem(-2, buildHeader(context.getString(R.string.widget_previous), start - PAGE))
        var group: String? = null
        rows.drop(start).take(PAGE).forEach { task ->
            val label = header(task.date)
            if (label != group) {
                group = label
                builder.addItem(label.hashCode().toLong() shl 32, buildHeader(label))
            }
            builder.addItem(task.key.take(15).toLong(16), buildUpdate(task, task.checked))
        }
        if (start + PAGE < rows.size)
            builder.addItem(-3, buildHeader(context.getString(R.string.widget_next), start + PAGE))
        if (failed && rows.isNotEmpty()) builder.addItem(-1, buildHeader(context.getString(R.string.widget_refresh)))
        return builder.build()
    }

    private companion object { const val PAGE = 40 }
}
