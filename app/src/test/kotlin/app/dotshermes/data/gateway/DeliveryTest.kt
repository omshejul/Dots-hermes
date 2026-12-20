package app.dotshermes.data.gateway

import android.app.Application
import app.dotshermes.data.model.Delivery
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeliveryTest {
    @Test fun historyNeedsAReceiptOrAnExplicitlyLinkedReply() {
        fun message(id: String, role: String = "user") = JSONObject()
            .put("type", "message").put("id", id).put("role", role).put("text", "hello")
        val rows = GatewayProtocol.toMessages(listOf(
            message("pending"),
            message("confirmed").put("read", true),
            message("old"),
            message("reply", "agent").put("turn", "old"),
            message("unanswered").put("read", false),
            message("check-in", "agent"),
        )).associateBy { it.id }
        assertEquals(Delivery.Sent, rows.getValue("pending").delivery)
        assertEquals(Delivery.Read, rows.getValue("confirmed").delivery)
        assertEquals(Delivery.Read, rows.getValue("old").delivery)
        assertEquals(Delivery.Sent, rows.getValue("unanswered").delivery)
    }
}
