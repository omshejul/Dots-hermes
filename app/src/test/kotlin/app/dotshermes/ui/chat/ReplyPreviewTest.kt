package app.dotshermes.ui.chat

import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class ReplyPreviewTest {
    private fun message(text: String) = ChatMessage("local", Sender.Agent, MessageContent.Text(text),
        Instant.EPOCH, remoteId = "remote")

    @Test fun longDestinationKeepsTheLabelAndFollowingTextWithoutChangingTheWireQuote() {
        val link = "https://maps.google.com/?q=" + "x".repeat(400)
        val raw = "Found it! [**Riverside Cafe** pin]($link) for *Thursday*."
        val message = message(raw)
        assertEquals(ReplyPreview("Menaka", "Found it! Riverside Cafe pin for Thursday.", "remote"),
            message.replyPreview("Menaka"))
        assertEquals(raw.take(240) + "…", message.quote())
        assertEquals(raw, message.summary())
    }

    @Test fun roomNamesAndBareLinksFitAlongsideTheSurroundingText() {
        val message = message("See <https://www.example.org/path?x=42>,\nthen www.example.net/a.")
            .copy(speakerName = "Maya")
        assertEquals(ReplyPreview("Maya", "See example.org, then example.net.", "remote"),
            message.replyPreview("Menaka"))
        assertEquals("You", message.copy(sender = Sender.User).replyPreview("Menaka").title)
    }

    @Test fun cardsShowTheirCaptionOrTitleInsteadOfMarkup() {
        val card = "```html\n<title>Next week</title><p>Monday</p>\n```"
        assertEquals("Next week", message(card).replyPreview("Menaka").body)
        assertEquals("Schedule", message("**Schedule**\n\n$card").replyPreview("Menaka").body)
        assertEquals("View card in chat", message("<style>p { color: red }").replyPreview("Menaka").body)
    }
}
