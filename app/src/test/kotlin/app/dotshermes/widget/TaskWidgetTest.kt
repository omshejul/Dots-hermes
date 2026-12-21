package app.dotshermes.widget

import android.app.Application
import android.app.PendingIntent
import org.robolectric.Shadows.shadowOf
import android.appwidget.AppWidgetHostView
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.*
import androidx.core.graphics.ColorUtils
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.R
import app.dotshermes.data.AgentLink
import app.dotshermes.data.gateway.GatewayProtocol
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.push.Notifications
import app.dotshermes.ui.theme.DotPalettes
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

    @Test fun customWidgetInkPreservesReadableShadesAndLightensDarkOnes() {
        assertEquals(0xFF37DDCC.toInt(), TaskWidget.accent(DotPalettes.fromId("#37DDCC")))
        assertEquals(android.graphics.Color.WHITE, TaskWidget.accent(DotPalettes.fromId("#FFFFFF")))
        val dark = TaskWidget.accent(DotPalettes.fromId("#000000"))
        assertTrue(ColorUtils.calculateContrast(dark, 0xFF19191F.toInt()) >= 4.5)
    }

    @Test fun checkedTaskStaysInPlaceAfterRefresh() {
        val prefs = TaskWidget.prefs(context)
        val first = row(1, "Print plan", today)
        val second = row(2, "Book visit", today)
        val original = tasks(JSONArray().put(first).put(second))
        val marked = original.first().copy(checkedAt = System.currentTimeMillis())
        prefs.edit().saveTasks(listOf(marked, original.last())).apply()
        applySync(prefs, JSONObject().put("ok", true).put("items", JSONArray().put(second)), 0)
        assertEquals(listOf(marked, original.last()), TaskWidget.snapshot(context))
        TaskWidget.hide(context)
        assertEquals(listOf(original.last()), TaskWidget.snapshot(context))
    }

    @Test fun checkExpiresOrHidesEarlyWithoutLosingAnOfflineMessage() {
        val now = System.currentTimeMillis()
        val a = Task("a".repeat(64), "Print plan", today, checkedAt = now, queued = true)
        val b = Task("b".repeat(64), "Post letter", today, checkedAt = now)
        val prefs = TaskWidget.prefs(context)
        prefs.edit().saveTasks(listOf(a,b)).apply()
        assertTrue(a.visible(now + KEEP_MS - 1))
        assertFalse(a.visible(now + KEEP_MS))
        TaskWidget.hide(context, a.key)
        assertEquals(listOf(b), TaskWidget.snapshot(context))
        applySync(prefs, JSONObject().put("ok", true).put("items", JSONArray()), 0)
        assertTrue(prefs.cachedTasks().first().queued)
        finishDelivery(prefs, a, sent = true)
        assertEquals(listOf(b), TaskWidget.snapshot(context))
        applySync(prefs, JSONObject().put("ok", true).put("items", JSONArray()), 0)
        assertEquals(listOf(b), prefs.cachedTasks())
    }

    @Test fun aRefreshCannotClearACheckOrPermanentlyHideAnUnresolvedTask() {
        val task = Task("a".repeat(64), "Print plan", today)
        val checked = task.copy(checkedAt = 100)
        assertEquals(listOf(checked), mergeTasks(listOf(checked), listOf(task), 500))
        assertEquals(listOf(task), mergeTasks(listOf(checked), listOf(task), 2_000_000))
        assertTrue(mergeTasks(listOf(checked), emptyList(), KEEP_MS + 100).isEmpty())
    }

    @Test fun taskCompletionIsOneOrdinaryOwnerMessageAndRetriesKeepItsId() {
        val task = Task("a".repeat(64), "Print plan", today, checkedAt = 101, queued = true)
        val frame = JSONObject(GatewayProtocol.message(task.messageId, task.message()))
        assertEquals("message", frame.getString("type"))
        assertEquals(MAIN_CHAT, frame.getString("chat"))
        assertEquals("""I’ve finished the task "Print plan" (due 20 Dec 2026).""", frame.getString("text"))
        assertEquals(task.copy(hidden = true).messageId, frame.getString("client_id"))
        assertFalse(frame.has("complete"))
        assertFalse(frame.has("room"))
        val prefs = TaskWidget.prefs(context)
        prefs.edit().saveTasks(listOf(task)).apply()
        assertFalse(TaskWidget.confirm(context, task.copy(checkedAt = 0, queued = false)))
        assertFalse(TaskWidget.confirm(context, task.copy(key = "b".repeat(64), checkedAt = 0, queued = false)))
        finishDelivery(prefs, task, sent = true)
        assertFalse(prefs.cachedTasks().single().queued)
    }

    @Test fun checkedTaskHasStrikeThrough() {
        val task = tasks(JSONArray().put(row(1, "Print plan", today))).single()
        val view = builder.buildUpdate(task, true).apply(context, FrameLayout(context))
        assertTrue(view.findViewById<TextView>(R.id.widget_text).paint.isStrikeThruText)
    }

    @Test fun groupingIncludesUndatedAndOverdueAndSortsByDate() {
        val rows = tasks(JSONArray().put(row(1,"Later", null)).put(row(2,"Plan",today))
            .put(row(3,"Late",today.minusDays(1))).put(row(4,"Print",today.plusDays(1))))
        assertEquals(listOf("Late","Plan","Print","Later"), rows.map { it.title })
        assertEquals(listOf("Overdue","Today","Tomorrow","No date"), rows.map { builder.header(it.date) })
        assertEquals(8, builder.buildItems(rows, 0, false).itemCount)
        assertEquals(0, builder.buildItems(emptyList(), 0, false).itemCount)
    }

    @Test fun everyPageReachableAndStalePageRecovers() {
        val rows = tasks(JSONArray((1..82).map { row(it, "Task $it", today) }))
        val pages = listOf(0,40,80).map { builder.buildItems(rows, it, false) }
        val ids = pages.flatMap { page -> (0 until page.itemCount).filter {
            page.getItemView(it).layoutId == R.layout.widget_row }.map { page.getItemId(it) } }
        assertEquals((1L..82L).toList(), ids)
        assertEquals(3, builder.buildItems(rows.take(1), 80, true).itemCount)
    }

    @Test fun checkedRowDoesNotChangeHeightAndRecyclesCleanly() {
        val task = tasks(JSONArray().put(row(1, "Registration", today))).single()
        val view = builder.buildUpdate(task, true).apply(context, FrameLayout(context))
        assertEquals("Completed Registration", view.findViewById<ImageView>(R.id.widget_complete_box).contentDescription)
        val title = view.findViewById<TextView>(R.id.widget_text)
        val hide = view.findViewById<TextView>(R.id.widget_hide)
        assertEquals(View.VISIBLE, hide.visibility)
        val width = View.MeasureSpec.makeMeasureSpec(155, View.MeasureSpec.EXACTLY)
        view.measure(width, 0)
        val height = view.measuredHeight
        builder.buildUpdate(task, false).reapply(context, view)
        view.measure(width, 0)
        assertEquals(height, view.measuredHeight)
        assertFalse(title.paint.isStrikeThruText)
        assertEquals(View.INVISIBLE, hide.visibility)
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

    @Test fun retryDoesNotLoseCachedTasksAndFailureRestoresTheRow() {
        val prefs = TaskWidget.prefs(context)
        val original = row(1, "Test", today)
        val task = tasks(JSONArray().put(original)).single()
        val queued = task.copy(checkedAt = System.currentTimeMillis(), queued = true)
        prefs.edit().saveTasks(listOf(queued)).apply()
        assertTrue(applySync(prefs, null, 0))
        val bad = JSONObject().put("ok", true).put("items", JSONArray().put(JSONObject().put("key","?")))
        assertTrue(applySync(prefs, bad, 1))
        assertEquals(queued, prefs.cachedTasks().single())
        assertTrue(prefs.getBoolean("failed", false))
        finishDelivery(prefs, queued, sent = false)
        assertEquals(task, TaskWidget.snapshot(context).single())
        val updated = JSONObject().put("ok", true).put("items", JSONArray())
        assertFalse(applySync(prefs, updated, 2))
        assertFalse(prefs.getBoolean("failed", true))
        assertTrue(TaskWidget.snapshot(context).isEmpty())
    }

    @Test fun confirmedTapOpensOwnerWithoutAPrefillAndTheAnimationCannotReplay() {
        val intent = TaskWidget.doneIntent(context, owner)
        assertEquals(TaskWidget.DONE, intent.action)
        assertEquals(app.dotshermes.MainActivity::class.java.name, intent.component!!.className)
        assertEquals(owner.id, intent.getStringExtra(Notifications.EXTRA_AGENT))
        assertEquals(MAIN_CHAT, intent.getStringExtra(Notifications.EXTRA_CHAT))
        assertFalse(intent.hasExtra("text"))
        val delivery = WidgetDelivery("confirmed-id")
        assertNull(delivery.openOnce("stale-id"))
        assertSame(delivery, delivery.openOnce("confirmed-id"))
        assertNull(delivery.openOnce("confirmed-id"))
    }

    @Test fun customMessageOpensOnlyTheOwnerAndPassesTheVersionKey() {
        val task = Task("b".repeat(64), "Book appointment", today)
        val intent = TaskWidget.messageIntent(context, owner, task)
        assertEquals(TaskWidget.MESSAGE, intent.action)
        assertEquals(app.dotshermes.MainActivity::class.java.name, intent.component!!.className)
        assertEquals(owner.id, intent.getStringExtra(Notifications.EXTRA_AGENT))
        assertEquals(MAIN_CHAT, intent.getStringExtra(Notifications.EXTRA_CHAT))
        assertEquals(task.key, intent.getStringExtra(TaskWidget.REMINDER_KEY))
        assertFalse(intent.hasExtra("text"))
        assertFalse(intent.hasExtra("complete"))
        assertFalse(intent.hasExtra(TaskWidget.DELIVERY_ID))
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
            builder.buildItems(listOf(Task("1".repeat(64), "Check list", today)), 0, false))
    }

    @Test fun launcherListRendersAndScrolls() {
        AppContainer.init(context)
        val sample = listOf("Return library books", "Pick up coffee", "Water the plants",
            "Review the floor plan", "Book a site visit", "Call the electrician", "Order samples")
        val rows = (1..12).map { row(it, sample.getOrNull(it-1) ?: "Task $it", if(it < 4) today else today.plusDays(1)) }
        val host = AppWidgetHostView(context)
        fun remote(checkedIndex: Int = -1) = RemoteViews(context.packageName, R.layout.scrollable_widget).apply {
            setInt(R.id.widget_button, "setColorFilter", 0xFFFFADCF.toInt())
            setEmptyView(R.id.list_view, R.id.empty_view)
            setPendingIntentTemplate(R.id.list_view, TaskWidget.template(context))
            setOnClickPendingIntent(R.id.widget_button, PendingIntent.getActivity(context, 0,
                TaskWidget.addIntent(context, owner), PendingIntent.FLAG_IMMUTABLE))
            androidx.core.widget.RemoteViewsCompat.setRemoteAdapter(context, this, 1, R.id.list_view,
                builder.buildItems(tasks(JSONArray(rows)).mapIndexed { i, task ->
                    if (i == checkedIndex) task.copy(checkedAt = 1) else task
                }, 0, false))
        }
        val view = remote().apply(context, host)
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
        assertTrue("The title must open the same confirmation as the circle",
            list.getChildAt(1).findViewById<TextView>(R.id.widget_text).performClick())
        val tap = shadowOf(context).nextStartedActivity
        assertEquals(TaskConfirmationActivity::class.java.name, tap.component!!.className)
        assertEquals(rows.first().getString("key"), tap.getStringExtra("complete"))
        assertTrue(list.getChildAt(1).findViewById<ImageView>(R.id.widget_complete_box).performClick())
        val complete = shadowOf(context).nextStartedActivity
        assertEquals(rows.first().getString("key"), complete.getStringExtra("complete"))
        assertTrue(view.findViewById<ImageButton>(R.id.widget_button).performClick())
        assertEquals(TaskWidget.ADD, shadowOf(context).nextStartedActivity.action)
        assertTrue(list.getChildAt(8).bottom <= list.height)
        assertEquals(sample.last(), list.getChildAt(8).findViewById<TextView>(R.id.widget_text).text)
        fun save(name: String) {
            val bitmap = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
            host.draw(Canvas(bitmap))
            java.io.File("build/zen-previews").apply { mkdirs() }.resolve(name).outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        save("widget.png")
        list.scrollListBy(71)
        val first = list.firstVisiblePosition
        val offset = list.getChildAt(0).top
        assertTrue(first > 0)
        remote(4).reapply(context, view)
        host.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
        host.layout(0, 0, 320, 300)
        assertEquals(first, list.firstVisiblePosition)
        assertEquals(offset, list.getChildAt(0).top)
        val marked = list.getChildAt(6 - first)
        assertTrue(marked.findViewById<TextView>(R.id.widget_text).paint.isStrikeThruText)
        val hide = marked.findViewById<TextView>(R.id.widget_hide)
        assertTrue(hide.performClick())
        val hidden = shadowOf(context).nextStartedActivity
        assertEquals(rows[4].getString("key"), hidden.getStringExtra("hide"))
        assertFalse(hidden.hasExtra("complete"))
        save("widget-checked.png")
    }
}
