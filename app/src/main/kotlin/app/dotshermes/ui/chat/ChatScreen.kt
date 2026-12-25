package app.dotshermes.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.voice.Dictation
import app.dotshermes.AppContainer
import app.dotshermes.widget.TaskWidget
import androidx.compose.material.icons.rounded.Stop
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.data.model.AgentActivity
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.components.CircleIconButton
import app.dotshermes.ui.dot.ClayDot
import androidx.compose.material.icons.rounded.Call
import app.dotshermes.ui.dot.DotMood
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.ui.update.UpdatePill
import app.dotshermes.update.UpdateState
import app.dotshermes.voice.Playback
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.ui.dots.HeroDot
import app.dotshermes.ui.dots.HeroDots
import androidx.compose.material3.CircularProgressIndicator
import android.net.Uri
import android.widget.Toast
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.Language
import app.dotshermes.data.model.ScreenState
import app.dotshermes.data.model.ToolKind
import app.dotshermes.voice.RecordingState
import android.Manifest
import java.time.ZoneId
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.core.content.ContextCompat
import androidx.compose.ui.res.stringResource
import app.dotshermes.R
import app.dotshermes.ui.calendarDate
import app.dotshermes.ui.dayLabel
import app.dotshermes.ui.rememberToday
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.push.DueReminder
import app.dotshermes.data.model.Sender
import app.dotshermes.data.model.SubDot
import app.dotshermes.ui.dot.DotSpecies
import app.dotshermes.ui.theme.DotPalettes

internal fun composerBlockReason(length: Int, pendingSpeech: Boolean, groupAttachment: Boolean): String? = when {
    groupAttachment -> "Group rooms only accept text. Close the room to send attachments."
    pendingSpeech -> "Finish or discard the current dictation before sending."
    length > app.dotshermes.attach.SHARE_TEXT_LIMIT -> "Message and quote exceed 16,000 characters. Shorten the message or cancel the reply."
    else -> null
}

fun AgentActivity.toMood(): DotMood = when (this) {
    AgentActivity.Idle -> DotMood.Idle
    AgentActivity.Thinking, is AgentActivity.Working -> DotMood.Thinking
    AgentActivity.Typing -> DotMood.Talking
    AgentActivity.Reacting -> DotMood.Happy
}

@Composable
private fun AgentActivity.statusLabel(): String? = when (this) {
    AgentActivity.Idle, AgentActivity.Reacting -> null
    AgentActivity.Thinking, AgentActivity.Typing, is AgentActivity.Working -> stringResource(R.string.status_typing)
}

/** Micro et lecteur : état et actions, regroupés pour ne pas alourdir la signature de l'écran. */
class VoiceControls(
    val recording: androidx.compose.runtime.State<RecordingState?>,
    val playback: Playback,
    val onStartRecording: () -> Boolean,
    val onSendRecording: () -> Unit,
    val onCancelRecording: () -> Unit,
    val onToggle: (messageId: String) -> Unit,
    val onSeek: (messageId: String, fraction: Float) -> Unit,
)

// Open the notification's screen directly. History must never schedule or redeliver an alert.
private fun ChatMessage.reminderFor(agent: String?): DueReminder? {
    val checkin = reminderCheckin ?: return null
    val body = (content as? MessageContent.Text)?.text ?: return null
    if (agent == null || remoteId.isNullOrBlank() || body.isBlank()) return null
    return DueReminder(remoteId, body, agent, at = sentAt.toEpochMilli(), checkin = checkin)
}

/** La conversation unique avec l'agent. */
@Composable
fun ChatScreen(
    state: ChatUiState,
    connection: ConnectionState.Connected?,
    appearance: DotAppearance,
    onSend: (String) -> Unit,
    onReact: (messageId: String, emoji: String) -> Unit,
    onApproval: (messageId: String, approved: Boolean) -> Unit,
    onClarify: (messageId: String, response: String) -> Unit,
    onOpenAgent: () -> Unit,
    voice: VoiceControls,
    onOpenActivity: () -> Unit = {},
    onOpenScreen: () -> Unit = {},
    screen: ScreenState = ScreenState(),
    browsing: Boolean = false,
    onLoadOlder: () -> Unit = {},
    onTakeover: () -> Unit = {},
    /** Messages non lus dans les autres dots : pastille sur le bouton qui ouvre la fiche des dots. */
    otherUnread: Int = 0,
    /** Tous les dots dans l'ordre : le suivant se devine derrière la mascotte, un glissement y passe. */
    heroDots: List<HeroDot> = emptyList(),
    activeChat: String = MAIN_CHAT,
    canRead: Boolean = false,
    chatLoaded: Boolean = true,
    onQueue: ((String, String?, String?, Boolean, (Boolean) -> Unit) -> Unit)? = null,
    chatUnread: Int = 0,
    onSwitchDot: (String) -> Unit = {},
    onSendFile: (uri: Uri, caption: String, replyTo: String?, dismissPreview: Boolean, onTooBig: () -> Unit, saved: (Boolean) -> Unit) -> Unit = { _, _, _, _, _, saved -> saved(false) },
    attachments: AttachmentControls? = null,
    /** Salon de groupe : invite ces sous-dots dans la conversation affichée (liste vide : salon fermé). */
    onSetRoom: (List<String>) -> Unit = {},
    /** Plusieurs agents Hermes : le nom de l'en-tête ouvre leur menu ; null avec un seul agent (en-tête d'avant). */
    onOpenAgents: (() -> Unit)? = null,
    /** Messages non lus chez les autres agents : pastille à côté du nom. */
    otherAgentsUnread: Int = 0,
    updateState: UpdateState = UpdateState.Idle,
    onUpdate: () -> Unit = {},
    onReport: ((ChatMessage) -> Unit)? = null,
    onWatchBrowser: (() -> Unit)? = null,
    onOpenBrowser: (() -> Unit)? = null,
    chatUncovered: Boolean = canRead,
) {
    val palette = LocalDotPalette.current
    val context = LocalContext.current
    val agent by AppContainer.agents.activeId.collectAsStateWithLifecycle()
    val revision by Dictation.revision.collectAsStateWithLifecycle()
    val prefs = Dictation.prefs(context)
    val scope = rememberCoroutineScope()
    var uploading by remember { mutableStateOf(false) }
    val tick = rememberChatTick()
    val export = key(agent, activeChat) { rememberChatExport(attachments) }
    var menu by remember(agent, activeChat) { mutableStateOf<MessageTarget?>(null) }
    var followUp by remember(agent, activeChat) { mutableStateOf<Pair<ChatMessage, FollowUp>?>(null) }
    val repo = remember(agent, connection?.demo) { agent?.takeUnless { connection?.demo == true }?.let(AppContainer.agents::repo) }
    val reminderAgent = agent?.takeIf {
        activeChat == MAIN_CHAT && state.room.isEmpty() && connection?.demo != true &&
            AppContainer.agents.store.get(it)?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL
    }
    val receipts = repo?.receipts
    val nav = remember(repo, activeChat) { ChatNavigation(receipts, activeChat) }
    LaunchedEffect(nav) { receipts?.hidden?.collect { nav.refresh() } }
    val messages = remember(state.rows) { state.rows.navigableMessages() }
    val byReference = remember(messages) { messages.associateBy { it.reference } }
    fun deleteChoice(chosen: List<ChatMessage>): DeleteChoice? {
        if (receipts == null) return null
        val ids = chosen.mapNotNull { it.remoteId }
        val able = repo.canForget && activeChat == MAIN_CHAT && state.room.isEmpty() && ids.size == chosen.size && ids.size in 1..50
        return DeleteChoice(hide = { nav.delete(chosen) },
            forget = if (able) ({ confirm -> repo.forget(ids, confirm) }) else null)
    }
    val selection = remember(messages, nav.selected) {
        if (nav.selected.isEmpty()) emptyList() else messages.filter { it.id in nav.selected }
    }
    LaunchedEffect(nav, messages) {
        if (selection.size != nav.selected.size) nav.selected = selection.mapTo(mutableSetOf()) { it.id }
        if (menu?.message?.let { target -> messages.none { it.id == target.id } } == true) menu = null
    }
    val selecting = selection.isNotEmpty()
    val more = (state.rows.lastOrNull() as? ChatRow.Older)?.hasMore == true
    val cursor = repo?.oldestSeq?.collectAsStateWithLifecycle()?.value?.takeIf { it > 0 } ?: messages.lastOrNull()?.seq
    val online = connection?.online == true

    // Keep only the reference for a linked draft. The widget uses its own two-line reminder.
    var replyId by key(agent, activeChat) { rememberSaveable { mutableStateOf<String?>(null) } }
    var reminderQuote by key(agent, activeChat) { rememberSaveable { mutableStateOf<String?>(null) } }
    val source = replyId?.let { id -> byReference[id] ?: messages.find { it.id == id } }
    val replyTo = source?.remoteId ?: source?.id?.takeIf { connection?.demo == true }
    val reply = remember(source, reminderQuote) { source?.summary() ?: reminderQuote }
    fun clearReply() { replyId = null; reminderQuote = null }
    // Never convert a reply into a direct answer when history is cleared or still loading.
    fun missingSource(): Boolean {
        // An unsent message has no id yet. Quoting it without one would outlive forgetting it.
        val unsent = source?.sender == Sender.User && replyTo == null
        if (replyId == null || (source != null && !unsent)) return false
        Toast.makeText(context, if (unsent) "That message hasn’t sent yet. Cancel the reply to send separately."
            else "Original message unavailable. Cancel the reply to send separately.", Toast.LENGTH_SHORT).show()
        return true
    }
    fun withReply(body: String) = reply?.let { it.lineSequence().joinToString("\n") { line -> "> $line" } + "\n\n" + body } ?: body
    var draft by rememberSaveable(agent, activeChat) {
        mutableStateOf(if (activeChat == MAIN_CHAT) prefs.getString("draft-$agent", "").orEmpty() else "")
    }
    val previews = repo?.previews
    val link = remember(draft) { app.dotshermes.data.gateway.previewLinks(draft, 1).firstOrNull() }
    var dismissed by rememberSaveable(agent, activeChat, link?.url) { mutableStateOf(false) }
    val audio = remember(revision, agent) { prefs.getString("audio-$agent", null) }
    val phase by remember(voice.recording, audio, revision, agent, activeChat) {
        derivedStateOf {
            val live = voice.recording.value?.takeIf { it.owner == null || it.owner == agent }
            when {
                activeChat != MAIN_CHAT -> DictationPhase.Idle
                live?.finishing == true -> DictationPhase.Finishing
                live != null -> DictationPhase.Recording
                audio == null -> DictationPhase.Idle
                prefs.getBoolean("failed-$agent", false) -> DictationPhase.Failed
                else -> DictationPhase.Queued
            }
        }
    }
    LaunchedEffect(draft, activeChat, agent) {
        if (activeChat == MAIN_CHAT && agent != null && AppContainer.agents.store.get(agent!!) != null) {
            if (draft.isBlank()) prefs.edit().remove("draft-$agent").apply()
            else prefs.edit().putString("draft-$agent", draft).apply()
        }
    }
    var attachmentsOpen by remember(agent, activeChat) { mutableStateOf(false) }
    // Keep both the camera result and its review scoped to the conversation that opened it.
    var photo by key(agent, activeChat) { rememberSaveable { mutableStateOf<java.io.File?>(null) } }
    val takePhoto = key(agent, activeChat) { rememberCameraLauncher { photo = it } }
    var roomSheetOpen by rememberSaveable { mutableStateOf(false) }
    val listState = key(agent, activeChat) { rememberLazyListState() }
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycle.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    val pending = key(agent) { receipts?.unread?.collectAsStateWithLifecycle()?.value?.get(activeChat).orEmpty() }
    val unread = remember(agent, activeChat, started) { UnreadSession() }
    val ids = unread.targets(pending)
    val timeline = remember(state.rows, ids) { state.rows.withUnread(ids) }
    val today = rememberToday()
    val marker = timeline.divider
    val dragging by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(timeline.loadBefore, cursor, connection?.online, started) {
        if (started && timeline.loadBefore != null) onLoadOlder()
    }
    val timeWidth = with(LocalDensity.current) { 76.sp.toPx() }
    val timeReveal = remember(agent, activeChat, timeWidth) { TimestampReveal(scope, timeWidth) }
    val requested by app.dotshermes.push.Notifications.requestedChat.collectAsStateWithLifecycle()
    val widgetRequest = requested?.takeIf {
        it.completion != null && it.agent == agent && it.chat == activeChat && activeChat == MAIN_CHAT
    }
    LaunchedEffect(requested, agent, activeChat, state.rows.isEmpty(), canRead, pending.isEmpty()) {
        val target = requested ?: return@LaunchedEffect
        if (target.agent == agent && target.chat == activeChat) {
            nav.browser = null
            nav.selected = emptySet()
            nav.destination = null
        }
        if (target.addReminder || target.reminderKey != null) return@LaunchedEffect
        if (widgetRequest != null) {
            menu = null
            attachmentsOpen = false
            roomSheetOpen = false
            return@LaunchedEffect
        }
        if (canRead && target.agent == agent && target.chat == activeChat && state.rows.isNotEmpty()) {
            menu = null
            attachmentsOpen = false
            if (pending.isEmpty()) {
                listState.scrollToItem(0)
                app.dotshermes.push.Notifications.requestedChat.compareAndSet(target, null)
            }
        }
    }

    /** Qui parle dans un salon : un sous-dot invité, ou le dot de la conversation ; un sous-dot fermé depuis garde son nom. */
    fun lookFor(message: ChatMessage): DotAppearance {
        val id = message.speaker ?: return appearance
        return state.speakerLooks[id] ?: DotAppearance(name = message.speakerName ?: "Dot", palette = DotPalettes.Sky, species = DotSpecies.Nuage)
    }

    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val inputFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun beginReply(source: ChatMessage) {
        reminderQuote = null
        replyId = source.reference
        attachmentsOpen = false
        if (phase != DictationPhase.Recording) {
            inputFocus.requestFocus()
            keyboard?.show()
        }
    }

    val threshold = with(LocalDensity.current) { 48.dp.roundToPx() }
    val atLatest by remember(listState, threshold) {
        derivedStateOf { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset <= threshold }
    }
    val showJump = !atLatest && menu == null && !attachmentsOpen && nav.destination == null
    fun jumpToLatest() {
        scope.launch { listState.animateScrollToItem(0) }
    }
    fun sentReply() {
        unread.dismiss(ids)
        jumpToLatest()
    }
    // Capture the old viewport before the reverse list anchors to a new first row.
    val newestKey = state.rows.firstOrNull()?.key
    val follow = remember(newestKey) { atLatest && menu == null && nav.browser == null && !selecting && nav.destination == null && !listState.isScrollInProgress }
    LaunchedEffect(newestKey) {
        if (follow && menu == null && !listState.isScrollInProgress && widgetRequest == null &&
            pending.isEmpty() && timeline.loadBefore == null)
            listState.animateScrollToItem(0)
    }

    // Seul le sur-message le plus récent porte l'aperçu de l'écran : c'est lui qui correspond au navigateur actuel.
    val newestToolsKey = state.rows.firstOrNull { it is ChatRow.Tools }?.key

    var committing by remember(agent, activeChat) { mutableStateOf(false) }
    fun readyToSend(body: String, attachment: Boolean): Boolean {
        if (committing || uploading || selecting || nav.browser != null || missingSource()) return false
        // The worker may have saved a transcript one frame before the editor consumes it.
        val pending = activeChat == MAIN_CHAT && (phase != DictationPhase.Idle ||
            prefs.contains("audio-$agent") || prefs.contains("text-$agent"))
        val reason = composerBlockReason(body.length, pending, attachment && state.room.isNotEmpty())
        if (reason != null) Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
        return reason == null
    }
    fun attach(uri: Uri) {
        val caption = withReply(draft)
        if (!readyToSend(caption, attachment = true)) return
        photo = null
        val quoted = replyId
        val task = reminderQuote
        attachmentsOpen = false
        committing = true
        onSendFile(uri, caption, replyTo, dismissed, {
            Toast.makeText(context, R.string.chat_file_too_big, Toast.LENGTH_SHORT).show()
        }) { ok ->
            committing = false
            if (ok) {
                sentReply()
                if (replyId == quoted && reminderQuote == task && withReply(draft) == caption) {
                    draft = ""
                    clearReply()
                }
            }
        }
    }

    fun sendPhoto(file: java.io.File) {
        if (photo != file) return
        attach(context.cameraUri(file))
    }

    val portraitTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 7.dp
    val headerGlass = rememberGraphicsLayer()
    var headerHeightPx by remember { mutableIntStateOf(0) }
    val headerHeight = with(LocalDensity.current) { headerHeightPx.toDp() }

    // The viewport extends under both overlays. Only the scroll endpoints need clearance.
    var composerHeightPx by remember { mutableIntStateOf(0) }
    val composerHeight = with(LocalDensity.current) { composerHeightPx.toDp() }
    val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    val headerVisible = focused && lifecycle == androidx.lifecycle.Lifecycle.State.RESUMED &&
        menu == null && followUp == null && !roomSheetOpen && !attachmentsOpen && photo == null &&
        nav.browser == null && !selecting && nav.destination == null

    val visible = canRead && headerVisible
    // Only a tap in this visible composer can earn a completion signal. Don't replay
    // it when a saved transcript comes back after switching chats or resuming.
    var awaitingTranscript by remember(agent, activeChat, visible) { mutableStateOf(false) }
    val confirm = rememberChatConfirm()
    LaunchedEffect(revision, agent, activeChat) {
        if (activeChat == MAIN_CHAT && agent != null) {
            val merged = Dictation.takeDraft(context, agent!!, draft)
            val added = merged != draft
            draft = merged
            if (added && visible && awaitingTranscript) confirm()
            if (added || phase == DictationPhase.Idle || phase == DictationPhase.Failed) awaitingTranscript = false
        }
    }
    val attention = remember(agent, activeChat) { PortraitAttention(scope) }
    val receiveExpressions = visible && activeChat == MAIN_CHAT && state.room.isEmpty() &&
        appearance.species == DotSpecies.Menaka
    LaunchedEffect(repo, receiveExpressions, attention) {
        if (receiveExpressions) repo?.replyExpressions?.collect { attention.reply(it) }
    }
    fun reactTo(message: ChatMessage, emoji: String) {
        tick()
        onReact(message.id, emoji)
        if (message.sender == Sender.Agent && message.speaker == null && state.room.isEmpty()) {
            attention.reaction(emoji, message.reactions[Sender.User])
        }
    }

    JumpToMessage(nav, timeline.rows, listState, headerHeightPx, cursor, more, online, onLoadOlder)

    fun submit(text: String) {
        val outgoing = withReply(text)
        if (!readyToSend(outgoing, attachment = false)) return
        attention.clear()
        committing = true
        val typed = draft
        val quote = reply
        val quoteId = replyId
        val widgetQuote = reminderQuote
        fun saved(ok: Boolean) {
            committing = false
            if (ok) {
                sentReply()
                if (replyId == quoteId && reminderQuote == widgetQuote) clearReply()
                if (text == typed && draft == typed) draft = ""
                attachmentsOpen = false
            }
        }
        // Only a visible review answered directly from the private composer can authorize.
        val layout = listState.layoutInfo
        val visibleReview = if (visible && chatLoaded && activeChat == MAIN_CHAT && quote == null && quoteId == null && widgetRequest == null &&
            !listState.isScrollInProgress && text == typed && state.room.isEmpty())
            layout.visibleItemsInfo.firstNotNullOfOrNull { item ->
                val row = timeline.rows.getOrNull(item.index) as? ChatRow.Bubble
                val shown = minOf(item.offset + item.size, layout.viewportEndOffset - headerHeightPx) - maxOf(item.offset, 0)
                row?.message?.remoteId?.takeIf { it.startsWith("review-") && row.key == item.key && shown >= minOf(item.size, threshold) }
            } else null
        if (onQueue != null) onQueue(outgoing, visibleReview, replyTo, text == typed && dismissed, ::saved)
        else {
            onSend(outgoing)
            saved(true)
        }
    }

    LaunchedEffect(requested, canRead, agent, activeChat, phase, focused, lifecycle, photo, chatLoaded, committing, uploading) {
        val target = requested ?: return@LaunchedEffect
        if (!target.addReminder && target.reminderKey == null) return@LaunchedEffect
        if (target.agent != agent || target.chat != MAIN_CHAT || activeChat != MAIN_CHAT || !canRead ||
            !chatLoaded || !focused || lifecycle != androidx.lifecycle.Lifecycle.State.RESUMED || photo != null ||
            phase != DictationPhase.Idle || committing || uploading) return@LaunchedEffect
        if (!app.dotshermes.push.Notifications.requestedChat.compareAndSet(target, null)) return@LaunchedEffect
        menu = null
        attachmentsOpen = false
        roomSheetOpen = false
        if (target.reminderKey != null) {
            // Resolve the exact version from the paired owner's cache, never from incoming text.
            val task = TaskWidget.snapshot(context).singleOrNull { it.key == target.reminderKey }
            if (task == null || TaskWidget.owner()?.id != target.agent) {
                Toast.makeText(context, R.string.widget_changed, Toast.LENGTH_SHORT).show()
                return@LaunchedEffect
            }
            onSetRoom(emptyList())
            replyId = null
            reminderQuote = task.reminderQuote()
        } else if (draft.isBlank() && reply == null) draft = "Add reminder "
        inputFocus.requestFocus()
        keyboard?.show()
    }
    val widgetSend = widgetRequest?.let { target ->
        widgetSendMotion(target, timeline.rows, listState, composerHeightPx,
            ready = visible && chatLoaded && headerHeightPx > 0 && composerHeightPx > 0)
    }
    val ready = visible && chatLoaded && headerHeightPx > 0 && composerHeightPx > 0
    val open = requested?.takeIf {
        it.agent == agent && it.chat == activeChat && !it.addReminder &&
            it.reminderKey == null && it.completion == null && pending.isNotEmpty()
    }
    val needsPosition = marker != null && marker.first != unread.positioned
    // A reconnect can prepend a full page in one frame. Read the position before the
    // list anchors to the last cached bubble, which will no longer be at the bottom.
    val wasAtLatest = remember(unread, marker?.first) { ready && atLatest && !listState.isScrollInProgress }
    LaunchedEffect(ready, marker?.first, open, dragging, widgetRequest) {
        if (!ready || marker == null || (!needsPosition && open == null)) return@LaunchedEffect
        // Opening a notification takes priority. Never move someone already browsing older messages.
        if (widgetRequest == null && !dragging && !listState.isScrollInProgress &&
            nav.highlight == null && (wasAtLatest || atLatest || open != null)) {
            listState.showUnread(timeline, headerHeightPx, animate = false)
        }
        unread.positioned = marker.first
        if (open != null) app.dotshermes.push.Notifications.requestedChat.compareAndSet(open, null)
    }
    val reveal = unread.reveal(marker?.first, ready && !needsPosition)
    val currentTimeline by androidx.compose.runtime.rememberUpdatedState(timeline)
    // The list is measured upwards from the composer. Use the existing status slot
    // when a whole screen of messages fits between two day separators.
    val headerDay by remember(listState, headerHeightPx) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val top = layout.viewportEndOffset - headerHeightPx
            var message: ChatMessage? = null
            for (item in layout.visibleItemsInfo) {
                if (item.offset >= top || item.offset + item.size <= 0) continue
                val row = currentTimeline.rows.getOrNull(item.index)
                if (row?.key != item.key) continue
                if (row is ChatRow.Day && item.offset + item.size / 2 in 0 until top) return@derivedStateOf null
                if (row is ChatRow.Bubble) message = row.message
            }
            message?.sentAt?.atZone(ZoneId.systemDefault())?.toLocalDate()
        }
    }
    LaunchedEffect(ready, unread, listState, marker, needsPosition, timeline.loadBefore, ids) {
        if (!ready || receipts == null || needsPosition || timeline.loadBefore != null) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow {
            val layout = listState.layoutInfo
            // Reverse layout measures from the composer upwards. Ignore both floating overlays.
            val top = layout.viewportEndOffset - headerHeightPx
            if (listState.isScrollInProgress) return@snapshotFlow null
            val divider = layout.visibleItemsInfo.firstOrNull { it.key == marker?.key }
            val past = marker != null && (divider?.let { it.offset >= top }
                ?: ((layout.visibleItemsInfo.lastOrNull()?.index ?: -1) < currentTimeline.index))
            val seq = layout.visibleItemsInfo.firstNotNullOfOrNull { item ->
                val bubble = currentTimeline.rows.getOrNull(item.index) as? ChatRow.Bubble
                val shown = minOf(item.offset + item.size, top) - maxOf(item.offset, 0)
                bubble?.message?.seq?.takeIf {
                    item.key == bubble.key && bubble.message.sender == app.dotshermes.data.model.Sender.Agent &&
                        shown >= minOf(item.size, threshold, top / 2) && shown > 0
                }
            }
            seq to past
        }.collectLatest { position ->
            val (seq, past) = position ?: return@collectLatest
            if (past && marker != null && unread.hasSeen(marker.first)) unread.dismiss(ids)
            if (seq != null) {
                kotlinx.coroutines.delay(300)
                if (marker != null && seq >= marker.first && !past) unread.hold(ids)
                receipts.readThrough(activeChat, seq)
            }
        }
    }

    ChatSurface {
        val readyForMotion = chatUncovered && chatLoaded && headerVisible
        val goodbye = rememberGoodbye(
            readyForMotion && activeChat == MAIN_CHAT && appearance.species == DotSpecies.Menaka &&
                (canRead || connection?.demo == true) && WindowInsets.ime.getBottom(LocalDensity.current) == 0
        )
        val wallpaper = if (readyForMotion && rememberChatFeature("doodle_motion")) rememberDoodleMotion() else null
        ChatDoodles(appearance.doodles, motion = wallpaper, composerHeightPx = composerHeightPx)
        Box(Modifier.fillMaxSize().imePadding()
            .then(if (menu != null || attachmentsOpen || nav.browser != null) Modifier.clearAndSetSemantics {} else Modifier)) {
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.fillMaxSize().underChatHeader(portraitTop, headerHeight, headerGlass),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = headerHeight, bottom = composerHeight + 4.dp),
            ) {
                items(timeline.rows, key = { it.key }, contentType = { it::class }) { row ->
                    val lifted = menu?.takeIf { row is ChatRow.Bubble && row.message.id == it.message.id }
                    val fade = if (lifted == null) Modifier else Modifier.graphicsLayer {
                        alpha = 1f - (lifted.lift.value * 3f).coerceAtMost(1f)
                    }
                    val movement = when {
                        widgetSend?.key == row.key -> widgetSend.modifier
                        row is ChatRow.Unread -> Modifier
                        else -> Modifier.animateItem()
                    }
                    val bubble = (row as? ChatRow.Bubble)?.message
                    val highlighted = bubble != null && bubble.reference == nav.highlight
                    val chosen = bubble != null && bubble.id in nav.selected
                    val selectable = selecting && bubble != null && bubble.reference in byReference
                    val tint = if (highlighted || chosen) palette.deep.copy(alpha = .26f) else Color.Transparent
                    Box(movement.fillMaxWidth().then(fade).background(tint, RoundedCornerShape(18.dp))
                        .then(if (highlighted) Modifier.semantics { stateDescription = "Highlighted message" } else Modifier)) {
                        when (row) {
                            is ChatRow.Unread -> UnreadDivider(row.count, reveal)
                            is ChatRow.Action -> ActionPill(row) { id ->
                                agent?.let { app.dotshermes.device.changeProgress(context, it, id) }
                            }
                            is ChatRow.Day -> DaySeparator(dayLabel(row.date, today))
                            is ChatRow.Bubble -> Box(if (selectable) Modifier.clearAndSetSemantics {} else Modifier) {
                                MessageRow(
                                    headerHeightPx = headerHeightPx,
                                    row = row,
                                    onOpenReminder = row.message.reminderFor(reminderAgent)?.let { item ->
                                        { tick(); context.startActivity(item.intent(context)) }
                                    },
                                    recovery = { agent?.let { DeliveryRecovery(row.message, it, activeChat) } },
                                    onMenu = {
                                        if (menu == null) tick()
                                        menu = it
                                    },
                                    nav = nav,
                                    previews = previews.takeIf { canRead },
                                    avoidJump = showJump,
                                    replySource = byReference[row.message.replyTo],
                                    agentName = state.agentName,
                                    onReply = ::beginReply,
                                    onChecklist = { updated ->
                                        if (draft.isNotEmpty() || replyId != null || reminderQuote != null ||
                                            phase != DictationPhase.Idle || committing || uploading || state.room.isNotEmpty()) {
                                            Toast.makeText(context, "Finish your draft or close the room first.", Toast.LENGTH_SHORT).show()
                                        } else {
                                            draft = "My checklist update:\n" + updated.prependIndent("> ")
                                            inputFocus.requestFocus()
                                        }
                                    },
                                    timeReveal = timeReveal,
                                    speakerLook = if (row.showSpeaker) lookFor(row.message) else null,
                                    onReact = { emoji -> reactTo(row.message, emoji) },
                                    onApproval = { approved -> onApproval(row.message.id, approved) },
                                    onClarify = { response -> onClarify(row.message.id, response) },
                                    playback = voice.playback,
                                    onToggleVoice = { voice.onToggle(row.message.id) },
                                    onSeekVoice = { fraction -> voice.onSeek(row.message.id, fraction) },
                                    attachments = attachments,
                                    onTakeover = onTakeover,
                                )
                            }
                            is ChatRow.Tools -> ToolTrail(
                                row,
                                screen = screen.takeIf { row.key == newestToolsKey && row.calls.any { it.kind == ToolKind.Web } },
                                onOpenScreen = onOpenScreen,
                            )
                            is ChatRow.Typing -> TypingBubble(speaker = row.speaker?.let { id -> state.speakerLooks[id] })
                            is ChatRow.Older -> OlderMessages(row.hasMore, cursor, onLoadOlder)
                        }
                        if (selectable) SelectionOverlay(requireNotNull(bubble), nav)
                    }
                }
            }
            if (selecting) SelectionBar(nav, selection, deleteChoice(selection), Modifier.onSizeChanged { headerHeightPx = it.height })
            else ChatHeader(
                state.agentName, state.activity, connection, appearance, { tick(); onOpenAgent() },
                onCall = if (activeChat == MAIN_CHAT && connection?.demo == false && voice.recording.value == null) ({
                    tick()
                    context.startActivity(app.dotshermes.voice.VoiceCallActivity.intent(context, agentId = agent))
                }) else null,
                goodbye = goodbye,
                animatePortrait = headerVisible && (canRead || connection?.demo == true),
                cue = when {
                    phase == DictationPhase.Recording -> DotMood.Listening
                    attention.cue != null -> attention.cue
                    state.activity != AgentActivity.Idle -> null
                    !atLatest || listState.isScrollInProgress || draft.isNotEmpty() || reply != null ||
                        !chatLoaded || activeChat != MAIN_CHAT || state.room.isNotEmpty() -> DotMood.Quiet
                    else -> null
                },
                portraitTop, headerGlass, nav, Modifier.onSizeChanged { headerHeightPx = it.height },
                updateState = updateState,
                onUpdate = onUpdate,
                onOpenActivity = onOpenActivity,
                otherUnread = otherUnread,
                heroDots = heroDots,
                activeChat = activeChat,
                onSwitchDot = onSwitchDot,
                speakingName = state.speakingName,
                visibleDay = headerDay?.let { calendarDate(it, today) },
                onOpenAgents = onOpenAgents,
                otherAgentsUnread = otherAgentsUnread,
            )
            AnimatedVisibility(
                visible = showJump,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = composerHeight + 6.dp),
                enter = fadeIn(tween(140)) + scaleIn(initialScale = 0.75f),
                exit = fadeOut(tween(110)) + scaleOut(targetScale = 0.75f),
            ) {
                androidx.compose.material3.BadgedBox(badge = {
                    if (chatUnread > 0) androidx.compose.material3.Badge {
                        androidx.compose.material3.Text(if (chatUnread > 99) "99+" else chatUnread.toString())
                    }
                }) {
                    val toUnread = marker != null && timeline.index < listState.firstVisibleItemIndex
                    CircleIconButton(Icons.Rounded.KeyboardArrowDown, stringResource(if (toUnread) R.string.chat_jump_unread else R.string.chat_jump_latest), {
                        if (toUnread) scope.launch { listState.showUnread(timeline, headerHeightPx, animate = true) }
                        else jumpToLatest()
                    },
                        modifier = Modifier.shadow(4.dp, CircleShape), size = 48.dp, container = Ink.Raised)
                }
            }
            if (nav.destination != null && nav.destination !in byReference && more) {
                androidx.activity.compose.BackHandler { nav.destination = null }
                androidx.compose.material3.TextButton({ nav.destination = null },
                    Modifier.align(Alignment.BottomCenter).padding(bottom = composerHeight + 8.dp)
                        .background(Ink.Raised, CircleShape)) {
                    Text("Cancel jump to original", color = Ink.Primary)
                }
            }
            BrowsingPill(
                visible = nav.destination == null && !selecting && (onWatchBrowser != null ||
                    !appearance.zenMode && browsing && screen.hasFrame),
                agentName = state.agentName,
                onClick = onWatchBrowser ?: onOpenScreen,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = composerHeight + 4.dp),
            )
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { composerHeightPx = it.height }
                    .padding(top = 8.dp),
            ) {
                if (selecting) {
                    Spacer(Modifier.navigationBarsPadding())
                    return@Column
                }
                if (uploading) Text("Sending photos…", Modifier.padding(12.dp), color = Ink.Secondary)
                AnimatedContent(
                    targetState = remember(source, state.agentName, reminderQuote, replyId) {
                        source?.replyPreview(state.agentName)
                            ?: reminderQuote?.let { ReplyPreview(it.substringBefore('\n'), it.substringAfter('\n')) }
                            ?: replyId?.let { ReplyPreview("Original message unavailable", null, it) }
                    },
                    transitionSpec = { fadeIn(tween(140)) togetherWith fadeOut(tween(100)) },
                    label = "reply-preview",
                ) { preview ->
                    if (preview != null) ReplyBar(preview, onJump = nav::jump, onCancel = ::clearReply)
                }
                val file = photo
                val composer: @Composable () -> Unit = {
                    if (previews != null && link != null && !dismissed) {
                        DraftLinkCard(previews, link, canRead) { dismissed = true }
                    }
                    Composer(
                        inputFocus = inputFocus,
                        draft = draft,
                        onDraftChange = {
                            if (it != draft && file == null) attention.typed()
                            draft = it
                        },
                        agentName = state.agentName,
                        onSend = {
                            tick()
                            if (file == null) submit(it) else sendPhoto(file)
                        },
                        voice = voice,
                        phase = if (file == null) phase else DictationPhase.Idle,
                        canDictate = file == null && activeChat == MAIN_CHAT,
                        caption = file != null,
                        onDictationTap = { tick(); awaitingTranscript = true },
                        onDiscard = {
                            awaitingTranscript = false
                            if (phase == DictationPhase.Recording || phase == DictationPhase.Finishing) voice.onCancelRecording()
                            else agent?.let { Dictation.discard(context, it) }
                        },
                        onRetry = {
                            val owner = agent
                            if (owner != null && audio != null) {
                                Dictation.queue(context, owner, java.io.File(context.filesDir, "dictation/$audio"))
                            }
                        },
                        room = if (file == null) state.room else emptyList(),
                        roomBar = {
                            RoomBar(state.room, state.speakerLooks, state.agentName, onOpen = { roomSheetOpen = true }, onClose = { onSetRoom(emptyList()) })
                        },
                    )
                }
                if (file == null) composer() else {
                    AttachmentViewer(file, stringResource(R.string.photo_preview), "image/jpeg", captionBar = composer) {
                        photo = null
                        file.delete()
                    }
                }
            }
        }
        if (!selecting) ComposerMenu(
            expanded = attachmentsOpen,
            onExpandedChange = { attachmentsOpen = it },
            zenSettings = if (appearance.zenMode) onOpenAgent else null,
            onOpenRoom = if (state.roomCandidates.isNotEmpty() && reminderQuote == null) ({ roomSheetOpen = true }) else null,
            onSend = if (draft.isEmpty() && phase == DictationPhase.Idle) ::submit else null,
            allowAttachment = { readyToSend(withReply(draft), attachment = true) },
            onAttach = ::attach,
            onBrowser = onOpenBrowser?.takeUnless { phase == DictationPhase.Recording || phase == DictationPhase.Finishing }?.let {
                { focusManager.clearFocus(); it() }
            },
            onCamera = takePhoto.takeUnless { phase == DictationPhase.Recording || phase == DictationPhase.Finishing },
            onAlbum = { uris ->
                val id = agent
                val caption = withReply(draft)
                if (id != null && activeChat == MAIN_CHAT && readyToSend(caption, attachment = true)) {
                    val quoted = replyId
                    val task = reminderQuote
                    attachmentsOpen = false
                    uploading = true
                    val hidePreview = dismissed
                    scope.launch {
                        if (app.dotshermes.attach.sendAlbum(context, id, uris, caption, replyTo, hidePreview)) {
                            sentReply()
                            if (replyId == quoted && reminderQuote == task && withReply(draft) == caption) {
                                draft = ""
                                clearReply()
                            }
                        } else Toast.makeText(context, "Couldn’t save those photos. Please try again.", Toast.LENGTH_LONG).show()
                        uploading = false
                    }
                }
            },
        )
        val search = repo?.chatSearch?.takeIf {
            activeChat == MAIN_CHAT && state.room.isEmpty() &&
                agent?.let(AppContainer.agents.store::get)?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL
        }
        key(nav) { ChatBrowser(nav, messages, state.agentName, attachments, cursor, more, online, onLoadOlder, search) }
        menu?.let { target ->
            val owner = agent
            val seq = target.message.seq
            MessageActions(target, nav, onExport = export,
                onFollowUp = if (state.room.isNotEmpty() || committing || uploading) null
                    else ({ followUp = target.message to it }),
                onReport = if (onReport == null || target.message.speaker != null) null else ({ onReport(target.message) }),
                onDelete = if (owner == null || seq == null) null else deleteChoice(listOf(target.message)),
                onDismiss = { menu = null },
                onReact = { reactTo(target.message, it) },
                onReply = { beginReply(target.message) },
            )
        }
    }
    followUp?.let { (target, action) ->
        val request = remember(target, action, state.rows) { action.request(target, state.rows) }
        if (request == null || state.room.isNotEmpty()) {
            LaunchedEffect(target) { followUp = null }
        } else FollowUpDialog(action, target, request, dismiss = { followUp = null }) { done ->
            tick()
            // A separate follow-up never inherits the draft, quote or a visible review.
            fun saved(ok: Boolean) {
                done(ok)
                if (ok) sentReply()
            }
            if (onQueue != null) onQueue(request, null, target.remoteId, true, ::saved)
            else { onSend(request); saved(true) }
        }
    }
    if (roomSheetOpen) {
        RoomSheet(
            candidates = state.roomCandidates,
            invited = state.room,
            looks = state.speakerLooks,
            hostName = state.agentName,
            onApply = { ids ->
                onSetRoom(ids)
                roomSheetOpen = false
            },
            onDismiss = { roomSheetOpen = false },
        )
    }
}

// Inline links, preview cards and the shared-links browser all use LocalUriHandler.
@Composable
private fun ChatSurface(content: @Composable BoxScope.() -> Unit) {
    val context = LocalContext.current
    val fallback = LocalUriHandler.current
    val links = remember(context, fallback) { GmailLinks(fallback) { context.startActivity(it) } }
    CompositionLocalProvider(LocalUriHandler provides links) {
        Box(Modifier.fillMaxSize().background(Ink.Surface), content = content)
    }
}

/** En-tête Dots : le personnage au centre, vivant, avec son nom et ce qu'il est en train de faire. */
@Composable
private fun ChatHeader(
    name: String,
    activity: AgentActivity,
    connection: ConnectionState.Connected?,
    appearance: DotAppearance,
    onOpenAgent: () -> Unit,
    onCall: (() -> Unit)?,
    goodbye: Modifier,
    animatePortrait: Boolean,
    cue: DotMood?,
    portraitTop: Dp,
    glass: GraphicsLayer,
    nav: ChatNavigation,
    modifier: Modifier = Modifier,
    updateState: UpdateState,
    onUpdate: () -> Unit,
    onOpenActivity: () -> Unit = {},
    otherUnread: Int = 0,
    heroDots: List<HeroDot> = emptyList(),
    activeChat: String = MAIN_CHAT,
    onSwitchDot: (String) -> Unit = {},
    speakingName: String? = null,
    visibleDay: String? = null,
    onOpenAgents: (() -> Unit)? = null,
    otherAgentsUnread: Int = 0,
) {
    val palette = LocalDotPalette.current
    val tint = if (Ink.dark) Color(0xC2323237) else Color(0xBDF7F7FA)
    val switchAgent = if (appearance.zenMode) null else onOpenAgents
    val switchLabel = stringResource(R.string.cd_switch_agent)
    Box(modifier.fillMaxWidth().padding(top = portraitTop, start = 14.dp, end = 14.dp)) {
        if (onCall != null) {
            val offset = if (appearance.zenMode) 7.dp else 52.dp
            Box(Modifier.align(Alignment.TopEnd).padding(top = offset)) {
                CircleIconButton(Icons.Rounded.Call, "Call Menaka", onCall, Modifier.shadow(2.dp, CircleShape))
            }
        }
        Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            NavigationButtons(nav)
            if (!appearance.zenMode) Box(Modifier.widthIn(max = 104.dp)) { ConnectionPill(connection) }
        }
        if (!appearance.zenMode) {
            Row(Modifier.fillMaxWidth().height(PortraitSize), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.width(PortraitSize + 12.dp))
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    val button = Modifier.shadow(2.dp, CircleShape)
                    CircleIconButton(Icons.Rounded.Insights, stringResource(R.string.activity_title), onOpenActivity, button)
                    Box {
                        CircleIconButton(Icons.Rounded.MoreHoriz, stringResource(R.string.cd_my_dots), onOpenAgent, button)
                        if (otherUnread > 0) {
                            Box(Modifier.align(Alignment.TopEnd).size(10.dp).background(Ink.Danger, CircleShape).border(1.5.dp, Ink.Surface, CircleShape))
                        }
                    }
                }
            }
        }
        Column(
            modifier = Modifier.align(Alignment.TopCenter),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(-NameOverlap),
            ) {
                val openProfile = Modifier.semantics { contentDescription = name }.clickable(onClick = onOpenAgent)
                val mood = if (appearance.species == DotSpecies.Menaka && cue != null) cue else activity.toMood()
                if (heroDots.size > 1) {
                    HeroDots(heroDots, activeChat, mood, PortraitSize, onSwitchDot, openProfile, animatePortrait, goodbye)
                } else {
                    val portrait = Modifier.size(PortraitSize).then(goodbye).shadow(3.dp, CircleShape)
                    val framed = if (appearance.species == DotSpecies.Menaka) portrait
                        else portrait.background(lerp(palette.base, Color.White, 0.5f))
                    ClayDot(
                        palette, framed.then(openProfile),
                        mood = mood, accessory = appearance.accessory, species = appearance.species,
                        animatePortrait = animatePortrait,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .shadow(3.dp, CircleShape)
                        .nameGlass(glass, portraitTop, tint, Ink.Surface)
                        .border(0.5.dp, Color.White.copy(alpha = if (Ink.dark) 0.15f else 0.6f), CircleShape)
                        .clickable(
                            onClickLabel = if (switchAgent != null) switchLabel else null,
                            onClick = switchAgent ?: onOpenAgent,
                        )
                        .heightIn(min = 31.dp)
                        .padding(start = 14.dp, end = 7.dp, top = 3.dp, bottom = 3.dp),
                ) {
                    Text(name, modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge, color = Ink.Primary)
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
                        tint = Ink.Primary.copy(alpha = 0.44f), modifier = Modifier.size(18.dp))
                    if (switchAgent != null && otherAgentsUnread > 0) {
                        Box(Modifier.size(8.dp).background(Ink.Danger, CircleShape))
                    }
                }
            }
            UpdatePill(updateState, onUpdate)
            // Keep space for transient status so the scroll endpoints stay put during typing.
            AnimatedContent(
                targetState = when {
                    appearance.zenMode && connection == null -> stringResource(R.string.conn_offline)
                    appearance.zenMode && connection?.online != true -> stringResource(R.string.conn_reconnecting)
                    appearance.zenMode && connection?.demo == true -> stringResource(R.string.conn_demo)
                    else -> speakingName?.let { stringResource(R.string.room_speaking, it) } ?: activity.statusLabel() ?: visibleDay
                },
                modifier = Modifier.padding(vertical = 3.dp).heightIn(
                    min = with(LocalDensity.current) { MaterialTheme.typography.labelSmall.lineHeight.toDp() + 4.dp },
                ),
                transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(150)) },
                label = "status",
            ) { label ->
                if (label != null) Text(
                    label,
                    modifier = Modifier.background(Ink.Raised.copy(alpha = 0.95f), CircleShape)
                        .padding(horizontal = 9.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = Ink.Primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ConnectionPill(connection: ConnectionState.Connected?) {
    val pulse by rememberInfiniteTransition(label = "pulse").animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_200), RepeatMode.Reverse),
        label = "pulse-alpha",
    )
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(Ink.Raised.copy(alpha = 0.85f))
            .border(0.5.dp, Ink.Separator, CircleShape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val online = connection?.online == true
        Box(Modifier.size(7.dp).graphicsLayer { alpha = pulse }.background(if (online) Ink.Success else Ink.Warning, CircleShape))
        Spacer(Modifier.width(6.dp))
        val label = when {
            connection == null -> stringResource(R.string.conn_offline)
            !connection.online -> stringResource(R.string.conn_reconnecting)
            connection.demo -> stringResource(R.string.conn_demo)
            else -> stringResource(R.string.latency_ms, connection.latencyMs)
        }
        Text(label, style = MaterialTheme.typography.labelMedium, color = Ink.Primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DaySeparator(label: String) {
    Box(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp), contentAlignment = Alignment.Center) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = Ink.Primary.copy(alpha = 0.82f),
            textAlign = TextAlign.Center,
            modifier = Modifier.background(Ink.Raised, CircleShape)
                .border(0.5.dp, Ink.Separator, CircleShape)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun Composer(
    inputFocus: FocusRequester,
    draft: String,
    onDraftChange: (String) -> Unit,
    agentName: String,
    onSend: (String) -> Unit,
    voice: VoiceControls,
    phase: DictationPhase,
    canDictate: Boolean,
    onDictationTap: () -> Unit,
    onDiscard: () -> Unit,
    onRetry: () -> Unit,
    caption: Boolean = false,
    room: List<SubDot> = emptyList(),
    roomBar: @Composable () -> Unit = {},
) {
    val palette = LocalDotPalette.current
    val context = LocalContext.current
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) voice.onStartRecording()
    }
    fun startRecording() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            voice.onStartRecording()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
        // Salon ouvert : le bandeau reste visible au-dessus du champ, on sait à qui l'on écrit.
        AnimatedVisibility(visible = room.isNotEmpty(), enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            roomBar()
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            val gap = 8.dp
            val recording = phase == DictationPhase.Recording || phase == DictationPhase.Finishing
            val canRecord = canDictate && phase == DictationPhase.Idle
            val canSend = phase == DictationPhase.Idle && (caption || draft.isNotBlank())
            val actionSpace = ComposerButtonSize + gap
            val reveal by animateFloatAsState(if (canSend) 1f else 0f, tween(210), label = "send")
            // Lay out speech at the final draft width. Only the mic and field edge move as Send appears.
            val reserve = if (recording || canSend) actionSpace * (1f - reveal) else 0.dp
            if (!caption) Spacer(Modifier.width(actionSpace))
            Column(
                Modifier.weight(1f).shadow(3.dp, RoundedCornerShape(20.dp)).background(Ink.Fill),
            ) {
                DictationHeader(phase, voice.recording, onDiscard) { onDictationTap(); onRetry() }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = ComposerButtonSize)
                        .padding(start = 16.dp, end = if (canRecord || recording) 0.dp else 16.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column(Modifier.weight(1f).padding(end = reserve)
                        .animateContentSize(tween(180), alignment = Alignment.BottomStart)
                        .padding(vertical = 9.dp)) {
                        Box {
                            if (draft.isEmpty() && !recording) {
                                Text(
                                    when {
                                        caption -> stringResource(R.string.photo_caption)
                                        room.isEmpty() -> stringResource(R.string.composer_placeholder, agentName)
                                        else -> stringResource(R.string.room_placeholder)
                                    },
                                    style = MaterialTheme.typography.bodyLarge, color = Ink.Secondary,
                                )
                            }
                            // Preserve IME composition when typing. Move the caret after a newly inserted transcript.
                            var edit by remember { mutableStateOf(TextFieldValue(draft, TextRange(draft.length))) }
                            val value = if (edit.text == draft) edit else TextFieldValue(draft, TextRange(draft.length))
                            SideEffect { edit = value }
                            BasicTextField(
                                value = value,
                                readOnly = phase == DictationPhase.Queued || phase == DictationPhase.Failed,
                                onValueChange = { edit = it; onDraftChange(it.text) },
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = Ink.Primary),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                maxLines = if (recording) 2 else 6,
                                modifier = Modifier.fillMaxWidth().focusRequester(inputFocus),
                            )
                            if (recording && draft.isEmpty()) LivePreview(voice.recording)
                        }
                        if (recording && draft.isNotEmpty()) LivePreview(voice.recording)
                    }
                    if (canRecord || recording) {
                        AnimatedContent(
                            targetState = phase,
                            modifier = Modifier.padding(end = 2.dp).size(ComposerButtonSize),
                            transitionSpec = {
                                (scaleIn(tween(200, 55), initialScale = .68f) + fadeIn(tween(155, 55))) togetherWith
                                    (scaleOut(tween(115), targetScale = .72f) + fadeOut(tween(95)))
                            },
                            label = "dictation-control",
                        ) { target ->
                            if (target == DictationPhase.Idle || target == DictationPhase.Recording) {
                                val stop = target == DictationPhase.Recording
                                Box(
                                    Modifier.size(ComposerButtonSize).clip(CircleShape)
                                        .clickable(enabled = target == phase, role = Role.Button) {
                                            onDictationTap()
                                            if (stop) voice.onSendRecording() else startRecording()
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (stop) {
                                        Icon(Icons.Rounded.Stop, stringResource(R.string.dictation_stop),
                                            Modifier.size(32.dp).background(palette.base, CircleShape).padding(5.dp),
                                            tint = palette.onBase)
                                    } else {
                                        val label = if (draft.isBlank()) R.string.dictation_start else R.string.dictation_continue
                                        Icon(Icons.Outlined.Mic, stringResource(label), Modifier.size(22.dp),
                                            tint = Ink.Primary.copy(alpha = .78f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (canSend || reveal > 0f) {
                Box(
                    Modifier.width(actionSpace * reveal).wrapContentWidth(Alignment.End, unbounded = true)
                        .size(ComposerButtonSize)
                        .graphicsLayer {
                            alpha = ((reveal - .5f) * 2f).coerceIn(0f, 1f)
                            scaleX = .5f + .5f * reveal
                            scaleY = scaleX
                        }
                        .shadow(3.dp, CircleShape).background(palette.base)
                        .clickable(enabled = canSend && reveal >= .9f, role = Role.Button) { onSend(draft) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.ArrowUpward, stringResource(R.string.cd_send),
                        Modifier.size(22.dp), tint = palette.onBase)
                }
            }
        }
    }
}

/** Pastille flottante tant que l'agent navigue : un tap ouvre son écran en direct. */
@Composable
private fun BrowsingPill(visible: Boolean, agentName: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val palette = LocalDotPalette.current
    AnimatedVisibility(visible, modifier = modifier, enter = fadeIn() + scaleIn(initialScale = 0.8f), exit = fadeOut() + scaleOut(targetScale = 0.8f)) {
        Row(
            Modifier.clip(CircleShape).background(Ink.Raised).border(0.5.dp, Ink.Separator, CircleShape)
                .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RecordingDot()
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Rounded.Language, null, tint = palette.deep, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.chat_browsing, agentName), style = MaterialTheme.typography.labelLarge, color = Ink.Primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * A page of tools or hidden rows still advances the sequence cursor.
 */
@Composable
private fun OlderMessages(hasMore: Boolean, cursor: Long?, onLoadOlder: () -> Unit) {
    val palette = LocalDotPalette.current
    if (hasMore) {
        LaunchedEffect(cursor) { onLoadOlder() }
        Box(Modifier.fillMaxWidth().padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(18.dp), color = palette.base, strokeWidth = 2.dp)
        }
    } else {
        Text(
            stringResource(R.string.chat_start),
            style = MaterialTheme.typography.labelSmall,
            color = Ink.Tertiary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 4.dp),
        )
    }
}
