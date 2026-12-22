package app.dotshermes.voice

import android.app.Application
import android.os.Looper
import app.dotshermes.data.AgentLink
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DialMicTest {
    @Test fun preselectedMuteSilencesFirstFrameAndReadSpanningUnmute() {
        val server = MockWebServer()
        val frames = LinkedBlockingQueue<ByteString>()
        val sockets = LinkedBlockingQueue<WebSocket>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { sockets.add(webSocket) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { frames.add(bytes) }
        }))
        var status: String? = CALL_CONNECTING
        val call = VoiceCall(RuntimeEnvironment.getApplication(), null, null) { status = it }
        val stop = java.util.concurrent.CountDownLatch(1)
        var reads = 0
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(buffer: ByteArray, start: Int, size: Int, blocking: Boolean): Int {
                    if (++reads == 2) call.muted = false
                    if (reads > 3) {
                        stop.await(12, SECONDS)
                        return 0
                    }
                    buffer.fill(47, start, start + size)
                    return size
                }
            }
        }
        try {
            server.start()
            call.start(AgentLink("local", server.url("/dots").toString(), "test", "remote"))
            val socket = requireNotNull(sockets.poll(5, SECONDS))
            call.muted = true
            assertEquals(0, reads)
            socket.send("""{"type":"ready"}""")
            val deadline = System.nanoTime() + SECONDS.toNanos(5)
            while (status == CALL_CONNECTING && System.nanoTime() < deadline) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertNull(status)
            repeat(2) { assertArrayEquals(ByteArray(960), frames.poll(5, SECONDS)?.toByteArray()) }
            assertArrayEquals(ByteArray(960) { 47 }, frames.poll(5, SECONDS)?.toByteArray())
        } finally {
            call.close()
            stop.countDown()
            ShadowAudioRecord.clearSource()
            server.shutdown()
        }
    }
}
