package app.dotshermes.voice

import android.app.Application
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.style.CharacterStyle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CaptionWordsTest {
    private fun SpannableStringBuilder.alphaAt(index: Int): Int {
        val paint = TextPaint().apply { alpha = 255 }
        getSpans(index, index + 1, CharacterStyle::class.java).single().updateDrawState(paint)
        return paint.alpha
    }

    @Test fun onlyNewWordsFadeAndTheFullTextStaysAvailable() {
        val line = "Screen visible\nTap the top right menu"
        val text = SpannableStringBuilder(line)
        val words = CaptionWords(text)
        assertEquals(255, text.alphaAt(text.lastIndex))
        val duration = words.begin(text, "Screen visible")
        assertEquals(255, text.alphaAt(0))
        assertEquals(0, text.alphaAt(text.indexOf("Tap")))
        words.elapsed = 80f
        assertTrue(text.alphaAt(text.indexOf("Tap")) in 1..254)
        assertEquals(0, text.alphaAt(text.lastIndex))
        assertEquals(line, text.toString())
        words.elapsed = duration.toFloat()
        assertEquals(255, text.alphaAt(text.lastIndex))
        assertEquals(0L, words.begin(text, line))
    }

    @Test fun shortUpdatesFadeTogetherAndLongInstructionsFinishPromptly() {
        val short = SpannableStringBuilder("Open app")
        val words = CaptionWords(short)
        assertEquals(130L, words.begin(short, "Opening app"))
        words.elapsed = 65f
        assertEquals(128, short.alphaAt(0))
        assertEquals(128, short.alphaAt(short.lastIndex))
        val long = SpannableStringBuilder("स्क्रीन पर ऊपर देखें ".repeat(30).trim())
        val reveal = CaptionWords(long)
        val duration = reveal.begin(long, null)
        assertTrue(duration in 200L..580L)
        reveal.elapsed = duration.toFloat()
        assertEquals(255, long.alphaAt(long.lastIndex))
    }
}
