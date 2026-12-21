package app.dotshermes.ui.chat

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.data.gateway.ChatSearch
import app.dotshermes.data.model.*
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
class ChatSearchUiTest {
    @get:Rule val ui = createComposeRule()
    private val hidden = MutableStateFlow(setOf("owner:4", "other:12"))
    private val requests = mutableListOf<JSONObject>()
    private val search = ChatSearch(hidden) { requests.add(JSONObject(it)) }
    private val nav = ChatNavigation(null, MAIN_CHAT).apply { browser = ChatFilter.All }
    private val field get() = ui.onNodeWithContentDescription("Search messages")
    private var online by mutableStateOf(true)

    private fun open() {
        val messages = listOf(ChatMessage("latest", Sender.User, MessageContent.Text("Tile deposit"), Instant.now()))
        ui.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                ChatBrowser(nav, messages, "Menaka", null, 99, false, online, {}, search)
            }
        }
    }

    private fun reply(ref: String, seq: Int, count: Int = 1) {
        val row = JSONObject().put("id", "server-$seq").put("seq", seq).put("ts", 123456789L)
            .put("sender", "agent").put("text", "Bathroom quote number $seq")
        search.receive(JSONObject().put("type", "chat_search").put("ok", true).put("ref", ref)
            .put("answer", "The quote was ₹800").put("sources", count).put("hits", JSONArray().put(row)))
        ui.waitForIdle()
    }

    @Test fun enterRanksAndRefinesWithoutSendingChat() {
        open()
        field.performTextInput("What will the washroom cost?")
        ui.runOnIdle { assertTrue(requests.isEmpty()) }
        field.performImeAction()
        ui.onNodeWithText("Searching by meaning…").assertIsDisplayed()
        val first = requests.single()
        assertEquals("chat_search", first.getString("type"))
        assertEquals("[4]", first.getJSONArray("hidden").toString())
        assertEquals("owner", first.getString("chat"))
        reply(first.getString("ref"), 42)
        ui.onNodeWithText("The quote was ₹800").assertIsDisplayed()
        ui.onNodeWithText("Bathroom quote number 42").assertIsDisplayed()
        ui.onNodeWithText("Refine search").performClick()
        field.performTextInput("the one before")
        ui.onNodeWithText("Search with AI").performClick()
        ui.waitForIdle()
        val next = requests.last()
        assertEquals("What will the washroom cost?", next.getJSONArray("previous").getString(0))
        assertEquals(42, next.getInt("anchor"))
        reply(next.getString("ref"), 21, 0)
        ui.onNodeWithText("The quote was ₹800").assertDoesNotExist()
        ui.onNodeWithText("Bathroom quote number 21").performClick()
        ui.runOnIdle { assertEquals("server-21", nav.destination) }
        assertEquals(2, requests.size)
    }

    @Test fun offlineTypingAndMediaStayLocalAndUnansweredSearchCanBeCancelled() {
        online = false
        open()
        field.performTextInput("deposit")
        field.performImeAction()
        ui.waitUntil(5000) { ui.onAllNodesWithText("Tile deposit").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle { online = true }
        ui.onNodeWithText("Files").performClick()
        field.performImeAction()
        ui.onNodeWithText("Search with AI").assertDoesNotExist()
        ui.onNodeWithText("All").performClick()
        ui.runOnIdle { assertTrue(requests.isEmpty()) }
        field.performImeAction()
        ui.onNodeWithText("Cancel").performClick()
        ui.waitForIdle()
        val old = requests.first().getString("ref")
        assertTrue(requests.last().getBoolean("cancel"))
        assertEquals(old, requests.last().getString("ref"))
        reply(old, 50)
        ui.onNodeWithText("The quote was ₹800").assertDoesNotExist()
        ui.onNodeWithText("Tile deposit").assertIsDisplayed()
    }

    @Test fun staleResponsesCannotRevealHiddenMessagesOrLeakAcrossClear() {
        open()
        field.performTextInput("cost")
        field.performImeAction()
        ui.waitForIdle()
        reply(requests.single().getString("ref"), 4)
        ui.onNodeWithText("Retry").assertIsDisplayed().performClick()
        ui.onNodeWithText("Bathroom quote number 4").assertDoesNotExist()
        ui.waitForIdle()
        reply(requests.last().getString("ref"), 5)
        ui.onNodeWithText("The quote was ₹800").assertIsDisplayed()
        hidden.value += "owner:5"
        ui.onNodeWithText("The quote was ₹800").assertDoesNotExist()
        ui.onNodeWithText("Bathroom quote number 5").assertDoesNotExist()
        field.performImeAction()
        ui.waitForIdle()
        search.reset()
        reply(requests.last().getString("ref"), 7)
        ui.onNodeWithText("The quote was ₹800").assertDoesNotExist()
        ui.onNodeWithText("Bathroom quote number 7").assertDoesNotExist()
    }
}
