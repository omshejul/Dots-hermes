package app.dotshermes.push

import android.app.Application
import android.app.TimePickerDialog
import android.content.DialogInterface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.dotshermes.AppContainer
import app.dotshermes.places.Places
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h742dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReminderScreenTest {
    @get:Rule val rule = createComposeRule()
    private val item = DueReminder("one", "Reminder: Call the university\nThe office closes in 40 minutes.\nCan you call now?", "demo",
        checkin = """{"question":"Can you call now?","options":["I’ll do it","Already called"]}""")
    private val replies = mutableListOf<String>()
    private val delays = mutableListOf<Pair<Long, String>>()
    private val actions = mutableListOf<String>()
    private val observations = mutableListOf<String>()
    private val feedback = mutableListOf<HapticFeedbackType>()
    private val haptics = object : HapticFeedback {
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { feedback += hapticFeedbackType }
    }

    private fun show(reminder: DueReminder = item, fontScale: Float = 1f, save: suspend () -> Boolean = { true }) {
        val look = DotAppearance(palette = DotPalettes.Bubblegum)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale), LocalHapticFeedback provides haptics) {
                DotsTheme(look.palette, dark = true) {
                    ReminderChat(reminder, look, { replies.add(it); save() },
                        { until, text -> delays.add(until to text); save() }, { observations.add(it) }) { actions.add(it) }
                }
            }
        }
    }

    @Test fun quickReplySendsTheChoiceOnceAndWaitsForSave() {
        val saved = CompletableDeferred<Boolean>()
        show { saved.await() }
        rule.onNodeWithText("Call the university").assertIsDisplayed()
        rule.onNodeWithText("The office closes in 40 minutes. Can you call now?").assertIsDisplayed()
        rule.onNodeWithText("I’ll do it").assertIsDisplayed()
        rule.onNodeWithText("Already called").performTouchInput { doubleClick() }
        rule.onNodeWithText("I’ll do it").assertIsNotEnabled()
        rule.onNodeWithText("When I get home").assertIsNotEnabled()
        rule.runOnIdle {
            assertEquals(listOf("Already called"), replies)
            assertTrue(actions.isEmpty())
            assertTrue(delays.isEmpty())
            saved.complete(true)
        }
        rule.runOnIdle {
            assertEquals(listOf("close"), actions)
            assertTrue(observations.isEmpty())
        }
    }

    @Test fun failedSaveRetainsDraftForRetry() {
        show(item.copy(body = "Call the university", checkin = "invalid")) { replies.size > 1 }
        rule.onNodeWithText("Reply").performClick()
        val input = rule.onNode(hasSetTextAction())
        input.assertIsFocused().performTextInput("  ")
        rule.onNodeWithContentDescription("Send").assertIsNotEnabled()
        input.performTextReplacement("Call after the meeting")
        rule.onNodeWithContentDescription("Send").performClick()
        rule.onNodeWithText("Couldn’t save. Try again.").assertIsDisplayed()
        assertTrue(actions.isEmpty())
        input.assertTextContains("Call after the meeting").performImeAction()
        rule.runOnIdle {
            assertEquals(listOf("Call after the meeting", "Call after the meeting"), replies)
            assertEquals(listOf("close"), actions)
            assertTrue(observations.isEmpty())
        }
    }

    @Test fun cancelSnoozeThenCloseSendsNothing() {
        show()
        rule.onNode(hasSetTextAction()).performTextInput("Draft")
        rule.onNodeWithText("Remind me in…").performClick()
        rule.onNodeWithContentDescription("Cancel").performClick()
        rule.onNode(hasSetTextAction()).assertTextContains("Draft")
        rule.onNodeWithContentDescription("Close").performClick()
        rule.runOnIdle {
            assertEquals(listOf("close"), actions)
            assertTrue(replies.isEmpty() && delays.isEmpty())
            assertEquals(listOf("reminder_closed"), observations)
        }
    }

    @Test fun presetUsesTapTimeAndQueuesOneSnooze() {
        show()
        rule.runOnIdle { assertTrue(feedback.isEmpty()) }
        rule.onNodeWithText("Remind me in…").performClick()
        for (label in listOf("5 minutes", "15 minutes", "30 minutes", "1 hour", "Custom time")) {
            rule.onNodeWithText(label).assertIsDisplayed()
        }
        val earliest = System.currentTimeMillis() + 900_000
        rule.onNodeWithText("15 minutes").performClick()
        rule.runOnIdle {
            val (until, text) = delays.single()
            assertTrue(until in earliest..(System.currentTimeMillis() + 900_000))
            assertEquals("Remind me in 15 minutes.", text)
            assertEquals(listOf("close"), actions)
            assertTrue(replies.isEmpty())
            assertEquals(listOf("reminder_snoozed"), observations)
            assertEquals(List(2) { HapticFeedbackType.TextHandleMove }, feedback)
        }
    }

    @Test fun failedSnoozeRecordsNothing() {
        show { false }
        rule.onNodeWithText("Remind me in…").performClick()
        rule.onNodeWithText("5 minutes").performClick()
        rule.onNodeWithText("Couldn’t save. Try again.").assertIsDisplayed()
        assertTrue(observations.isEmpty())
    }

    @Test fun cancellingHomeSetupKeepsTheReminderAndDraft() {
        show()
        rule.onNode(hasSetTextAction()).performTextInput("Draft")
        rule.onNodeWithText("When I get home").performScrollTo().performClick()
        rule.onNodeWithText("Where’s home?").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNode(hasSetTextAction()).assertTextContains("Draft")
        rule.onNodeWithText("Remind me in…").assertIsEnabled()
        assertTrue(replies.isEmpty() && delays.isEmpty() && actions.isEmpty() && observations.isEmpty())
    }

    @Test fun inAppReminderWaitsForResumeAndKeepsHomeSetupThroughSettings() {
        val app = RuntimeEnvironment.getApplication()
        AppContainer.init(app)
        shadowOf(app).denyPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).setIsInteractive(true)
        shadowOf(app.getSystemService(android.app.KeyguardManager::class.java)).setKeyguardLocked(false)
        app.getSharedPreferences("local_places", 0).edit().putString("name:home", "18.1,73.2").apply()
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val look = DotAppearance(palette = DotPalettes.Bubblegum)
        AppContainer.inForeground = true
        try {
            rule.runOnUiThread {
                owner.lifecycle.currentState = Lifecycle.State.STARTED
                DueReminders.deliver(app, item)
            }
            rule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    DotsTheme(look.palette, dark = true) { DueReminders.Present(look) }
                }
            }
            rule.onNodeWithText("Call the university").assertDoesNotExist()
            rule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            rule.onNode(hasSetTextAction()).performTextInput("Draft")
            rule.onNodeWithText("When I get home").performScrollTo().performClick()
            rule.onNodeWithText("Allow precise location").assertIsEnabled()
            rule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
            rule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            rule.onNodeWithText("Arriving at Home").assertIsDisplayed()
            rule.onNodeWithText("Cancel").performClick()
            rule.onNode(hasSetTextAction()).assertTextContains("Draft")
            rule.onNodeWithText("When I get home").assertIsEnabled()
            assertTrue(Places(app).rules().isEmpty())
        } finally {
            DueReminders.clear(item)
            AppContainer.inForeground = false
        }
    }

    @Test fun groupedRemindersOfferWorkWithoutMarkingAnythingDone() {
        show(item.copy(group = true, checkin = ""))
        rule.onNodeWithText("When I get home").performScrollTo().assertIsDisplayed()
        rule.onNodeWithContentDescription("Other arrival places").performClick()
        rule.onNodeWithText("When I reach work").performClick()
        rule.onNodeWithText("Where do you work?").assertIsDisplayed()
        assertEquals(List(2) { HapticFeedbackType.TextHandleMove }, feedback)
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Mark all done").assertIsEnabled()
        assertTrue(actions.isEmpty() && observations.isEmpty())
    }

    @Test fun locationReminderCanUseAnotherSavedPlaceAndRetainsDetailsDuringSetup() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION)
        app.getSharedPreferences("local_places", 0).edit().putString("name:studio", "18.1,73.2").apply()
        show(item.copy(place = "Leaving work"))
        rule.onNodeWithContentDescription("Other arrival places").performScrollTo().performClick()
        rule.onNodeWithText("When I reach Studio").performClick()
        rule.onNodeWithText("Arriving at Studio").assertIsDisplayed()
        rule.onNodeWithText("The office closes in 40 minutes.").assertIsDisplayed()
        rule.onNodeWithText("Allow precise location").assertIsEnabled()
        rule.onNodeWithText("Urgent alarm").assertDoesNotExist()
        rule.onNodeWithText("Cancel").performClick()
        assertTrue(actions.isEmpty() && observations.isEmpty())
    }

    @Test fun onlyExplicitGroupActionsContributeToRoutine() {
        show(item.copy(group = true))
        rule.onNodeWithText("Open chat").performClick()
        rule.onNodeWithText("Tomorrow").performClick()
        rule.onNodeWithText("In 2 hours").performClick()
        rule.onNodeWithText("Mark all done").performClick()
        assertEquals(listOf("reminder_later", "reminder_later", "reminder_done"), observations)
    }

    @Test fun customMidnightMeansTomorrow() {
        show()
        rule.onNodeWithText("Remind me in…").performClick()
        rule.onNodeWithText("Custom time").performClick()
        rule.runOnIdle {
            val picker = ShadowDialog.getLatestDialog() as TimePickerDialog
            picker.updateTime(0, 0)
            picker.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        }
        rule.runOnIdle {
            val midnight = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant()
            assertEquals(midnight.toEpochMilli() to "Remind me tomorrow at 12:00 am.", delays.single())
            assertEquals(listOf("close"), actions)
        }
    }

    @Test @Config(qualifiers = "w320dp-h568dp-mdpi")
    fun longReminderAndFourChoicesScrollAboveComposer() {
        show(item.copy(body = "Call the university\n" + "Ask for the application form. ".repeat(25),
            checkin = """{"question":"Can you call now?","options":["Yes","No","Already called","I’ll ask my colleague"]}"""),
            fontScale = 1.5f)
        rule.onNodeWithText("Call the university").assertIsDisplayed()
        rule.onNodeWithText("I’ll ask my colleague").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Remind me in…").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("When I get home").performScrollTo().assertIsDisplayed()
        rule.onNode(hasSetTextAction()).assertIsDisplayed()
        rule.onNodeWithContentDescription("Close").assertIsDisplayed()
    }
}
