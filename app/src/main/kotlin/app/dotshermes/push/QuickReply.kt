package app.dotshermes.push

import app.dotshermes.AppContainer
import app.dotshermes.data.gateway.GatewayProtocol
import app.dotshermes.data.model.MAIN_CHAT
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.UUID

/**
 * Actions lancées depuis une notification (réponse, feu vert), toujours vers l'agent [agent] qui a
 * écrit. Si l'app tourne et que cet agent est connecté, elles passent par sa socket ; sinon,
 * connexion éclair avec l'appairage mémorisé de cet agent. Agent inconnu (retiré entre-temps) : rien ne part.
 */
object QuickReply {
    private val client by lazy { OkHttpClient.Builder().pingInterval(25, java.util.concurrent.TimeUnit.SECONDS).build() }

    private val privateClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    }

    suspend fun sendToOwner(agent: String, text: String, id: String, onAck: (String) -> Unit = {}) =
        oneShot(agent, GatewayProtocol.message(id, text, MAIN_CHAT)) {
            val match = it.optString("type") == "ack" && it.optString("client_id") == id
            if (match) onAck(it.optString("id"))
            match
        }

    suspend fun send(agent: String, text: String, chat: String = MAIN_CHAT): Boolean {
        val link = AppContainer.agents.store.get(agent) ?: return false
        val repo = AppContainer.agents.repo(agent)
        repo.startSaved(link.config)
        val committed = CompletableDeferred<Boolean>()
        repo.sendTo(chat, text) { committed.complete(it) }
        return committed.await()
    }

    /** Approuver / refuser une commande : terminé quand le gateway confirme la résolution. */
    suspend fun answerApproval(agent: String, approvalId: String, approved: Boolean): Boolean {
        if (AppContainer.agents.store.get(agent) == null) return false
        if (AppContainer.agents.repo(agent).answerApprovalIfConnected(approvalId, approved)) return true
        return oneShot(agent, GatewayProtocol.approval(approvalId, approved)) {
            it.optString("type") == "approval_resolved" && it.optString("approval_id") == approvalId
        }
    }

    /**
     * Connexion éclair : `hello` sans rattrapage (last_seq immense, rien à rejouer), une trame,
     * puis attente de la trame de confirmation [done] avant de fermer.
     */
    suspend fun request(agent: String, frame: JSONObject, timeout: Long = 90000, expected: app.dotshermes.data.model.GatewayConfig? = null): JSONObject? {
        val ref = UUID.randomUUID().toString()
        var answer: JSONObject? = null
        oneShot(agent, frame.put("ref", ref).toString(), timeout, hello = false, expected = expected, privateInput = frame.optString("type") == "secret") {
            val match = it.optString("type") == "mobile_result" && it.optString("ref") == ref
            if (match) answer = it
            match
        }
        return answer
    }

    private suspend fun oneShot(agent: String, frame: String, timeout: Long = 15000, hello: Boolean = true,
                                expected: app.dotshermes.data.model.GatewayConfig? = null, privateInput: Boolean = false, done: (JSONObject) -> Boolean): Boolean {
        val config = AppContainer.agents.store.get(agent)?.config ?: return false
        if (expected != null && expected != config) return false
        val confirmed = CompletableDeferred<Boolean>()
        val request = Request.Builder().url(config.url).header("Authorization", "Bearer ${config.token}").build()
        val socket = (if (privateInput) privateClient else client).newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (hello)
                    webSocket.send(GatewayProtocol.hello(Long.MAX_VALUE / 2, foreground = false, pushToken = null))
                if (!webSocket.send(frame)) confirmed.complete(false)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val reply = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (done(reply)) confirmed.complete(true)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                confirmed.complete(false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                confirmed.complete(false)
            }
        })
        return try { withTimeoutOrNull(timeout) { confirmed.await() } ?: false } finally { socket.cancel() }
    }
}
