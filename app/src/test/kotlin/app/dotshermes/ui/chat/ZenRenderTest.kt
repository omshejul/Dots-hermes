package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.DotPalettes
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.data.AgentLink
import app.dotshermes.data.gateway.GatewayProtocol
import app.dotshermes.push.ReminderActivity
import app.dotshermes.push.dueReminder
import org.json.JSONObject
import org.robolectric.Shadows.shadowOf
import app.dotshermes.places.LocatorControls
import app.dotshermes.push.ChatSound
import app.dotshermes.push.DueReminder
import app.dotshermes.push.ReminderScreen
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.R
import app.dotshermes.ui.agent.AgentSettings
import app.dotshermes.ui.dot.DotSpecies
import app.dotshermes.ui.dot.DotAccessory
import app.dotshermes.data.model.*
import app.dotshermes.ui.*
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.ui.update.UpdateDialog
import app.dotshermes.ui.update.shouldPrompt
import app.dotshermes.update.Release
import app.dotshermes.update.UpdateState
import app.dotshermes.voice.*
import java.io.File
import java.time.Instant
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], application=Application::class, qualifiers="w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ZenRenderTest {
    @get:Rule val rule = createComposeRule()

    @Test @Config(qualifiers="w360dp-h800dp-mdpi")
    fun multiSelectInDarkChat() = multiSelect(dark = true)

    @Test @Config(qualifiers="w320dp-h700dp-mdpi")
    fun multiSelectInCompactLightChat() = multiSelect(dark = false)

    private fun multiSelect(dark: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val agent = "selection-test"
        AppContainer.agents.store.upsert(AgentLink(agent, BuildConfig.DEFAULT_GATEWAY_URL, "test"))
        AppContainer.agents.select(agent)
        val now = Instant.parse("2026-12-20T08:30:00Z")
        fun note(i: Long, text: String, from: Sender = Sender.Agent) =
            ChatMessage("m$i", from, MessageContent.Text(text), now.plusSeconds(i * 120), seq = i)
        val messages = listOf(
            note(1, "The garden opens at nine. The pond is a short walk from the gate."),
            note(2, "What should I bring?", Sender.User),
            note(3, "A sketchbook and a soft pencil."),
            note(4, "I’ll take my watercolours too.", Sender.User),
            note(5, "Pack the brushes").copy(reminderKind = ReminderKind.Reminder),
            note(6, "The benches by the fountain are in the shade."),
            note(7, "Perfect", Sender.User)
        )
        val rows = buildChatRows(messages, AgentActivity.Idle)
        val look = DotAppearance(palette = requireNotNull(DotPalettes.custom("#AA00E8")))
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            DotsTheme(look.palette, dark) {
                ChatScreen(ChatUiState(rows = rows), ConnectionState.Connected("test", 31), look,
                    { error("Selecting cannot send") }, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}))
            }
        }
        rule.onNodeWithText("Pack the brushes").performTouchInput { longClick() }
        rule.onNodeWithContentDescription("Select messages").performClick()
        rule.mainClock.advanceTimeBy(600)
        val card = rule.onNodeWithContentDescription("Pack the brushes").assertIsOn()
        val mine = rule.onNodeWithContentDescription("Perfect").assertIsOff()
        mine.performTouchInput { click() }
        mine.assertIsOn()
        rule.onNodeWithText("2").assertIsDisplayed()
        rule.onNodeWithContentDescription("Delete selected").assertIsDisplayed()
        rule.onNodeWithContentDescription("Jump to latest").assertDoesNotExist()
        rule.mainClock.advanceTimeBy(500)
        captureView(view, "multi-select-" + if (dark) "dark" else "light")
        card.performTouchInput { click() }
        card.assertIsOff()
        rule.onNodeWithContentDescription("Cancel selection").performClick()
        rule.onNodeWithText("Pack the brushes").assertIsDisplayed()
        Assert.assertNull(shadowOf(app).nextStartedActivity)
        AppContainer.agents.remove(agent)
    }

    @Test fun reminderCardReopensTheOriginalCheckinOnlyOnTap() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val agent = "garden-test"
        AppContainer.agents.store.upsert(AgentLink(agent, BuildConfig.DEFAULT_GATEWAY_URL, "test"))
        AppContainer.agents.select(agent)
        val checkin = """{"question":"Finished watering?","options":["Yes","Later"]}"""
        val body = "Reminder: Water the basil\nFinished watering?"
        val event = JSONObject().put("type", "message").put("id", "garden-1").put("role", "agent")
            .put("ts", 123456789L).put("text", body).put("reminder", true).put("checkin", checkin)
        val message = requireNotNull(GatewayProtocol.toMessage(event))
        val rows = buildChatRows(listOf(message), AgentActivity.Idle)
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                ChatScreen(ChatUiState(rows = rows, messageCount = 1), ConnectionState.Connected("test", 31),
                    DotAppearance(), { error("Opening a reminder cannot send") },
                    {_,_->}, {_,_->}, {_,_->}, {}, VoiceControls(mutableStateOf(null),Playback(),{true},{},{},{},{_,_->}))
            }
        }
        rule.waitForIdle()
        Assert.assertNull(shadowOf(app).nextStartedActivity)
        val card = rule.onNodeWithText("Water the basil", substring = true)
        card.performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Copy").assertIsDisplayed()
        Assert.assertNull(shadowOf(app).nextStartedActivity)
        rule.onNodeWithText("Copy").performClick()
        rule.mainClock.advanceTimeBy(600)
        card.performTouchInput { click() }
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
        val intent = checkNotNull(shadowOf(app).nextStartedActivity) { "A tap should open the reminder screen" }
        Assert.assertEquals(ReminderActivity::class.java.name, intent.component?.className)
        Assert.assertEquals(DueReminder("garden-1", body, agent, at = 123456789L, checkin = checkin), intent.dueReminder())
        Assert.assertNull(shadowOf(app).nextStartedActivity)
        rule.onNodeWithText("Copy").assertDoesNotExist()
    }

    @Test fun reminderCardsInLightChat() = reminderCards(false)

    @Test @Config(qualifiers="w320dp-h650dp-mdpi")
    fun reminderCardsInCompactDarkChat() = reminderCards(true)

    private fun reminderCards(compact: Boolean) {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val now = Instant.parse("2026-11-03T03:40:45Z")
        fun note(id: String, body: String, kind: ReminderKind? = null) =
            ChatMessage(id, Sender.Agent, MessageContent.Text(body), now, reminderKind = kind)
        val messages = listOf(
            note("a", "The seedlings are ready."),
            note("b", "Reminder: Water the basil", ReminderKind.Reminder),
            note("c", "Bring the trays inside before the evening rain.", ReminderKind.Alarm),
            note("d", "Reminder: rain tomorrow"),
        )
        val rows = buildChatRows(messages, AgentActivity.Idle)
        val bubbles = rows.filterIsInstance<ChatRow.Bubble>()
        Assert.assertTrue(bubbles.none { it.groupedWithNext || it.groupedWithPrev })
        Assert.assertFalse(bubbles.any { it.message.reminderKind != null && it.showTime })
        val appearance = DotAppearance(palette = DotPalettes.Grape)
        lateinit var time: String
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, if (compact) 1.35f else 1f)) {
                time = formatTime(now)
                DotsTheme(appearance.palette, compact) {
                    ChatScreen(ChatUiState(rows = rows, messageCount = messages.size), ConnectionState.Connected("test", 31),
                        appearance, { error("Viewing cards cannot send") },
                        {_,_->}, {_,_->}, {_,_->}, {}, VoiceControls(mutableStateOf(null),Playback(),{true},{},{},{},{_,_->}))
                }
            }
        }
        rule.waitForIdle()
        rule.onAllNodesWithContentDescription(time, useUnmergedTree = true).assertCountEquals(2)
        rule.onNodeWithText("Reminder").assertIsDisplayed()
        rule.onNodeWithText("Alarm").assertIsDisplayed()
        rule.onNodeWithText("Reminder: Water the basil").assertDoesNotExist()
        rule.onNodeWithText("Reminder: rain tomorrow").assertIsDisplayed()
        captureView(view, "reminder-cards-$compact")
        rule.onNodeWithText("Water the basil").performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Copy").assertIsDisplayed()
        rule.onNodeWithText("Reply").assertIsDisplayed()
    }

    @Test fun actionInLightChat() = actionInChat(false)

    @Test
    @Config(qualifiers="w320dp-h650dp-mdpi")
    fun actionInCompactDarkChat() = actionInChat(true)

    private fun actionInChat(compact: Boolean) {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val now = Instant.parse("2026-11-03T03:40:45Z")
        val record = MessageContent.Action("Reminder set", "Bring the drawings to the studio")
        val messages = listOf(
            ChatMessage("a", Sender.User, MessageContent.Text("Remind me about the drawings"), now, seq = 1),
            ChatMessage("b", Sender.Agent, record, now, seq = 2),
            ChatMessage("c", Sender.Agent, MessageContent.Text("I’ll remind you at 5"), now, seq = 3),
        )
        val rows = buildChatRows(messages, AgentActivity.Idle)
        Assert.assertEquals(1, rows.filterIsInstance<ChatRow.Action>().size)
        Assert.assertNull(rows.withUnread(setOf(2L)).divider)
        Assert.assertEquals(1, rows.withUnread(setOf(2L, 3L)).divider?.count)
        val user = rows.filterIsInstance<ChatRow.Bubble>().last()
        Assert.assertTrue(user.showReceipt && user.showTime && !user.groupedWithNext)
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, if (compact) 1.35f else 1f)) {
                DotsTheme(DotAppearance().palette, compact) {
                    ChatScreen(ChatUiState(rows = rows, messageCount = messages.size), ConnectionState.Connected("test",31),
                        DotAppearance(), { error("A history record cannot send a message") },
                        {_,_->}, {_,_->}, {_,_->}, {}, VoiceControls(mutableStateOf(null),Playback(),{true},{},{},{},{_,_->}))
                }
            }
        }
        rule.onNodeWithText(record.detail).assertDoesNotExist()
        rule.onNodeWithText(record.label).assertIsDisplayed()
        captureView(view, "history-$compact")
        rule.onNodeWithText(record.label).performClick()
        rule.onNodeWithText(record.detail).assertIsDisplayed()
        val clock = java.time.format.DateTimeFormatter.ofLocalizedDateTime(
            java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.MEDIUM)
        rule.onNodeWithText(clock.format(now.atZone(java.time.ZoneId.systemDefault()))).assertIsDisplayed()
        rule.onNodeWithContentDescription("Close").performClick()
        rule.onNodeWithText(record.detail).assertDoesNotExist()
        rule.onNodeWithText(record.label).assertIsDisplayed()
    }

    @Test fun widgetPrefillsAtEndWithoutSendingOrOverwriting() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val agents = AppContainer.agents
        val agent = "widget-test"
        agents.store.upsert(AgentLink(agent, "wss://localhost", "test"))
        agents.select(agent)
        val request = app.dotshermes.push.Notifications.requestedChat
        request.value = app.dotshermes.push.Notifications.OpenChat(agent, MAIN_CHAT, addReminder = true)
        var sent = ""
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                ChatScreen(ChatUiState(), ConnectionState.Connected("test", 31), DotAppearance(), { sent = it },
                    {_,_->}, {_,_->}, {_,_->}, {}, VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}),
                    canRead = true)
            }
        }
        val input = rule.onNode(hasSetTextAction())
        input.assertIsFocused().assertTextEquals("Add reminder ")
        input.performTextInput("call tomorrow")
        rule.runOnIdle {
            Assert.assertNull(request.value)
            request.value = app.dotshermes.push.Notifications.OpenChat(agent, MAIN_CHAT, addReminder = true)
        }
        input.assertTextEquals("Add reminder call tomorrow")
        Assert.assertEquals("", sent)
        rule.onNodeWithContentDescription("Send").performClick()
        Assert.assertEquals("Add reminder call tomorrow", sent)
        agents.remove(agent)
    }

    @Test fun alarmDraftRequiresSend() {
        lateinit var view: android.view.View
        var closed = false
        val ring = app.dotshermes.push.Ring("ring", "demo", "Site visit", "", 0L,
            checkin="""{"question":"Did you leave for the site visit?","options":["On my way","Leaving in 10 min","Plans changed"]}""")
        val restored = app.dotshermes.push.Ring.decode(ring.encode())
        rule.setContent {
            view = LocalView.current
            app.dotshermes.push.AlarmReply(restored) { closed = true }
        }
        rule.onNodeWithText("Did you leave for the site visit?").assertIsDisplayed()
        rule.onNodeWithContentDescription("Send").assertIsNotEnabled()
        captureView(view,"alarm-reply")
        rule.onNodeWithText("On my way").performClick()
        val field = rule.onNode(hasSetTextAction())
        field.assertTextContains("On my way")
        field.performTextInput(" now")
        field.assertTextContains("On my way now")
        rule.onNodeWithContentDescription("Send").assertIsEnabled()
        Assert.assertFalse(closed)
        rule.onNodeWithText("Skip").performClick()
        Assert.assertTrue(closed)
    }

    @Test fun moonlightAndDawn() {
        var hour by mutableStateOf(7)
        lateinit var view: android.view.View
        var action = ""
        rule.setContent {
            view = LocalView.current
            val at = java.time.ZonedDateTime.now().withHour(hour).withMinute(30).toInstant().toEpochMilli()
            app.dotshermes.push.AlarmFace(app.dotshermes.push.Ring("ring", "demo", "Leave for the site visit",
                "Bring the floor plans and laser measure. Meet Riya at Gate 2 by 8.",at)) { action = it }
        }
        rule.onNodeWithText("Leave for the site visit").assertIsDisplayed()
        captureView(view,"dawn")
        rule.runOnIdle { hour=22 }
        rule.waitForIdle()
        captureView(view,"moonlight")
        val bell=rule.onNodeWithContentDescription("Alarm controls")
        bell.performTouchInput { swipe(center, center.copy(x=center.x-158f),300) }
        rule.waitForIdle()
        Assert.assertEquals("snooze",action)
        rule.mainClock.advanceTimeBy(1000)
        bell.performTouchInput { swipe(center, center.copy(x=center.x+158f),300) }
        rule.waitForIdle()
        Assert.assertEquals("stop",action)
    }

    @Test fun fullScreenReminders() {
        val look = DotAppearance()
        var item by mutableStateOf(DueReminder("first", "Call Mum before you leave for work.", "demo"))
        lateinit var view: android.view.View
        var selected = ""
        rule.setContent {
            view = LocalView.current
            DotsTheme(look.palette, dark = item.place.isEmpty()) {
                ReminderScreen(item, look) { selected = it }
            }
        }
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Reply").assertIsDisplayed()
        rule.onNodeWithText("Remind me in…").assertIsDisplayed()
        rule.onNodeWithText("Mark as done").assertDoesNotExist()
        captureView(view, "due-time")
        rule.runOnIdle {
            item = item.copy(body = "Reminder: Call the university\nThe office closes in 40 minutes.\nCan you call now?",
                checkin = """{"question":"Can you call now?","options":["I’ll do it","Already called"]}""")
        }
        rule.onNodeWithText("Already called").assertIsDisplayed()
        captureView(view, "due-chat")
        rule.runOnIdle { item = item.copy(group = true) }
        rule.onNode(hasSetTextAction()).assertDoesNotExist()
        rule.onNodeWithText("In 2 hours").performClick()
        Assert.assertEquals("later", selected)
        rule.onNodeWithText("Mark all done").performClick()
        Assert.assertEquals("done", selected)
        rule.onNodeWithText("Tomorrow").performClick()
        Assert.assertEquals("tomorrow", selected)
        rule.onNodeWithText("Open chat").performClick()
        Assert.assertEquals("chat", selected)
        rule.runOnIdle { item = DueReminder("second", "Pick up the drawings on your way out.", "demo", place = "Leaving Work") }
        rule.mainClock.advanceTimeBy(650)
        rule.onNodeWithText("Tomorrow").assertDoesNotExist()
        rule.onNodeWithText("Leaving Work", substring = true).assertIsDisplayed()
        captureView(view, "due-place")
        rule.onNodeWithText("Reply").performClick()
        rule.onNode(hasSetTextAction()).assertIsFocused()
        rule.onNodeWithContentDescription("Close").performClick()
        Assert.assertEquals("close", selected)
    }

    @Test @Config(qualifiers="w320dp-h568dp-mdpi")
    fun longReminderCanScrollWithoutHidingActions() {
        val look = DotAppearance()
        val item = DueReminder("long", "Pick up the drawings. ".repeat(35), "demo", true)
        rule.setContent { DotsTheme(look.palette) { ReminderScreen(item, look) {} } }
        rule.onNodeWithText("Mark all done").assertIsDisplayed()
        rule.onNodeWithText("Open chat").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Tomorrow").assertIsDisplayed()
        rule.onNodeWithText(item.body).assertIsDisplayed()
    }

    @Test fun reminderIntentsAreDistinctAndPrivate() {
        val app = RuntimeEnvironment.getApplication()
        val a = DueReminder("a", "First", "demo")
        val b = DueReminder("b", "Second", "demo")
        Assert.assertNotEquals(a.open(app), b.open(app))
        val intent = org.robolectric.Shadows.shadowOf(a.open(app)).savedIntent
        Assert.assertEquals("First", intent.getStringExtra("body"))
        Assert.assertFalse(app.packageManager.getActivityInfo(intent.component!!, 0).exported)
    }

    @Test fun light() = render(false)
    @Test @Config(qualifiers="w320dp-h640dp-mdpi") fun compact() = render(true)

    @Test @Config(qualifiers="w320dp-h568dp-mdpi")
    fun locatingDoesNotMoveAPinWithoutConfirmation() {
        var located by mutableStateOf(false)
        var moved = false
        rule.setContent {
            Box(Modifier.fillMaxSize()) {
                LocatorControls(true, false, located, false, { located = true }, { located = false }, { moved = true })
            }
        }
        rule.onNodeWithText("Use my location").assertDoesNotExist()
        rule.onNodeWithContentDescription("My location").performClick()
        rule.onNodeWithText("Use my location").assertIsDisplayed()
        rule.onNodeWithContentDescription("Back to pin").performClick()
        rule.onNodeWithText("Use my location").assertDoesNotExist()
        Assert.assertFalse(moved)
        rule.onNodeWithContentDescription("My location").performClick()
        rule.onNodeWithText("Use my location").performClick()
        Assert.assertTrue(moved)
    }

    @Test fun liveSearchCancelsOldResultsAndRequiresConfirmation() {
        val old = app.dotshermes.places.Point(19.0, 73.0)
        val target = app.dotshermes.places.Point(28.46716, 77.08181)
        var saved: app.dotshermes.places.Point? = null
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                app.dotshermes.places.MapPicker("work", old, {}, suggestions = { term, _ ->
                    if (term == "Gal") kotlinx.coroutines.delay(1800)
                    listOf(app.dotshermes.places.PlaceMatch(term, "Gurugram", point = target))
                }) { _, point -> saved = point }
            }
        }
        val input = rule.onNode(hasSetTextAction())
        input.performTextInput("Gal")
        rule.mainClock.advanceTimeBy(450)
        rule.onNodeWithText("Use this pin").assertIsNotEnabled()
        input.performTextReplacement("Galleria Market")
        rule.mainClock.advanceTimeBy(2500)
        rule.onNodeWithText("Gal").assertDoesNotExist()
        rule.onNodeWithText("Gurugram").performClick()
        rule.waitForIdle()
        Assert.assertNull(saved)
        rule.onNodeWithText("Use this pin").performClick()
        Assert.assertEquals(target, saved)
    }

    @Test fun unknownWorkOpensSearchableMap() {
        val request = app.dotshermes.places.PlaceRequest(
            app.dotshermes.places.PlaceCommand("work", true, "You’ve left work."), "add", "") {}
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = true) { app.dotshermes.places.PlacePrompt(request) }
        }
        rule.onNodeWithText("Where do you work?").assertIsDisplayed()
        rule.onNodeWithText("Choose on map").performClick()
        rule.onNodeWithText("Address or landmark").assertIsDisplayed()
        rule.onNodeWithText("Search").assertIsDisplayed()
        rule.onNodeWithText("Save place").assertIsNotEnabled()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Where do you work?").assertIsDisplayed()
    }

    @Test fun screenFollowsDictationState() {
        var active by mutableStateOf(false)
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            KeepAwakeDuringDictation(active)
        }
        rule.runOnIdle { Assert.assertFalse(view.keepScreenOn); active = true }
        rule.runOnIdle { Assert.assertTrue(view.keepScreenOn); active = false }
        rule.runOnIdle { Assert.assertFalse(view.keepScreenOn) }
    }

    @Test fun profileShowsTimeAndPlaceReminders() {
        val context = RuntimeEnvironment.getApplication()
        val place = app.dotshermes.places.Rule("demo", app.dotshermes.places.PlaceCommand("work", true, "Pick up keys", after = "19:00"), app.dotshermes.places.Point(1.0, 2.0))
        val prefs = context.getSharedPreferences("local_places", 0)
        prefs.edit().putString("rule:demo", place.encode()).commit()
        val list = listOf("Call Mum", "Check tickets").map { app.dotshermes.data.gateway.ScheduledReminder(it, 1900000000000, true) }
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                app.dotshermes.ui.agent.ProfileReminders("demo", list, false)
            }
        }
        rule.onNodeWithText("Call Mum").assertIsDisplayed()
        rule.onNodeWithText("Around ", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Pick up keys").assertIsDisplayed()
        rule.onNodeWithText("Leaving Work · Once · After 19:00").assertIsDisplayed()
        rule.onNodeWithText("Offline · Last synced schedule").assertIsDisplayed()
        rule.onNodeWithText("Pick up keys").performClick()
        rule.onNodeWithText("View or move pin · 100 m").performClick()
        rule.onNodeWithText("Use this pin").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("View all (3)").performClick()
        rule.onNodeWithText("Check tickets").assertIsDisplayed()
        rule.runOnIdle { prefs.edit().remove("rule:demo").commit() }
        rule.onNodeWithText("Pick up keys").assertDoesNotExist()
    }

    @Test fun longTitlesDoNotCreateAnEmptyExpansion() {
        val list = listOf("Call Mum", "Read ".repeat(16)).map {
            app.dotshermes.data.gateway.ScheduledReminder(it, 1900000000000, true, it)
        }
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                app.dotshermes.ui.agent.ProfileReminders("demo", list, true)
            }
        }
        rule.onNodeWithText("View all (2)").assertDoesNotExist()
        rule.onNodeWithText("Call Mum").performClick()
        rule.onNodeWithText("Edit reminder").assertIsDisplayed()
        rule.onNodeWithText("The time is flexible.", substring = true).assertExists()
        rule.onNodeWithText("Save").assertIsNotEnabled()
    }

    @Test fun reactionsStayAtBottomRightClearOfReceiptsAndTheNextBubble() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val read = app.getString(R.string.receipt_read)
        val start = Instant.parse("2026-12-20T10:14:00Z")
        val messages = listOf(
            ChatMessage("a", Sender.Agent, MessageContent.Text("See you at the gate"), start,
                reactions = mapOf(Sender.User to "👍")),
            ChatMessage("b", Sender.Agent, MessageContent.Text("Bring the tickets"), start.plusSeconds(5)),
            ChatMessage("c", Sender.User, MessageContent.Text("OK"), start.plusSeconds(60),
                reactions = mapOf(Sender.User to "❤️", Sender.Agent to "🎉")),
        )
        lateinit var view: android.view.View
        var large by mutableStateOf(false)
        rule.setContent {
            view = LocalView.current
            val look = DotAppearance()
            val state = ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle))
            CompositionLocalProvider(LocalDensity provides Density(1f, if (large) 1.5f else 1f)) {
                DotsTheme(look.palette, dark = large) {
                    ChatScreen(state, ConnectionState.Connected("test", 31), look, {}, {_,_->}, {_,_->}, {_,_->}, {},
                        VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}))
                }
            }
        }
        fun bounds(text: String) = rule.onNodeWithText(text).assertIsDisplayed().getUnclippedBoundsInRoot()
        fun checkCorner(text: String, lastEmoji: String) {
            val bubble = bounds(text)
            val emoji = bounds(lastEmoji)
            Assert.assertTrue(emoji.right in (bubble.right - 10.dp)..bubble.right)
            Assert.assertTrue(emoji.top < bubble.bottom && emoji.bottom > bubble.bottom)
        }
        for (scaled in listOf(false, true)) {
            rule.runOnIdle { large = scaled }
            rule.mainClock.advanceTimeBy(1000)
            checkCorner("See you at the gate", "👍")
            checkCorner("OK", "🎉")
            Assert.assertTrue(bounds("👍").bottom < bounds("Bring the tickets").top)
            val receipt = rule.onNodeWithText(read, substring = true, useUnmergedTree = true).getUnclippedBoundsInRoot()
            Assert.assertTrue(bounds("❤️").top > receipt.bottom)
            captureView(view, "reactions-$scaled")
        }
    }

    @Test fun localDayChipsAndLongChatHeader() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val today = java.time.LocalDate.now()
        val zone = java.time.ZoneId.systemDefault()
        fun note(id: String, day: java.time.LocalDate, minute: Int = 0) =
            ChatMessage(id, if (minute % 2 == 0) Sender.Agent else Sender.User, MessageContent.Text(id),
                day.atTime(12, minute).atZone(zone).toInstant())
        val sample = listOf(note("Found the old sketch", today.minusYears(1)),
            note("Have you packed yet?", today.minusDays(1)), note("Just finished!", today.minusDays(1), 1),
            note("See you at the gate", today), note("On my way", today, 1))
        var messages by mutableStateOf(sample)
        var dark by mutableStateOf(false)
        var activity by mutableStateOf<AgentActivity>(AgentActivity.Idle)
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            val look = DotAppearance()
            val rows = buildChatRows(messages, activity)
            DotsTheme(look.palette, dark = dark) {
                ChatScreen(ChatUiState(rows = rows, activity = activity), ConnectionState.Connected("test", 31),
                    look, {}, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}))
            }
        }
        for (night in listOf(false, true)) {
            rule.runOnIdle { dark = night }
            rule.onNodeWithText("Today").assertIsDisplayed()
            val yesterday = rule.onNodeWithText("Yesterday").assertIsDisplayed().getUnclippedBoundsInRoot()
            Assert.assertTrue(yesterday.bottom <= rule.onNodeWithText("Have you packed yet?").getUnclippedBoundsInRoot().top)
            rule.onNodeWithText(today.minusYears(1).year.toString(), substring = true).assertIsDisplayed()
            captureView(view, "chat-days-$night")
        }
        rule.runOnIdle {
            dark = false
            messages = (0..35).map { note("Note $it", today.minusDays(1), it) }
        }
        rule.waitForIdle()
        val locale = app.resources.configuration.locales[0]
        val day = today.minusDays(1)
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale,
            if (day.year == today.year) "EEEdMMM" else "yMMMd")
        val date = day.format(java.time.format.DateTimeFormatter.ofPattern(pattern, locale))
        rule.onNodeWithText("Note 35").assertIsDisplayed()
        rule.onNodeWithText(date, ignoreCase = true).assertIsDisplayed()
        captureView(view, "chat-day-long")
        rule.runOnIdle { activity = AgentActivity.Typing }
        rule.onNodeWithText(app.getString(R.string.status_typing)).assertIsDisplayed()
        rule.onNodeWithText(date, ignoreCase = true).assertDoesNotExist()
        rule.runOnIdle { activity = AgentActivity.Idle }
        rule.onNodeWithText(date, ignoreCase = true).assertIsDisplayed()
        rule.onNodeWithText("Note 0").assertDoesNotExist()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(messages.size)
        rule.onNodeWithText("Note 0").assertIsDisplayed()
        rule.onNodeWithText("Yesterday").assertIsDisplayed()
        rule.onNodeWithText(date, ignoreCase = true).assertDoesNotExist()
    }

    @Test fun sharedMinuteAndSwipeToSeeEachTime() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val clock = android.text.format.DateFormat.getTimeFormat(app)
        val start = Instant.parse("2026-12-20T10:14:00Z")
        val time = clock.format(java.util.Date.from(start))
        val next = clock.format(java.util.Date.from(start.plusSeconds(60)))
        var dark by mutableStateOf(true)
        var delivery by mutableStateOf(Delivery.Sending)
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            val messages = listOf(
                ChatMessage("a", Sender.User, MessageContent.Text("Almost there"), start),
                ChatMessage("b", Sender.Agent, MessageContent.Text("See you at the gate"), start.plusSeconds(10)),
                ChatMessage("c", Sender.Agent, MessageContent.Text("I’ll bring the tickets"), start.plusSeconds(40)),
                ChatMessage("d", Sender.User, MessageContent.Text("Perfect!"), start.plusSeconds(60), delivery),
            )
            val state = ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle))
            val look = DotAppearance()
            DotsTheme(look.palette, dark = dark) {
                ChatScreen(state, ConnectionState.Connected("test", 31), look, {}, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}))
            }
        }
        for (mode in listOf(true, false)) {
            rule.runOnIdle { dark = mode }
            for ((state, label) in listOf(Delivery.Sending to R.string.receipt_sending,
                Delivery.Sent to R.string.receipt_sent, Delivery.Read to R.string.receipt_read)) {
                rule.runOnIdle { delivery = state }
                rule.onNodeWithText("$next · ${app.getString(label)}").assertIsDisplayed()
                rule.onNodeWithText(next).assertDoesNotExist()
                rule.onNodeWithText(app.getString(R.string.receipt_read)).assertDoesNotExist()
            }
            rule.onNodeWithText(time).assertIsDisplayed()
            val outgoing = rule.onNodeWithText("Perfect!")
            val read = app.getString(R.string.receipt_read)
            val before = outgoing.getUnclippedBoundsInRoot()
            fun checkFooter(text: String, label: String) {
                val pill = rule.onNodeWithText(text).getUnclippedBoundsInRoot()
                val body = rule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()
                val footer = rule.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot()
                Assert.assertEquals(pill.right - 14.dp, footer.right)
                Assert.assertTrue(footer.top >= body.bottom && footer.bottom < pill.bottom && footer.left > pill.left)
            }
            checkFooter("Perfect!", "$next · $read")
            checkFooter("I’ll bring the tickets", time)
            captureView(view, "times-$mode")

            val root = rule.onRoot()
            val touch = rule.onNodeWithText("See you at the gate").fetchSemanticsNode().boundsInRoot.center
            fun pull(dx: Float) = root.performTouchInput { moveBy(Offset(dx, 0f)) }
            fun shift() = (before.left - outgoing.getUnclippedBoundsInRoot().left).value
            fun checkClosed() {
                Assert.assertEquals(before, outgoing.getUnclippedBoundsInRoot())
                rule.onNodeWithText(time).assertIsDisplayed()
                rule.onNodeWithText("$next · $read").assertIsDisplayed()
                rule.onNodeWithText(next).assertDoesNotExist()
                rule.onNodeWithContentDescription("Cancel reply").assertDoesNotExist()
            }

            root.performTouchInput { down(touch) }
            pull(-34f)
            val partial = shift()
            Assert.assertTrue("expected a partial drag, got $partial", partial in 1f..34f)
            pull(-20f)
            Assert.assertEquals(partial + 20f, shift(), 1f)
            val timestampX = rule.onNodeWithText(next).getUnclippedBoundsInRoot().left
            captureView(view, "partial-$mode")
            pull(9f)
            Assert.assertEquals(partial + 11f, shift(), 1f)
            Assert.assertEquals(timestampX + 9.dp, rule.onNodeWithText(next).getUnclippedBoundsInRoot().left)
            pull(-90f)
            rule.mainClock.advanceTimeBy(1500)
            val full = shift()
            Assert.assertTrue(full > partial + 20f)
            rule.onAllNodesWithText(time).assertCountEquals(3)
            rule.onNodeWithText(next).assertIsDisplayed()
            rule.onNodeWithText(read).assertIsDisplayed()
            captureView(view, "peek-$mode")
            // Reverse a long drag without paying back any extra distance or accidentally replying.
            pull(12f)
            Assert.assertEquals(full - 12f, shift(), 1f)
            pull(180f)
            checkClosed()
            root.performTouchInput { up() }
            checkClosed()

            for (cancelled in listOf(false, true)) {
                root.performTouchInput { down(touch) }
                pull(-60f)
                Assert.assertTrue(shift() > 0f)
                root.performTouchInput { if (cancelled) cancel() else up() }
                rule.mainClock.advanceTimeBy(400)
                checkClosed()
            }
        }
    }

    @Test fun timestampsStayWithTheVoiceNoteFileAndCard() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val start = Instant.parse("2026-12-20T10:14:00Z")
        val messages = listOf(
            ChatMessage("file", Sender.Agent, MessageContent.File("Tickets.pdf", "application/pdf", 1024), start),
            ChatMessage("task", Sender.Agent, MessageContent.Task("Plan a trip", listOf(TaskStep("Tickets", StepState.Done))),
                start.plusSeconds(60)),
            ChatMessage("voice", Sender.User, MessageContent.Voice(5000, emptyList()), start.plusSeconds(120)),
        )
        val state = ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle))
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            DotsTheme(DotAppearance().palette, dark = false) {
                ChatScreen(state, ConnectionState.Connected("test", 31), DotAppearance(), {}, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}),
                    attachments = AttachmentControls({ null }, { _, _ -> }))
            }
        }
        val clock = android.text.format.DateFormat.getTimeFormat(app)
        val times = messages.map { clock.format(java.util.Date.from(it.sentAt)) }
        val file = rule.onNodeWithText("Tickets.pdf").getUnclippedBoundsInRoot()
        val stamp = rule.onNodeWithText(times[0], useUnmergedTree = true).getUnclippedBoundsInRoot()
        Assert.assertEquals(file.right - 14.dp, stamp.right)
        Assert.assertTrue(stamp.left > file.left && stamp.bottom < file.bottom)
        rule.onNodeWithText(times[1]).assertIsDisplayed()
        rule.onNodeWithText("${times[2]} · ${app.getString(R.string.receipt_read)}").assertIsDisplayed()
        captureView(view, "times-media")
    }

    @Test fun verticalScrollFromBubbleDoesNotRevealOrReply() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val at = Instant.parse("2026-12-20T10:14:00Z")
        val messages = (1..40).map { ChatMessage("id$it", Sender.Agent, MessageContent.Text("Note $it"), at) }
        val state = ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle))
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                ChatScreen(state, ConnectionState.Connected("test", 31), DotAppearance(), {}, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}))
            }
        }
        val bubble = rule.onNodeWithText("Note 34")
        val start = bubble.fetchSemanticsNode().boundsInRoot.center
        rule.onRoot().performTouchInput {
            down(start)
            moveBy(Offset(-20f, 48f))
            moveBy(Offset(-36f, 92f))
        }
        val moved = bubble.fetchSemanticsNode().boundsInRoot.center
        Assert.assertTrue(moved.y > start.y + 60f)
        Assert.assertEquals(start.x, moved.x, 1f)
        val time = android.text.format.DateFormat.getTimeFormat(RuntimeEnvironment.getApplication())
            .format(java.util.Date.from(at))
        Assert.assertTrue(rule.onAllNodesWithText(time).fetchSemanticsNodes().size <= 1)
        rule.onRoot().performTouchInput { up() }
        rule.onNodeWithContentDescription("Cancel reply").assertDoesNotExist()
    }

    @Test fun coveredChatDoesNotClearNewReplies() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val agents = AppContainer.agents
        agents.store.upsert(AgentLink("test-read", "wss://localhost", "test"))
        agents.select("test-read")
        val inbox = agents.repo("test-read").receipts
        val messages = (1..30).map {
            ChatMessage("id$it", Sender.Agent, MessageContent.Text("Reminder $it for the weekend"),
                Instant.now(), seq = it.toLong())
        }
        val state = ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle),
            messageCount = messages.size)
        var canRead by mutableStateOf(false)
        AppContainer.inForeground = false
        inbox.incoming("owner", 30, "Reminder 30 for the weekend")
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                ChatScreen(state, ConnectionState.Connected("test", 31), DotAppearance(), {}, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}), canRead = canRead)
            }
        }
        rule.mainClock.advanceTimeBy(1100)
        Assert.assertEquals(1, inbox.counts.value["owner"])
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(18)
        rule.runOnIdle { canRead = true }
        rule.mainClock.advanceTimeBy(1100)
        Assert.assertEquals(1, inbox.counts.value["owner"])
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        rule.mainClock.advanceTimeBy(1100)
        rule.waitForIdle()
        Assert.assertTrue(inbox.counts.value.isEmpty())
        agents.remove("test-read")
    }

    @Test fun attachmentSurfaceGrowsFromTheButtonAndReverses() {
        lateinit var view: android.view.View
        var open by mutableStateOf(false)
        var keyboard by mutableStateOf(0.dp)
        var selected = 0
        rule.setContent {
            view = LocalView.current
            DotsTheme(DotAppearance().palette, dark = true) {
                Box(Modifier.fillMaxSize().background(Ink.Surface).padding(bottom = keyboard)) {
                    ComposerMenu(open, { open = it }, { selected++ }, {}, {}, {})
                }
            }
        }
        val button = rule.onNodeWithContentDescription("Attachments and settings")
        val panel = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
        val start = button.getUnclippedBoundsInRoot()
        rule.mainClock.autoAdvance = false
        button.performTouchInput { click() }
        rule.mainClock.advanceTimeBy(80)
        val between = panel.getUnclippedBoundsInRoot()
        captureView(view, "plus-opening")
        rule.mainClock.advanceTimeBy(360)
        val end = panel.getUnclippedBoundsInRoot()
        captureView(view, "plus-dark")
        Assert.assertTrue(start.right < between.right && between.right < end.right)
        Assert.assertTrue(start.top > between.top && between.top > end.top)
        Assert.assertEquals(start.left, between.left)
        Assert.assertEquals(start.bottom, between.bottom)
        rule.onRoot().performTouchInput { click(center) }
        rule.runOnIdle { Assert.assertFalse(open) }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(96)
        val closing = rule.onNode(hasClickAction() and isEnabled()).getUnclippedBoundsInRoot()
        Assert.assertTrue(start.right < closing.right && closing.right < end.right)
        Assert.assertEquals(start.bottom, closing.bottom)
        captureView(view, "plus-closing")
        rule.mainClock.autoAdvance = true
        Assert.assertEquals(start, button.getUnclippedBoundsInRoot())
        rule.runOnIdle { keyboard = 610.dp }
        button.performClick()
        Assert.assertTrue(panel.getUnclippedBoundsInRoot().bottom <= start.bottom - 610.dp)
        rule.onNodeWithText("Settings").performScrollTo().performClick()
        rule.runOnIdle { Assert.assertEquals(1, selected) }
        button.assertIsDisplayed()
    }

    @Test fun floatingHeaderMatchesRegularChat() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val keyboardHeight = mutableStateOf(0.dp)
        val now = Instant.now()
        val latestTime = android.text.format.DateFormat.getTimeFormat(RuntimeEnvironment.getApplication())
            .format(java.util.Date.from(now))
        var messages by mutableStateOf((1..30).map { ChatMessage("id$it", Sender.Agent,
            MessageContent.Text("Reminder $it for the weekend"), now.minusSeconds((30 - it) * 60L)) })
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            val look = DotAppearance()
            DotsTheme(look.palette, dark = true) {
                val state = ChatUiState(activity = AgentActivity.Idle,
                    rows = buildChatRows(messages, AgentActivity.Idle),
                    messageCount = messages.size)
                Box(Modifier.padding(bottom = keyboardHeight.value)) {
                    ChatScreen(state, ConnectionState.Connected("test", 31), look, {}, {_,_->}, {_,_->}, {_,_->}, {},
                        VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}))
                }
            }
        }
        val title = rule.onNodeWithText("Menaka", useUnmergedTree = true)
        val bounds = title.getUnclippedBoundsInRoot()
        rule.onNodeWithContentDescription("Activity").assertDoesNotExist()
        rule.onNodeWithContentDescription("My dots").assertDoesNotExist()
        rule.onNodeWithText("31 ms").assertDoesNotExist()
        val list = rule.onNode(hasScrollToIndexAction())
        Assert.assertTrue(list.getUnclippedBoundsInRoot().top < bounds.top)
        val field = rule.onNode(hasSetTextAction())
        val plus = rule.onNodeWithContentDescription("Attachments and settings")
        val bottom = list.getUnclippedBoundsInRoot().bottom
        Assert.assertTrue(bottom > plus.getUnclippedBoundsInRoot().bottom)
        fun checkNewest() {
            rule.waitForIdle()
            val inputTop = field.getUnclippedBoundsInRoot().top
            Assert.assertTrue(rule.onNodeWithText("Reminder 30 for the weekend")
                .getUnclippedBoundsInRoot().bottom < inputTop)
            Assert.assertTrue(rule.onAllNodesWithText(latestTime).onFirst()
                .getUnclippedBoundsInRoot().bottom < inputTop)
        }
        checkNewest()
        field.performTextInput("First line\nSecond line\nThird line")
        checkNewest()
        rule.runOnIdle { keyboardHeight.value = 300.dp }
        checkNewest()
        Assert.assertTrue(field.getUnclippedBoundsInRoot().bottom <= bottom - 300.dp)
        rule.runOnIdle { keyboardHeight.value = 0.dp }
        field.performTextClearance()
        rule.waitForIdle()
        val newest = rule.onNodeWithText("Reminder 30 for the weekend")
        val original = newest.getUnclippedBoundsInRoot()
        val anchor = plus.getUnclippedBoundsInRoot()
        plus.performClick()
        rule.mainClock.advanceTimeBy(600)
        val panel = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
        val open = panel.getUnclippedBoundsInRoot()
        Assert.assertEquals(anchor.left, open.left)
        Assert.assertEquals(anchor.bottom, open.bottom)
        Assert.assertTrue(open.top < original.top)
        rule.onNodeWithText("Photos").assertIsDisplayed()
        rule.onRoot().performTouchInput { click(topRight + androidx.compose.ui.geometry.Offset(-15f, 120f)) }
        rule.mainClock.advanceTimeBy(600)
        Assert.assertEquals(anchor, plus.getUnclippedBoundsInRoot())
        Assert.assertEquals(original, newest.getUnclippedBoundsInRoot())
        list.performScrollToIndex(10)
        // Scroll partway through a row so its text crosses the floating composer.
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 12f) }
        Assert.assertEquals(bounds, title.getUnclippedBoundsInRoot())
        captureView(view, "floating")
        Assert.assertTrue(rule.onAllNodesWithText("Reminder ", substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().any { it.boundsInRoot.bottom > field.fetchSemanticsNode().boundsInRoot.top })
        val reading = rule.onNodeWithText("Reminder 15 for the weekend")
        val before = reading.getUnclippedBoundsInRoot()
        rule.runOnIdle { messages = messages + ChatMessage("new", Sender.Agent, MessageContent.Text("New reply"), Instant.now()) }
        rule.mainClock.advanceTimeBy(700)
        Assert.assertEquals(before, reading.getUnclippedBoundsInRoot())
        rule.onNodeWithContentDescription("Jump to latest").performClick()
        rule.mainClock.advanceTimeBy(1200)
        checkNewest()
        rule.onNodeWithContentDescription("Jump to latest").assertDoesNotExist()
        rule.onNodeWithText("New reply").assertIsDisplayed()
        Assert.assertEquals(bounds, title.getUnclippedBoundsInRoot())
    }

    @Test fun updateDownloadLeavesChatUsableAndOnlyVerifiedFileGetsFocus() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val release = Release("99.0.1", 5L, "test")
        var state by mutableStateOf<UpdateState>(UpdateState.Checking)
        var recording by mutableStateOf(false)
        var deferred by mutableStateOf<String?>(null)
        var sent = ""
        var installs = 0
        var settings = 0
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            DotsTheme(DotAppearance().palette) {
                val prompt = state.shouldPrompt(deferred, recording)
                ChatScreen(ChatUiState(), ConnectionState.Connected("test",31), DotAppearance(), { sent = it },
                    {_,_->}, {_,_->}, {_,_->}, {}, VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}),
                    updateState = if (prompt || recording) UpdateState.Idle else state, onUpdate = { deferred = null })
                if (prompt) UpdateDialog(state, { installs++ }, { settings++ }, { deferred = release.version })
            }
        }
        val input = rule.onNode(hasSetTextAction())
        input.performTextInput("On my way")
        rule.runOnIdle { state = UpdateState.Downloading(release, 0.64f) }
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNodeWithContentDescription("Downloading… 64%").assertIsDisplayed().assertHasNoClickAction()
        input.assertIsFocused().assertTextEquals("On my way")
        captureView(view, "update-download")
        rule.onNodeWithContentDescription("Send").performClick()
        rule.runOnIdle { Assert.assertEquals("On my way", sent); state = UpdateState.Downloading(release, 1f) }
        rule.onNodeWithText("Install now").assertDoesNotExist()
        input.performTextInput("A second message")
        rule.runOnIdle { recording = true; state = UpdateState.Available(release) }
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.runOnIdle { recording = false }
        rule.onNode(isDialog()).assertExists()
        rule.onNodeWithText("Install now").assertIsDisplayed()
        captureView(org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView, "update-install")
        rule.onNodeWithText("Later").performClick()
        input.assertTextEquals("A second message")
        rule.runOnIdle { state = UpdateState.Checking }
        rule.waitForIdle()
        rule.runOnIdle { state = UpdateState.Available(release) }
        rule.onNode(isDialog()).assertDoesNotExist()
        Assert.assertEquals(0, installs)
        captureView(view, "update-later")
        rule.onNodeWithText("Install").performClick()
        rule.onNodeWithText("Install now").performClick()
        rule.runOnIdle { state = UpdateState.NeedsPermission(release) }
        rule.onNodeWithText("Open settings").performClick()
        rule.runOnIdle { Assert.assertEquals(1, installs); Assert.assertEquals(1, settings) }
        Assert.assertTrue(UpdateState.Available(release.copy(version = "99.0.2")).shouldPrompt(release.version, false))
    }

    @Test @Config(qualifiers="w320dp-h640dp-mdpi")
    fun updateRetryIsCenteredBelowProfileName() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val release = Release("99.0.1", 5L, "test")
        var state by mutableStateOf<UpdateState>(UpdateState.Failed(null, "Offline"))
        var retries = 0
        lateinit var view: android.view.View
        val look = DotAppearance()
        rule.setContent {
            view = LocalView.current
            DotsTheme(look.palette, dark = true) {
                ChatScreen(ChatUiState(), ConnectionState.Connected("test",31), look, {}, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}),
                    updateState = state, onUpdate = { retries++ })
            }
        }
        rule.onNodeWithText("Retry").assertDoesNotExist()
        rule.runOnIdle { state = UpdateState.Failed(release, "Interrupted") }
        val retry = rule.onNodeWithText("Retry").assertIsDisplayed()
        val name = rule.onNodeWithText(ChatUiState().agentName).getUnclippedBoundsInRoot()
        val pill = retry.getUnclippedBoundsInRoot()
        Assert.assertTrue(pill.top >= name.bottom)
        Assert.assertEquals((name.left + name.right).value, (pill.left + pill.right).value, 2f)
        captureView(view, "update-retry")
        retry.performClick()
        rule.runOnIdle { Assert.assertEquals(1, retries) }
    }

    @Test @Config(qualifiers="w320dp-h640dp-mdpi")
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    fun holdShowsMenuBeforeTextSelection() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val text = "Your appointment is at four. " + "More details here. ".repeat(60)
        val messages = listOf(ChatMessage("long", Sender.Agent, MessageContent.Text(text), Instant.now()))
        val state = ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle))
        lateinit var view: android.view.View
        var reaction = ""
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.3f)) {
                DotsTheme(DotAppearance().palette, dark = false) {
                    ChatScreen(state, ConnectionState.Connected("test",31), DotAppearance(), {}, {_,v->reaction=v}, {_,_->}, {_,_->}, {},
                        VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}))
                }
            }
        }
        rule.onNodeWithText("Read more").assertIsDisplayed().performClick()
        rule.mainClock.advanceTimeBy(1200)
        captureView(view, "expanded")
        rule.onNodeWithContentDescription("Jump to latest").performClick()
        rule.mainClock.advanceTimeBy(1500)
        rule.onNodeWithText("Show less").assertIsDisplayed().performClick()
        rule.mainClock.advanceTimeBy(1200)
        captureView(view, "collapsed")
        rule.onNodeWithText("Read more").assertIsDisplayed()
        rule.onNodeWithText("Your appointment", substring=true).performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        for (label in listOf("Reply", "Copy", "Share", "Select text")) rule.onNodeWithText(label).assertIsDisplayed()
        captureView(view, "hold")
        rule.onNodeWithText("Select text").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Back").assertIsDisplayed()
        val selection = rule.onNode(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.SetSelection) and hasText("Your appointment", substring = true))
        selection.performTextInputSelection(androidx.compose.ui.text.TextRange(5, 16))
        selection.assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.TextSelectionRange,
            androidx.compose.ui.text.TextRange(5, 16)))
        captureView(view, "select")
        rule.onNodeWithText("Back").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("👍").performClick()
        rule.mainClock.advanceTimeBy(500)
        Assert.assertEquals("👍", reaction)
        rule.onNodeWithText("Reply").assertDoesNotExist()
    }

    @Test fun tapToCopyAndReply() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val messages = listOf(ChatMessage("u", Sender.User, MessageContent.Text("Lunch?"), Instant.now()),
            ChatMessage("a", Sender.Agent, MessageContent.Text("How about three?"), Instant.now()))
        val state = ChatUiState(activity = AgentActivity.Idle, rows = buildChatRows(messages, AgentActivity.Idle))
        var sent = ""
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            DotsTheme(DotAppearance().palette, dark = true) {
                ChatScreen(state, ConnectionState.Connected("test",31), DotAppearance(), {sent = it}, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}))
            }
        }
        rule.onNode(hasSetTextAction()).performTextInput("Draft")
        rule.onNodeWithText("How about three?").performTouchInput { swipeRight() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithContentDescription("Cancel reply").assertIsDisplayed()
        rule.onNode(hasSetTextAction()).assertIsFocused().assertTextEquals("Draft")
        rule.onNodeWithContentDescription("Cancel reply").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNode(hasSetTextAction()).performTextClearance()
        rule.onNodeWithText("Lunch?").performTouchInput { click() }
        rule.mainClock.advanceTimeBy(600)
        captureView(view, "menu")
        rule.onNodeWithText("Copy").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("How about three?").performTouchInput { click() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Reply").performClick()
        rule.onNodeWithContentDescription("Cancel reply").assertIsDisplayed()
        rule.onNode(hasSetTextAction()).performTextInput("Perfect")
        rule.mainClock.advanceTimeBy(600)
        captureView(view, "reply")
        rule.onNodeWithContentDescription("Send").performClick()
        rule.onNodeWithContentDescription("Cancel reply").assertDoesNotExist()
        Assert.assertEquals("> How about three?\n\nPerfect", sent)
    }

    @Test fun settingsOpensBrowserPairingAndSessionManagement() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        var pair = 0
        var sessions = 0
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = false) {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    AgentSettings(ConnectionState.Connected("test", 1), DotAppearance(),
                        {}, {}, {}, {}, "1", "Check for updates", {}, {}, onDoodles = {},
                        onConnectBrowser = { pair++ }, onBrowserSessions = { sessions++ })
                }
            }
        }
        rule.onNodeWithText("Connect a browser").performScrollTo().performClick()
        rule.onNodeWithText("Browser sessions").performScrollTo().performClick()
        Assert.assertEquals(1, pair)
        Assert.assertEquals(1, sessions)
    }

    @Test fun settingsKeepMenakaAfterUpgrade() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val owner = "settings-owner"
        AppContainer.agents.store.upsert(AgentLink(owner, BuildConfig.DEFAULT_GATEWAY_URL, "fixture"))
        app.getSharedPreferences("legacy", 0).edit().putBoolean("zen_mode", false).putString("species", "Nuage")
            .putString("accessory", "WingedCap").putString("name", "Mena").putString("palette", "sky").commit()
        val look = AppearanceStore(app, "legacy").state.value
        Assert.assertEquals(DotSpecies.Menaka, look.species)
        Assert.assertEquals(DotAccessory.None, look.accessory)
        Assert.assertEquals("Mena", look.name)
        Assert.assertEquals("sky", look.palette.id)
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            DotsTheme(look.palette, dark = true) {
                Box(Modifier.background(Ink.Grouped).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                    AgentSettings(ConnectionState.Connected("test", 0), look.copy(name = "Menaka"),
                    {}, {}, {}, {}, "0.3.10", "Check for updates", {}, {}, onDoodles = {}, agentId = owner,
                    onRequestChange = {})
                }
            }
        }
        rule.onNodeWithText("Mascot").assertDoesNotExist()
        rule.onNodeWithText("Accessory").assertDoesNotExist()
        rule.onNodeWithText("Reminders").assertIsDisplayed()
        rule.onNodeWithText("Zen mode").assertDoesNotExist()
        rule.onNodeWithText("Link previews").assertDoesNotExist()
        rule.onNodeWithText("Manage full-screen reminders").assertDoesNotExist()
        rule.onNodeWithText("Allow full-screen reminders").assertDoesNotExist()
        rule.onNodeWithText("Private routine log").assertDoesNotExist()
        rule.onNodeWithText("Personal check-ins").assertDoesNotExist()
        rule.onNodeWithText("Start fresh").assertDoesNotExist()
        rule.onNodeWithText("Clear conversation").assertDoesNotExist()
        rule.onNodeWithText("Request a change").assertExists()
        rule.onNodeWithText("Device access").assertIsDisplayed()
        captureView(view, "settings")
        rule.onNodeWithText("Device access").performClick()
        rule.onNodeWithText("Phone status").assertExists()
        rule.onNode(hasText("Done") and hasAnyAncestor(isDialog())).performClick()
        rule.onNodeWithText("Places").performClick()
        rule.onNodeWithText("Home").assertIsDisplayed()
        rule.onNodeWithText("Work").assertIsDisplayed()
        rule.onAllNodesWithText("Save here")[0].performClick()
        rule.onNodeWithText("Save this spot as Home?").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNode(hasText("Done") and hasAnyAncestor(isDialog())).performClick()
        rule.onNodeWithText("Notification sound").performClick()
        for (tone in ChatSound.entries) {
            rule.onNode(hasText(tone.label) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        rule.onNodeWithText("Slack Boosted").performScrollTo().performClick()
        rule.onNodeWithText("Save").performClick()
        rule.waitForIdle()
        Assert.assertEquals(ChatSound.SlackBoosted, ChatSound.current(app))
        rule.onNodeWithText("Slack Boosted").assertIsDisplayed()
        rule.onNodeWithText("Notification sound").performClick()
        rule.onNodeWithText("Payal 2").performScrollTo().performClick()
        rule.onNodeWithText("Payal 2").assertIsSelected()
        rule.onNodeWithText("Payal").performScrollTo().assertIsNotSelected()
        rule.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        Assert.assertEquals(ChatSound.SlackBoosted, ChatSound.current(app))
        rule.onNodeWithText("Notification sound").performClick()
        rule.onNode(hasText("Bindi") and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        rule.onNodeWithText("Save").performClick()
        rule.waitForIdle()
        Assert.assertEquals("Bindi", ChatSound.current(app)?.name)
        ChatSound.Jhumka.select(app)
        AppContainer.agents.remove(owner)
    }

    @Test fun startupOnlyShowsPairingOnRequest() {
        var connection by mutableStateOf<ConnectionState>(ConnectionState.Disconnected)
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                app.dotshermes.ui.Startup(DotAppearance(), connection, saved = true, adding = false) {
                    androidx.compose.material3.Text("Pairing key")
                }
            }
        }
        rule.onNodeWithText("Pairing key").assertDoesNotExist()
        rule.runOnIdle { connection = ConnectionState.Connecting("Syncing") }
        rule.onNodeWithText("Pairing key").assertDoesNotExist()
        rule.runOnIdle { connection = ConnectionState.Failed("Expired") }
        rule.onNodeWithText("Pairing key").assertDoesNotExist()
        rule.onNodeWithText("Connection settings").performClick()
        rule.onNodeWithText("Pairing key").assertIsDisplayed()
    }

    @Test fun mutedLegacyChatStaysMutedUntilAnExplicitChoice() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val legacy = android.app.NotificationChannel("hermes_messages", "Chat", android.app.NotificationManager.IMPORTANCE_HIGH)
        legacy.setSound(null, null)
        manager.createNotificationChannel(legacy)
        Assert.assertEquals("hermes_messages", ChatSound.channel(context))
        ChatSound.Payal.select(context)
        Assert.assertEquals("hermes_messages_payal", ChatSound.channel(context))
    }

    @Test fun documentOpensInsideChat() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val file = File(app.cacheDir, "example.txt").apply { writeText("Lunch at three") }
        val visible = mutableStateOf(true)
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                if (visible.value) AttachmentViewer(file, file.name, "text/plain",
                    { error("Unexpected external viewer") }, close = { visible.value = false })
            }
        }
        rule.waitUntil(5000) { rule.onAllNodesWithText("Lunch at three").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Save").assertDoesNotExist()
        rule.onNodeWithText("Share").assertDoesNotExist()
        rule.onNodeWithText("Open with").assertIsDisplayed()
        rule.onNodeWithText("Close").performClick()
        rule.onNodeWithText("Lunch at three").assertDoesNotExist()
    }

    private fun captureView(view: android.view.View, label: String) {
        val bitmap = rule.runOnIdle {
            Bitmap.createBitmap(view.width,view.height, Bitmap.Config.ARGB_8888).also {
                view.draw(android.graphics.Canvas(it))
            }
        }
        File("build/zen-previews").apply { mkdirs() }.resolve("$label.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG,100,it)
        }
    }

    private fun render(compact: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        val agent = "test-dictation"
        AppContainer.agents.store.upsert(AgentLink(agent, "wss://localhost", "test", "remote"))
        AppContainer.agents.select(agent)
        val messages = listOf("Remind me to call mum after lunch", "I’ll remind you at 2:30 ❤️", "Actually make it 3")
            .mapIndexed { i, text -> ChatMessage("id$i", if (i==1) Sender.Agent else Sender.User, MessageContent.Text(text), Instant.now()) }
        val activity = AgentActivity.Thinking
        val state = ChatUiState(activity=activity, rows=buildChatRows(messages,activity), messageCount=messages.size)
        val recording = mutableStateOf<RecordingState?>(null)
        val sent = mutableListOf<String>()
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f,if (compact) 1.35f else 1f)) {
                DotsTheme(DotAppearance().palette, compact) {
                    ChatScreen(state, ConnectionState.Connected("test",31),DotAppearance(),{ sent += it },{_,_->},{_,_->},{_,_->},{},
                        VoiceControls(recording,Playback(),{true},{},{},{},{_,_->}))
                }
            }
        }
        fun capture(label:String) {
            rule.onNodeWithText("Menaka").assertIsDisplayed()
            captureView(view, "$label-$compact")
        }
        rule.onNodeWithContentDescription("Typing…").assertIsDisplayed()
        rule.onNodeWithText("Typing…").assertIsDisplayed()
        capture("zen")
        val plus = rule.onNodeWithContentDescription("Attachments and settings").getUnclippedBoundsInRoot()
        val initialMic = rule.onNodeWithContentDescription("Dictate a message").getUnclippedBoundsInRoot()
        val send = rule.onNodeWithContentDescription("Send")
        send.assertDoesNotExist()
        rule.onNodeWithContentDescription("Attachments and settings").performClick()
        for (button in listOf("Camera","Photos","Video","Files","Settings")) rule.onNodeWithText(button).assertIsDisplayed()
        captureView(view, "attachments-$compact")
        rule.onNodeWithText("Settings").performClick()
        rule.onNodeWithContentDescription("Attachments and settings").assertIsDisplayed()
        rule.runOnIdle { recording.value=RecordingState(7500,List(40){ (it%7)/7f }) }
        capture("record")
        send.assertDoesNotExist()
        val preview = "pick up the birthday cake on my way home"
        val editor = rule.onNode(hasSetTextAction())
        rule.runOnIdle { recording.value = recording.value!!.copy(preview = preview) }
        rule.onNodeWithText(preview).assertIsDisplayed()
        editor.assertTextEquals("")
        capture("live")
        val speechBounds = editor.getUnclippedBoundsInRoot()
        editor.performTextInput("Remind me to")
        rule.onNodeWithContentDescription("Discard recording").performClick()
        rule.onNodeWithText("Keep").performClick()
        rule.onNodeWithText(preview).assertIsDisplayed()
        editor.assertTextEquals("Remind me to")
        rule.runOnIdle { recording.value = recording.value!!.copy(offline = true) }
        rule.onNodeWithContentDescription("Recording locally").assertIsDisplayed()
        capture("local")
        val file = File.createTempFile("voice-", ".pcm", app.cacheDir)
        val prefs = Dictation.prefs(app)
        rule.runOnIdle {
            prefs.edit().putString("audio-$agent", file.name).apply()
            recording.value = recording.value!!.copy(finishing = true)
        }
        rule.onNodeWithText("Finishing…").assertIsDisplayed()
        capture("finishing")
        rule.runOnIdle {
            recording.value = null
            Dictation.change()
        }
        rule.onNodeWithText("Transcription pending").assertIsDisplayed()
        send.assertDoesNotExist()
        capture("queued")
        rule.runOnIdle { Dictation.complete(app, agent, file, null) }
        rule.onNodeWithText("Retry").assertIsDisplayed()
        Assert.assertTrue(file.exists())
        send.assertDoesNotExist()
        rule.onNodeWithText("Remind me to").assertIsDisplayed()
        capture("saved")
        rule.runOnIdle {
            val final = "pick up the birthday cake on my way home."
            Dictation.complete(app, agent, file, final)
            Dictation.complete(app, agent, file, final)
            Dictation.change()
        }
        rule.onNodeWithContentDescription("Continue dictating").assertIsDisplayed()
        editor.assertTextEquals("Remind me to pick up the birthday cake on my way home.")
        Assert.assertFalse(file.exists())
        Assert.assertFalse(prefs.contains("text-$agent"))
        capture("draft")
        fun checkActions() {
            val mic = rule.onNodeWithContentDescription("Continue dictating").getUnclippedBoundsInRoot()
            val button = send.assertHasClickAction().getUnclippedBoundsInRoot()
            for (action in listOf(mic, button)) {
                Assert.assertEquals(plus.right - plus.left, action.right - action.left)
                Assert.assertEquals(plus.top, action.top)
                Assert.assertEquals(plus.bottom, action.bottom)
            }
            Assert.assertEquals(plus.left, view.width.dp - button.right)
            Assert.assertEquals(speechBounds.right, editor.getUnclippedBoundsInRoot().right)
            Assert.assertEquals(ComposerButtonSize + 8.dp, initialMic.left - mic.left)
            Assert.assertTrue(button.left - mic.right >= 8.dp)
        }
        checkActions()
        editor.performTextReplacement("After lunch")
        checkActions()
        capture("short")
        send.performClick()
        editor.assertTextEquals("")
        send.assertDoesNotExist()
        Assert.assertEquals(listOf("After lunch"), sent)
        Assert.assertEquals(initialMic, rule.onNodeWithContentDescription("Dictate a message").getUnclippedBoundsInRoot())
    }
}
