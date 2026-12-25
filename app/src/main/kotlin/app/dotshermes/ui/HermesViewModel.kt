package app.dotshermes.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentRegistry
import app.dotshermes.data.RoutingChatRepository
import app.dotshermes.data.AgentStore
import app.dotshermes.data.model.AgentActivity
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.data.model.GatewayConfig
import app.dotshermes.data.model.MessageContent
import app.dotshermes.ui.dots.appearance
import app.dotshermes.ui.chat.ChatRow
import app.dotshermes.ui.chat.isCommandProgress
import app.dotshermes.ui.chat.buildChatRows
import app.dotshermes.ui.theme.ThemeMode
import app.dotshermes.ui.theme.DoodleDensity
import app.dotshermes.ui.theme.DotPalette
import java.time.Instant
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import android.net.Uri
import app.dotshermes.attach.Attachments
import app.dotshermes.data.model.ActivitySnapshot
import app.dotshermes.data.model.UsageWindow
import app.dotshermes.data.model.CronAction
import app.dotshermes.data.model.ScreenInput
import app.dotshermes.data.model.ScreenState
import app.dotshermes.data.model.ToolCall
import app.dotshermes.ui.activity.TurnSummary
import app.dotshermes.ui.activity.summarizeTurns
import app.dotshermes.ui.activity.currentTurnTools
import kotlinx.coroutines.flow.map
import java.io.File
import app.dotshermes.voice.Playback
import app.dotshermes.voice.RecordingState
import app.dotshermes.voice.VoicePlayer
import app.dotshermes.voice.VoiceRecorder

data class ChatUiState(
    val agentName: String = "Menaka",
    val activity: AgentActivity = AgentActivity.Idle,
    val rows: List<ChatRow> = emptyList(),
    val messageCount: Int = 0,
    /** Apparence de chaque sous-dot, pour la mascotte au-dessus de ses bulles. */
    val speakerLooks: Map<String, DotAppearance> = emptyMap(),
)

private val DoneWords = listOf("fait", "done", "finished")

class HermesViewModel(
    /** L'agent affiché (ou la démo) : toutes les actions de l'écran passent par lui. */
    private val repository: RoutingChatRepository,
    private val agents: AgentRegistry,
    private val recorder: VoiceRecorder,
    private val player: VoicePlayer,
    private val attachments: Attachments,
) : ViewModel() {

    val screen: StateFlow<ScreenState> = repository.screen
    val activitySnapshot: StateFlow<ActivitySnapshot?> = repository.activitySnapshot
    val usage: StateFlow<UsageWindow?> = repository.usage

    /** Les derniers échanges et le travail qu'ils ont déclenché, pour la vue Activité. */
    val turns: StateFlow<List<TurnSummary>> = combine(repository.messages, repository.tools) { messages, tools ->
        summarizeTurns(messages, tools)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Outils du tour en cours (le dernier tour qui a des outils), pour « En ce moment ». */
    val liveTools: StateFlow<List<ToolCall>> = combine(repository.messages, repository.tools, repository.activity) { messages, tools, activity ->
        currentTurnTools(messages, tools, busy = activity != AgentActivity.Idle)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val recording: StateFlow<RecordingState?> = recorder.state
    val playback: StateFlow<Playback> = player.state

    init {
        agents.connectSaved()
    }

    val connection: StateFlow<ConnectionState> = repository.connection
    val appearance: StateFlow<DotAppearance> = agents.activeAppearance

    val activeAgent: StateFlow<String?> = agents.activeId
    /** First pairing may be cancelled while the gateway responds. */
    val addingAgent: StateFlow<Boolean> = agents.pending.map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, agents.pending.value != null)

    fun cancelAddAgent() = agents.cancelAdd()

    val activeChat: StateFlow<String> = repository.activeChat
    val unread: StateFlow<Map<String, Int>> = repository.unread

    val chat: StateFlow<ChatUiState> =
        combine(appearance, repository.messages, repository.hasOlder, repository.activity, repository.dots) {
                look, messages, hasOlder, activity, dots ->
            val visibleMessages = messages.filterNot {
                (it.sender == app.dotshermes.data.model.Sender.Agent && (it.content as? app.dotshermes.data.model.MessageContent.Text)?.text?.trim() ==
                    "Codex thread could not be resumed; starting a new one.") ||
                    it.isCommandProgress()
            }
            ChatUiState(
                agentName = look.displayName,
                activity = if (activity is AgentActivity.Working) AgentActivity.Thinking else activity,
                rows = buildChatRows(visibleMessages, activity, hasOlder = hasOlder),
                messageCount = messages.size,
                speakerLooks = dots.associate { it.id to it.appearance(look) },
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatUiState())

    fun connect(token: String) {
        val config = GatewayConfig(BuildConfig.DEFAULT_GATEWAY_URL, token.trim())
        viewModelScope.launch {
            if (config.isDemo) {
                repository.connect(config)
                return@launch
            }
            repository.leaveDemo()
            val active = agents.activeId.value
            if (agents.pending.value != null || active == null || agents.store.get(active) == null) agents.connectNew(config)
            else agents.reconnect(active, config)
        }
    }

    fun disconnect() {
        if (repository.isDemo) {
            repository.leaveDemo()
            return
        }
        agents.activeId.value?.let(agents::remove)
    }

    fun send(text: String, replyTo: String? = null) {
        if (text.isNotBlank()) repository.send(text.trim(), replyTo)
    }

    /** Lecture d'un vocal : fichier local tout de suite, sinon téléchargé une fois auprès du gateway. */
    fun toggleVoice(messageId: String) {
        val current = player.state.value
        if (current.messageId == messageId && current.loading) return
        viewModelScope.launch {
            if (current.messageId != messageId) player.markLoading(messageId)
            val file = repository.attachmentFile(messageId)
            if (file == null) player.stop() else player.toggle(messageId, file)
        }
    }

    fun seekVoice(messageId: String, fraction: Float) = player.seek(messageId, fraction)

    /** Fichier choisi sur le téléphone : copié en privé puis envoyé, avec le brouillon comme légende. */
    fun sendAttachment(uri: Uri, caption: String, replyTo: String?, dismissPreview: Boolean, onTooBig: () -> Unit, saved: (Boolean) -> Unit) {
        val target = agents.activeId.value?.let(agents::repo)
        val chat = activeChat.value
        viewModelScope.launch {
            var tooLarge = false
            var name = "Attachment"
            val file = runCatching { attachments.import(uri, { name = it }) { tooLarge = true } }.getOrNull()
            when {
                file == null && target != null -> target.failedImport(chat, name, caption.trim(), tooLarge, replyTo = replyTo, dismissPreview = dismissPreview, saved = saved)
                file == null -> {
                    if (tooLarge) onTooBig()
                    saved(false)
                }
                target != null -> target.sendAttachment(chat, file.file, file.name, file.mime, caption.trim(), replyTo, dismissPreview, saved)
                else -> {
                    repository.sendFile(file.file, file.name, file.mime, caption.trim(), replyTo)
                    saved(true)
                }
            }
        }
    }

    suspend fun attachmentFile(messageId: String): File? = repository.attachmentFile(messageId)

    fun openAttachment(file: File, mime: String) = attachments.open(file, mime)

    fun watchScreen(on: Boolean, takeover: Boolean) = repository.watchScreen(on, takeover)

    fun screenInput(input: ScreenInput) = repository.screenInput(input)

    /**
     * Fin de la prise en main. L'agent attend d'ordinaire sur une question (outil clarify, qui garde
     * son tour — et donc son navigateur — ouvert) : on y répond. Sinon, on le lui dit dans la conversation.
     */
    /** [doneAnswer] / [doneMessage] : réponse et message envoyés à l'agent, dans la langue du téléphone. */
    fun handBackScreen(doneAnswer: String, doneMessage: String) {
        // Demande explicite de l'agent (outil browser_request_takeover) : c'est elle qui retient son tour.
        repository.messages.value.lastOrNull { !it.historicalRoom && (it.content as? MessageContent.Takeover)?.pending == true }?.let {
            repository.finishTakeover(it.id)
            return
        }
        val pending = repository.messages.value.lastOrNull { !it.historicalRoom && (it.content as? MessageContent.Clarify)?.answer == null && it.content is MessageContent.Clarify }
        if (pending != null) {
            val choices = (pending.content as MessageContent.Clarify).choices
            // Le choix proposé par l'agent qui veut dire « c'est fait » (il peut répondre en français ou en anglais).
            val done = choices.firstOrNull { c -> DoneWords.any { c.contains(it, ignoreCase = true) } }
            repository.answerClarify(pending.id, done ?: doneAnswer)
        } else {
            repository.send(doneMessage)
        }
    }

    fun refreshActivity() = repository.refreshActivity()

    fun requestUsage(from: Instant, to: Instant) = repository.requestUsage(from, to)

    fun cronAction(id: String, action: CronAction) = repository.cronAction(id, action)

    fun stopTurn() = repository.stopTurn()

    fun loadOlder() = repository.loadOlder()

    override fun onCleared() {
        player.stop()
    }

    fun toggleReaction(messageId: String, emoji: String) = repository.toggleReaction(messageId, emoji)

    fun answerApproval(messageId: String, approved: Boolean) = repository.answerApproval(messageId, approved)

    fun answerClarify(messageId: String, response: String) = repository.answerClarify(messageId, response)

    /** Réglages du dot principal de l'agent affiché : chaque agent a son nom et sa couleur. */
    private val activeStore get() = agents.appearance(agents.activeId.value ?: AgentStore.PRIMARY_ID)

    fun setDoodles(density: DoodleDensity) = activeStore.setDoodles(density)
    fun setPalette(palette: DotPalette) = activeStore.setPalette(palette)

    fun setAgentName(name: String) = activeStore.setName(name)

    fun setTheme(theme: ThemeMode) = agents.theme.setTheme(theme)
}
