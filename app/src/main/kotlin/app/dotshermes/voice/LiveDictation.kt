package app.dotshermes.voice

import app.dotshermes.data.AgentLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal const val SAMPLE_RATE = 24_000
internal const val BYTES_PER_SECOND = SAMPLE_RATE * 2

/** One recording per socket. Never accept a preview or a partial upload as a saved draft. */
internal class LiveDictation private constructor(
    agent: AgentLink,
    private val preview: (String?) -> Unit,
) : WebSocketListener() {
    private val result = CompletableDeferred<String?>()
    private val partial = StringBuilder()
    @Volatile private var expectedBytes = -1L
    private val socket = client.newWebSocket(
        Request.Builder().url(agent.url.trim())
            .header("Authorization", "Bearer ${agent.token.trim()}")
            .header("X-Menaka-Dictation", "pcm24")
            .header("X-Menaka-Agent", requireNotNull(agent.remoteId))
            .build(), this
    )

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (result.isCompleted) return
        val event = runCatching { JSONObject(text) }.getOrNull()
        when {
            event == null -> fail(webSocket)
            event.has("delta") && partial.length < 100_000 -> {
                partial.append(event.optString("delta"))
                preview(partial.takeLast(480).toString())
            }
            event.has("final") && expectedBytes > 0 && event.optLong("bytes") == expectedBytes ->
                result.complete(event.optString("final").takeIf { it.isNotBlank() })
            else -> fail(webSocket)
        }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail(webSocket)
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail(webSocket)

    private fun fail(webSocket: WebSocket) {
        if (result.complete(null)) preview(null)
        webSocket.cancel()
    }

    fun send(data: ByteArray, size: Int) {
        if (result.isCompleted) return
        // Slow networks must never block microphone reads or grow an unbounded upload queue.
        if (socket.queueSize() > BYTES_PER_SECOND * 8 || !socket.send(data.toByteString(0, size))) fail(socket)
    }

    suspend fun finish(bytes: Long): String? {
        expectedBytes = bytes
        if (result.isCompleted || !socket.send("finish:$bytes")) return null
        return withTimeoutOrNull(12_000) { result.await() }
    }

    fun close() {
        result.complete(null)
        socket.cancel()
    }

    companion object {
        private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS)
            .followRedirects(false).build()

        fun connect(agent: AgentLink, preview: (String?) -> Unit): LiveDictation? =
            runCatching { LiveDictation(agent, preview) }.getOrNull()
    }
}
