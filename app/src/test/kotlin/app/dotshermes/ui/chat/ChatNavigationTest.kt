package app.dotshermes.ui.chat

import app.dotshermes.data.model.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ChatNavigationTest {
    private val time = Instant.parse("2026-12-20T20:00:00Z")
    private fun note(id: String, body: MessageContent, sender: Sender = Sender.Agent) =
        ChatMessage("local-$id", sender, body, time, remoteId = id)
    private fun rows(vararg items: ChatMessage) =
        buildChatRows(items.toList(), AgentActivity.Idle, hasOlder = true).navigableMessages()

    @Test fun searchCombinesDateAndKeywordUsingDeviceMidnightAndRoomHistory() {
        val day = LocalDate.of(2026, 12, 21)
        val india = ZoneId.of("Asia/Kolkata")
        val source = note("one", MessageContent.Text("Search THIS")).copy(speaker = "team", speakerName = "Maya")
        val results = rows(source, source.copy(id = "after", remoteId = "two", sentAt = time.plusSeconds(86400)),
            note("action", MessageContent.Action("Search this", "Record")),
            note("approval", MessageContent.Approval("Search this", "Details")),
            note("unrelated", MessageContent.Text("Different")))
        fun find(zone: ZoneId) = results.searchChat(ChatFilter.All, " search this ", day, emptySet(), emptySet(), zone)
        assertEquals(listOf(source.copy(historicalRoom = true)), find(india).map { it.message })
        assertEquals(listOf("two"), find(ZoneId.of("UTC")).map { it.message.reference })
        assertEquals(3, results.size)
    }

    @Test fun gallerySeparatesDocumentsMediaAndEachWebLink() {
        val data = rows(
            note("file", MessageContent.File("Guide.PDF", "application/pdf", 54, caption = "Read www.example.com/a.")),
            note("video", MessageContent.File("demo.mov", "video/quicktime", 88)),
            note("photo", MessageContent.File("photo.jpg", "image/jpeg", 11)),
            note("audio", MessageContent.Voice(123, listOf(.5f), transcript = "Call home")),
            note("text", MessageContent.Text("[Docs](https://example.org/a(b)) https://example.org/a(b) http://test.com/x?y=1&z=2!")),
            note("review-x", MessageContent.Text("Verify https://review.example.com/")),
            note("invalid", MessageContent.Text("file://private http://user:secret@host/ javascript:alert(1)")))
        fun search(filter: ChatFilter, needle: String = "") =
            data.searchChat(filter, needle, null, setOf("file"), setOf("photo"))
        assertEquals(listOf("audio","photo","video"), search(ChatFilter.Media).map { it.message.reference })
        assertEquals("audio", search(ChatFilter.Media, "call").single().message.reference)
        assertEquals("file", search(ChatFilter.Files, "guide").single().message.reference)
        assertEquals(listOf("https://example.org/a(b)", "http://test.com/x?y=1&z=2", "https://www.example.com/a"),
            search(ChatFilter.Links).map { it.url })
        assertEquals("file", search(ChatFilter.Pinned).single().message.reference)
        assertEquals("photo", search(ChatFilter.Starred).single().message.reference)
    }

    @Test fun fallbackNeverSuppliesDeletedContentToSearchCopyOrNestedQuotes() {
        val fallback = "> Deleted https://private.example.org"
        val text = note("reply", MessageContent.Text("$fallback\n\nVisible"), Sender.User).copy(replyTo = "missing")
        val file = note("photo", MessageContent.File("photo.jpg", "image/jpeg", 10, caption = fallback),
            Sender.User).copy(replyTo = "missing")
        val visible = rows(text, file)
        assertEquals(listOf("photo.jpg", "Visible"), visible.map { it.quote() })
        assertTrue(visible.searchChat(ChatFilter.All, "deleted", null, emptySet(), emptySet()).isEmpty())
        assertTrue(visible.searchChat(ChatFilter.Links, "", null, emptySet(), emptySet()).isEmpty())
        assertEquals("$fallback\n\nVisible", text.copy(replyTo = null).withoutReplyFallback().summary())
        assertEquals("Visible", text.copy(content = MessageContent.Text("Visible")).withoutReplyFallback().summary())
    }

    @Test fun gallerySkipsImageEmbedsAndCodeAndKeepsSignedLinksExact() {
        val body = "![x](https://example.com/private) `https://example.org/sample`\n" +
            "```html\n<a href=\"https://example.org/test\">link</a>\n```\nhttps://example.org/a%2F?x=1&y=2#p"
        assertEquals(listOf("https://example.org/a%2F?x=1&y=2#p"), sharedUrls(body))
    }

    @Test fun quoteStaysOnOneLineWithoutSplittingEmoji() {
        val text = note("x", MessageContent.Text("a".repeat(239) + "🚀" + "\nSecond line"))
        assertEquals("a".repeat(239) + "…", text.quote())
        assertEquals("First Second", note("x", MessageContent.Text(" First \nSecond")).quote())
    }
}
