package app.dotshermes.data.gateway

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import app.dotshermes.R
import app.dotshermes.attach.ImportedFile
import app.dotshermes.attach.MAX_ATTACHMENT_BYTES
import app.dotshermes.data.ChatRepository
import app.dotshermes.data.toolLabel
import app.dotshermes.data.model.ActivitySnapshot
import app.dotshermes.data.model.UsageWindow
import app.dotshermes.data.model.AgentActivity
import app.dotshermes.data.model.AgentProfile
import app.dotshermes.data.model.ApprovalStatus
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.data.model.CronAction
import app.dotshermes.data.model.Delivery
import app.dotshermes.data.model.GatewayConfig
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.ScreenInput
import app.dotshermes.data.model.ScreenState
import app.dotshermes.data.model.Sender
import app.dotshermes.data.model.SendFailure
import app.dotshermes.data.model.SubDot
import app.dotshermes.data.model.SubDotDraft
import app.dotshermes.data.model.ToolCall
import app.dotshermes.data.webpair.WebSession
import app.dotshermes.data.webpair.WebTokenResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import app.dotshermes.device.DeviceAccess
import app.dotshermes.device.RoutineFeedback
import app.dotshermes.device.RoutineLog
import app.dotshermes.device.DraftReview
import app.dotshermes.device.SecretPrompt
import app.dotshermes.device.secretName
import app.dotshermes.device.ChatConsent
import app.dotshermes.device.PhoneSend
import app.dotshermes.device.planSchedule
import app.dotshermes.device.MessageDraft
import app.dotshermes.device.issue
import app.dotshermes.push.BatteryCare
import app.dotshermes.push.inUse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "GatewayChat"
private val ReconnectBackoffMs = longArrayOf(1_000, 2_000, 5_000, 10_000, 30_000)

/** L'agent servi par un gateway : identifiant stable (routage des push) et nom de son profil Hermes. */
data class ServerAgent(val id: String, val name: String)

/** Tout ce que l'app sait d'une conversation (dot principal ou sous-dot). */
private data class ChatData(
    val messages: List<ChatMessage> = emptyList(),
    val tools: List<ToolCall> = emptyList(),
    val activity: AgentActivity = AgentActivity.Idle,
    val hasOlder: Boolean = false,
    val oldestSeq: Long = 0,
    /** Première page reçue ; sinon elle est demandée à l'ouverture de la conversation. */
    val loaded: Boolean = false,
    val loadingOlder: Boolean = false,
    /** Salon de groupe : sous-dots invités ; chaque message tapé ici leur est soumis. */
    val room: List<String> = emptyList(),
    /** Sous-dot qui parle en ce moment dans le salon (trame `activity`) ; null : le dot lui-même. */
    val speaker: String? = null,
)

/**
 * Client WebSocket du plugin « dots » du gateway Hermes (docs/protocole-gateway.md).
 *
 * Une seule socket pour toutes les conversations : chaque événement porte sa `chat`, rangé dans
 * [chats] ; les flux publics (`messages`, `tools`…) décrivent la conversation affichée ([activeChat]).
 * Le gateway est la source de vérité : à chaque (re)connexion, `hello` rejoue ce qui a été manqué
 * depuis [lastSeq], et les messages tapés hors ligne partent dès le `welcome`.
 */
class GatewayChatRepository(
    /** Pour les messages de statut et d'erreur, dans la langue du téléphone. */
    private val context: Context,
    private val scope: CoroutineScope,
    /** Où ranger les vocaux et pièces jointes téléchargés depuis le gateway (cache : rechargeables). */
    private val audioCacheDir: File,
    /** Une demande de feu vert a été tranchée (ici ou ailleurs) : sa notification peut partir. */
    private val onApprovalResolved: (approvalId: String) -> Unit = {},
    private val client: OkHttpClient = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).build(),
    private val localAgent: String = app.dotshermes.data.AgentStore.PRIMARY_ID,
) : ChatRepository {

    internal val previews = LinkPreviews(context.getSharedPreferences("link-previews-$localAgent", Context.MODE_PRIVATE), scope) {
        LocalLinkPreview.load(context, it)
    }

    private val _scheduled = MutableStateFlow<List<ScheduledReminder>?>(null)
    val scheduled = _scheduled.asStateFlow()

    override val profile: StateFlow<AgentProfile> =
        MutableStateFlow(AgentProfile(name = "Menaka", tagline = context.getString(R.string.profile_tagline_gateway))).asStateFlow()

    /** Identité annoncée par le gateway dans `welcome` (plugin 1.2+) ; null avant, ou avec un plugin plus ancien. */
    private val _serverAgent = MutableStateFlow<ServerAgent?>(null)
    val serverAgent: StateFlow<ServerAgent?> = _serverAgent.asStateFlow()

    private val _connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    private val chats = MutableStateFlow(mapOf(MAIN_CHAT to ChatData()))
    private val _activeChat = MutableStateFlow(MAIN_CHAT)
    override val activeChat: StateFlow<String> = _activeChat.asStateFlow()

    private fun <T> ofActive(pick: (ChatData) -> T): StateFlow<T> =
        combine(chats, _activeChat) { all, active -> pick(all[active] ?: ChatData()) }
            .stateIn(scope, SharingStarted.Eagerly, pick(ChatData()))

    // Edits carry only the ID. Remember the latest live reply, never a row loaded from history.
    private var liveReplyId: String? = null
    private val _replyExpressions = MutableSharedFlow<String>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val replyExpressions = _replyExpressions.asSharedFlow()

    internal val receipts = app.dotshermes.push.ChatReceipts(context, localAgent, scope)
    internal val chatSearch = ChatSearch(receipts.hidden) { frame ->
        !retired && shown && foreground && _activeChat.value == MAIN_CHAT &&
            config?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL &&
            (_connection.value as? ConnectionState.Connected)?.online == true && socket?.send(frame) == true
    }
    internal val memoryFiles = MemoryFiles(enabled = {
        val link = app.dotshermes.AppContainer.agents.store.get(localAgent)
        !retired && foreground && context.inUse() && activeMainChat() &&
            !app.dotshermes.AppContainer.chatRepository.isDemo &&
            link != null && link.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL && link.config == config &&
            !link.remoteId.isNullOrBlank() && link.remoteId == _serverAgent.value?.id &&
            (_connection.value as? ConnectionState.Connected)?.online == true
    }) { frame -> socket?.send(frame) == true }
    override val messages: StateFlow<List<ChatMessage>> =
        combine(chats, _activeChat, receipts.hidden) { all, chat, hidden ->
            val rows = all[chat]?.messages.orEmpty()
            if (hidden.isEmpty()) rows else rows.filterNot { "$chat:${it.seq}" in hidden }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    override val tools: StateFlow<List<ToolCall>> = ofActive { it.tools }
    override val activity: StateFlow<AgentActivity> = ofActive { it.activity }
    // A page may consist solely of tools or hidden messages. Its cursor still advances.
    internal val oldestSeq: StateFlow<Long> = ofActive { it.oldestSeq }
    override val hasOlder: StateFlow<Boolean> = ofActive { it.hasOlder }
    override val room: StateFlow<List<String>> = ofActive { it.room }
    override val speaker: StateFlow<String?> = ofActive { it.speaker }

    override val chatActivity: StateFlow<Map<String, AgentActivity>> =
        chats.map { all -> all.mapValues { it.value.activity } }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override val unread: StateFlow<Map<String, Int>> = receipts.counts

    private val _dots = MutableStateFlow<List<SubDot>>(emptyList())
    override val dots: StateFlow<List<SubDot>> = _dots.asStateFlow()

    /** Création en cours : la conversation du nouveau dot s'ouvre dès que le gateway la confirme. */
    @Volatile private var pendingDotRef: String? = null

    @Volatile private var foreground = true
    @Volatile private var consent: ChatConsent? = null
    private var lastDraftTurn: String? = null
    private val deviceRequest = Mutex()

    /** Cet agent est celui affiché (voir [setShown]). */
    @Volatile private var shown = true

    fun setShown(shown: Boolean) {
        if (!shown) browser.stop()
        this.shown = shown
    }

    internal val browser = LiveBrowserClient(enabled = { foreground && activeMainChat() }) { frame ->
        !retired && config?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL &&
            socket?.send(frame) == true
    }
    @Volatile private var pushToken: String? = null

    private val _screen = MutableStateFlow(ScreenState())
    override val screen: StateFlow<ScreenState> = _screen.asStateFlow()

    private val _activitySnapshot = MutableStateFlow<ActivitySnapshot?>(null)
    override val activitySnapshot: StateFlow<ActivitySnapshot?> = _activitySnapshot.asStateFlow()

    private val _usage = MutableStateFlow<UsageWindow?>(null)
    override val usage: StateFlow<UsageWindow?> = _usage.asStateFlow()

    /** Le flux d'écran est demandé : à renvoyer après une reconnexion. */
    @Volatile private var watchingScreen = false

    /** Téléchargements de vocaux et pièces jointes en cours, par identifiant distant. */
    private class Download(val ticket: MessageContent.File? = null) {
        val result = CompletableDeferred<ByteArray?>()
    }
    private val audioRequests = ConcurrentHashMap<String, Download>()
    // Keep each agent isolated under the existing read-grant FileProvider root.
    private val ticketDir = File(context.cacheDir, "voice/tickets/$localAgent")
    private val ticketLock = Mutex()
    private var ticketCleanup: Job? = null

    /** Jetons web demandés (appairage d'un navigateur), par `ref` : la réponse `web_token` la reprend. */
    private val webTokenRequests = ConcurrentHashMap<String, CompletableDeferred<WebTokenResult>>()

    /** Navigateurs appairés avec cet agent ; null tant que la liste n'a pas été demandée ([requestWebSessions]). */
    private val _webSessions = MutableStateFlow<List<WebSession>?>(null)
    val webSessions: StateFlow<List<WebSession>?> = _webSessions.asStateFlow()

    @Volatile private var config: GatewayConfig? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var lastSeq = 0L
    @Volatile private var helloSentAt = 0L
    private var attempt = 0
    private var reconnectJob: Job? = null

    /** Issue de la première connexion : "" si `welcome` reçu, sinon le message d'erreur. */
    @Volatile private var firstOutcome: CompletableDeferred<String>? = null

    // The disk snapshot, replay, outgoing commits and receipts share a single ordering.
    // Nothing on this dispatcher waits for a network round trip.
    private val serial = Dispatchers.IO.limitedParallelism(1)
    @Volatile private var local: LocalChat? = null
    @Volatile private var revision = 0L
    private var handshake: Job? = null
    @Volatile private var sending: Pair<WebSocket, String>? = null
    private var receiptTimeout: Job? = null
    private var reactionRetry: Job? = null
    private var reactionReceipts = false
    private val sentReactions = mutableSetOf<String>()
    @Volatile private var retired = false

    @Synchronized internal fun startSaved(link: GatewayConfig) {
        if (retired || config != null || _connection.value is ConnectionState.Failed) return
        config = link
        _connection.value = ConnectionState.Connecting(context.getString(R.string.gateway_connecting))
        scope.launch(serial) {
            if (config !== link) return@launch
            try {
                val disk = LocalChat.open(context, localAgent, link)
                local = disk
                expireTickets()
                val meta = disk.restore()
                val dots = GatewayProtocol.toDots(meta.optJSONArray("dots"))
                lastSeq = meta.optLong("seq")
                revision = meta.optLong("revision")
                (listOf(MAIN_CHAT) + dots.map { it.id }).forEach { chat ->
                    val page = disk.page(chat)
                    if (page.getJSONArray("events").length() > 0 || chat == MAIN_CHAT && lastSeq > 0)
                        onHistoryPage(page)
                }
                onDots(dots)
                val pending = disk.pending()
                pending.forEach { item -> updateMessages(item.chat) { it + disk.decode(item) } }
                if (disk.hasWork()) scheduleDelivery(restoring = true)
            } catch (e: Exception) {
                Log.e(TAG, "Local restore unavailable", e)
                lastSeq = 0
            }
            if (config === link) try {
                open(link)
            } catch (_: IllegalArgumentException) {
                config = null
                _connection.value = ConnectionState.Failed(context.getString(R.string.gateway_error_invalid_url))
            }
        }
    }

    internal fun forget(link: GatewayConfig) {
        retired = true
        chatSearch.reset()
        previews.forget()
        scope.launch(serial) {
            expireTickets(clear = true)
            LocalChat.open(context, localAgent, link).forget()
        }
    }

    override suspend fun connect(config: GatewayConfig) {
        closeSocket()
        this.config = config
        local = LocalChat.open(context, localAgent, config)
        revision = 0
        lastSeq = 0
        attempt = 0
        resetChats()
        _connection.value = ConnectionState.Connecting(context.getString(R.string.gateway_connecting))
        val outcome = CompletableDeferred<String>().also { firstOutcome = it }
        try {
            withContext(serial) {
                if (this@GatewayChatRepository.config === config) {
                    // Explicit pairing can replace the server behind this agent slot.
                    expireTickets(clear = true)
                    open(config)
                }
            }
        } catch (e: IllegalArgumentException) {
            outcome.complete(context.getString(R.string.gateway_error_invalid_url))
        }
        val error = withTimeoutOrNull(15_000) { outcome.await() } ?: context.getString(R.string.gateway_error_timeout)
        firstOutcome = null
        if (error.isNotEmpty()) {
            this.config = null
            closeSocket()
            _connection.value = ConnectionState.Failed(error)
        }
    }

    override fun disconnect() {
        config = null
        closeSocket()
        firstOutcome?.complete(context.getString(R.string.gateway_error_cancelled))
        resetChats()
        _connection.value = ConnectionState.Disconnected
    }

    private fun resetChats() {
        previews.reset()
        chatSearch.reset()
        chats.value = mapOf(MAIN_CHAT to ChatData())
        _activeChat.value = MAIN_CHAT
        _dots.value = emptyList()
    }

    // -- Conversations ------------------------------------------------------------------------------

    /** Conversation demandée avant que la liste des dots soit connue (ouverture depuis une notification). */
    @Volatile private var requestedChat: String? = null

    override fun selectChat(chat: String) {
        if (chat != MAIN_CHAT && _dots.value.none { it.id == chat }) {
            requestedChat = chat
            return
        }
        requestedChat = null
        if (chat != MAIN_CHAT) browser.stop()
        _activeChat.value = chat
        requestFirstPage(chat)
    }

    /** Première ouverture d'une conversation : sa page la plus récente. */
    private fun requestFirstPage(chat: String) {
        val data = chats.value[chat] ?: ChatData()
        if (data.loaded || data.loadingOlder) return
        val ws = socket ?: return
        updateChat(chat) { it.copy(loadingOlder = true) }
        ws.send(GatewayProtocol.historyPage(0, chat))
    }

    override fun setRoom(dots: List<String>) {
        if (dots.isNotEmpty()) browser.stop()
        val chat = _activeChat.value
        val known = _dots.value.mapTo(HashSet()) { it.id }
        updateChat(chat) { it.copy(room = dots.distinct().filter { id -> id in known && id != chat }) }
    }

    override fun createDot(draft: SubDotDraft) {
        val ref = UUID.randomUUID().toString()
        pendingDotRef = ref
        socket?.send(GatewayProtocol.dotCreate(ref, draft))
    }

    override fun updateDot(id: String, draft: SubDotDraft) {
        socket?.send(GatewayProtocol.dotUpdate(id, draft))
    }

    private val clearRequests = ConcurrentHashMap<String, CompletableDeferred<String>>()

    override suspend fun clearMain(fresh: Boolean): String {
        val ws = socket ?: return "offline"
        if (_connection.value !is ConnectionState.Connected || _activeChat.value != MAIN_CHAT) return "offline"
        if (chats.value[MAIN_CHAT]?.messages?.any { it.sender == Sender.User && it.remoteId == null } == true) return "busy"
        val ref = UUID.randomUUID().toString()
        val reply = CompletableDeferred<String>()
        clearRequests[ref] = reply
        try {
            val frame = JSONObject().put("type", "clear_main").put("ref", ref)
                .put("mode", if (fresh) "fresh" else "history").put("seq", lastSeq)
            if (!ws.send(frame.toString())) return "offline"
            return withTimeoutOrNull(15_000) { reply.await() } ?: "unknown"
        } finally {
            clearRequests.remove(ref)
        }
    }

    private val forgetRequests = ConcurrentHashMap<String, CompletableDeferred<ForgetReply>>()

    /** Older gateways never announce it. Then only this phone can hide a message. */
    @Volatile internal var canForget = false
        private set

    /** Preview without [confirm]. Passing back the previewed sequences deletes exactly those. */
    internal suspend fun forget(ids: List<String>, confirm: List<Long>? = null): ForgetReply {
        val ws = socket ?: return ForgetReply("offline")
        if ((_connection.value as? ConnectionState.Connected)?.online != true) return ForgetReply("offline")
        val ref = UUID.randomUUID().toString()
        val reply = CompletableDeferred<ForgetReply>()
        forgetRequests[ref] = reply
        try {
            val frame = JSONObject().put("type", "forget").put("ref", ref).put("ids", org.json.JSONArray(ids))
            if (confirm != null) frame.put("confirm", org.json.JSONArray(confirm))
            if (!ws.send(frame.toString())) return ForgetReply("offline")
            return withTimeoutOrNull(15_000) { reply.await() } ?: ForgetReply("unknown")
        } finally {
            forgetRequests.remove(ref)
        }
    }

    private fun forgotten(seqs: List<Long>, ids: Set<String>) {
        if (seqs.isEmpty()) return
        val gone = seqs.toHashSet()
        // Keep the number hidden too, in case an older page or a download is already on its way.
        gone.forEach { if (!forgotten(it)) receipts.deleteForMe(MAIN_CHAT, it) }
        for (kind in listOf("pins", "stars")) {
            val marks = receipts.marks(MAIN_CHAT, kind)
            if (marks.any { it in ids }) receipts.saveMarks(MAIN_CHAT, kind, marks - ids)
        }
        updateChat(MAIN_CHAT) { chat ->
            chat.copy(messages = chat.messages.filterNot { it.seq in gone }, tools = chat.tools.filterNot { it.seq in gone })
        }
        // Downloads are named after the message, tickets after its number.
        audioCacheDir.listFiles().orEmpty().forEach { if (it.isFile && it.name.take(32) in ids) it.delete() }
        ticketDir.listFiles().orEmpty().forEach { file ->
            if (file.name.substringAfter('-').substringBefore('-').toLongOrNull() in gone) file.delete()
        }
        chatSearch.reset()
        // Nothing left on this page. Older messages may still be on the server.
        val chat = chats.value[MAIN_CHAT] ?: return
        if (chat.loaded && chat.messages.none { it.seq != null } && chat.tools.isEmpty())
            updateChat(MAIN_CHAT) { it.copy(loaded = false, loadingOlder = false, oldestSeq = 0L) }
    }

    private fun forgotten(seq: Long?) = "$MAIN_CHAT:$seq" in receipts.hidden.value

    override fun deleteDot(id: String) {
        socket?.send(GatewayProtocol.dotDelete(id))
    }

    // -- Envoi --------------------------------------------------------------------------------------

    override fun send(text: String, replyTo: String?) = enqueue(_activeChat.value, MessageContent.Text(text), replyTo = replyTo)

    internal fun sendTyped(chat: String, text: String, visible: String?, replyTo: String? = null, dismissPreview: Boolean = false, saved: (Boolean) -> Unit) =
        enqueue(chat, MessageContent.Text(text), saved, visibleReview = visible, replyTo = replyTo, dismissPreview = dismissPreview)

    internal fun sendTo(chat: String, text: String, saved: (Boolean) -> Unit = {}) =
        enqueue(chat, MessageContent.Text(text), saved)

    override fun sendVoice(file: File, durationMs: Long, waveform: List<Float>) =
        enqueue(_activeChat.value, MessageContent.Voice(durationMs, waveform, localPath = file.path))

    override fun sendFile(file: File, name: String, mime: String, caption: String, replyTo: String?) =
        enqueue(_activeChat.value, MessageContent.File(name, mime, file.length(), localPath = file.path, caption = caption), replyTo = replyTo)

    internal fun sendAttachment(chat: String, file: File, name: String, mime: String, caption: String,
                                replyTo: String? = null, dismissPreview: Boolean = false, saved: (Boolean) -> Unit) =
        enqueue(chat, MessageContent.File(name, mime, file.length(), file.path, caption), saved, replyTo = replyTo, dismissPreview = dismissPreview)

    internal fun sendAlbum(photos: List<File>, caption: String, replyTo: String? = null, dismissPreview: Boolean = false, saved: (Boolean) -> Unit) {
        require(photos.size in 2..10)
        val first = photos.first()
        enqueue(MAIN_CHAT, MessageContent.File(first.name, "image/jpeg", first.length(), first.path, caption),
            saved, photos, replyTo = replyTo, dismissPreview = dismissPreview)
    }

    // Shares and reminder replies target the displayed private pairing, even if a room is open.
    // It cannot supply a review marker or use the typed-composer consent path.
    internal fun sendShared(link: GatewayConfig, body: MessageContent, replyTo: String? = null, saved: (Boolean) -> Unit) {
        require(body is MessageContent.Text || body is MessageContent.File)
        startSaved(link)
        enqueue(MAIN_CHAT, body, saved, privateTo = link, replyTo = replyTo)
    }

    internal fun failedImport(chat: String, name: String, caption: String, tooLarge: Boolean,
                              album: Boolean = false, replyTo: String? = null, dismissPreview: Boolean = false, saved: (Boolean) -> Unit) =
        enqueue(chat, MessageContent.File(name, "application/octet-stream", 0, caption = caption), saved,
            failure = if (tooLarge) SendFailure.TooLarge else SendFailure.Unavailable, failedAlbum = album, replyTo = replyTo, dismissPreview = dismissPreview)

    private fun enqueue(chat: String, body: MessageContent, saved: (Boolean) -> Unit = {},
                        album: List<File> = emptyList(), visibleReview: String? = null,
                        failure: SendFailure? = null, failedAlbum: Boolean = false, replyTo: String? = null,
                        dismissPreview: Boolean = false, privateTo: GatewayConfig? = null) {
        val message = userMessage(body).copy(replyTo = replyTo, failure = failure, album = failedAlbum || album.isNotEmpty(),
            delivery = if (failure == null) Delivery.Sending else Delivery.Failed)
        val room = if (privateTo == null) chats.value[chat]?.room.orEmpty() else emptyList()
        val owner = config
        scope.launch(serial) {
            try {
                check(owner != null && config === owner && !retired)
                check(privateTo == null || privateTo == owner)
                check(chat == MAIN_CHAT || _dots.value.any { it.id == chat })
                check(body !is MessageContent.Text || body.text.isNotBlank())
                // The room may have changed while an import was being prepared.
                check(room.isEmpty() || body is MessageContent.Text)
                if (dismissPreview) previews.dismiss(message.id)
                checkNotNull(local).enqueue(chat, message, room, album)
            } catch (e: Exception) {
                Log.e(TAG, "Could not queue message", e)
                scope.launch(Dispatchers.Main) {
                    saved(false)
                    android.widget.Toast.makeText(context, "Couldn’t save this message. Please try again.", android.widget.Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            if (failure == null && chat == MAIN_CHAT && room.isEmpty() && sharingRoutines()) {
                val target = chats.value[chat]?.messages?.lastOrNull {
                    if (replyTo != null) it.remoteId == replyTo else it.content !is MessageContent.Action
                }
                target?.seq?.let { RoutineFeedback.respond(context, it, "suggestion_replied") }
            }
            if (visibleReview != null && replyTo == null && chat == MAIN_CHAT && room.isEmpty() && body is MessageContent.Text &&
                shown && foreground && context.inUse() && _activeChat.value == MAIN_CHAT) {
                val latest = chats.value[chat]?.messages?.lastOrNull { it.content !is MessageContent.Action }
                if (latest?.remoteId == visibleReview && latest.sender == Sender.Agent)
                    consent?.typed(visibleReview, (latest.content as? MessageContent.Text)?.text, body.text, message.id)
            }
            if (chat == MAIN_CHAT) consent?.let { if (it.marker(message.id) == null) it.result.complete(false) }
            updateMessages(chat) { it + message }
            if (failure == null) scheduleDelivery()
            scope.launch(Dispatchers.Main) { saved(true) }
            flush()
        }
    }

    internal fun retryDelivery(chat: String, id: String, files: List<ImportedFile> = emptyList()) {
        val disk = local ?: return
        scope.launch(serial) {
            if (retired || local !== disk) return@launch
            val queued = disk.retry(chat, id, files) ?: return@launch
            updateMessages(chat) { rows -> rows.map { if (it.id == id && it.remoteId == null) queued else it } }
            scheduleDelivery()
            flush()
        }
    }

    internal fun cancelDelivery(chat: String, id: String) {
        val disk = local ?: return
        scope.launch(serial) {
            if (retired || local !== disk || !disk.cancel(chat, id)) return@launch
            updateMessages(chat) { rows -> rows.filterNot { it.id == id && it.remoteId == null } }
        }
    }

    private fun scheduleDelivery(restoring: Boolean = false) {
        try { OutboxWorker.schedule(context, localAgent, restoring) }
        catch (e: RuntimeException) { Log.w(TAG, "Background retry unavailable", e) }
    }

    // One message per socket until its matching acknowledgement. A reconnect can safely retry
    // the same client ID, including after Android has killed the sending process.
    internal fun flush() {
        scope.launch(serial) {
            val ws = socket ?: return@launch
            if (retired || (_connection.value as? ConnectionState.Connected)?.online != true) return@launch
            val disk = local ?: return@launch
            val item = try {
                flushReactions(ws, disk)
                if (sending?.first === ws) return@launch
                disk.first()
            } catch (e: android.database.sqlite.SQLiteException) {
                Log.e(TAG, "Will retry outbox read", e)
                scheduleDelivery()
                return@launch
            } ?: return@launch
            if (item.chat != MAIN_CHAT && _dots.value.none { it.id == item.chat }) {
                disk.fail(item.client, SendFailure.Rejected)
                flush()
                return@launch
            }
            val message = disk.decode(item)
            if (ws !== socket || retired) return@launch
            sending = ws to item.client
            receiptTimeout?.cancel()
            receiptTimeout = scope.launch(serial) {
                delay(90_000)
                if (sending == (ws to item.client) && socket === ws) reject(item.client, SendFailure.Unconfirmed)
            }
            try {
                val sent = when (val body = message.content) {
                    is MessageContent.Text -> {
                        val frame = JSONObject(GatewayProtocol.message(item.client, body.text, item.chat, replyTo = message.replyTo))
                        frame.put("room", JSONObject(item.json).optJSONArray("room"))
                        consent?.marker(item.client)?.let { frame.put("review_id", it) }
                        ws.send(frame.toString())
                    }
                    is MessageContent.Voice -> {
                        val voice = File(body.localPath!!)
                        if (voice.length() > 6L * 1024 * 1024) return@launch reject(item.client, SendFailure.TooLarge)
                        if (voice.length() == 0L) throw java.io.IOException("Recording missing")
                        ws.send(GatewayProtocol.voice(item.client, voice.readBytes(), body.durationMs, body.waveform, item.chat))
                    }
                    is MessageContent.File -> {
                        if (body.size > MAX_ATTACHMENT_BYTES) return@launch reject(item.client, SendFailure.TooLarge)
                        val paths = JSONObject(item.json).optJSONArray("albumPaths")
                        if (paths == null) sendFileFrame(ws, item.chat, message)
                        else {
                            val photos = org.json.JSONArray()
                            for (i in 0 until paths.length()) {
                                val photo = File(paths.getString(i))
                                if (photo.length() !in 1..1_000_000L) throw java.io.IOException("Photo missing or changed")
                                val data = photo.readBytes()
                                photos.put(java.util.Base64.getEncoder().encodeToString(data))
                            }
                            ws.send(JSONObject().put("type", "album").put("client_id", item.client)
                                .put("reply_to", message.replyTo).put("caption", body.caption).put("photos", photos).toString())
                        }
                    }
                    else -> false
                }
                if (!sent && sending == (ws to item.client)) ws.cancel()
            } catch (e: java.io.IOException) {
                if (socket === ws) reject(item.client, SendFailure.Unavailable)
            }
        }
    }

    private fun finishDelivery(id: String) {
        if (sending?.second == id) {
            receiptTimeout?.cancel()
            sending = null
        }
        flush()
    }

    private fun reject(id: String, reason: SendFailure) {
        if (sending?.second != id) return
        if (consent?.marker(id) != null) consent?.result?.complete(false)
        local?.fail(id, reason)?.let { failed ->
            updateWhere({ it.id == id && it.remoteId == null }) { failed }
        }
        finishDelivery(id)
    }

    private suspend fun sendFileFrame(ws: WebSocket, chat: String, message: ChatMessage): Boolean {
        val attachment = message.content as MessageContent.File
        val file = File(attachment.localPath!!)
        if (attachment.size == 0L || file.length() != attachment.size) throw java.io.IOException("Attachment changed")
        val count = partCount(file.length())
        file.inputStream().buffered().use { input ->
            val stream = java.io.DataInputStream(input)
            repeat(count) { index ->
                val bytes = ByteArray(minOf(PART_BYTES.toLong(), attachment.size - index * PART_BYTES).toInt())
                stream.readFully(bytes)
                val packet = GatewayProtocol.file(message.id, bytes, attachment.name, attachment.mime, attachment.caption, chat, message.replyTo)
                val wire = if (count == 1) packet else JSONObject(packet).put("type", "file_part")
                    .put("part", index).put("count", count).toString()
                while (socket === ws && sending?.second == message.id && ws.queueSize() > 4_000_000) delay(100)
                if (socket !== ws || sending?.second != message.id || !ws.send(wire)) return false
            }
        }
        return true
    }

    private fun userMessage(content: MessageContent) = ChatMessage(
        id = UUID.randomUUID().toString(), sender = Sender.User, content = content, sentAt = Instant.now(), delivery = Delivery.Sending,
    )

    override suspend fun attachmentFile(messageId: String): File? {
        val message = findMessage(messageId) ?: return null
        val file = message.content as? MessageContent.File
        if (file?.ticketUntil != null) return ticketFile(message, file, manual = true)
        val (localPath, cacheName, isVoice) = when (val c = message.content) {
            is MessageContent.Voice -> {
                val ext = c.name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,10}")) } ?: "m4a"
                Triple(c.localPath, "${message.remoteId}.$ext", true)
            }
            is MessageContent.File -> Triple(c.localPath, "${message.remoteId}-${c.name.replace('/', '_')}", false)
            else -> return null
        }
        localPath?.let { File(it) }?.takeIf { it.exists() }?.let { return it }
        val remoteId = message.remoteId ?: return null
        val cached = File(audioCacheDir, cacheName)
        if (cached.exists()) return cached
        // Previous builds cached every voice format under .m4a. Keep those notes available offline.
        if (isVoice) File(audioCacheDir, "$remoteId.m4a").takeIf { it.isFile }?.let { return it }
        if (message.sender == Sender.User && message.seq != null) {
            val path = withContext(serial) { local?.mediaPath(message.seq) }
            path?.let { File(it) }?.takeIf { it.isFile }?.let { return it }
        }
        val bytes = download(remoteId, isVoice) ?: return null
        return withContext(Dispatchers.IO) {
            if (forgotten(message.seq)) return@withContext null
            audioCacheDir.mkdirs()
            cached.writeBytes(bytes)
            cached
        }
    }

    private suspend fun download(id: String, voice: Boolean, ticket: MessageContent.File? = null): ByteArray? {
        val ws = socket ?: return null
        val request = Download(ticket)
        val active = audioRequests.putIfAbsent(id, request)
        if (active != null) return withTimeoutOrNull(60_000) { active.result.await() }
        try {
            if (!ws.send(if (voice) GatewayProtocol.audioGet(id) else GatewayProtocol.fileGet(id))) return null
            return withTimeoutOrNull(60_000) { request.result.await() }
        } finally {
            audioRequests.remove(id, request)
            request.result.complete(null)
        }
    }

    // Called on serial. Only keep the extra offline copy until the event ends.
    private fun expireTickets(clear: Boolean = false, clearedThrough: Long = 0) {
        ticketCleanup?.cancel()
        val now = System.currentTimeMillis()
        var next = Long.MAX_VALUE
        for (file in ticketDir.listFiles().orEmpty()) {
            val until = file.name.substringBefore('-').toLongOrNull() ?: 0L
            val seq = file.name.substringAfter('-').substringBefore('-').toLongOrNull() ?: 0L
            if (clear || until <= now || seq <= clearedThrough) file.delete() else next = minOf(next, until)
        }
        if (next != Long.MAX_VALUE) ticketCleanup = scope.launch(serial) {
            delay(next - now)
            expireTickets()
        }
    }

    private fun prefetchTickets(messages: List<ChatMessage>) {
        val origin = socket ?: return
        for (message in messages) {
            val file = message.content as? MessageContent.File ?: continue
            if ((file.ticketUntil ?: continue) <= System.currentTimeMillis()) continue
            scope.launch(serial) { if (socket === origin) ticketFile(message, file) }
        }
    }

    // Serialize prefetch and taps. A disconnect or failed write leaves no partial ticket.
    private suspend fun ticketFile(message: ChatMessage, file: MessageContent.File, manual: Boolean = false): File? = withContext(serial) {
        ticketLock.withLock {
            val expiry = file.ticketUntil ?: return@withLock null
            // An explicit tap after expiry can still retrieve the original. Discard it on the next cleanup.
            val until = if (manual && expiry <= System.currentTimeMillis()) 0L else expiry
            val id = message.remoteId ?: return@withLock null
            fun valid() = !retired && (until == 0L || System.currentTimeMillis() < until) &&
                "$MAIN_CHAT:${message.seq}" !in receipts.hidden.value &&
                chats.value[MAIN_CHAT]?.messages?.any { it.remoteId == id && it.content == file } == true
            if (!valid()) return@withLock null
            val cached = File(ticketDir, "$until-${message.seq}-$id-${file.name}")
            if (cached.isFile && cached.length() == file.size) return@withLock cached
            val origin = socket ?: return@withLock null
            val bytes = download(id, false, file) ?: return@withLock null
            if (bytes.size.toLong() != file.size || socket !== origin || !valid()) return@withLock null
            val temp = File(ticketDir, "pending")
            try {
                ticketDir.mkdirs()
                temp.writeBytes(bytes)
                if (!temp.renameTo(cached)) return@withLock null
                if (until > 0) expireTickets()
                cached
            } catch (_: java.io.IOException) {
                null
            } finally {
                temp.delete()
            }
        }
    }

    /** Feu vert donné depuis une notification, quand l'app est déjà connectée. */
    fun answerApprovalIfConnected(approvalId: String, approved: Boolean): Boolean {
        if (socket == null || _connection.value !is ConnectionState.Connected) return false
        socket?.send(GatewayProtocol.approval(approvalId, approved))
        updateWhere({ it.remoteId == approvalId }) { m ->
            val approval = m.content as? MessageContent.Approval ?: return@updateWhere m
            m.copy(content = approval.copy(status = if (approved) ApprovalStatus.Approved else ApprovalStatus.Declined))
        }
        return true
    }

    override fun watchScreen(on: Boolean, takeover: Boolean) {
        watchingScreen = on
        socket?.send(GatewayProtocol.screenWatch(on, takeover))
        if (!on) _screen.update { it.copy(live = false) }
    }

    override fun loadOlder() {
        val chat = _activeChat.value
        val data = chats.value[chat] ?: return
        if (!data.hasOlder || data.loadingOlder || data.oldestSeq <= 1) return
        updateChat(chat) { it.copy(loadingOlder = true) }
        scope.launch(serial) {
            val page = local?.page(chat, data.oldestSeq)
            if (page != null && page.getJSONArray("events").length() > 0) onHistoryPage(page)
            else if (socket?.send(GatewayProtocol.historyPage(data.oldestSeq, chat)) != true)
                updateChat(chat) { it.copy(loadingOlder = false) }
        }
    }

    override fun screenInput(input: ScreenInput) {
        socket?.send(GatewayProtocol.screenInput(input))
    }

    override fun refreshActivity() {
        socket?.send(GatewayProtocol.activityGet())
    }

    override fun requestUsage(from: Instant, to: Instant) {
        socket?.send(GatewayProtocol.usageGet(from, to))
    }

    override fun cronAction(id: String, action: CronAction) {
        socket?.send(GatewayProtocol.cronAction(id, action.wire))
    }

    override fun finishTakeover(messageId: String) {
        val target = findMessage(messageId) ?: return
        val takeover = target.content as? MessageContent.Takeover ?: return
        updateWhere({ it.id == messageId }) { it.copy(content = takeover.copy(pending = false)) }
        target.remoteId?.let { socket?.send(GatewayProtocol.takeoverDone(it)) }
    }

    override fun stopTurn() {
        socket?.send(GatewayProtocol.stop(_activeChat.value))
    }

    override fun toggleReaction(messageId: String, emoji: String) {
        val chat = _activeChat.value
        val disk = local ?: return
        scope.launch(serial) {
            if (retired || local !== disk) return@launch
            val target = chats.value[chat]?.messages?.find { it.id == messageId } ?: return@launch
            val next = emoji.takeUnless { target.reactions[Sender.User] == it }
            disk.react(chat, target, next)
            if (chat == MAIN_CHAT && sharingRoutines() &&
                next in setOf("👍", "❤", "❤️", "🙏", "🥰")) {
                target.seq?.let { RoutineFeedback.respond(context, it, "suggestion_appreciated") }
            }
            updateMessages(chat) { rows -> rows.map { m ->
                if (m.id != messageId) m else m.copy(reactions =
                    if (next == null) m.reactions - Sender.User else m.reactions + (Sender.User to next))
            } }
            scheduleDelivery()
            flush()
        }
    }

    // A lost reaction receipt must never hold up messages or another target. Retry the
    // same operation ID until the gateway confirms it or a newer tap supersedes it.
    private fun flushReactions(ws: WebSocket, disk: LocalChat) {
        val changes = disk.reactions()
        for (change in changes) {
            if (change.client in sentReactions) continue
            if (!ws.send(GatewayProtocol.reaction(change))) {
                ws.cancel()
                return
            }
            if (reactionReceipts) sentReactions.add(change.client)
            else disk.acknowledged(change.client) // Old gateways have a fire-and-forget hook only.
        }
        if (sentReactions.isNotEmpty() && reactionRetry?.isActive != true) {
            reactionRetry = scope.launch(serial) {
                delay(15_000)
                if (socket === ws) {
                    sentReactions.clear()
                    flush()
                }
            }
        }
    }

    override fun answerApproval(messageId: String, approved: Boolean) {
        val target = findMessage(messageId) ?: return
        val approval = target.content as? MessageContent.Approval ?: return
        if (approval.status != ApprovalStatus.Pending) return
        val status = if (approved) ApprovalStatus.Approved else ApprovalStatus.Declined
        updateWhere({ it.id == messageId }) { it.copy(content = approval.copy(status = status)) }
        socket?.send(GatewayProtocol.approval(target.remoteId ?: messageId, approved))
    }

    override fun answerClarify(messageId: String, response: String) {
        val target = findMessage(messageId) ?: return
        val clarify = target.content as? MessageContent.Clarify ?: return
        if (clarify.answer != null) return
        updateWhere({ it.id == messageId }) { it.copy(content = clarify.copy(answer = response)) }
        socket?.send(GatewayProtocol.clarify(target.remoteId ?: messageId, response))
    }

    internal fun syncPortrait(palette: String) {
        if (config?.url != app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) return
        val ramp = app.dotshermes.LauncherIcon.portraitRamp(context, palette)
        socket?.send(JSONObject().put("type", "portrait_ramp")
            .put("rgb", Base64.getEncoder().encodeToString(ramp))
            .put("zone", java.time.ZoneId.systemDefault().id).toString())
    }

    override fun setForeground(foreground: Boolean) {
        if (!foreground) {
            browser.stop()
            browser.reset()
        }
        this.foreground = foreground
        socket?.send(GatewayProtocol.presence(foreground))
    }

    override fun setPushToken(token: String) {
        if (token == pushToken) return
        pushToken = token
        socket?.send(GatewayProtocol.pushToken(token))
    }

    // -- Sessions web (docs/appairage-web.md) -------------------------------------------------------

    /**
     * Demande au gateway un jeton web pour le navigateur d'[origin] (appairage par QR code). Seule
     * l'app, avec le jeton maître, peut en obtenir ; le `DOTS_TOKEN` ne quitte jamais le téléphone.
     * [WebTokenResult.Unavailable] si l'agent n'est pas connecté ou ne répond pas en [timeoutMs].
     */
    suspend fun createWebToken(origin: String, label: String, timeoutMs: Long = 10_000): WebTokenResult {
        val ws = socket ?: return WebTokenResult.Unavailable
        if (_connection.value !is ConnectionState.Connected) return WebTokenResult.Unavailable
        val ref = UUID.randomUUID().toString()
        val reply = CompletableDeferred<WebTokenResult>()
        webTokenRequests[ref] = reply
        try {
            if (!ws.send(GatewayProtocol.webTokenCreate(ref, origin, label))) return WebTokenResult.Unavailable
            return withTimeoutOrNull(timeoutMs) { reply.await() } ?: WebTokenResult.Unavailable
        } finally {
            webTokenRequests.remove(ref)
        }
    }

    /** Redemande la liste des navigateurs appairés ; elle arrive dans [webSessions]. */
    fun requestWebSessions(): Boolean {
        if (_connection.value !is ConnectionState.Connected) return false
        return socket?.send(GatewayProtocol.webSessionsGet()) == true
    }

    /** Révoque un navigateur : le gateway ferme ses sockets et renvoie la liste à jour. */
    fun revokeWebSession(id: String): Boolean {
        if (_connection.value !is ConnectionState.Connected) return false
        return socket?.send(GatewayProtocol.webRevoke(id)) == true
    }

    private fun onWebToken(frame: JSONObject) {
        val reply = webTokenRequests[frame.optString("ref")] ?: return
        val token = frame.optString("token")
        reply.complete(
            when {
                frame.optString("error") == "origin_not_allowed" -> WebTokenResult.OriginNotAllowed(frame.optString("origin"))
                token.isNotEmpty() -> WebTokenResult.Granted(token, frame.optString("id"))
                else -> WebTokenResult.Unavailable
            },
        )
    }

    // -- Transport ---------------------------------------------------------------------------------

    private fun open(config: GatewayConfig) {
        val request = Request.Builder()
            .url(config.url.trim())
            .header("Authorization", "Bearer ${config.token.trim()}")
            .build()
        val ws = client.newWebSocket(request, Listener())
        socket = ws
        handshake?.cancel()
        handshake = scope.launch {
            delay(15_000)
            if (socket === ws) ws.cancel()
        }
    }

    private fun closeSocket() {
        memoryFiles.reset()
        consent?.result?.complete(false)
        SecretPrompt.pending.value?.takeIf { it.agent == localAgent }?.close(true)
        DraftReview.pending.value?.takeIf { it.agent == localAgent }?.cancel()
        reconnectJob?.cancel()
        reconnectJob = null
        handshake?.cancel()
        receiptTimeout?.cancel()
        reactionRetry?.cancel()
        socket?.close(1000, null)
        socket = null
        browser.reset()
        cancelDownloads()
    }

    private fun cancelDownloads() {
        audioRequests.forEach { (id, request) ->
            if (audioRequests.remove(id, request)) request.result.complete(null)
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            scope.launch(serial) { sendHello(webSocket) }
        }

        private fun sendHello(webSocket: WebSocket) {
            if (webSocket !== socket || retired) return
            if (_connection.value is ConnectionState.Connecting) {
                _connection.value = ConnectionState.Connecting(context.getString(R.string.gateway_syncing))
            }
            helloSentAt = SystemClock.elapsedRealtime()
            val hello = JSONObject(GatewayProtocol.hello(lastSeq, foreground, pushToken)).put("revision", revision)
            if (config?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) {
                hello.put("browser_live", true).put("secret_input", true)
                hello.put("places", true).put("profile_reminders", true).put("device_info", true).put("drafts", true).put("one_time", true).put("chat_consent", true)
                hello.put("routines", sharingRoutines()).put("timing", sharingTiming())
            }
            if (lastSeq > 0) {
                val pending = chats.value.values.flatMap { it.messages }
                    .filter { it.sender == Sender.User && it.delivery == Delivery.Sent }
                    .sortedByDescending { it.seq }.mapNotNull { it.remoteId }.take(64)
                if (pending.isNotEmpty()) hello.put("pending_reads", org.json.JSONArray(pending))
            }
            webSocket.send(hello.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
            try {
                val frame = JSONObject(text)
                val type = frame.optString("type")
                if (type == "browser_active" || type == "browser_frame") {
                    if (foreground && webSocket === socket && !retired &&
                        config?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) browser.receive(frame)
                } else if (type == "chat_search") chatSearch.receive(frame)
                else if (type == "memory_files") memoryFiles.receive(frame)
                else if (type == "device_request") deviceInfo(webSocket, frame)
                else scope.launch(serial) {
                    if (webSocket !== socket || retired) return@launch
                    try {
                        // A fast tool request must see the preceding owner acknowledgement.
                        if (frame.optString("type") == "secret_request") return@launch secretPrompt(webSocket, frame)
                        if (frame.optString("type") == "draft_request") return@launch draftReview(webSocket, frame)
                        local?.record(frame)
                        handleFrame(frame)
                    } catch (e: Exception) {
                        Log.e(TAG, "Unable to commit gateway frame", e)
                        webSocket.cancel()
                    }
                }
            } catch (_: JSONException) {
                // Android's parser can include the original private frame in its exception message.
                Log.w(TAG, "Trame illisible")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            scope.launch(serial) { if (webSocket === socket) onDropped(null) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== socket) return
            val reason = when (response?.code) {
                401 -> context.getString(R.string.gateway_error_token_refused)
                404 -> context.getString(R.string.gateway_error_not_found)
                else -> context.getString(R.string.gateway_error_unreachable, t.message ?: t.javaClass.simpleName)
            }
            scope.launch(serial) { if (webSocket === socket) onDropped(reason, tokenRefused = response?.code == 401) }
        }
    }

    /** Coupure : échec de la première connexion, ou reconnexion avec backoff sans quitter le chat. */
    private fun onDropped(reason: String?, tokenRefused: Boolean = false) {
        chatSearch.reset()
        memoryFiles.reset()
        consent?.result?.complete(false)
        SecretPrompt.pending.value?.takeIf { it.agent == localAgent }?.close(true)
        DraftReview.pending.value?.takeIf { it.agent == localAgent }?.cancel()
        socket = null
        browser.reset()
        cancelDownloads()
        receiptTimeout?.cancel()
        reactionRetry?.cancel()
        sending = null
        if (firstOutcome?.complete(reason ?: context.getString(R.string.gateway_error_closed)) == true) return
        val current = config ?: return
        chats.update { all -> all.mapValues { it.value.copy(activity = AgentActivity.Idle, speaker = null, loadingOlder = false) } }
        if (tokenRefused) {
            config = null
            _connection.value = ConnectionState.Failed(reason!!)
            return
        }
        (_connection.value as? ConnectionState.Connected)?.let { _connection.value = it.copy(online = false) }
        val wait = ReconnectBackoffMs[minOf(attempt, ReconnectBackoffMs.lastIndex)]
        attempt++
        reconnectJob?.cancel()
        reconnectJob = scope.launch(serial) {
            delay(wait)
            if (config === current && socket == null) {
                try {
                    open(current)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Reconnexion impossible", e)
                }
            }
        }
    }

    /** Le plugin envoie ses libellés d'outils en français : on les remplace par ceux de l'app, traduits. */
    private fun tool(event: JSONObject): ToolCall? =
        GatewayProtocol.toTool(event) { name -> toolLabel(name)?.let(context::getString) }

    private fun secretPrompt(origin: WebSocket, frame: JSONObject) {
        val link = config ?: return
        if (link.url != app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) return
        val ref = frame.optString("ref").takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return
        val turn = frame.optString("turn").takeIf { it.isNotBlank() } ?: return
        val name = frame.optString("name").takeIf(secretName::matches) ?: return
        fun cancel() {
            if (socket === origin) origin.send(JSONObject().put("type", "secret_cancel").put("ref", ref).toString())
        }
        fun current(): Boolean {
            val chat = chats.value[MAIN_CHAT] ?: return false
            return socket === origin && config == link && shown && foreground && context.inUse() &&
                _activeChat.value == MAIN_CHAT && chat.room.isEmpty() &&
                app.dotshermes.AppContainer.agents.activeId.value == localAgent &&
                app.dotshermes.AppContainer.agents.store.get(localAgent)?.config == link &&
                chat.messages.lastOrNull { it.sender == Sender.User }?.remoteId == turn
        }
        val prompt = SecretPrompt(localAgent, ref, name, ::current, ::cancel)
        if (!current() || !SecretPrompt.pending.compareAndSet(null, prompt)) return cancel()
        scope.launch {
            kotlinx.coroutines.delay(80_000)
            prompt.close(true)
        }
    }

    private fun draftReview(origin: WebSocket, frame: JSONObject) {
        val link = config ?: return
        if (link.url != app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) return
        val ref = frame.optString("ref").takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return
        fun reply(result: JSONObject) {
            if (socket === origin) origin.send(JSONObject().put("type", "draft_result")
                .put("ref", ref).put("result", result).toString())
        }
        val args = frame.optJSONObject("args") ?: return reply(issue("invalid_draft"))
        val turn = args.optString("turn").takeIf { it.isNotBlank() } ?: return reply(issue("invalid_turn"))
        fun privateChat(): Boolean {
            val chat = chats.value[MAIN_CHAT] ?: return false
            return socket === origin && config == link && shown && foreground && context.inUse() &&
                _activeChat.value == MAIN_CHAT && chat.room.isEmpty() &&
                app.dotshermes.AppContainer.agents.activeId.value == localAgent &&
                app.dotshermes.AppContainer.agents.store.get(localAgent)?.config == link
        }
        fun current() = privateChat() &&
            chats.value[MAIN_CHAT]?.messages?.lastOrNull { it.sender == Sender.User }?.remoteId == turn
        if (!current() || lastDraftTurn == turn) return reply(issue("no_current_request"))
        val draft = MessageDraft.parse(args) ?: return reply(issue("invalid_draft"))
        lastDraftTurn = turn
        scope.launch(Dispatchers.Main.immediate) {
            if (!current()) return@launch reply(issue("expired"))
            if (!draft.scheduled && draft.delivery != "switch") {
                reply(DraftReview(localAgent, draft, ::current).resolve(context.applicationContext))
                return@launch
            }
            val outcome = runCatching {
                withTimeoutOrNull(85_000) {
                    planSchedule(context.applicationContext, localAgent, draft, ::current) { plan ->
                        val review = ChatConsent(ref, plan.question())
                        if (consent != null) return@planSchedule issue("busy")
                        consent = review
                        try {
                            if (!origin.send(JSONObject().put("type", "draft_question").put("ref", ref)
                                    .put("text", review.question).toString())) return@planSchedule issue("unavailable")
                            val yes = withTimeoutOrNull(65_000) { review.result.await() }
                                ?: return@planSchedule issue("expired")
                            if (!yes) return@planSchedule issue("cancelled")
                            if (!privateChat()) return@planSchedule issue("stale")
                            PhoneSend.approve(context, localAgent, plan.draft, plan.target, plan.version)
                        } finally {
                            if (consent === review) consent = null
                        }
                    }
                } ?: issue("expired")
            }.getOrElse { issue("unavailable") }
            reply(outcome)
        }
    }

    private fun sharingTiming(): Boolean {
        val owner = app.dotshermes.widget.TaskWidget.owner() ?: return false
        return !retired && owner.id == localAgent && owner.config == config && DeviceAccess(context, localAgent).timingEnabled()
    }

    private fun sharingRoutines(): Boolean {
        if (retired || !RoutineLog.enabled(context)) return false
        val owner = app.dotshermes.widget.TaskWidget.owner() ?: return false
        return owner.id == localAgent && owner.config == config
    }

    internal fun routineSharingChanged() {
        if (config?.url != app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) return
        socket?.send(JSONObject().put("type", "routine_access").put("routines", sharingRoutines()).put("timing", sharingTiming()).toString())
    }

    private fun activeMainChat() = shown && _activeChat.value == MAIN_CHAT &&
        chats.value[MAIN_CHAT]?.room?.isEmpty() == true &&
        app.dotshermes.AppContainer.agents.activeId.value == localAgent

    private val batteryCare = BatteryCare()

    internal fun batteryChanged(change: Intent? = null) {
        val ws = socket ?: return
        if ((_connection.value as? ConnectionState.Connected)?.online != true || !sharingRoutines() || !activeMainChat()) return
        batteryCare.update(context, localAgent, foreground && context.inUse(), change) {
            socket === ws && sharingRoutines() && activeMainChat() && ws.send(it)
        }
    }

    private fun deviceInfo(origin: WebSocket, frame: JSONObject) {
        val link = config ?: return
        if (link.url != app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) return
        val ref = frame.optString("ref").takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return
        fun reply(result: JSONObject) {
            if (socket === origin) origin.send(JSONObject().put("type", "device_result")
                .put("ref", ref).put("result", result).toString())
        }
        val args = frame.optJSONObject("args")
        val sections = args?.optJSONArray("sections")
        if (sections == null || sections.length() !in 1..DeviceAccess.requestSections.size) return reply(issue("invalid_sections"))
        val requested = (0 until sections.length()).map { sections.optString(it) }.toSet()
        if (!DeviceAccess.requestSections.containsAll(requested)) return reply(issue("invalid_sections"))
        fun connected() = socket === origin && config == link && activeMainChat() &&
            app.dotshermes.AppContainer.agents.store.get(localAgent)?.config == link &&
            ("routines" !in requested || sharingRoutines()) &&
            (requested.none { it in DeviceAccess.extraSections } || app.dotshermes.widget.TaskWidget.owner()?.id == localAgent)
        if (!connected()) return reply(issue("open_main_chat"))
        scope.launch(Dispatchers.IO) {
            if (!deviceRequest.tryLock()) return@launch reply(issue("busy"))
            try {
                val access = DeviceAccess(context, localAgent)
                val result = access.snapshot(context, requested, { foreground && context.inUse() }, ::connected, args)
                reply(if (connected()) result else issue("session_changed"))
            } finally {
                deviceRequest.unlock()
            }
        }
    }

    private fun handleFrame(frame: JSONObject) {
        when (frame.optString("type")) {
            "voice_call" -> if (config?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) {
                app.dotshermes.AppContainer.agents.store.forPush(_serverAgent.value?.id)?.let { link ->
                    app.dotshermes.push.DueReminders.deliver(context, app.dotshermes.push.DueReminder(
                        frame.optString("id"), frame.optString("text"), link.id,
                        at = frame.optLong("ts"), checkin = "voice_call"))
                }
            }
            "welcome" -> onWelcome(frame)
            "ack" -> {
                val remoteId = frame.optString("id")
                val clientId = frame.optString("client_id")
                if (frame.has("chat") && chats.value.any { (chat, data) ->
                        chat != GatewayProtocol.chatOf(frame) && data.messages.any { it.id == clientId }
                    }) return
                if (frame.optBoolean("cleared")) {
                    chats.update { all -> all.mapValues { (_, data) ->
                        data.copy(messages = data.messages.filterNot { it.id == clientId })
                    } }
                    finishDelivery(clientId)
                    return
                }
                updateWhere({ it.id == frame.optString("client_id") }) {
                    it.copy(remoteId = remoteId, delivery = maxOf(it.delivery, Delivery.Sent), failure = null,
                        sentAt = frame.optLong("ts").takeIf { ts -> ts > 0 }?.let(Instant::ofEpochMilli) ?: it.sentAt,
                        seq = frame.optLong("seq").takeIf { s -> s > 0 })
                }
                bumpSeq(frame)
                finishDelivery(clientId)
            }
            "read" -> updateWhere({ it.remoteId == frame.optString("id") }) { it.copy(delivery = Delivery.Read) }
            "activity" -> updateChat(GatewayProtocol.chatOf(frame)) {
                val activity = GatewayProtocol.activity(frame.optString("state"))
                it.copy(activity = activity, speaker = GatewayProtocol.speakerOf(frame).takeIf { activity != AgentActivity.Idle })
            }
            "action" -> {
                GatewayProtocol.toMessage(frame)?.let { upsert(MAIN_CHAT, listOf(it)) }
                bumpSeq(frame)
            }
            "message", "approval", "clarify" -> {
                if (frame.optBoolean("urgent") && frame.has("reminder_group") &&
                    config?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) {
                    app.dotshermes.push.Alarms.deliver(context, app.dotshermes.push.Ring(frame.getString("id"),
                        localAgent,frame.getString("text"),frame.optString("description"),frame.getLong("at"),checkin=frame.optString("checkin"),period=frame.optInt("period"),
                        wakeUp=frame.optBoolean("wake_up"), wakeReleased=frame.optBoolean("wake_released")))
                } else if (frame.has("reminder_group") && frame.optString("role") == "agent" &&
                    config?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) {
                    app.dotshermes.AppContainer.agents.store.forPush(_serverAgent.value?.id)?.let { link ->
                        app.dotshermes.push.DueReminders.deliver(context, app.dotshermes.push.DueReminder(
                            frame.optString("id"), frame.optString("text"), link.id, frame.optBoolean("reminder_group"),
                            at = frame.optLong("ts", System.currentTimeMillis()), checkin = frame.optString("checkin")
                        ))
                    }
                }
                GatewayProtocol.toMessage(frame)?.let { message ->
                    val chat = GatewayProtocol.chatOf(frame)
                    if (chat == MAIN_CHAT && frame.optBoolean("personal_check") && message.sender == Sender.Agent &&
                        sharingRoutines())
                        RoutineFeedback.offered(context, frame.optLong("seq"), frame.optLong("ts"))
                    if (message.sender == Sender.User) confirmed(listOf(frame))
                    if (chat == MAIN_CHAT) consent?.let {
                        if (message.remoteId != it.id) it.result.complete(false)
                    }
                    upsert(chat, listOf(message))
                    if (chat == MAIN_CHAT) prefetchTickets(listOf(message))
                    incomingMessage(frame)
                }
                bumpSeq(frame)
            }
            "tool" -> {
                tool(frame)?.let { upsertTools(GatewayProtocol.chatOf(frame), listOf(it)) }
                bumpSeq(frame)
            }
            "tool_update" -> chats.update { all ->
                all.mapValues { (_, data) ->
                    if (data.tools.none { it.id == frame.optString("id") }) data
                    else data.copy(tools = data.tools.map { tool ->
                        if (tool.id != frame.optString("id")) tool
                        else tool.copy(
                            state = GatewayProtocol.toolState(frame.optString("state")),
                            durationMs = frame.optLong("duration_ms", -1).takeIf { it >= 0 },
                        )
                    })
                }
            }
            "transcript" -> updateWhere({ it.remoteId == frame.optString("id") }) { m ->
                val voice = m.content as? MessageContent.Voice ?: return@updateWhere m
                m.copy(content = voice.copy(transcript = frame.optString("text")))
            }
            "screen_frame" -> {
                val bytes = runCatching { Base64.getDecoder().decode(frame.optString("data")) }.getOrNull()
                if (bytes != null) {
                    _screen.value = ScreenState(
                        frame = bytes, url = frame.optString("url"), title = frame.optString("title"),
                        live = frame.optBoolean("live"), receivedAt = Instant.now(),
                    )
                }
            }
            "screen_idle" -> _screen.update { it.copy(live = false, idle = true) }
            "history_page" -> onHistoryPage(frame)
            "dots" -> onDots(GatewayProtocol.toDots(frame.optJSONArray("dots")))
            "dot_created" -> if (frame.optString("ref") == pendingDotRef) {
                pendingDotRef = null
                val id = frame.optString("id")
                // La liste arrive juste après : on prépare la conversation (vide, donc chargée) et on l'ouvre.
                updateChat(id) { it.copy(loaded = true) }
                _activeChat.value = id
            }
            "profile_reminders" -> {
                val items = frame.getJSONArray("items")
                _scheduled.value = List(items.length()) { index ->
                    ScheduledReminder(items.getJSONObject(index))
                }
                if (config?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL) {
                    app.dotshermes.push.Alarms.sync(context,localAgent,_scheduled.value.orEmpty().filter { it.urgent }.map {
                        app.dotshermes.push.Ring("alarm-${it.id}-${it.nextMs/1000}",localAgent,it.title,it.description,it.nextMs,checkin=it.checkin,period=it.period,wakeUp=it.wakeUp,wakeReleased=it.wakeReleased,sleepMs=it.sleepMs)
                    })
                }
            }
            "draft_decision" -> {
                val chat = chats.value[MAIN_CHAT] ?: return
                if (_activeChat.value == MAIN_CHAT && foreground && shown && chat.room.isEmpty() && context.inUse()) {
                    val last = chat.messages.lastOrNull { it.content !is MessageContent.Action }?.takeIf { it.sender == Sender.User && it.remoteId != null }
                    consent?.accept(frame, last?.id)
                }
            }
            "place_request" -> {
                val origin = socket ?: return
                if (config?.url != app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL || !foreground || !shown || _activeChat.value != MAIN_CHAT) return
                val ref = frame.optString("ref")
                val args = frame.optJSONObject("args") ?: return
                val turn = chats.value[MAIN_CHAT]?.messages?.lastOrNull { it.sender == Sender.User }?.remoteId
                fun current() = socket === origin && foreground && shown && _activeChat.value == MAIN_CHAT &&
                    chats.value[MAIN_CHAT]?.messages?.lastOrNull { it.sender == Sender.User }?.remoteId == turn
                scope.launch(Dispatchers.Main.immediate) {
                    app.dotshermes.places.PlaceRequest.accept(context, args, ::current) { result ->
                        origin.send(JSONObject().put("type", "place_result").put("ref", ref).put("result", result).toString())
                    }
                }
            }
            "reminder_hint" -> {
                val remote = _serverAgent.value?.id.orEmpty()
                app.dotshermes.push.ReminderHints.sync(context, remote, frame.optLong("next_ms"))
                app.dotshermes.push.PersonalCheck.hint(context, remote, frame.optLong("followup_until"))
            }
            "main_cleared" -> {
                val result = frame.optString("result")
                if (result == "ok") {
                    chatSearch.reset()
                    memoryFiles.reset()
                    liveReplyId = null
                    expireTickets(clear = true)
                    lastSeq = maxOf(lastSeq, frame.getLong("seq"))
                    receipts.readThrough(MAIN_CHAT, frame.getLong("seq"))
                    updateChat(MAIN_CHAT) { data ->
                        ChatData(loaded = true, messages = data.messages.filter { it.sender == Sender.User && it.remoteId == null })
                    }
                }
                clearRequests[frame.optString("ref")]?.complete(result)
            }
            "forgotten" -> {
                forgotten(GatewayProtocol.forgotten(frame, "seqs"), frame.strings("ids"))
                bumpSeq(frame)
                requestFirstPage(MAIN_CHAT)
            }
            "forget_result" -> forgetRequests[frame.optString("ref")]?.complete(ForgetReply(
                frame.optString("result"), GatewayProtocol.forgotten(frame, "seqs"), frame.optInt("count")))
            "dot_deleted" -> {
                val id = frame.optString("id")
                if (_activeChat.value == id) _activeChat.value = MAIN_CHAT
                chats.update { it - id }
            }
            "takeover_done" -> updateWhere({ it.remoteId == frame.optString("id") }) { m ->
                (m.content as? MessageContent.Takeover)?.let { m.copy(content = it.copy(pending = false)) } ?: m
            }
            "activity_snapshot" -> _activitySnapshot.value = GatewayProtocol.toActivity(frame)
            "usage" -> _usage.value = GatewayProtocol.toUsage(frame)
            "audio", "file_data" -> {
                val request = audioRequests.remove(frame.optString("id")) ?: return
                val data = frame.optString("data")
                val ticket = request.ticket
                val valid = ticket == null || (frame.optString("type") == "file_data" &&
                    frame.optString("mime") == ticket.mime && frame.optString("name") == ticket.name &&
                    data.length.toLong() == (ticket.size + 2) / 3 * 4)
                val bytes = if (valid && data.isNotEmpty()) runCatching { Base64.getDecoder().decode(data) }.getOrNull() else null
                request.result.complete(bytes?.takeIf { ticket == null || it.size.toLong() == ticket.size })
            }
            "edit" -> {
                val id = frame.optString("id")
                val content = GatewayProtocol.textContent(frame)
                updateWhere({ it.remoteId == id }) { it.copy(content = content) }
                if (content.isFinal && id == liveReplyId) {
                    liveReplyId = null
                    emitReplyExpression(frame)
                }
            }
            "reaction", "reaction_ack" -> {
                if (frame.optString("type") == "reaction_ack") sentReactions.remove(frame.optString("client_id"))
                val id = frame.optString("message_id")
                val (chat, snapshot) = local?.reactionSnapshot(id) ?: return
                updateMessages(chat) { rows -> rows.map { m ->
                    if (m.remoteId == id) m.copy(reactions = snapshot) else m
                } }
            }
            "approval_resolved" -> updateWhere({ it.remoteId == frame.optString("approval_id") }) { m ->
                onApprovalResolved(frame.optString("approval_id"))
                val approval = m.content as? MessageContent.Approval ?: return@updateWhere m
                val status = if (frame.optString("choice") == "deny") ApprovalStatus.Declined else ApprovalStatus.Approved
                m.copy(content = approval.copy(status = status))
            }
            "web_token" -> onWebToken(frame)
            "web_sessions" -> _webSessions.value = GatewayProtocol.toWebSessions(frame)
            "error" -> {
                if (frame.has("client_id")) reject(frame.optString("client_id"), SendFailure.Rejected)
                Log.w(TAG, "Erreur gateway : ${frame.optString("code")}")
                // Plugin d'avant les sessions web : la trame est inconnue, l'erreur ne porte pas de `ref`.
                // Seules nos demandes de jeton peuvent la provoquer ici : on les clôt sans attendre le délai.
                if (frame.optString("code") == "unknown_type") webTokenRequests.values.forEach { it.complete(WebTokenResult.Unsupported) }
            }
        }
    }

    private fun onDots(dots: List<SubDot>) {
        _dots.value = dots
        val known = dots.mapTo(HashSet()) { it.id } + MAIN_CHAT
        // Dot fermé ailleurs (autre appareil) : sa conversation disparaît aussi ici.
        if (_activeChat.value !in known) _activeChat.value = MAIN_CHAT
        // Un sous-dot fermé quitte aussi les salons où il était invité.
        chats.update { all -> all.filterKeys { it in known }.mapValues { (_, data) -> data.copy(room = data.room.filter { it in known }) } }
        requestedChat?.takeIf { it in known }?.let(::selectChat)
    }

    private fun emitReplyExpression(frame: JSONObject) {
        if (!foreground || !shown || _activeChat.value != MAIN_CHAT || _serverAgent.value?.name != "Menaka") return
        _replyExpressions.tryEmit((frame.opt("expression") as? String)?.takeIf { it.isNotBlank() } ?: "neutral")
    }

    private fun incomingMessage(event: JSONObject, replay: Boolean = false) {
        if (event.optString("type") != "message" || event.optString("role") != "agent" ||
            event.has("reminder_group") || event.optBoolean("ticket") ||
            event.optString("kind") == "takeover" || GatewayProtocol.speakerOf(event) != null) return
        // Completed calls are already seen. Only a missed call merits an alert.
        if (GatewayProtocol.audioCall(event)?.missed == false) return
        val chat = GatewayProtocol.chatOf(event)
        val reminder = event.optBoolean("reminder")
        val authored = !reminder || (event.has("expression") &&
            (event.optBoolean("work_result") || event.optBoolean("personal_check")))
        val liveReply = authored && !replay && chat == MAIN_CHAT &&
            event.optLong("seq") > lastSeq && !event.optBoolean("control")
        if (liveReply) liveReplyId = event.optString("id")
        if (event.has("final") && !event.optBoolean("final")) return
        if (liveReply) emitReplyExpression(event)
        if (reminder) return
        val body = event.optString("text").ifBlank {
            if (event.optString("kind") == "voice") "Voice message" else event.optString("name")
        }
        if (chat == MAIN_CHAT && config?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL)
            app.dotshermes.widget.TaskWidget.refresh(context)
        receipts.incoming(chat, event.optLong("seq"), body, replay = replay)
    }

    private fun onWelcome(frame: JSONObject) {
        val current = config ?: return
        liveReplyId = null
        handshake?.cancel()
        revision = frame.optLong("revision")
        reactionReceipts = frame.optBoolean("reactions")
        sentReactions.clear()
        attempt = 0
        frame.optString("agent_id").takeIf { it.isNotEmpty() }?.let { _serverAgent.value = ServerAgent(it, frame.optString("agent")) }
        app.dotshermes.push.ReminderHints.sync(context, frame.optString("agent_id"), frame.optLong("next_ms"))
        app.dotshermes.push.PersonalCheck.hint(context, frame.optString("agent_id"), frame.optLong("followup_until"))
        if (foreground) app.dotshermes.push.ReminderHints.check(context)
        val history = frame.optJSONArray("history")
        val replayed = if (history == null) emptyList() else List(history.length()) { history.getJSONObject(it) }
        val checkpoint = receipts.checkpoint(frame.optLong("seq"))
        replayed.filter { it.optLong("seq") > checkpoint }.forEach { incomingMessage(it, replay = true) }
        onDots(GatewayProtocol.toDots(frame.optJSONArray("dots")))
        confirmed(replayed)
        if (frame.optBoolean("reset")) {
            chatSearch.reset()
            memoryFiles.reset()
            expireTickets(clearedThrough = frame.optLong("reset_seq"))
            // Nouvelle fenêtre (première connexion ou trop de retard) : le dot principal repart de sa page
            // la plus récente, les sous-dots rechargeront la leur à l'ouverture. On garde le non-envoyé.
            chats.update { all ->
                all.mapValues { (chat, data) ->
                    ChatData(messages = data.messages.filter { it.sender == Sender.User && it.remoteId == null }, loaded = false, room = data.room)
                        .let { if (chat == MAIN_CHAT) it.copy(hasOlder = frame.optBoolean("has_more"), loaded = true) else it }
                }
            }
            val mainMessages = GatewayProtocol.toMessages(replayed)
            updateMessages(MAIN_CHAT) { unsent -> mainMessages + unsent }
            upsertTools(MAIN_CHAT, replayed.filter { it.optString("type") == "tool" }.mapNotNull(::tool))
            updateChat(MAIN_CHAT) { it.copy(oldestSeq = replayed.minOfOrNull { e -> e.optLong("seq") } ?: 0L) }
        } else {
            replayed.groupBy(GatewayProtocol::chatOf).forEach { (chat, events) ->
                upsert(chat, GatewayProtocol.toMessages(events))
                updateMessages(chat) { rows -> rows.sortedBy { it.seq ?: Long.MAX_VALUE } }
                upsertTools(chat, events.filter { it.optString("type") == "tool" }.mapNotNull(::tool))
            }
        }
        frame.rows("patches").groupBy(GatewayProtocol::chatOf).forEach { (chat, changes) ->
            val currentChat = chats.value[chat] ?: return@forEach
            val ids = currentChat.messages.mapTo(HashSet()) { it.remoteId } + currentChat.tools.map { it.id }
            val known = changes.filter { it.optString("id") in ids }
            upsert(chat, GatewayProtocol.toMessages(known))
            upsertTools(chat, known.mapNotNull(::tool))
        }
        canForget = frame.has("forgotten")
        forgotten(GatewayProtocol.forgotten(frame, "forgotten"), frame.strings("forgotten_ids"))
        lastSeq = frame.optLong("seq")
        val activities = frame.optJSONObject("activities")
        val speakers = frame.optJSONObject("speakers")
        chats.update { all ->
            all.mapValues { (chat, data) ->
                data.copy(activity = GatewayProtocol.activity(activities?.optString(chat).orEmpty()), speaker = GatewayProtocol.speakerOf(speakers, chat))
            }
        }
        _connection.value = ConnectionState.Connected(
            gatewayUrl = current.url,
            latencyMs = (SystemClock.elapsedRealtime() - helloSentAt).toInt(),
        )
        firstOutcome?.complete("")
        batteryChanged()
        prefetchTickets(chats.value[MAIN_CHAT]?.messages.orEmpty())
        if (watchingScreen) socket?.send(GatewayProtocol.screenWatch(true))
        requestFirstPage(_activeChat.value)
        flush()
    }

    // A late receipt may first arrive as an echo in a dot's history page after a reset.
    private fun confirmed(events: List<JSONObject>) {
        val clients = events.filter { it.optString("role") == "user" && it.optString("client_id").isNotBlank() }
            .associate { it.optString("client_id") to GatewayProtocol.chatOf(it) }
        if (clients.isEmpty()) return
        val active = sending?.second?.takeIf { id ->
            val chat = clients[id] ?: return@takeIf false
            chats.value[chat]?.messages?.any { it.id == id && it.remoteId == null } == true
        }
        chats.update { all -> all.mapValues { (chat, data) ->
            data.copy(messages = data.messages.filterNot { it.remoteId == null && clients[it.id] == chat })
        } }
        active?.let(::finishDelivery)
    }

    /** Insère ou remplace par identifiant distant, en gardant la clé locale des messages déjà affichés. */
    private fun upsert(chat: String, incoming: List<ChatMessage>) {
        if (incoming.isEmpty()) return
        updateMessages(chat) { list ->
            val byRemote = list.withIndex().associate { (i, m) -> m.remoteId to i }
            val result = list.toMutableList()
            for (message in incoming) {
                val index = byRemote[message.remoteId]
                if (index == null) {
                    val pending = result.indexOfFirst { it.remoteId == null && it.sender == Sender.User }
                    if (pending >= 0) result.add(pending, message) else result += message
                } else {
                    val existing = result[index]
                    result[index] = message.copy(
                        id = existing.id,
                        delivery = maxOf(existing.delivery, message.delivery),
                        content = keepLocalAudio(existing.content, message.content),
                    )
                }
            }
            result
        }
    }

    /** Page d'historique (première d'une conversation ou plus ancienne) : insérée en tête, sans doublon. */
    private fun onHistoryPage(frame: JSONObject) {
        val chat = GatewayProtocol.chatOf(frame)
        val events = frame.optJSONArray("events")
        val page = if (events == null) emptyList() else List(events.length()) { events.getJSONObject(it) }
        confirmed(page)
        val older = GatewayProtocol.toMessages(page)
        if (chat == MAIN_CHAT) prefetchTickets(older)
        val olderTools = page.filter { it.optString("type") == "tool" }.mapNotNull(::tool)
        updateChat(chat) { data ->
            val knownMessages = data.messages.mapNotNullTo(HashSet()) { it.remoteId }
            val snapshots = older.associateBy { it.remoteId }
            val knownTools = data.tools.mapTo(HashSet()) { it.id }
            val pageOldest = page.minOfOrNull { it.optLong("seq") }
            data.copy(
                messages = older.filter { it.remoteId !in knownMessages } + data.messages.map { row ->
                    snapshots[row.remoteId]?.let { row.copy(reactions = it.reactions) } ?: row
                },
                tools = olderTools.filter { it.id !in knownTools } + data.tools,
                oldestSeq = when {
                    pageOldest == null -> data.oldestSeq
                    data.oldestSeq == 0L -> pageOldest
                    else -> minOf(data.oldestSeq, pageOldest)
                },
                hasOlder = frame.optBoolean("has_more") && page.isNotEmpty(),
                loaded = true,
                loadingOlder = false,
            )
        }
    }

    /** Le gateway ne connaît pas nos chemins locaux : on garde le fichier déjà présent sur l'appareil. */
    private fun keepLocalAudio(existing: MessageContent, incoming: MessageContent): MessageContent {
        if (existing is MessageContent.File && incoming is MessageContent.File) {
            return incoming.copy(localPath = incoming.localPath ?: existing.localPath)
        }
        if (existing !is MessageContent.Voice || incoming !is MessageContent.Voice) return incoming
        return incoming.copy(localPath = incoming.localPath ?: existing.localPath, transcript = incoming.transcript ?: existing.transcript)
    }

    private fun upsertTools(chat: String, incoming: List<ToolCall>) {
        if (incoming.isEmpty()) return
        updateChat(chat) { data ->
            val byId = incoming.associateBy { it.id }
            data.copy(tools = data.tools.map { byId[it.id] ?: it } + incoming.filter { new -> data.tools.none { it.id == new.id } })
        }
    }

    private fun bumpSeq(frame: JSONObject) {
        receipts.checkpoint(frame.optLong("seq"))
        lastSeq = maxOf(lastSeq, frame.optLong("seq"))
    }

    private fun updateChat(chat: String, transform: (ChatData) -> ChatData) =
        chats.update { all -> all + (chat to transform(all[chat] ?: ChatData())) }

    private fun updateMessages(chat: String, transform: (List<ChatMessage>) -> List<ChatMessage>) =
        updateChat(chat) { it.copy(messages = transform(it.messages)) }

    private fun findMessage(id: String): ChatMessage? =
        chats.value.values.firstNotNullOfOrNull { data -> data.messages.firstOrNull { it.id == id } }

    /** Les identifiants sont uniques sur toutes les conversations : une mise à jour par id les parcourt toutes. */
    private fun updateWhere(predicate: (ChatMessage) -> Boolean, transform: (ChatMessage) -> ChatMessage) =
        chats.update { all ->
            all.mapValues { (_, data) ->
                if (data.messages.none(predicate)) data else data.copy(messages = data.messages.map { if (predicate(it)) transform(it) else it })
            }
        }
}


private fun JSONObject.strings(name: String): Set<String> {
    val rows = optJSONArray(name) ?: return emptySet()
    return List(rows.length()) { rows.optString(it) }.toSet()
}

// Each non-final chunk is a multiple of three so the joined base64 has no interior padding.
internal const val PART_BYTES = 3 * 1024 * 1024
internal fun partCount(bytes: Long) = ((bytes + PART_BYTES - 1) / PART_BYTES).toInt().coerceAtLeast(1)

data class ScheduledReminder(
    val title: String, val nextMs: Long, val exact: Boolean, val id: String = "",
    val urgent: Boolean = false, val description: String = "", val checkin: String = "",
    val period: Int = 0, val wakeUp: Boolean = false, val wakeReleased: Boolean = false,
    val sleepMs: Long = 0L, val voiceCall: Boolean = false,
) {
    internal constructor(item: JSONObject) : this(
        item.getString("title"), item.getLong("next_ms"), item.getBoolean("exact"), item.optString("id"),
        item.optBoolean("urgent"), item.optString("description"), item.optString("checkin"), item.optInt("period"),
        item.optBoolean("wake_up"), item.optBoolean("wake_released"), item.optLong("sleep_ms"), item.optBoolean("voice_call")
    )

    internal fun edit(title: String, description: String, urgent: Boolean, period: Int, time: Long): JSONObject {
        val original = JSONObject().put("title", this.title).put("id", id).put("exact", exact).put("next_ms", nextMs)
        if (this.urgent || this.period != 0) original.put("period", this.period)
        if (this.urgent || checkin.isNotEmpty()) original.put("checkin", checkin)
        if (this.urgent || this.description.isNotEmpty()) {
            original.put("urgent", this.urgent).put("description", this.description)
        }
        if (wakeUp) original.put("wake_up", true).put("wake_released", wakeReleased).put("sleep_ms", sleepMs)
        if (voiceCall) original.put("voice_call", true)
        return JSONObject().put("type", "reminder_edit").put("original", original)
            .put("independent_repeat", true)
            .put("title", title.trim()).put("description", description).put("urgent", urgent).put("period", period)
            // The displayed occurrence can be deferred. Only explicit time edits should move the series.
            .apply { if (time != nextMs) put("time_ms", time) }
    }
}
