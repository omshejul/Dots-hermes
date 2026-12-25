package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import org.robolectric.shadows.ShadowDialog
import java.io.File
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
import app.dotshermes.data.gateway.GatewayProtocol
import app.dotshermes.data.model.*
import app.dotshermes.device.PhoneSend
import app.dotshermes.device.parseChangeProgress
import app.dotshermes.device.supportPayload
import app.dotshermes.device.supportPreview
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.agent.AgentSettings
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SupportTest {
    @get:Rule val rule = createComposeRule()
    private val link = AgentLink("local", BuildConfig.DEFAULT_GATEWAY_URL, "synthetic-bearer-value", "test")
    private val message = ChatMessage("local-id", Sender.User, MessageContent.Text("> Other chat\n\nYes"),
        Instant.now(), remoteId = "selected")

    @Test fun usesTheExistingIdentityWithTheReadersSupportPrefix() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("messaging_identity", 0)
        assertTrue(prefs.edit().putString(link.id, "f".repeat(64)).commit())
        try {
            // Fixture from Python hmac.digest with the restricted reader's support domain.
            assertEquals("1ba3a81b560ac9a0e3895763692d13dcd81378a6c7f06b33880b3b579e4d8544",
                PhoneSend.supportProof(context, link, """{"action":"change"}"""))
        } finally {
            prefs.edit().remove(link.id).commit()
        }
    }

    @Test fun allowlistOnlySelectedTextOrMediaType() {
        val problem = JSONObject(supportPayload(link, message, "")!!)
        assertEquals("problem", problem.getString("action"))
        assertEquals("Yes", problem.getString("message"))
        assertEquals("selected", problem.getString("message_id"))
        assertEquals("relevant", problem.getString("context"))
        assertEquals(setOf("chat", "agent_id", "message_id", "message", "comment", "action", "ts", "context"),
            problem.keys().asSequence().toSet())
        assertEquals("😀".repeat(1200), supportPreview(MessageContent.Text("😀".repeat(1250))))
        val file = MessageContent.File("private.jpg", "image/jpeg", 50, "private path", "private caption")
        val voice = MessageContent.Voice(500, listOf(0.4f), "private path", "private transcript")
        for ((content, summary) in listOf(file to "Photo", voice to "Voice message", file.copy(mime="video/mp4") to "File")) {
            val payload = supportPayload(link, message.copy(content = content), "yes")!!
            assertFalse(payload.contains("private"))
            assertEquals(summary, JSONObject(payload).getString("message"))
        }
        assertNull(supportPayload(link, message.copy(speaker = "room"), ""))
        assertNull(supportPayload(link, message.copy(remoteId = null), ""))
        assertNull(supportPayload(link.copy(url = "wss://other.invalid"), message, "test"))
        assertNull(supportPayload(link, null, "  "))
        assertNull(supportPayload(link, null, "x ".repeat(501)))
        assertNull(supportPayload(link, null, link.token))
        assertNull(supportPayload(link, message, link.token))
        val protected = supportPayload(link, message.copy(content = MessageContent.Text(link.token)), "")!!
        assertFalse(protected.contains(link.token))
        assertEquals("[Message preview omitted]", JSONObject(protected).getString("message"))
        for (text in listOf("Drop a location pin. 📌", "PIN 1234", "Your code is 4567", "password reset", "123456",
                "API_KEY=example", "name@example.org", "https://example.org/?x=y", "a".repeat(64))) {
            val report = JSONObject(supportPayload(link, message.copy(content = MessageContent.Text(text)), text)!!)
            assertEquals(text, report.getString("message"))
            assertEquals(text, report.getString("comment"))
            assertEquals(text, JSONObject(supportPayload(link, null, text)!!).getString("comment"))
        }
        val change = JSONObject(supportPayload(link, null, "  Larger text  ")!!)
        assertEquals("change", change.getString("action"))
        assertEquals("Larger text", change.getString("comment"))
        assertFalse(change.has("message") || change.has("message_id") || change.has("context"))
    }

    private fun snapshot(name: String) {
        rule.waitForIdle()
        val image = rule.runOnIdle {
            val view = ShadowDialog.getLatestDialog().window!!.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File("build/zen-previews").apply { mkdirs() }.resolve("support-$name.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun reportLocationPinWithComment() {
        val text = "I sent a location pin for the library."
        val selected = message.copy(content = MessageContent.Text(text))
        val attempts = mutableListOf<String>()
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                SupportDialog(text, {}) {
                    attempts += supportPayload(link, selected, it)!!
                    if (attempts.size == 1) "offline" else "sent"
                }
            }
        }
        rule.onNodeWithText(text).assertIsDisplayed()
        val comment = "The pin opens the wrong address."
        rule.onNodeWithText("Comment (optional)").performTextInput(comment)
        snapshot("map")
        rule.onNodeWithText("Send report").performClick()
        rule.onNodeWithText("Reconnect", substring = true).assertIsDisplayed()
        snapshot("error")
        rule.onNodeWithText("Send report").performClick()
        rule.onNodeWithText("Problem report sent").assertIsDisplayed()
        assertEquals(comment, JSONObject(attempts.last()).getString("comment"))
        snapshot("sent")
    }

    @Test fun savedReportWaitsForDeliveryWithoutAnotherSendButton() {
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                SupportDialog("I sent a location pin for the library.", {}) { "queued" }
            }
        }
        rule.onNodeWithText("Leave out passwords", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Send report").performClick()
        rule.onNodeWithText("Report queued").assertIsDisplayed()
        rule.onNodeWithText("retry automatically", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Problem report sent").assertDoesNotExist()
        rule.onNodeWithText("Send report").assertDoesNotExist()
        snapshot("queued")
    }

    @Test fun outboxRequiresConfirmationBeforeStoppingRetries() {
        val item = app.dotshermes.device.SupportEntry("local", "I sent a location pin for the library.",
            "The pin opens the wrong address.", null)
        var removed: String? = null
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                SupportOutboxSheet(listOf(item), {}) { removed = it; true }
            }
        }
        rule.onNodeWithText("Queued").assertIsDisplayed()
        snapshot("outbox")
        rule.onNodeWithText("Stop retries").performClick()
        rule.onNodeWithText("Stop retries?").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { assertNull(removed) }
        rule.onNodeWithText("Stop retries").performClick()
        rule.onAllNodesWithText("Stop retries").onLast().performClick()
        rule.runOnIdle { assertEquals(item.id, removed) }
    }

    @Test fun unavailableMessageKeepsDraftWithoutOfferingToResend() {
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                SupportDialog("A meeting at the library. ".repeat(15), {}) { "missing_message" }
            }
        }
        rule.onNodeWithText("Show full preview").performClick()
        rule.onNodeWithText("Show less").performScrollTo().performClick()
        rule.onNodeWithText("Comment (optional)").performTextInput("Please check the time.")
        snapshot("long")
        rule.onNodeWithText("Send report").performClick()
        rule.onNodeWithText("Message unavailable").assertIsDisplayed()
        rule.onNodeWithText("Please check the time.").assertIsDisplayed()
        rule.onNodeWithText("Send report").assertDoesNotExist()
        rule.onNodeWithText("Done").assertIsDisplayed()
        snapshot("missing")
    }

    @Test fun holdReportCancelAndSendOnceWithoutChat() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val state = ChatUiState(rows = buildChatRows(listOf(message), AgentActivity.Idle))
        var selected by mutableStateOf<ChatMessage?>(null)
        val sent = mutableListOf<String>()
        val receipt = CompletableDeferred<String>()
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                ChatScreen(state, ConnectionState.Connected("test", 1), DotAppearance(), { fail() },
                    { _, _ -> fail() }, { _, _ -> fail() }, { _, _ -> fail() }, {},
                    VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, { _, _ -> }),
                    onReport = { selected = it })
                selected?.let { target ->
                    SupportDialog(supportPreview(target.content), { selected = null }) {
                        sent += it
                        receipt.await()
                    }
                }
            }
        }
        fun report() {
            rule.onNodeWithText("Other chat", substring = true).performTouchInput { longClick() }
            rule.onNodeWithText("Copy").assertIsDisplayed()
            rule.onNodeWithText("Select text").assertIsDisplayed()
            rule.onNodeWithText("Report a problem").performClick()
            rule.onNodeWithText("Yes").assertIsDisplayed()
            rule.onNodeWithText("may read the full message, related chat history", substring = true).assertIsDisplayed()
            rule.onNodeWithText("Comment (optional)").assertIsDisplayed()
            assertEquals(message, selected)
        }
        report()
        snapshot("report")
        rule.onNodeWithText("Cancel").performClick()
        assertTrue(sent.isEmpty())
        report()
        rule.onNodeWithText("Send report").assertIsEnabled().performClick()
        rule.onNodeWithText("Sending…").assertIsNotEnabled()
        rule.onNodeWithText("Cancel").assertIsNotEnabled()
        snapshot("sending")
        rule.runOnIdle { receipt.complete("sent") }
        rule.onNodeWithText("Problem report sent", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Done").performClick()
        assertEquals(listOf(""), sent)
    }

    @Test fun definitelyUnavailableKeepsDraftForRetryAndNeverClaimsSuccessEarly() {
        val attempts = mutableListOf<String>()
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                SupportDialog(null, {}) {
                    attempts += it
                    if (attempts.size == 1) "unavailable" else "sent"
                }
            }
        }
        rule.onNodeWithText("What would you change?").performTextInput("Larger text")
        rule.onNodeWithText("Send request").performClick()
        rule.onNodeWithText("Nothing was sent", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Larger text").assertExists()
        rule.onNodeWithText("Change request sent", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Send request").assertIsEnabled().performClick()
        rule.onNodeWithText("Change request sent", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Send request").assertDoesNotExist()
        assertEquals(listOf("Larger text", "Larger text"), attempts)
    }

    @Test fun onlyOpeningOrRefreshingAChangeReceiptLooksUpItsOwnStage() {
        val key = "action-support-" + "a".repeat(64)
        val change = ChatRow.Action(key, Instant.ofEpochMilli(1000), MessageContent.Action("Change request sent", "Larger text"))
        var item by mutableStateOf(change)
        val seen = mutableListOf<String>()
        val stages = listOf("received", "testing", "released", "unknown")
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                ActionPill(item) { id ->
                    seen += id
                    parseChangeProgress(JSONObject().put("stage", stages[seen.lastIndex]).put("updated_ms", 123456L))
                }
            }
        }
        rule.waitForIdle()
        assertTrue(seen.isEmpty())
        rule.onNodeWithText("Change request sent").performClick()
        rule.onNodeWithText("Request received").assertIsDisplayed()
        rule.onNodeWithText("No updates yet.").assertIsDisplayed()
        rule.onNodeWithText("Larger text").assertIsDisplayed()
        snapshot("progress")
        for (stage in listOf("Testing", "Released", "Couldn’t load progress")) {
            rule.onNodeWithContentDescription("Refresh progress").performClick()
            rule.onNodeWithText(stage).assertIsDisplayed()
        }
        rule.onNodeWithContentDescription("Close").performClick()
        rule.runOnIdle { item = change.copy(record = MessageContent.Action("Problem report sent", "Example")) }
        rule.onNodeWithText("Problem report sent").performClick()
        rule.onNodeWithText("Example").assertIsDisplayed()
        snapshot("details")
        rule.onNodeWithText("Latest progress").assertDoesNotExist()
        assertEquals(List(4) { key }, seen)
        assertNull(parseChangeProgress(JSONObject().put("stage", "released")))
    }

    @Test fun supportReceiptsUseTheExistingActionFeedInBothChatModes() {
        val records = listOf("Change request sent", "Problem report sent").mapIndexed { index, label ->
            val event = JSONObject().put("type", "action").put("chat", MAIN_CHAT)
                .put("id", "action-support-$index").put("seq", index + 1).put("ts", 123456L + index)
                .put("label", label).put("detail", "Details $index")
            GatewayProtocol.toMessage(event)!!
        }
        for (zen in listOf(false, true)) {
            val rows = buildChatRows(records, AgentActivity.Idle, zenMode = zen)
            val receipts = rows.filterIsInstance<ChatRow.Action>()
            assertEquals(listOf("Problem report sent", "Change request sent"), receipts.map { it.record.label })
            assertEquals(listOf("Details 1", "Details 0"), receipts.map { it.record.detail })
            assertTrue(rows.none { it is ChatRow.Bubble })
            assertNull(rows.withUnread(setOf(1L, 2L)).divider)
        }
    }

    @Test fun settingsRequiresTextAndKeepsItOnBusyOrOffline() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        var opened by mutableStateOf(false)
        val sent = mutableListOf<String>()
        rule.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    AgentSettings(AgentProfile("Menaka", ""), ConnectionState.Connected("test", 1), DotAppearance(),
                        {}, {}, {}, {}, "1", "Check for updates", {}, {}, onDoodles = {},
                        onRequestChange = { opened = true })
                }
                if (opened) SupportDialog(null, { opened = false }) {
                    sent += it
                    listOf("busy", "offline", "unknown")[sent.lastIndex]
                }
            }
        }
        rule.onNodeWithText("Request a change").performScrollTo().performClick()
        rule.onNodeWithText("Only your request goes", substring = true).assertIsDisplayed()
        rule.onNodeWithText("related chat history", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Send request").assertIsNotEnabled()
        val field = rule.onNodeWithText("What would you change?")
        field.performTextInput("   ")
        rule.onNodeWithText("Send request").assertIsNotEnabled()
        field.performTextReplacement("Larger text")
        rule.onNodeWithText("Send request").performClick()
        rule.onNodeWithText("is busy", substring = true).assertExists()
        rule.onNodeWithText("Send request").performClick()
        rule.onNodeWithText("Reconnect", substring = true).assertExists()
        rule.onNodeWithText("Send request").performClick()
        rule.onNodeWithText("Couldn’t confirm", substring = true).assertExists()
        rule.onNodeWithText("Larger text").assertIsDisplayed()
        rule.onNodeWithText("Check your chat", substring = true).assertExists()
        rule.onNodeWithText("Send request").assertDoesNotExist()
        snapshot("unknown")
        assertEquals(List(3) { "Larger text" }, sent)
    }

    @Test fun holdingAFileReportsWithoutOpeningIt() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        val file = message.copy(content = MessageContent.File("sample.pdf", "application/pdf", 200))
        val state = ChatUiState(rows = buildChatRows(listOf(file), AgentActivity.Idle))
        var selected: ChatMessage? = null
        rule.setContent {
            DotsTheme(DotAppearance().palette) {
                ChatScreen(state, ConnectionState.Connected("test", 1), DotAppearance(), { fail() },
                    { _, _ -> fail() }, { _, _ -> fail() }, { _, _ -> fail() }, {},
                    VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, { _, _ -> }),
                    attachments = AttachmentControls({ error("unexpected download") }, { _, _ -> fail() }),
                    onReport = { selected = it })
            }
        }
        rule.onNodeWithText("sample.pdf").performTouchInput { longClick() }
        rule.onNodeWithText("Copy").assertDoesNotExist()
        rule.onNodeWithText("Report a problem").performClick()
        rule.runOnIdle { assertEquals(file, selected) }
    }
}
