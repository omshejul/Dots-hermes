package app.dotshermes.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationCardTextTest {
    private val page = """<!doctype html>
<html lang="en">
<head><meta charset="utf-8">
<title>Inbox &amp; newsletter shortlist</title>
<style>.row { color: red }</style></head>
<body><p>First item</p></body></html>"""
    private val fenced = "```html-preview\n$page\n```"

    @Test fun finishedCardUsesPlainTitleAndCompleteSource() {
        assertEquals(NotificationCardText("Inbox & newsletter shortlist", page), notificationCardText(fenced))
    }

    @Test fun strippedOrPartialPushNeverShowsMarkupOrRenders() {
        val expected = NotificationCardText("Inbox & newsletter shortlist", null)
        assertEquals(expected, notificationCardText("html-preview\n" + page.substringBefore(".row") + "…"))
        assertEquals(expected, notificationCardText(page))
        assertEquals(expected, notificationCardText(fenced.dropLast(1)))
        val fallback = NotificationCardText("View card in chat", null)
        assertEquals(fallback, notificationCardText("```html-preview\n<style>.row {"))
        assertEquals(fallback, notificationCardText("html-preview\n<!doctype html>\n<meta charset="))
        assertEquals(fallback, notificationCardText("<div class=\"card\">Report</div>"))
        assertEquals(fallback, notificationCardText("<style…"))
        assertEquals(fallback, notificationCardText("> html-preview"))
        assertEquals(fallback, notificationCardText("<title>&lt;script&gt;</title>"))
    }

    @Test fun captionCanPrecedeOrFollowTheCard() {
        val expected = NotificationCardText("Your estimate", page)
        assertEquals(expected, notificationCardText("**Your estimate**\n\n$fenced"))
        assertEquals(expected, notificationCardText("$fenced\n\n# Your estimate"))
        assertEquals(expected.copy(html = null), notificationCardText("Your estimate\nhtml-preview\n$page"))
        assertEquals("a".repeat(119) + "…", notificationCardText("a".repeat(150) + "\n$fenced")?.caption)
    }

    @Test fun onlyTheFirstEligibleTopLevelFenceCanRender() {
        val html = "<p>One</p>"
        val first = "~~~HTML\n$html\n~~~"
        val quoted = "> ```html\n> <p>Example</p>\n> ```"
        val decorated = "```html-preview example\n<p>Example</p>\n```"
        val fallback = NotificationCardText("View card in chat", null)
        assertEquals(fallback, notificationCardText(quoted))
        assertEquals(fallback, notificationCardText(decorated))
        assertEquals(fallback.copy(html = html), notificationCardText("$quoted\n\n$first\n\n$fenced"))
        assertEquals(fallback, notificationCardText("```html\n\n```"))
    }

    @Test fun ordinaryMessagesKeepTheExistingNotification() {
        for (body in listOf("Hi <3", "3 < 4 > 1", "**Budget** < ₹500", "What is HTML?", "List<String>",
            "<https://example.com>", "```kotlin\nif (a < b) return\n```")) {
            assertNull(body, notificationCardText(body))
        }
    }
}
