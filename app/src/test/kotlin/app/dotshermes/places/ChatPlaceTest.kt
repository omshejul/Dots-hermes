package app.dotshermes.places

import android.app.Application
import app.dotshermes.device.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatPlaceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val places get() = Places(app)
    private val point = Point(18.1, 73.2)
    private val sample = PlaceMatch("City Museum", "Pune, India", "museum", point)

    @Test fun exactSavedAndAliasesSkipSearchAndNeverMovePins() = runBlocking {
        places.save("home", point)
        places.save("work", point)
        places.save("city-museum", point)
        for ((input, key) in listOf("my house" to "home", "ghar" to "home", "my office" to "work",
                "City Museum" to "city-museum")) {
            assertEquals(ChatPlace(key, point), resolveChatPlace(app, input, { true },
                lookup = { error("Searched a saved pin") }, pick = { error("Unnecessary dialog") }))
        }
        assertEquals(3, places.names().size)
    }

    @Test fun requireUniqueVerifiedVenueAndLocality() = runBlocking {
        val name = "city museum, pune"
        val other = sample.copy(id = "another")
        assertEquals(ChatPlace(name, point), verifiedPlace(name, listOf(other.copy(address = "Paris"), sample)) { it })
        assertNull(verifiedPlace(name, listOf(other, sample)) { error("Ambiguous") })
        assertNull(verifiedPlace("city museum", listOf(sample)) { error("Only a name") })
        assertNull(verifiedPlace(name, listOf(sample)) { other })
        assertNull(verifiedPlace(name, listOf(sample)) { it.copy(address = "Paris") })
        assertNull(verifiedPlace(name, listOf(sample)) { it.copy(point = Point(Double.NaN, 0.0)) })
        assertEquals(ChatPlace(name, point), resolveChatPlace(app, name, { true },
            lookup = { verifiedPlace(it, listOf(sample)) { match -> match } }, pick = { error("Unnecessary map") }))
        assertTrue(places.names().isEmpty())
    }

    @Test fun personalPlacesAmbiguityAndOutageOnlyOpenMapIfCurrent() = runBlocking {
        val calls = mutableListOf<String>()
        for (name in listOf("home", "my office", "a location", "central station", "city museum")) {
            assertNull(resolveChatPlace(app, name, { true }, lookup = {
                assertTrue(it in listOf("central station", "city museum"))
                if (it == "central station") throw java.io.IOException()
                null
            }, pick = { calls.add(it); null }))
        }
        assertEquals(listOf("home", "work", "a location", "central station", "city museum"), calls)
        var current = true
        assertNull(resolveChatPlace(app, "city museum", { current }, lookup = { current = false; null },
            pick = { error("Stale picker") }))
    }

    private val monitor = Rule("one", PlaceCommand("home", task = "Pending message"), point,
        monitor = "paired", registered = System.currentTimeMillis())
    private val request = MessageDraft(Channel.whatsapp, "", "", "", "switch")
    private fun setupMonitor() {
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        shadowOf(app.getSystemService(android.location.LocationManager::class.java)).setLocationEnabled(true)
        app.getSharedPreferences("local_places", 0).edit().putString("rule:one", monitor.encode()).commit()
        places.save("home", point)
    }
    private fun pending() = JSONObject().put("id", "one").put("version", "original")
        .put("channel", "sms").put("recipient", "+12025550101").put("subject", "").put("body", "Reached 🏡")
        .put("place", "home").put("delivery", "arrive").put("status", "pending")

    @Test fun channelOnlySwitchRecoversOriginalEvenForWrongToolArguments() = runBlocking {
        setupMonitor()
        for (args in listOf(request, request.copy(delivery = "leave", place = "work", body = "wrong", replaceId = "one"))) {
            val result = planSchedule(app, "paired", args, { true }, { ids, _, _, _, _ ->
                assertEquals(listOf("one"), ids)
                pending()
            }) {
                assertEquals("original", it.version)
                assertEquals(monitor, it.target.replace)
                assertEquals("Send “Reached 🏡” to +12025550101 via WhatsApp instead of SMS when you get home?", it.question())
                issue("cancelled")
            }
            assertEquals("cancelled", result.getString("error"))
            assertEquals(listOf(monitor), places.rules())
        }
    }

    @Test fun staleOrAmbiguousSwitchCannotBecomeAnotherSend() = runBlocking {
        setupMonitor()
        for (status in listOf("closed", "ambiguous", "unavailable")) {
            val result = planSchedule(app, "paired", request, { true },
                { _, _, _, _, _ -> JSONObject().put("status", status) }) { error("Unexpected approval") }
            assertEquals(status, result.getString("error"))
        }
        val failed = planSchedule(app, "paired", request, { true },
            { _, _, _, _, _ -> pending().put("place", "elsewhere") }) { error("Mismatched fence") }
        assertEquals("switch_protocol_mismatch", failed.getString("error"))
        places.save("home", Point(19.0, 73.0))
        val result = planSchedule(app, "paired", request, { true },
            { _, _, _, _, _ -> pending() }) { error("Moved pin") }
        assertEquals("stale", result.getString("error"))
        assertEquals(listOf(monitor), places.rules())
    }

    @Test fun missingAccessHasSpecificOutcome() = runBlocking {
        setupMonitor()
        shadowOf(app).denyPermissions(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val result = planSchedule(app, "paired", request, { true },
            { _, _, _, _, _ -> pending() }) { error("No background permission") }
        assertEquals("location_permission", result.getString("error"))
    }
}
