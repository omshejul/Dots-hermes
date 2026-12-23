package app.dotshermes.ui.agent

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.AppContainer
import app.dotshermes.data.gateway.MemoryFiles
import app.dotshermes.data.model.AgentProfile
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MemoriesDialogTest {
    @get:Rule val ui = createComposeRule()
    private var online by mutableStateOf(true)
    private val requests = mutableListOf<JSONObject>()
    private val client = MemoryFiles({ online }) { requests.add(JSONObject(it)) }

    private fun capture(name: String) {
        val directory = System.getenv("MENAKA_MEMORY_RENDER_DIR")?.takeIf { it.isNotBlank() } ?: return
        val image = ui.runOnIdle {
            val view = ShadowDialog.getLatestDialog().window!!.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File(directory).apply { mkdirs() }.resolve("$name.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun answer(path: String, vararg names: String, next: Int? = null, error: String? = null,
                       text: String? = null, offset: Int = 0) {
        ui.waitForIdle()
        val request = requests.last()
        assertEquals("memory_files", request.getString("type"))
        assertEquals(path, request.getString("path"))
        assertEquals(if (path.endsWith(".md")) "read" else "list", request.getString("action"))
        if (!path.endsWith(".md")) assertEquals(offset, request.getInt("offset"))
        val entries = JSONArray()
        for (name in names) entries.put(JSONObject().put("kind", if (name.endsWith(".md")) "file" else "folder")
            .put("name", name))
        client.receive(JSONObject().put("type", "memory_files").put("ref", request.getString("ref"))
            .put("ok", error == null).put("error", error).put("text", text)
            .put("entries", entries).put("next_offset", next))
        ui.waitForIdle()
    }

    @Test fun opensFromSettingsOnlyReadsOnTapThenReturnsToParentAndSettings() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        var opened by mutableStateOf(false)
        var dark by mutableStateOf(false)
        ui.setContent {
            DotsTheme(DotPalettes.Bubblegum, dark = dark) {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    AgentSettings(AgentProfile("Menaka", ""), ConnectionState.Connected("test", 1), DotAppearance(),
                        {}, {}, {}, {}, "1", "Check for updates", {}, {}, onDoodles = {},
                        onMemories = { opened = true })
                }
                if (opened) MemoriesDialog(client, online) { opened = false }
            }
        }
        assertTrue(requests.isEmpty())
        ui.onNodeWithText("Memories").performScrollTo().performClick()
        answer("", "topics", "CONTINUITY.md", "MEMORY.md", "PROFILE.md", "REFLECTION.md", "USER.md")
        capture("memories-light")
        ui.onNodeWithText("topics").performClick()
        ui.runOnIdle { dark = true }
        answer("topics", "plans")
        ui.onNodeWithText("plans").performClick()
        answer("topics/plans", "show.md")
        assertEquals(3, requests.size)
        ui.onNodeWithText("show.md").performClick()
        val body = "# Exhibition\n\nThe pottery exhibition opens in **April**.\n\n## Before opening\n\n" +
            "- Collect the finished pieces\n- Print the display labels\n- Confirm the lighting plan"
        answer("topics/plans/show.md", text = body)
        ui.waitUntil(5_000) { ui.onAllNodesWithText("Source").fetchSemanticsNodes().isNotEmpty() }
        capture("memory-note-dark")
        ui.onNodeWithText("Source").performClick()
        ui.onNodeWithText(body).assertIsDisplayed()
        capture("memory-source-dark")
        ui.onNodeWithText("Preview").performClick()
        ui.runOnIdle { dark = false }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("Exhibition").fetchSemanticsNodes().isNotEmpty() }
        capture("memory-note-light")
        ui.onNodeWithContentDescription("Up one level").performClick()
        ui.onNodeWithText(body).assertDoesNotExist()
        ui.onNodeWithText("show.md").assertHasClickAction()
        ui.onNodeWithText("topics").performClick()
        ui.onNodeWithText("plans").assertHasClickAction()
        ui.onNodeWithContentDescription("All memories").performClick()
        ui.onNodeWithText("PROFILE.md").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close memories").performClick()
        ui.onNodeWithContentDescription("Refresh").assertDoesNotExist()
        assertEquals(4, requests.size)
    }

    @Test fun paginatesRetriesRefreshesAndDropsOldNamesOnDisconnect() {
        ui.setContent { DotsTheme(DotAppearance().palette) { MemoriesDialog(client, online) {} } }
        answer("", "topics")
        ui.onNodeWithText("topics").performClick()
        answer("topics", "plans", next = 1)
        ui.onNodeWithText("Show more").performClick()
        answer("topics", error = "busy", offset = 1)
        ui.onNodeWithText("Retry").performClick()
        answer("topics", "work", offset = 1)
        ui.onNodeWithText("work").assertIsDisplayed()
        ui.onNodeWithText("plans").assertIsDisplayed()
        ui.onNodeWithContentDescription("Refresh").performClick()
        answer("topics", "revised.md")
        ui.onNodeWithText("work").assertDoesNotExist()
        ui.onNodeWithText("revised.md").assertIsDisplayed()
        ui.runOnIdle { online = false }
        ui.onNodeWithText("revised.md").assertDoesNotExist()
        ui.onNodeWithText("Reconnect to view memories.").assertIsDisplayed()
        ui.runOnIdle { online = true }
        answer("topics")
        ui.onNodeWithText("This folder is empty.").assertIsDisplayed()
    }
}
