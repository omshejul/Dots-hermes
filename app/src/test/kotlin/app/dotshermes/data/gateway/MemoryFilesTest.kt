package app.dotshermes.data.gateway

import android.app.Application
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MemoryFilesTest {
    private var active = true
    private val sent = mutableListOf<JSONObject>()
    private val files = MemoryFiles({ active }) { sent.add(JSONObject(it)) }
    private fun reply(ref: String = sent.last().getString("ref")) =
        JSONObject().put("type", "memory_files").put("ref", ref).put("ok", true)

    @Test fun restrictsRequestsToMemoryNamesAndPrivateSessions() {
        runBlocking {
            for (path in listOf("logs", ".forget-epoch", "../PROFILE.md", "/topics", "topics//plan.md",
                    "topics/../USER.md", "topics/a/b/c/d/new.md", "topics/index-2.md", "topics/INDEX.md")) {
                assertEquals(MemoryPage.Error.Unavailable, files.load(path, 0))
            }
            assertEquals(MemoryPage.Error.Unavailable, files.load("PROFILE.md", 1))
            active = false
            assertEquals(MemoryPage.Error.Unavailable, files.load("", 0))
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun lateRepliesWrongTypesAndRevokedAccessNeverSupplyANote() {
        runBlocking {
            val first = async(start = CoroutineStart.UNDISPATCHED) { files.load("PROFILE.md", 0) }
            val stale = reply().put("text", "Older")
            files.reset()
            assertEquals(MemoryPage.Error.Unavailable, first.await())
            val second = async(start = CoroutineStart.UNDISPATCHED) { files.load("topics/plans/show.md", 0) }
            val frame = sent.last()
            assertEquals("read", frame.getString("action"))
            assertEquals("topics/plans/show.md", frame.getString("path"))
            assertFalse(frame.has("offset") || frame.has("chat") || frame.has("text"))
            files.receive(stale)
            files.receive(reply().put("type", "message").put("text", "Wrong"))
            files.receive(reply().put("text", "Current"))
            assertEquals("Current", (second.await() as MemoryPage.Note).text)
            val last = async(start = CoroutineStart.UNDISPATCHED) { files.load("PROFILE.md", 0) }
            active = false
            files.receive(reply().put("text", "Old account"))
            assertEquals(MemoryPage.Error.Unavailable, last.await())
        }
    }

    @Test fun rejectsUnsafeChildrenInvalidCursorsAndOversizedResponses() {
        runBlocking {
            for ((name, cursor) in listOf("../c.md" to 1, "folder/c.md" to 1, "note.md" to 0)) {
                val page = async(start = CoroutineStart.UNDISPATCHED) { files.load("topics", 0) }
                val rows = JSONArray().put(JSONObject().put("name", name).put("kind", "file"))
                files.receive(reply().put("entries", rows).put("next_offset", cursor))
                assertEquals(MemoryPage.Error.Unavailable, page.await())
            }
            val file = async(start = CoroutineStart.UNDISPATCHED) { files.load("USER.md", 0) }
            files.receive(reply().put("text", "a".repeat(47_090)))
            assertEquals(MemoryPage.Error.TooLarge, file.await())
        }
    }
}
