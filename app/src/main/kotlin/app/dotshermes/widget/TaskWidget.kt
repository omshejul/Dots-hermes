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
import org.json.JSONArray

class TaskWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context)
        refresh(context)
    }

    override fun onDisabled(context: Context) {
        prefs(context).edit().remove("items").remove("page").apply()
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return super.onReceive(context, intent)
        val prefs = prefs(context)
        val key = intent.getStringExtra("complete")
        if (intent.hasExtra("page")) {
            prefs.edit().putInt("page", intent.getIntExtra("page", 0)).apply()
        } else if (key != null) {
            if (snapshot(context).none { it.key == key } || prefs.contains(key)) return
            prefs.edit().putBoolean(key, true).apply()
            TaskSync.enqueue(context, key)
        } else refresh(context)
        render(context)
    }

    companion object {
        const val ADD = "app.dotshermes.widget.ADD_REMINDER"
        private const val ACTION = "app.dotshermes.widget.TASK"
        internal fun prefs(context: Context) = context.getSharedPreferences("task_widget", 0)
        internal fun owner(agents: List<AgentLink> = AppContainer.agents.store.agents.value) =
            agents.singleOrNull { it.url == BuildConfig.DEFAULT_GATEWAY_URL }
        internal fun ids(context: Context) = AppWidgetManager.getInstance(context)
            .getAppWidgetIds(ComponentName(context, TaskWidget::class.java))

        internal fun snapshot(context: Context): List<Task> = runCatching {
            tasks(JSONArray(prefs(context).getString("items", "[]")))
        }.getOrDefault(emptyList())

        @Synchronized fun reset(context: Context) {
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

        @Synchronized fun render(context: Context) {
            val ids = ids(context)
            if (ids.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)
            val agent = owner()
            val prefs = prefs(context)
            val palette = AppContainer.agents.appearance(agent?.id ?: "main").state.value.palette
            val accent = ColorUtils.blendARGB(palette.base.toArgb(), palette.light.toArgb(), .68f)
            val failed = prefs.getBoolean("failed", false)
            val rows = if (agent != null) snapshot(context) else emptyList()
            val items = TasksWidgetBuilder(context, accent).buildItems(rows, prefs.getInt("page", 0), failed, prefs::contains)
            val empty = when {
                agent == null -> R.string.widget_connect
                failed -> R.string.widget_refresh
                !prefs.contains("items") -> R.string.widget_loading
                else -> R.string.widget_empty
            }
            val add = PendingIntent.getActivity(context, 0, addIntent(context, agent),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val action = Intent(context, TaskWidget::class.java).setAction(ACTION)
            val template = PendingIntent.getBroadcast(context, 0, action, PendingIntent.FLAG_MUTABLE)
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
