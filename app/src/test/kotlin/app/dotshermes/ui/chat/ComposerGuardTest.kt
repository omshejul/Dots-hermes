package app.dotshermes.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ComposerGuardTest {
    @Test fun textAndAttachmentsShareTheLimitIncludingQuotedLines() {
        val caption = "a".repeat(15999)
        assertNull(composerBlockReason(16000, pendingSpeech = false, groupAttachment = false))
        assertNotNull(composerBlockReason("> No\n\n$caption".length, pendingSpeech = false, groupAttachment = false))
    }

    @Test fun queuedSpeechAndGroupMediaCannotBeSentAsOrdinaryText() {
        assertNotNull(composerBlockReason(8, pendingSpeech = true, groupAttachment = false))
        assertNotNull(composerBlockReason(0, pendingSpeech = false, groupAttachment = true))
        assertNull(composerBlockReason(8, pendingSpeech = false, groupAttachment = false))
    }
}
