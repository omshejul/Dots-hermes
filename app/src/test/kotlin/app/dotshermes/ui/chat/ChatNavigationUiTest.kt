package app.dotshermes.ui.chat

import android.app.Application
import android.app.DatePickerDialog
import android.content.DialogInterface
import android.content.ClipboardManager
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.*
import app.dotshermes.push.Notifications
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import app.dotshermes.voice.Dictation
import app.dotshermes.voice.RecordingState
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatNavigationUiTest {
    @get:Rule val ui = createComposeRule()
    private val feedback = mutableListOf<HapticFeedbackType>()
    private val haptics = object : HapticFeedback {
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            feedback += hapticFeedbackType
        }
    }
    private fun expectTicks(count: Int) = ui.runOnIdle {
        assertEquals(List(count) { HapticFeedbackType.TextHandleMove }, feedback)
        feedback.clear()
    }

    private val agent = "navigation"
    private val app get() = RuntimeEnvironment.getApplication()
    private val receipts get() = AppContainer.agents.repo(agent).receipts
    private val time = Instant.parse("2026-12-21T11:42:00Z")
    private var messages by mutableStateOf(emptyList<ChatMessage>())
    private var more by mutableStateOf(false)
    private var sent: Triple<String, String?, String?>? = null
    private var openedUrl: String? = null
    private val document = MessageContent.File("budget.pdf", "application/pdf", 3600, caption = "April report")

    private fun note(i: Int, text: String = "Message $i", sender: Sender = Sender.Agent) =
        ChatMessage("local-$i", sender, MessageContent.Text(text), time.plusSeconds(i.toLong()),
            remoteId = "remote-$i", seq = i.toLong())

    @Before fun setup() {
        AppContainer.init(app)
        AppContainer.agents.store.upsert(AgentLink(agent, BuildConfig.DEFAULT_GATEWAY_URL, "test"))
        AppContainer.agents.select(agent)
        Notifications.requestedChat.value = null
    }

    @After fun teardown() {
        AppContainer.agents.remove(agent)
        Notifications.requestedChat.value = null
    }

    private var watchBrowser: (() -> Unit)? = null
    private fun open(onLoadOlder: () -> Unit = {}) {
        ui.setContent {
            val hidden by receipts.hidden.collectAsState()
            val visible = messages.filterNot { "$MAIN_CHAT:${it.seq}" in hidden }
            val links = object : UriHandler {
                override fun openUri(uri: String) { openedUrl = uri }
            }
            CompositionLocalProvider(LocalUriHandler provides links, LocalHapticFeedback provides haptics) {
                DotsTheme(DotAppearance().palette, dark = true) {
                    ChatScreen(ChatUiState(rows = buildChatRows(visible, AgentActivity.Idle, hasOlder = more, zenMode = true)),
                        ConnectionState.Connected("fixture", 4), DotAppearance(zenMode = true),
                        {}, { _, _ -> }, { _, _ -> }, { _, _ -> }, {},
                        VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, { _, _ -> }),
                        canRead = true, onLoadOlder = onLoadOlder, onWatchBrowser = watchBrowser,
                        attachments = AttachmentControls(load = { id ->
                            if (id == "local-7") app.cacheDir.resolve("a.txt").apply { writeText("Opened content") }
                            else null
                        }, open = { _, _ -> }),
                        onQueue = { text, review, target, _, saved ->
                            sent = Triple(text, review, target)
                            saved(true)
                        })
                }
            }
        }
    }

    @Test fun zenModeOffersWatchBeforeTheFirstFrame() {
        var opened = false
        watchBrowser = { opened = true }
        open()
        ui.onNodeWithText("Watch the screen", substring = true).assertIsDisplayed().performClick()
        ui.runOnIdle { assertTrue(opened) }
    }

    private fun click(label: String) = ui.onNodeWithContentDescription(label).performClick()

    @Test fun replyBarJumpsFromThePlainLabelAndHasASeparateCancelTarget() {
        val source = note(1, "Meet at [the market](https://maps.example/search?q=food).").copy(speakerName = "Maya")
        var jumped: String? = null
        var cancelled = false
        ui.setContent {
            DotsTheme(DotPalettes.custom("#000000")!!, dark = true) {
                ReplyBar(source.replyPreview("Menaka"), onJump = { jumped = it }, onCancel = { cancelled = true })
            }
        }
        ui.onNode(hasText("Maya") and hasText("Meet at the market.")).assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals("remote-1", jumped)
            assertFalse(cancelled)
            jumped = null
        }
        ui.onNodeWithContentDescription("Cancel reply").assertWidthIsEqualTo(48.dp)
            .assertHeightIsEqualTo(48.dp).performClick()
        ui.runOnIdle {
            assertTrue(cancelled)
            assertNull(jumped)
        }
    }

    @Test fun jumpFromLinkedReplyPagesToRemoteIdAcrossTwoOlderPages() {
        messages = (21..49).map { note(it) } + note(50, "> Hidden fallback\n\nMy answer", Sender.User).copy(replyTo = "remote-2")
        more = true
        var pages = 0
        open {
            pages++
            if (pages == 1) messages = (11..20).map { note(it) } + messages
            else {
                more = false
                messages = (1..10).map { note(it) } + messages
            }
        }
        ui.onNodeWithText("My answer").assertIsDisplayed()
        ui.onNodeWithText("Hidden fallback", substring = true).assertDoesNotExist()
        ui.onNodeWithText("View original").performClick()
        ui.mainClock.advanceTimeBy(900)
        ui.onNodeWithText("Message 2").assertIsDisplayed()
        ui.runOnIdle { assertEquals(2, pages) }
    }

    @Test fun deliberateChatActionsTickOnceAndPassiveUpdatesStayQuiet() {
        messages = listOf(note(1, "First"))
        open()
        ui.runOnIdle { messages = messages + note(2, "Second") }
        ui.onNodeWithText("Second").assertIsDisplayed()
        expectTicks(0)
        ui.onNodeWithText("Second").performTouchInput { doubleClick() }
        expectTicks(1)
        ui.onNodeWithText("Second").performTouchInput { longClick() }
        expectTicks(1)
        click("Select messages")
        expectTicks(1)
        click("First")
        expectTicks(1)
        click("Star")
        expectTicks(1)
        ui.onNodeWithText("First").performTouchInput { longClick() }
        expectTicks(1)
        click("Pin")
        expectTicks(1)
        ui.onNode(hasSetTextAction()).performTextInput("draft")
        expectTicks(0)
        click("Send")
        expectTicks(1)
    }

    @Test fun searchSettingsAndCallEachTickOnce() {
        open()
        click("Search chat")
        expectTicks(1)
        click("Close search")
        ui.onNodeWithText("Menaka").performClick()
        expectTicks(1)
        click("Attachments and settings")
        ui.onNodeWithText("Settings").performClick()
        expectTicks(1)
        click("Call Menaka")
        expectTicks(1)
    }

    @Test fun dictationConfirmsOnlyOnceForTheCurrentVisibleRecording() {
        val signals = mutableListOf<Int>()
        val recording = mutableStateOf<RecordingState?>(null)
        var visible by mutableStateOf(true)
        val prefs = Dictation.prefs(app)
        prefs.edit().putString("text-$agent", "Restored").apply()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        ui.setContent {
            val context = LocalView.current.context
            val receiver = remember { object : View(context) {
                override fun performHapticFeedback(effect: Int) = signals.add(effect)
            }.also { android.widget.FrameLayout(context).addView(it) } }
            CompositionLocalProvider(LocalView provides receiver, LocalHapticFeedback provides haptics) {
                DotsTheme(DotPalettes.Sky) {
                    ChatScreen(ChatUiState(), ConnectionState.Connected("test", 0), DotAppearance(),
                        {}, { _, _ -> }, { _, _ -> }, { _, _ -> }, {},
                        VoiceControls(recording, Playback(), { recording.value = RecordingState(owner = agent); true },
                            { recording.value = recording.value?.copy(finishing = true) }, {}, {}, { _, _ -> }),
                        canRead = visible)
                }
            }
        }
        val editor = ui.onNode(hasSetTextAction())
        editor.assertTextEquals("Restored")
        expectTicks(0)
        fun record(text: String, background: Boolean) {
            val file = java.io.File.createTempFile("speech", ".pcm", app.cacheDir)
            click("Continue dictating")
            expectTicks(1)
            ui.runOnIdle { prefs.edit().putString("audio-$agent", file.name).apply() }
            click("Stop and transcribe")
            expectTicks(1)
            if (background) ui.runOnIdle { visible = false }
            ui.runOnIdle {
                recording.value = null
                Dictation.complete(app, agent, file, text)
            }
            ui.runOnIdle { visible = true; Dictation.change() }
            expectTicks(0)
        }
        record("first", background = true)
        editor.assertTextEquals("Restored first")
        assertTrue(signals.isEmpty())
        record("second", background = false)
        editor.assertTextEquals("Restored first second")
        assertEquals(listOf(HapticFeedbackConstants.CONFIRM), signals)
    }

    @Test fun replyIncludesConditionsBeyondThePreview() {
        val first = "Details ".repeat(32)
        messages = listOf(note(1, "$first\n\nDo not publish."))
        open()
        ui.onNode(hasText("Details", substring = true)).performTouchInput { swipeRight() }
        ui.onNode(hasSetTextAction()).performTextInput("Understood")
        click("Send")
        ui.runOnIdle { assertEquals("> $first\n> \n> Do not publish.\n\nUnderstood", sent?.first) }
    }

    @Test fun checklistReviewIsAnExplicitDraft() {
        messages = listOf(note(1, "- [ ] Pack lunch"))
        open()
        click("Pack lunch")
        ui.onNodeWithText("Review checklist update").performClick()
        ui.onNode(hasSetTextAction()).assertTextEquals("My checklist update:\n> - [x] Pack lunch")
        assertNull(sent)
    }

    @Test fun checklistOnlyTicksWhenTheUserChangesIt() {
        messages = listOf(note(1, "- [ ] Pack lunch"))
        open()
        val task = ui.onNodeWithContentDescription("Pack lunch")
        task.assertIsOff()
        expectTicks(0)
        task.performClick().assertIsOn()
        expectTicks(1)
        task.performClick().assertIsOff()
        expectTicks(1)
    }

    @Test fun swipeAndLongPressMediaQuoteUseRemoteIdAndNeverAuthorizeReview() {
        messages = listOf(note(1).copy(content = document), note(2, "Send it?").copy(remoteId = "review-q"))
        open()
        ui.onNodeWithText("budget.pdf").performTouchInput { swipeLeft() }
        expectTicks(0)
        ui.onNodeWithText("budget.pdf").performTouchInput { swipeRight() }
        expectTicks(1)
        ui.onNodeWithText("budget.pdf · April report").assertIsDisplayed()
        click("Cancel reply")
        ui.onNodeWithText("budget.pdf").performTouchInput { longClick() }
        expectTicks(1)
        ui.onNodeWithText("Reply").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("Yes")
        click("Send")
        ui.runOnIdle { assertEquals(Triple("> budget.pdf · April report\n\nYes", null, "remote-1"), sent) }
    }

    @Test fun replyWaitsUntilTheMessageItQuotesHasBeenSent() {
        val mine = note(1, "Plum", Sender.User)
        messages = listOf(mine.copy(remoteId = null))
        open()
        ui.onNodeWithText("Plum").performTouchInput { longClick() }
        ui.onNodeWithText("Reply").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("Yes")
        click("Send")
        ui.runOnIdle {
            assertEquals(null, sent)
            messages = listOf(mine)
        }
        // The draft and quote are still there.
        click("Send")
        ui.runOnIdle { assertEquals(Triple("> Plum\n\nYes", null, "remote-1"), sent) }
    }

    @Test fun pinStarAndBulkActionsPersistOnlyForTheCurrentChat() {
        messages = listOf(note(1, "First"), note(2, "Second"))
        open()
        ui.onNodeWithText("First").performTouchInput { longClick() }
        click("Pin")
        click("Pinned messages")
        ui.waitUntil(5000) { ui.onAllNodesWithText("First").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("First").assertIsDisplayed()
        ui.onNodeWithText("Second").assertDoesNotExist()
        click("Close search")
        fun selectBoth() {
            ui.onNodeWithText("Second").performTouchInput { longClick() }
            click("Select messages")
            click("First")
        }
        selectBoth()
        click("Copy selected")
        ui.runOnIdle {
            val clipboard = app.getSystemService(ClipboardManager::class.java)
            assertEquals("First\n\nSecond", clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        selectBoth()
        click("Star")
        ui.runOnIdle {
            val restored = ChatNavigation(receipts, MAIN_CHAT)
            assertEquals(setOf("remote-1", "remote-2"), restored.stars)
            assertEquals(setOf("remote-1"), restored.pins)
            assertTrue(ChatNavigation(receipts, "other").stars.isEmpty())
        }
        selectBoth()
        click("Delete selected")
        ui.onNodeWithText("Delete and make Menaka forget").assertDoesNotExist()
        ui.onNodeWithText("Delete for me").performClick()
        ui.onNodeWithText("First").assertDoesNotExist()
        ui.onNodeWithContentDescription("Pinned messages").assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(ChatNavigation(receipts, MAIN_CHAT).stars.isEmpty())
            assertEquals(setOf("$MAIN_CHAT:1", "$MAIN_CHAT:2"), receipts.hidden.value)
        }
    }

    @Test fun searchLoadsOlderPagesAndJumpsWhileExcludingLocalDeletes() {
        more = true
        receipts.deleteForMe(MAIN_CHAT, 3)
        messages = (30..60).map { note(it) }
        open {
            more = false
            messages = listOf(note(2, "Needle visible"), note(3, "Needle hidden")) + messages
        }
        click("Search chat")
        ui.onNodeWithContentDescription("Search messages").performTextInput("needle")
        ui.waitUntil(5000) { ui.onAllNodesWithText("Needle visible").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Needle hidden").assertDoesNotExist()
        ui.onNodeWithText("Needle visible").performClick()
        ui.mainClock.advanceTimeBy(600)
        ui.onNodeWithText("Needle visible").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close search").assertDoesNotExist()
    }

    @Test fun galleryOpensExactFileAndLinkAndJumpsBackToSource() {
        messages = listOf(note(7).copy(content = document.copy(name = "a.txt", mime = "text/plain")),
            note(8, "Try https://example.org/menu."))
        open()
        click("Search chat")
        ui.onNodeWithText("Files").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("a.txt · April report").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("a.txt · April report").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("Opened content").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("Links").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("https://example.org/menu").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("https://example.org/menu").performClick()
        ui.runOnIdle { assertEquals("https://example.org/menu", openedUrl) }
        click("Show in chat")
        ui.onNodeWithContentDescription("Search messages").assertDoesNotExist()
        ui.onNodeWithText("Try https://example.org/menu.").assertIsDisplayed()
    }

    @Test fun datePickerFiltersAndClearsWithoutChangingQuery() {
        messages = listOf(note(1,"Coffee yesterday").copy(sentAt = time.minusSeconds(86400)), note(2,"Coffee today"))
        open()
        click("Search chat")
        ui.onNodeWithContentDescription("Search messages").performTextInput("Coffee")
        click("Filter by date")
        ui.runOnIdle {
            val picker = ShadowDialog.getLatestDialog() as DatePickerDialog
            picker.updateDate(2026, 11, 21)
            picker.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        }
        ui.waitUntil(5000) { ui.onAllNodesWithText("Coffee today").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Coffee yesterday").assertDoesNotExist()
        click("Clear date")
        ui.waitUntil(5000) { ui.onAllNodesWithText("Coffee yesterday").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("Search messages").assertTextEquals("Coffee")
    }

    @Test fun deletingSourceRemovesExcerptButLeavesReplyBody() {
        messages = listOf(note(1, "Secret"), note(2, "> Secret\n\nAnswer", Sender.User).copy(replyTo = "remote-1"))
        open()
        ui.onNode(hasText("Secret") and hasText("Menaka")).assertIsDisplayed().assertHasClickAction()
        ui.runOnIdle { receipts.deleteForMe(MAIN_CHAT, 1) }
        ui.onNodeWithText("Secret", substring = true).assertDoesNotExist()
        ui.onNodeWithText("View original").assertIsDisplayed()
        ui.onNodeWithText("Answer").assertIsDisplayed()
    }
}
