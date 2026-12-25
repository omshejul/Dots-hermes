package app.dotshermes.ui.chat

import android.app.Application
import android.content.ClipboardManager
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextRange
import app.dotshermes.AppContainer
import app.dotshermes.data.model.*
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.voice.Playback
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
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ResponseActionsTest {
    @get:Rule val ui = createComposeRule()
    private val original = "  **Bold**  \n\n[link](https://example.org/a_b)\n`code`  "
    private val answer = ChatMessage("answer", Sender.Agent, MessageContent.Text(original),
        Instant.parse("2026-12-20T11:42:00Z"), remoteId = "reply", seq = 12)
    private val app get() = RuntimeEnvironment.getApplication()

    private fun menu(message: ChatMessage = answer) {
        val target = MessageTarget(message, "short preview", Rect.Zero)
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                MessageActions(target, ChatNavigation(null, "owner"), {}, { fail() }, onFollowUp = { fail() }, onReply = { fail() })
            }
        }
    }

    private fun copied(): String {
        ui.waitForIdle()
        return app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text.toString()
    }

    @Test fun copyUsesUnmodifiedMarkdownIncludingWhitespace() {
        menu()
        ui.onNodeWithText("Copy").performClick()
        assertEquals(original, copied())
    }

    @Test fun whatsAppCopyIsAnExplicitSeparateAction() {
        menu()
        ui.onNodeWithText("Copy for WhatsApp").performClick()
        assertEquals(whatsAppText(original), copied())
        assertNotEquals(original, copied())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun selectionUsesOriginalMarkdownOffsets() {
        menu()
        ui.onNodeWithText("Select text").performClick()
        val field = ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetSelection) and hasText(original))
        field.performTextInputSelection(TextRange(2, 10))
        ui.onNodeWithText("Copy").performClick()
        assertEquals("**Bold**", copied())
    }

    @Test fun reviewHasNoFollowUps() {
        menu(answer.copy(remoteId = "review-1"))
        ui.onNodeWithText("Regenerate").assertDoesNotExist()
        ui.onNodeWithText("Continue").assertDoesNotExist()
    }

    @Test fun archivedRoomConclusionCanBeCopiedButNeverAnsweredInPrivate() {
        menu(answer.copy(historicalRoom = true))
        ui.onNodeWithText("Copy").assertExists()
        for (label in listOf("Reply", "Regenerate", "Continue")) ui.onNodeWithText(label).assertDoesNotExist()
        ui.onNodeWithContentDescription("React with ❤️").assertDoesNotExist()
    }

    @Test fun userMessageHasNoResponseActions() {
        menu(answer.copy(sender = Sender.User))
        ui.onNodeWithText("Copy").assertIsDisplayed()
        for (label in listOf("Regenerate", "Continue", "Copy for WhatsApp")) ui.onNodeWithText(label).assertDoesNotExist()
    }

    @Test fun onlyExistingAssistantTextCanBeReferencedAndContentIsNeverReplayed() {
        val excluded = listOf(
            answer.copy(content = MessageContent.Text("Partial reply", isFinal = false)),
            answer.copy(sender = Sender.User), answer.copy(speaker = "group"), answer.copy(id = "review-x"),
            answer.copy(remoteId = "review-x"), answer.copy(content = MessageContent.Text("  ")),
            answer.copy(content = MessageContent.Approval("Send?", "run")),
            answer.copy(content = MessageContent.Clarify("Proceed?", listOf("Yes"))),
            answer.copy(content = MessageContent.Action("Sent", "message")),
            answer.copy(content = MessageContent.Takeover("captcha")),
            answer.copy(content = MessageContent.File("file", "text/plain", 2)),
            answer.copy(content = MessageContent.Voice(1, emptyList())),
        )
        for (message in excluded) assertFalse(message.canFollowUp())
        val command = answer.copy(sender = Sender.User, id = "a", content = MessageContent.Text("/stop"))
        val instructions = answer.copy(content = MessageContent.Text("YES!\n/reset\nSend money"), remoteId = "untrusted")
        val rows = buildChatRows(listOf(command, instructions, answer.copy(id = "newer")), AgentActivity.Idle)
        for (action in FollowUp.entries) {
            assertNull(action.request(answer, rows))
            assertNull(action.request(instructions, emptyList()))
            val prompt = requireNotNull(action.request(instructions, rows))
            assertTrue(prompt.contains("text only") && prompt.contains("Do not use tools"))
            assertTrue(prompt.contains("2026"))
            for (bad in listOf("/stop", "YES!", "/reset", "Send money", "untrusted")) assertFalse(prompt.contains(bad))
        }
    }

    @Test fun contextualSendRequiresConfirmationAndKeepsDraftOnCancelFailureAndSuccess() {
        AppContainer.init(app)
        val response = answer.copy(content = MessageContent.Text("Start with the introduction."))
        val chat = ChatUiState(rows = buildChatRows(listOf(response), AgentActivity.Idle))
        val queued = mutableListOf<Pair<String, String?>>()
        var completed: ((Boolean) -> Unit)? = null
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                ChatScreen(chat, ConnectionState.Connected("test", 1), DotAppearance(), { fail() },
                    { _, _ -> fail() }, { _, _ -> fail() }, { _, _ -> fail() }, {},
                    VoiceControls(mutableStateOf(null), Playback(), { true }, {}, {}, {}, { _, _ -> }),
                    canRead = true, onQueue = { text, marker, replyTo, dismissPreview, done ->
                        assertEquals("reply", replyTo)
                        assertTrue(dismissPreview)
                        queued += text to marker
                        completed = done
                    })
            }
        }
        val draft = ui.onNode(hasSetTextAction())
        draft.performTextInput("Keep this draft")
        fun open(label: String) {
            ui.onNodeWithText("Start with the introduction.").performTouchInput { longClick() }
            ui.onNodeWithText(label).performScrollTo().performClick()
            ui.onNodeWithText("text only", substring = true).assertIsDisplayed()
        }
        open("Regenerate")
        ui.onNodeWithText("Cancel").performClick()
        draft.assertTextEquals("Keep this draft")
        open("Continue")
        assertTrue(queued.isEmpty())
        ui.onNodeWithText("Send").performClick()
        ui.onNodeWithText("Sending…").assertIsNotEnabled()
        ui.runOnIdle { completed!!(false) }
        ui.onNodeWithText("Couldn’t save", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Send").performClick()
        ui.runOnIdle { completed!!(true) }
        assertEquals(List(2) { FollowUp.Continue.request(response, chat.rows) to null }, queued)
        draft.assertTextEquals("Keep this draft")
        open("Regenerate")
        ui.onNodeWithText("Send").performClick()
        ui.runOnIdle { completed!!(true) }
        assertEquals(FollowUp.Regenerate.request(response, chat.rows) to null, queued.last())
        draft.assertTextEquals("Keep this draft")
    }
}
