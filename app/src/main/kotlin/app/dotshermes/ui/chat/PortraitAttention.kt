package app.dotshermes.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.dotshermes.ui.dot.DotMood
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Short local cues. Only edits from the composer count, never selection or restored drafts. */
internal class PortraitAttention(private val scope: CoroutineScope) {
    var cue by mutableStateOf<DotMood?>(null)
        private set
    private var expiry: Job? = null

    fun typed() = show(DotMood.Keyboard)

    fun reaction(emoji: String, previous: String?) {
        val next = if (emoji == previous) null else when (emoji) {
            "❤️" -> DotMood.Loved
            "👍" -> DotMood.Proud
            "👎" -> DotMood.Concerned
            "😂" -> DotMood.Amused
            "😮" -> DotMood.Surprised
            "😢" -> DotMood.Sympathetic
            else -> null
        }
        if (next != null) show(next, 1_850)
        else if (cue != DotMood.Keyboard) clear()
    }

    fun reply(expression: String) {
        if (cue == DotMood.Keyboard) return
        val next = when (expression) {
            "warm" -> DotMood.Warm
            "curious" -> DotMood.Curious
            "playful" -> DotMood.Playful
            "delighted" -> DotMood.Delighted
            "surprised" -> DotMood.Surprised
            "concerned" -> DotMood.Concerned
            "sympathetic" -> DotMood.Sympathetic
            "proud" -> DotMood.Proud
            "relieved" -> DotMood.Relieved
            "focused" -> DotMood.Focused
            "amused" -> DotMood.Amused
            "shy" -> DotMood.Shy
            else -> return clear()
        }
        show(next, 3_200)
    }

    private fun show(next: DotMood, hold: Long = 1_350) {
        expiry?.cancel()
        cue = next
        expiry = scope.launch {
            delay(hold)
            cue = null
        }
    }

    fun clear() {
        expiry?.cancel()
        cue = null
    }
}
