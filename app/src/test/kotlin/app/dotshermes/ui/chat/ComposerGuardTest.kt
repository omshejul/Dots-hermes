package app.dotshermes.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ComposerGuardTest {
    @Test fun textAndAttachmentsShareTheLimitIncludingQuotedLines() {
        val caption = "a".repeat(15999)
        assertNull(composerBlockReason(16000, pendingSpeech = false))
        assertNotNull(composerBlockReason("> No\n\n$caption".length, pendingSpeech = false))
    }

    @Test fun queuedSpeechCannotBeSentAsOrdinaryText() {
        assertNotNull(composerBlockReason(8, pendingSpeech = true))
        assertNull(composerBlockReason(8, pendingSpeech = false))
    }
}
