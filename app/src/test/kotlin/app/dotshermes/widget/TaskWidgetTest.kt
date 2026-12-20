package app.dotshermes.widget

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import org.robolectric.Shadows.shadowOf
import android.appwidget.AppWidgetHostView
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.*
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.R
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.push.Notifications
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], application=Application::class, qualifiers="w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TaskWidgetTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val today = LocalDate.of(2026, 12, 20)
    private val builder get() = TasksWidgetBuilder(context, 0xFFFFADCF.toInt(), today)
    private val owner = AgentLink("main", BuildConfig.DEFAULT_GATEWAY_URL, "test")
    private fun row(index: Int, title: String, day: LocalDate?) = JSONObject()
        .put("key", "%015x".format(index) + "a".repeat(49)).put("title", title).put("due", day?.toString() ?: "")

    @Test fun groupingIncludesUndatedAndOverdueAndSortsByDate() {
        val rows = tasks(JSONArray().put(row(1,"Later", null)).put(row(2,"Plan",today))
            .put(row(3,"Late",today.minusDays(1))).put(row(4,"Print",today.plusDays(1))))
        assertEquals(listOf("Late","Plan","Print","Later"), rows.map { it.title })
        assertEquals(listOf("Overdue","Today","Tomorrow","No date"), rows.map { builder.header(it.date) })
        assertEquals(8, builder.buildItems(rows, 0, false) { false }.itemCount)
        assertEquals(0, builder.buildItems(emptyList(), 0, false) { false }.itemCount)
    }

    @Test fun everyPageReachableAndStalePageRecovers() {
        val rows = tasks(JSONArray((1..82).map { row(it, "Task $it", today) }))
        val pages = listOf(0,40,80).map { builder.buildItems(rows, it, false) { false } }
        val ids = pages.flatMap { page -> (0 until page.itemCount).filter {
            page.getItemView(it).layoutId == R.layout.widget_row }.map { page.getItemId(it) } }
        assertEquals((1L..82L).toList(), ids)
        assertEquals(3, builder.buildItems(rows.take(1), 80, true) { false }.itemCount)
    }

    @Test fun pendingCompletionIsVisibleAndNotRetargeted() {
        val task = tasks(JSONArray().put(row(1, "Registration", today))).single()
        val view = builder.buildUpdate(task, true).apply(context, FrameLayout(context))
        assertEquals("Syncing Registration", view.findViewById<ImageView>(R.id.widget_complete_box).contentDescription)
        builder.buildUpdate(task, false).reapply(context, view)
        assertEquals("Complete Registration", view.findViewById<ImageView>(R.id.widget_complete_box).contentDescription)
        assertEquals("Registration", view.findViewById<TextView>(R.id.widget_text).text)
    }

    @Test fun privatePairingOnlyAndCacheRemovedOnUnpair() {
        AppContainer.init(context)
        val agents = app.dotshermes.data.AgentStore(context)
        agents.upsert(AgentLink("other", "wss://another", "other"))
        agents.upsert(owner)
        assertEquals(owner, TaskWidget.owner(agents.agents.value))
        TaskWidget.prefs(context).edit().putString("items", JSONArray().put(row(1,"Private",today)).toString()).apply()
        assertEquals("Private", TaskWidget.snapshot(context).single().title)
        agents.remove(owner.id)
        assertNull(TaskWidget.owner(agents.agents.value))
        assertTrue(TaskWidget.snapshot(context).isEmpty())
    }

    @Test fun retryDoesNotLoseCachedTasksAndSuccessClearsTheQueue() {
        val prefs = TaskWidget.prefs(context)
        val original = row(1, "Test", today)
        val id = original.getString("key")
        prefs.edit().putBoolean(id, true).putString("items", JSONArray().put(original).toString()).apply()
        assertTrue(applySync(prefs, null, id, 0))
        val bad = JSONObject().put("ok", true).put("items", JSONArray().put(JSONObject().put("key","?")))
        assertTrue(applySync(prefs, bad, id, 1))
        assertTrue(prefs.contains(id))
        assertTrue(prefs.getBoolean("failed", false))
        assertEquals("Test", TaskWidget.snapshot(context).single().title)
        val updated = JSONObject().put("ok", true).put("items", JSONArray())
        assertFalse(applySync(prefs, updated, id, 2))
        assertFalse(prefs.contains(id))
        assertFalse(prefs.getBoolean("failed", true))
        assertTrue(TaskWidget.snapshot(context).isEmpty())
    }

    @Test fun plusOpensOnlyTheOwnersMainChat() {
        val intent = TaskWidget.addIntent(context, owner)
        assertEquals(TaskWidget.ADD, intent.action)
        assertEquals(owner.id, intent.getStringExtra(Notifications.EXTRA_AGENT))
        assertEquals(MAIN_CHAT, intent.getStringExtra(Notifications.EXTRA_CHAT))
        assertFalse(intent.hasExtra("text"))
    }

    @Test @Config(sdk=[28]) fun androidNineUsesTheCompatService() {
        val views = RemoteViews(context.packageName, R.layout.scrollable_widget)
        androidx.core.widget.RemoteViewsCompat.setRemoteAdapter(context, views, 1, R.id.list_view,
            builder.buildItems(listOf(Task("1".repeat(64), "Check list", today)), 0, false) { false })
    }

    @Test fun launcherListRendersAndScrolls() {
        AppContainer.init(context)
        val sample = listOf("Return library books", "Pick up coffee", "Water the plants",
            "Review the floor plan", "Book a site visit")
        val rows = (1..12).map { row(it, sample.getOrNull(it-1) ?: "Task $it", if(it < 4) today else today.plusDays(1)) }
        val host = AppWidgetHostView(context)
        val view = RemoteViews(context.packageName, R.layout.scrollable_widget).apply {
            setInt(R.id.widget_button, "setColorFilter", 0xFFFFADCF.toInt())
            setEmptyView(R.id.list_view, R.id.empty_view)
            setPendingIntentTemplate(R.id.list_view, PendingIntent.getBroadcast(context, 0,
                Intent("widget.test").setPackage(context.packageName), PendingIntent.FLAG_MUTABLE))
            setOnClickPendingIntent(R.id.widget_button, PendingIntent.getActivity(context, 0,
                TaskWidget.addIntent(context, owner), PendingIntent.FLAG_IMMUTABLE))
            androidx.core.widget.RemoteViewsCompat.setRemoteAdapter(context, this, 1, R.id.list_view,
                builder.buildItems(tasks(JSONArray(rows)), 0, false) { false })
        }.apply(context, host)
        host.addView(view)
        host.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
        host.layout(0, 0, 320, 300)
        val list = view.findViewById<ListView>(R.id.list_view)
        assertEquals(14, list.count)
        assertTrue(list.canScrollVertically(1))
        assertEquals("Today", list.getChildAt(0).findViewById<TextView>(R.id.header).text)
        assertEquals(sample[0], list.getChildAt(1).findViewById<TextView>(R.id.widget_text).text)
        assertTrue(view.findViewById<ImageButton>(R.id.widget_button).width >= 40)
        assertTrue(list.getChildAt(1).findViewById<ImageView>(R.id.widget_complete_box).performClick())
        val complete = shadowOf(context).broadcastIntents.last { it.action == "widget.test" }
        assertEquals(rows.first().getString("key"), complete.getStringExtra("complete"))
        assertTrue(view.findViewById<ImageButton>(R.id.widget_button).performClick())
        assertEquals(TaskWidget.ADD, shadowOf(context).nextStartedActivity.action)
        val bitmap = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(bitmap))
        java.io.File("build/zen-previews").apply { mkdirs() }.resolve("widget.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
