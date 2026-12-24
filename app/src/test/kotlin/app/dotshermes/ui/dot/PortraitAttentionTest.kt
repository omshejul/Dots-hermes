package app.dotshermes.ui.dot

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.ui.chat.PortraitAttention
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PortraitAttentionTest {
    @get:Rule val ui = createComposeRule()

    @Test fun blinksContinueAcrossRapidChatChangesAndFinishWhileTyping() {
        var mood by mutableStateOf(DotMood.Idle)
        lateinit var pose: State<PaperPose>
        ui.mainClock.autoAdvance = false
        ui.setContent { pose = rememberPaperPose(mood) }
        val moods = listOf(DotMood.Keyboard, DotMood.Thinking, DotMood.Talking, DotMood.Warm)
        var closed = false
        var blinks = 0
        for (frame in 1..455) {
            if (frame <= 162 && frame % 18 == 0) {
                ui.runOnIdle { mood = moods[(frame / 18 - 1) % moods.size] }
            }
            ui.mainClock.advanceTimeByFrame()
            val current = pose.value
            if (!closed && current.blink == 1f) {
                closed = true
                blinks++
                if (blinks == 2) assertEquals(PaperPose.forMood(DotMood.Keyboard).gazeY, current.gazeY)
            }
            if (closed && current.blink == 0f) closed = false
            if (frame == 150) {
                assertEquals(1, blinks)
                assertFalse(closed)
            }
            if (blinks == 2 && !closed) break
        }
        assertEquals(2, blinks)
        assertFalse(closed)
    }

    @Test fun extendedTypingKeepsHerLookingDownAndSendingReleasesHerGaze() {
        lateinit var attention: PortraitAttention
        lateinit var pose: State<PaperPose>
        ui.mainClock.autoAdvance = false
        ui.setContent {
            val scope = rememberCoroutineScope()
            attention = remember { PortraitAttention(scope) }
            pose = rememberPaperPose(attention.cue ?: DotMood.Idle)
        }
        ui.runOnIdle {
            assertNull(attention.cue)
            attention.typed()
        }
        ui.mainClock.advanceTimeBy(1000)
        ui.runOnIdle {
            assertEquals(PaperPose.forMood(DotMood.Keyboard), pose.value)
            attention.typed()
        }
        ui.mainClock.advanceTimeBy(800)
        ui.runOnIdle {
            assertEquals(DotMood.Keyboard, attention.cue)
            assertTrue(pose.value.gazeY > 0)
        }
        ui.mainClock.advanceTimeBy(640)
        ui.runOnIdle { assertNull(attention.cue) }
        ui.mainClock.advanceTimeBy(800)
        ui.runOnIdle {
            assertEquals(PaperPose.Rest, pose.value)
            attention.reaction("❤️", null)
            assertEquals(DotMood.Loved, attention.cue)
            attention.reaction("❤️", "❤️")
            assertNull(attention.cue)
            attention.typed()
            attention.clear()
            assertNull(attention.cue)
        }
    }

    @Test fun allAgentCuesBlendAndNeverTakePriorityOverTheKeyboard() {
        lateinit var attention: PortraitAttention
        lateinit var pose: State<PaperPose>
        ui.mainClock.autoAdvance = false
        ui.setContent {
            val scope = rememberCoroutineScope()
            attention = remember { PortraitAttention(scope) }
            pose = rememberPaperPose(attention.cue ?: DotMood.Idle)
        }
        val names = "warm curious playful delighted surprised concerned sympathetic proud relieved focused amused shy".split(' ')
        val expressions = names.map { name ->
            ui.runOnIdle {
                attention.reply(name)
                requireNotNull(attention.cue)
            }
        }
        assertEquals(names.size, expressions.distinct().size)
        ui.runOnIdle { attention.reply("surprised") }
        ui.mainClock.advanceTimeBy(240)
        val inMotion = ui.runOnIdle { pose.value }
        assertTrue(inMotion.wide > 0)
        ui.runOnIdle { attention.reply("concerned") }
        ui.mainClock.advanceTimeByFrame()
        ui.runOnIdle {
            // Compose may deliver one last frame of the previous turn before the new effect starts.
            assertEquals(inMotion.wide, pose.value.wide, .01f)
            assertEquals(inMotion.tilt, pose.value.tilt, .2f)
            assertEquals(inMotion.drop, pose.value.drop, 1.1f)
        }
        ui.mainClock.advanceTimeBy(820)
        ui.runOnIdle {
            assertEquals(PaperPose.forMood(DotMood.Concerned), pose.value)
            attention.reply("neutral")
            assertNull(attention.cue)
            attention.reply("invalid")
            assertNull(attention.cue)
            attention.typed()
            attention.reply("amused")
            assertEquals(DotMood.Keyboard, attention.cue)
            attention.clear()
        }
    }

    @Test fun quickReactionsHaveDistinctCuesAndUndoClearsThem() {
        lateinit var attention: PortraitAttention
        ui.setContent {
            val scope = rememberCoroutineScope()
            attention = remember { PortraitAttention(scope) }
        }
        ui.runOnIdle {
            val all = listOf("❤️", "👍", "👎", "😂", "😮", "😢").map { emoji ->
                attention.reaction(emoji, null)
                val cue = requireNotNull(attention.cue)
                attention.reaction(emoji, emoji)
                assertNull(attention.cue)
                cue
            }
            assertEquals(6, all.distinct().size)
        }
    }

    @Test fun liveThemeUsesWeeklyStyleOnTickAndAfterTravel() {
        val previous = TimeZone.getDefault()
        // Choose two offsets an hour apart so the wall clock reads 05:30 and 06:30.
        val utc = LocalTime.now(ZoneOffset.UTC)
        val minutes = Math.floorMod(330 - (utc.hour * 60 + utc.minute) + 720, 1440) - 720
        fun setClock(extra: Int) = TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.ofTotalSeconds((minutes + extra) * 60)))
        val app = RuntimeEnvironment.getApplication()
        var hair: HairStyle? = null
        try {
            setClock(0)
            ui.setContent { DotsTheme(DotPalettes.Bubblegum) { hair = LocalHairStyle.current } }
            val before = ui.runOnIdle { requireNotNull(hair) }
            setClock(60)
            app.sendBroadcast(Intent(Intent.ACTION_TIME_TICK))
            ui.waitForIdle()
            assertEquals(HairStyle.current(), hair)
            setClock(0)
            app.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            ui.waitForIdle()
            assertEquals(before, hair)
        } finally {
            TimeZone.setDefault(previous)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@OptIn(ExperimentalTestApi::class)
class StaticPortraitTest {
    @get:Rule val ui = createComposeRule(effectContext = object : MotionDurationScale {
        override val scaleFactor = 0f
    })

    @Test fun noHeadTurnOrBlinkWhenMotionIsOff() {
        lateinit var pose: State<PaperPose>
        ui.mainClock.autoAdvance = false
        ui.setContent { pose = rememberPaperPose(DotMood.Thinking) }
        for (t in listOf(250L, 4500L)) {
            ui.mainClock.advanceTimeBy(t)
            ui.runOnIdle { assertEquals(PaperPose.Rest, pose.value) }
        }
    }
}
