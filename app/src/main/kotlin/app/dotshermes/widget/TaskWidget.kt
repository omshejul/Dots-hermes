package app.dotshermes.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import androidx.core.widget.RemoteViewsCompat
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.MainActivity
import app.dotshermes.R
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.push.Notifications
import app.dotshermes.ui.theme.DotPalette
import app.dotshermes.ui.theme.readableAccent

class TaskWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context)
        refresh(context)
    }

    override fun onDisabled(context: Context) {
        val prefs = prefs(context)
        val queued = prefs.cachedTasks().filter { it.queued }
        prefs.edit().remove("page").remove("items").apply {
            if (queued.isNotEmpty()) saveTasks(queued)
        }.apply()
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return super.onReceive(context, intent)
        // Also replace old broadcast templates on widgets installed before confirmation.
        render(context)
        refresh(context)
    }

    companion object {
        const val ADD = "app.dotshermes.widget.ADD_REMINDER"
        const val MESSAGE = "app.dotshermes.widget.MESSAGE"
        const val REMINDER_KEY = "widget_reminder_key"
        const val DONE = "app.dotshermes.widget.DONE"
        const val DELIVERY_ID = "widget_delivery_id"
        @Volatile internal var delivery: WidgetDelivery? = null
            private set
        private const val ACTION = "app.dotshermes.widget.TASK"
        internal fun prefs(context: Context) = context.getSharedPreferences("task_widget", 0)
        internal fun owner(agents: List<AgentLink> = AppContainer.agents.store.agents.value) =
            agents.singleOrNull { it.url == BuildConfig.DEFAULT_GATEWAY_URL }
        internal fun ids(context: Context) = AppWidgetManager.getInstance(context)
            .getAppWidgetIds(ComponentName(context, TaskWidget::class.java))

        internal fun snapshot(context: Context): List<Task> {
            val now = System.currentTimeMillis()
            return prefs(context).cachedTasks().filter { it.visible(now) }
        }

        @Synchronized internal fun confirm(context: Context, task: Task): Boolean {
            val prefs = prefs(context)
            val rows = prefs.cachedTasks()
            if (task.checked || task !in rows) return false
            val checked = task.copy(checkedAt = System.currentTimeMillis(), queued = true)
            prefs.edit().saveTasks(rows.map { if (it == task) checked else it }).apply()
            delivery = WidgetDelivery(checked.messageId)
            TaskSync.enqueue(context, task.key)
            app.dotshermes.device.RoutineLog.record(context, "commitment_done")
            render(context)
            return true
        }

        @Synchronized internal fun hide(context: Context, key: String? = null) {
            val prefs = prefs(context)
            val rows = prefs.cachedTasks()
            val updated = rows.map {
                if (it.checked && !it.hidden && (key == null || key == it.key)) it.copy(hidden = true) else it
            }
            if (rows != updated) {
                prefs.edit().saveTasks(updated).apply()
                render(context)
            }
        }

        @Synchronized fun reset(context: Context) {
            delivery = null
            prefs(context).edit().clear().apply()
            render(context)
            refresh(context)
        }

        fun refresh(context: Context) {
            if (ids(context).isNotEmpty() && owner() != null) TaskSync.enqueue(context)
        }

        internal fun addIntent(context: Context, agent: AgentLink?) =
            Intent(context, MainActivity::class.java).apply {
                action = ADD
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                if (agent != null) putExtra(Notifications.EXTRA_AGENT, agent.id).putExtra(Notifications.EXTRA_CHAT, MAIN_CHAT)
            }

        internal fun messageIntent(context: Context, agent: AgentLink, task: Task) =
            addIntent(context, agent).setAction(MESSAGE).putExtra(REMINDER_KEY, task.key)

        internal fun doneIntent(context: Context, agent: AgentLink) =
            addIntent(context, agent).setAction(DONE).putExtra(DELIVERY_ID, delivery?.clientId)

        internal fun template(context: Context) = PendingIntent.getActivity(context, 0,
            Intent(context, TaskConfirmationActivity::class.java).setAction(ACTION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        // Keep the selected shade unless it needs lightening against widget_shape_root.
        internal fun accent(palette: DotPalette): Int = if (palette.custom)
            palette.base.readableAccent(dark = true, surface = 0xFF19191F.toInt()).toArgb()
        else ColorUtils.blendARGB(palette.base.toArgb(), palette.light.toArgb(), .68f)

        @Synchronized fun render(context: Context, onlyIfThemeChanged: Boolean = false) {
            val ids = ids(context)
            if (ids.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)
            val agent = owner()
            val prefs = prefs(context)
            val palette = AppContainer.agents.appearance(agent?.id ?: "main").state.value.palette
            val accent = accent(palette)
            if (onlyIfThemeChanged && prefs.getInt("accent", 0) == accent) return
            prefs.edit().putInt("accent", accent).apply()
            val failed = prefs.getBoolean("failed", false)
            val rows = if (agent != null) snapshot(context) else emptyList()
            val items = TasksWidgetBuilder(context, accent).buildItems(rows, prefs.getInt("page", 0), failed)
            val empty = when {
                agent == null -> R.string.widget_connect
                failed -> R.string.widget_refresh
                !prefs.contains("items") -> R.string.widget_loading
                else -> R.string.widget_empty
            }
            val add = PendingIntent.getActivity(context, 0, addIntent(context, agent),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val action = Intent(context, TaskWidget::class.java).setAction(ACTION)
            val template = template(context)
            val retry = PendingIntent.getBroadcast(context, 1, action, PendingIntent.FLAG_IMMUTABLE)
            for (id in ids) {
                val views = RemoteViews(context.packageName, R.layout.scrollable_widget).apply {
                    setInt(R.id.widget_button, "setColorFilter", accent)
                    setOnClickPendingIntent(R.id.widget_button, add)
                    setTextViewText(R.id.empty_view, context.getString(empty))
                    setOnClickPendingIntent(R.id.empty_view, if (agent == null) add else retry)
                    setEmptyView(R.id.list_view, R.id.empty_view)
                    setPendingIntentTemplate(R.id.list_view, template)
                    RemoteViewsCompat.setRemoteAdapter(context, this, id, R.id.list_view, items)
                }
                manager.updateAppWidget(id, views)
            }
        }
    }
}
