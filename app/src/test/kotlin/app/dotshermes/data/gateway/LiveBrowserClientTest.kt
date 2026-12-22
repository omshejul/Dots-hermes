package app.dotshermes.data.gateway

import android.app.Application
import app.dotshermes.data.model.ScreenInput
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LiveBrowserClientTest {
    private val sent = mutableListOf<JSONObject>()
    private var visible = true
    private val client = LiveBrowserClient(enabled = { visible }) { sent.add(JSONObject(it)) }
    private val page get() = requireNotNull(client.view.value)
    private fun receive(epoch: Long = 0, grant: Boolean = false, data: String? = null, id: String = "demo",
                        ts: Long = 1, desktop: Boolean = false) {
        client.receive(JSONObject().put("type", if (data == null) "browser_active" else "browser_frame")
            .put("session", id).put("host", "test.example").put("control", grant).put("desktop", desktop)
            .put("epoch", epoch).put("ts", ts).put("data", data))
    }
    private fun take(): BrowserView {
        receive()
        client.watch("demo")
        receive(data = "AQ==")
        client.control(page, true)
        assertFalse(page.control)
        receive(epoch = 1, grant = true)
        assertTrue(page.control)
        assertNull(page.jpeg)
        receive(epoch = 1, grant = true, data = "AQ==", ts = 2)
        return page
    }

    @Test fun sameHostNavigationWaitsForAPictureFromTheCurrentEpoch() {
        val before = take()
        receive(epoch = 2, grant = true)
        val waiting = page
        assertNull(waiting.jpeg)
        assertFalse(client.input(before, ScreenInput.Tap(.2f, .3f)))
        assertFalse(client.input(waiting, ScreenInput.Key("Enter")))
        receive(epoch = 1, grant = true, data = "AQ==", ts = 3)
        assertNull(page.jpeg)
        receive(epoch = 2, grant = true, data = "Ag==", ts = 4)
        assertFalse(client.input(waiting, ScreenInput.Key("Enter")))
        assertTrue(client.input(page, ScreenInput.Tap(.4f, .6f)))
        assertEquals(1, sent.count { it.getString("type") == "browser_input" })
    }

    @Test fun typeLimitMatchesTheGatewayForNonBmpText() {
        val lease = take()
        val full = "🍎".repeat(1000)
        assertFalse(client.input(lease, ScreenInput.Type("")))
        assertFalse(client.input(lease, ScreenInput.Type(full + "x")))
        assertTrue(client.input(lease, ScreenInput.Type(full)))
        assertEquals(full, sent.last().getString("text"))
        assertEquals(1, sent.last().getInt("seq"))
    }

    @Test fun neverActWithoutWatchAndGrant() {
        receive()
        receive(grant = true, data = "AQ==")
        assertNull(page.jpeg)
        client.watch("wrong")
        assertTrue(sent.isEmpty())
        client.watch("demo")
        assertFalse(sent.single().getBoolean("takeover"))
        receive(grant = true, data = "AQ==")
        assertFalse(page.control)
        client.input(page, ScreenInput.Key("Enter"))
        client.control(page, true)
        client.input(page, ScreenInput.Type("test"))
        assertEquals(2, sent.size)
        assertTrue(sent.last().getBoolean("takeover"))
        assertTrue(sent.all { it.getString("type") == "browser_watch" })
    }

    @Test fun controlInputHasExactSessionAndSequenceAndHandbackBlocksImmediately() {
        val lease = take()
        client.input(lease, ScreenInput.Tap(.25f, .75f))
        client.input(lease, ScreenInput.Scroll(.2f, .2f, .5f))
        client.input(lease, ScreenInput.Type("query"))
        client.input(lease, ScreenInput.Key("Tab"))
        client.input(lease, ScreenInput.Viewport(true))
        val inputs = sent.filter { it.getString("type") == "browser_input" }
        assertEquals(listOf("click","scroll","type","key","viewport"), inputs.map { it.getString("action") })
        assertTrue(inputs.last().getBoolean("desktop"))
        inputs.forEachIndexed { index, packet ->
            assertEquals("demo", packet.getString("session"))
            assertEquals(index + 1, packet.getInt("seq"))
            assertEquals(1, packet.getInt("epoch"))
        }
        client.control(lease, false)
        assertTrue(page.releasing)
        assertFalse(sent.last().getBoolean("takeover"))
        assertTrue(sent.last().getBoolean("on"))
        client.input(lease, ScreenInput.Key("Enter"))
        receive(epoch = 2)
        assertFalse(page.control)
        assertFalse(page.releasing)
        client.input(lease, ScreenInput.Key("Enter"))
        assertEquals("browser_watch", sent.last().getString("type"))
    }

    @Test fun replacementStaleInputAndStaleFramesNeverCrossSessions() {
        val old = take()
        receive(epoch = 1, grant = true, data = "Ag==", ts = 4)
        receive(epoch = 1, grant = true, data = "AQ==", ts = 3)
        receive(epoch = 0, data = "Aw==", ts = 5)
        assertArrayEquals(byteArrayOf(2), page.jpeg)
        receive(id = "other")
        assertNull(page.jpeg)
        client.watch("other")
        receive(epoch = 3, grant = true, data = "Aw==", ts = 6)
        client.input(old, ScreenInput.Key("Enter"))
        client.stop("demo")
        assertEquals("other", page.page.session)
        assertTrue(sent.last().getBoolean("on"))
        assertNull(page.jpeg)
        receive(id = "")
        assertNull(client.page.value)
        assertNull(client.view.value)
    }

    @Test fun switchingAwayCannotUseOrStrandTheLease() {
        val lease = take()
        visible = false
        val count = sent.size
        client.input(lease, ScreenInput.Key("Tab"))
        assertEquals(count, sent.size)
        client.stop()
        assertEquals(count + 1, sent.size)
        assertFalse(sent.last().getBoolean("on"))
        assertNull(page.jpeg)
        client.watch("demo")
        assertEquals(count + 1, sent.size)
    }

    @Test fun closeReconnectAndViewportChangeDropStaleFramesAndControl() {
        val before = take()
        receive(epoch = 2, grant = true, desktop = true)
        assertNull(page.jpeg)
        client.input(before, ScreenInput.Key("Tab"))
        client.stop()
        assertFalse(sent.last().getBoolean("on"))
        assertFalse(page.control)
        assertNull(page.jpeg)
        client.reset()
        receive(epoch = 3, grant = true, data = "AQ==")
        assertNull(client.page.value)
        receive(epoch = 3, grant = true)
        client.watch("demo")
        assertFalse(page.control)
        assertFalse(sent.last().getBoolean("takeover"))
    }
}
