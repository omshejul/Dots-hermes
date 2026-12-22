package app.dotshermes.ui.agent

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.data.gateway.ScheduledReminder
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h620dp-mdpi")
class ProfileRemindersTest {
    @get:Rule val rule = createComposeRule()

    private fun schedule() = JSONObject().put("title", "Read").put("id", "story")
        .put("next_ms", 2_000_000_000_000L).put("exact", true)

    @Test fun ordinaryEditPreservesTheSeriesAndOnlyAnExplicitRescheduleMovesIt() {
        for (days in listOf(1, 7)) {
            val wire = schedule().put("period", days)
            if (days == 7) wire.put("checkin", "Done?").put("description", "Chapter 2").put("urgent", false)
            val item = ScheduledReminder(wire)
            val frame = item.edit(" Read more ", item.description, item.urgent, item.period, item.nextMs)
            assertEquals("Read more", frame.getString("title"))
            assertEquals(days, frame.getInt("period"))
            assertFalse(frame.getBoolean("urgent"))
            assertFalse(frame.has("time_ms"))
            val original = frame.getJSONObject("original")
            assertEquals(wire.length(), original.length())
            wire.keys().forEach { assertEquals(wire.get(it), original.get(it)) }
            val moved = item.edit(item.title, item.description, false, 0, item.nextMs + 60_000L)
            assertEquals(item.nextMs + 60_000L, moved.getLong("time_ms"))
            assertEquals(0, moved.getInt("period"))
            assertEquals(days, moved.getJSONObject("original").getInt("period"))
        }
    }

    @Test fun disablingRingingKeepsTheExistingDailyScheduleAndOriginalCheckin() {
        val wire = schedule().put("period", 1).put("urgent", true).put("description", "").put("checkin", "Done?")
        val item = ScheduledReminder(wire)
        val frame = item.edit(item.title, item.description, false, item.period, item.nextMs)
        assertFalse(frame.getBoolean("urgent"))
        assertEquals(1, frame.getInt("period"))
        val once = item.edit(item.title, item.description, false, 0, item.nextMs)
        assertTrue(once.getBoolean("independent_repeat"))
        assertEquals(0, once.getInt("period"))
        assertFalse(frame.has("time_ms"))
        val original = frame.getJSONObject("original")
        assertTrue(original.getBoolean("urgent"))
        assertEquals("Done?", original.getString("checkin"))
        assertEquals("story", original.getString("id"))
    }

    @Test fun repeatAndRingingAreIndependentAndArrivalUsesOnlySavedDetails() {
        val item = ScheduledReminder(schedule().put("period", 1))
        rule.setContent { DotsTheme(DotPalettes.Sky) { ProfileReminders("demo", listOf(item), true) } }
        rule.onNodeWithText("Daily · Around", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Read").performClick()
        rule.onNodeWithText("Urgent alarm").assertIsOff()
        rule.onNodeWithText("Daily").assertIsSelected()
        rule.onNodeWithText("Weekly").performClick().assertIsSelected()
        rule.onNodeWithText("Save").assertIsEnabled()
        rule.onNodeWithText("When I get home").assertIsNotEnabled()
        rule.onNodeWithText("Urgent alarm").performClick().assertIsOn()
        rule.onNodeWithText("Weekly").assertIsSelected()
        rule.onNodeWithText("Urgent alarm").performClick().assertIsOff()
        rule.onNodeWithText("Weekly").assertIsSelected()
        rule.onNodeWithText("Daily").performClick()
        rule.onNodeWithText("Save").assertIsNotEnabled()
        rule.onNodeWithText("When I get home").performScrollTo().assertIsEnabled().performClick()
        rule.onNodeWithText("Where’s home?").assertIsDisplayed()
    }

    @Test fun oneTimeCallsCannotBeTurnedIntoRepeatingAlarms() {
        val item = ScheduledReminder(schedule().put("voice_call", true))
        rule.setContent { DotsTheme(DotPalettes.Sky) { ProfileReminders("demo", listOf(item), true) } }
        rule.onNodeWithText("Read").performClick()
        rule.onNodeWithText("One-time audio call.").assertExists()
        rule.onNodeWithText("Urgent alarm").assertDoesNotExist()
        rule.onNodeWithText("Daily").assertDoesNotExist()
    }
}
