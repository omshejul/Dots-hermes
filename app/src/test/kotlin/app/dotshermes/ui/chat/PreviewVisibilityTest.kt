package app.dotshermes.ui.chat

import android.app.Application
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import app.dotshermes.data.gateway.LinkPreviews
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
class PreviewVisibilityTest {
    @get:Rule val ui = createComposeRule()

    @Test fun onlySettledFinalBubblesBetweenOverlaysStayActive() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("visible-links", 0)
        lateinit var previews: LinkPreviews
        var streaming by mutableStateOf(true)
        var scroll by mutableStateOf(false)
        var showing by mutableStateOf(true)
        ui.mainClock.autoAdvance = false
        ui.setContent {
            val scope = rememberCoroutineScope()
            previews = remember { LinkPreviews(prefs, scope) { error("Visibility alone must not send") } }
            val state = rememberLazyListState()
            val rows = List(10) { index ->
                val body = MessageContent.Text("https://example.org/$index", isFinal = index != 1 || !streaming)
                val sender = if (index == 0) Sender.User else Sender.Agent
                ChatRow.Bubble(ChatMessage("$index", sender, body, Instant.EPOCH), false, false, false, false)
            }
            LazyColumn(Modifier.size(240.dp), state, contentPadding = PaddingValues(vertical = 40.dp),
                reverseLayout = true) {
                items(rows, key = { it.key }) { Spacer(Modifier.height(64.dp)) }
            }
            if (showing) VisibleLinkPreviews(previews, state, rows, headerHeightPx = 40, threshold = 48)
            LaunchedEffect(scroll) { if (scroll) state.scrollToItem(3, 48) }
        }
        fun after(ms: Long, vararg ids: String) {
            ui.mainClock.advanceTimeBy(ms)
            ui.runOnIdle { assertEquals(ids.toSet(), previews.activeIds.value) }
        }
        after(100)
        after(400, "0")
        ui.runOnIdle { Snapshot.withMutableSnapshot { streaming = false } }
        after(100, "0")
        after(400, "0", "1")
        ui.runOnIdle { Snapshot.withMutableSnapshot { scroll = true } }
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
        after(100)
        after(400, "4", "5")
        ui.runOnIdle { Snapshot.withMutableSnapshot { showing = false } }
        after(100)
    }
}
