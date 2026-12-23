package app.dotshermes.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceHapticsTest {
    @Test fun onlyPhrasesAfterAPauseTriggerFeedback() {
        val detector = PhraseDetector()
        fun feed(ms: Int, level: Int) = (0 until SAMPLE_RATE * ms / 1000).count {
            detector.sample(if (it % 2 == 0) level else -level)
        }
        assertEquals(0, feed(500, 150))
        assertEquals(1, feed(2000, 32000))
        assertEquals(0, feed(60, 0))
        assertEquals(0, feed(300, 1500))
        assertEquals(0, feed(120, 0))
        assertEquals(1, feed(300, 1500))
    }
}
