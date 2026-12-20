package app.dotshermes.places

import android.app.Application
import app.dotshermes.device.MessageDraft
import app.dotshermes.device.Channel
import app.dotshermes.device.PhoneSend
import com.google.android.gms.location.Geofence.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OneTimeMessageTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val places get() = Places(app)
    private val now = System.currentTimeMillis()
    private val point = Point(18.1, 73.2)
    private val monitor = Rule("one", PlaceCommand("home", task = "Pending message"), point,
        monitor = "paired", registered = now)
    private fun save(rule: Rule) {
        app.getSharedPreferences("local_places", 0).edit().putString("rule:${rule.id}", rule.encode()).commit()
    }

    @Test fun noMessageOrApprovalOnPhoneAndReportsBothDirections() {
        save(monitor)
        assertEquals(monitor, places.rules().single())
        val summary = places.summary().toString()
        assertTrue(summary.contains("one_time_send"))
        assertEquals("server", places.summary().getJSONArray("reminders").getJSONObject(0).getString("transition"))
        for (privateValue in listOf("recipient", "channel", "body", "proof", "approval", "delivery")) {
            assertFalse(monitor.encode().contains(privateValue))
        }
        val queue = mutableListOf<String>()
        fun fire(type: Int, trusted: Boolean = true) =
            places.deliver("one", type, now, now, trusted) { _, event, _ -> queue.add(event) }
        fire(GEOFENCE_TRANSITION_ENTER, false)
        assertTrue(queue.isEmpty())
        fire(GEOFENCE_TRANSITION_ENTER)
        fire(GEOFENCE_TRANSITION_DWELL)
        fire(GEOFENCE_TRANSITION_EXIT)
        assertEquals(listOf("enter", "dwell", "leave"), queue)
        places.clearMonitors("paired")
        fire(GEOFENCE_TRANSITION_DWELL)
        assertEquals(3, queue.size)
        assertTrue(places.rules().isEmpty())
    }

    @Test fun onlyTheReviewedReminderCanBeReplacedAndAServerMonitorCannotBeEdited() {
        val old = Rule("old", PlaceCommand("home", task = "Text a friend"), point)
        save(old)
        save(monitor)
        assertFalse(places.completeWatch("one", PlaceTarget(point, old.copy(point = Point(1.0, 2.0)))))
        assertEquals(2, places.rules().size)
        assertTrue(places.completeWatch("one", PlaceTarget(point, old)))
        assertEquals("one", places.rules().single().id)
        var changed = true
        places.add(old.command, point, "one") { changed = it }
        assertFalse(changed)
    }

    @Test fun outOfBandProofOnlyMatchesTheWaitingReview() = runBlocking {
        val valid = "a".repeat(64)
        val answer = PhoneSend.proof("test") { request ->
            val digest = request.getString("digest")
            assertEquals("9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08", digest)
            PhoneSend.receive(mapOf("digest" to "old", "proof" to "b".repeat(64)))
            for (value in listOf("invalid", valid, "c".repeat(64))) {
                PhoneSend.receive(mapOf("digest" to digest, "proof" to value))
            }
            JSONObject().put("status", "review")
        }
        assertEquals(valid, answer)
        assertNull(PhoneSend.proof("test") { JSONObject().put("status", "rejected") })
    }

    @Test @Suppress("DEPRECATION")
    fun serverAuthorizesOneExactSmsAndAndroidHandsItToTheSim() {
        val key = "a".repeat(64)
        val answer = """{"status":"sms","recipient":"+12025550101","body":"Reached 🏡","sim":1}"""
        val frame = JSONObject().put("answer", answer).put("proof", "535157facf2ecd73065dac08b0aee0dd96a2a3f0f18d260e2af63ec51891fabe")
        assertNull(PhoneSend.verifiedAnswer(key, "another-request", frame))
        val valid = PhoneSend.verifiedAnswer(key, "request-1", frame)
        assertNotNull(valid)
        assertNull(PhoneSend.verifiedAnswer(key, "request-1", frame.put("answer", answer.replace("Reached", "Other"))))
        val permission = android.Manifest.permission.SEND_SMS
        val service = org.robolectric.Shadows.shadowOf(android.telephony.SmsManager.getSmsManagerForSubscriptionId(1))
        org.robolectric.Shadows.shadowOf(app).denyPermissions(permission)
        assertEquals("rejected", PhoneSend.finish(app, valid))
        assertNull(service.lastSentTextMessageParams)
        org.robolectric.Shadows.shadowOf(app).grantPermissions(permission)
        org.robolectric.shadows.ShadowSubscriptionManager.setDefaultSmsSubscriptionId(2)
        assertEquals("rejected", PhoneSend.finish(app, valid))
        assertNull(service.lastSentTextMessageParams)
        org.robolectric.shadows.ShadowSubscriptionManager.setDefaultSmsSubscriptionId(1)
        assertEquals("submitted", PhoneSend.finish(app, valid))
        val submitted = org.robolectric.Shadows.shadowOf(android.telephony.SmsManager.getSmsManagerForSubscriptionId(1)).lastSentTextMessageParams
        assertEquals("+12025550101", submitted.destinationAddress)
        assertEquals("Reached 🏡", submitted.text)
    }

    @Test fun switchPendingSmsToWhatsApp() {
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        org.robolectric.Shadows.shadowOf(app.getSystemService(android.location.LocationManager::class.java))
            .setLocationEnabled(true)
        places.save("home", point)
        save(monitor)
        val draft = MessageDraft(Channel.whatsapp,
            "+12025550101", "Arrived", "", "arrive", "home", monitor.id)
        assertNotNull(places.target(draft.copy(replaceId = "")))
        assertNotNull("Switch is blocked even with a valid saved place and permissions", places.target(draft))
    }
}
