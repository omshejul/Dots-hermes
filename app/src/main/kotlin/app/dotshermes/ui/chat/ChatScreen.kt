package app.dotshermes.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.voice.Dictation
import app.dotshermes.AppContainer
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Videocam
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.dotshermes.data.model.AgentActivity
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.ui.ChatUiState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.components.CircleIconButton
import app.dotshermes.ui.dot.ClayDot
import app.dotshermes.ui.dot.DotMood
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.voice.Playback
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.ui.dots.HeroDot
import app.dotshermes.ui.dots.HeroDots
import androidx.compose.material3.CircularProgressIndicator
import android.net.Uri
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.ui.graphics.vector.ImageVector
import app.dotshermes.data.model.ScreenState
import app.dotshermes.data.model.ToolKind
import app.dotshermes.voice.RecordingState
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.stringArrayResource
import app.dotshermes.R
import app.dotshermes.ui.dayLabel
import androidx.compose.material.icons.rounded.Groups
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.SubDot
import app.dotshermes.ui.dot.DotSpecies
import app.dotshermes.ui.theme.DotPalettes

fun AgentActivity.toMood(): DotMood = when (this) {
    AgentActivity.Idle -> DotMood.Idle
    AgentActivity.Thinking, is AgentActivity.Working -> DotMood.Thinking
    AgentActivity.Typing -> DotMood.Talking
    AgentActivity.Reacting -> DotMood.Happy
}

@Composable
private fun AgentActivity.statusLabel(): String = when (this) {
    AgentActivity.Idle, AgentActivity.Reacting -> stringResource(R.string.status_online)
    AgentActivity.Thinking, AgentActivity.Typing, is AgentActivity.Working -> stringResource(R.string.status_typing)
}

/** Micro et lecteur : état et actions, regroupés pour ne pas alourdir la signature de l'écran. */
class VoiceControls(
    val recording: RecordingState?,
    val playback: Playback,
    val onStartRecording: () -> Boolean,
    val onSendRecording: () -> Unit,
    val onCancelRecording: () -> Unit,
    val onToggle: (messageId: String) -> Unit,
    val onSeek: (messageId: String, fraction: Float) -> Unit,
)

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
    chatUnread: Int = 0,
    onSwitchDot: (String) -> Unit = {},
    onSendFile: (uri: Uri, caption: String, onTooBig: () -> Unit) -> Unit = { _, _, _ -> },
    attachments: AttachmentControls? = null,
    /** Salon de groupe : invite ces sous-dots dans la conversation affichée (liste vide : salon fermé). */
    onSetRoom: (List<String>) -> Unit = {},
    /** Plusieurs agents Hermes : le nom de l'en-tête ouvre leur menu ; null avec un seul agent (en-tête d'avant). */
    onOpenAgents: (() -> Unit)? = null,
    /** Messages non lus chez les autres agents : pastille à côté du nom. */
    otherAgentsUnread: Int = 0,
) {
    val palette = LocalDotPalette.current
    val context = LocalContext.current
    val agent by AppContainer.agents.activeId.collectAsStateWithLifecycle()
    val revision by Dictation.revision.collectAsStateWithLifecycle()
    val prefs = Dictation.prefs(context)
    val scope = rememberCoroutineScope()
    var uploading by remember { mutableStateOf(false) }
    var menu by remember(agent, activeChat) { mutableStateOf<MessageTarget?>(null) }
    var reply by rememberSaveable(agent, activeChat) { mutableStateOf<String?>(null) }
    fun withReply(body: String) = reply?.let { "> $it\n\n$body" } ?: body
    var draft by rememberSaveable(agent, activeChat) {
        mutableStateOf(if (activeChat == MAIN_CHAT) prefs.getString("draft-$agent", "").orEmpty() else "")
    }
    LaunchedEffect(draft, activeChat, agent) {
        if (activeChat == MAIN_CHAT && agent != null && prefs.contains("draft-$agent")) {
            if (draft.isBlank()) prefs.edit().remove("draft-$agent").apply()
            else prefs.edit().putString("draft-$agent", draft).apply()
        }
    }
    val audio = remember(revision, agent) { prefs.getString("audio-$agent", null) }
    LaunchedEffect(revision, agent, activeChat) {
        if (activeChat == MAIN_CHAT && agent != null) {
            prefs.getString("text-$agent", null)?.let {
                draft = listOf(draft, it).filter(String::isNotBlank).joinToString(" ")
                prefs.edit().putString("draft-$agent", draft).remove("text-$agent").apply()
            }
        }
    }
    var suggestionsOpen by rememberSaveable { mutableStateOf(false) }
    var roomSheetOpen by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val requested by app.dotshermes.push.Notifications.requestedChat.collectAsStateWithLifecycle()
    LaunchedEffect(requested, agent, activeChat, state.rows.isEmpty(), canRead) {
        val target = requested ?: return@LaunchedEffect
        if (canRead && target.agent == agent && target.chat == activeChat && state.rows.isNotEmpty()) {
            menu = null
            listState.scrollToItem(0)
            app.dotshermes.push.Notifications.requestedChat.compareAndSet(target, null)
        }
    }

    /** Qui parle dans un salon : un sous-dot invité, ou le dot de la conversation ; un sous-dot fermé depuis garde son nom. */
    fun lookFor(message: ChatMessage): DotAppearance {
        val id = message.speaker ?: return appearance
        return state.speakerLooks[id] ?: DotAppearance(name = message.speakerName ?: "Dot", palette = DotPalettes.Sky, species = DotSpecies.Nuage)
    }

    val inputFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun beginReply(source: String) {
        val text = source.lineSequence().joinToString(" ") { it.trim() }.trim()
        reply = if (text.length > 240) text.take(240) + "…" else text
        suggestionsOpen = false
        if (voice.recording == null) {
            inputFocus.requestFocus()
            keyboard?.show()
        }
    }

    val threshold = with(LocalDensity.current) { 48.dp.roundToPx() }
    val atLatest by remember(listState, threshold) {
        derivedStateOf { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset <= threshold }
    }
    fun jumpToLatest() {
        scope.launch { listState.animateScrollToItem(0) }
    }
    // Capture the old viewport before the reverse list anchors to a new first row.
    val newestKey = state.rows.firstOrNull()?.key
    val follow = remember(newestKey) { atLatest && menu == null && !listState.isScrollInProgress }
    LaunchedEffect(newestKey) {
        if (follow && menu == null && !listState.isScrollInProgress) listState.animateScrollToItem(0)
    }

    // Seul le sur-message le plus récent porte l'aperçu de l'écran : c'est lui qui correspond au navigateur actuel.
    val newestToolsKey = state.rows.firstOrNull { it is ChatRow.Tools }?.key

    fun attach(uri: Uri) {
        onSendFile(uri, withReply(draft)) { Toast.makeText(context, R.string.chat_file_too_big, Toast.LENGTH_SHORT).show() }
        reply = null
        draft = ""
        suggestionsOpen = false
    }

    fun submit(text: String) {
        val outgoing = withReply(text)
        if (outgoing.length > 16000) {
            Toast.makeText(context, "Please send this in shorter parts. Your draft is still here.", Toast.LENGTH_LONG).show()
            return
        }
        onSend(outgoing)
        jumpToLatest()
        reply = null
        draft = ""
        suggestionsOpen = false
    }

    // Hauteur mesurée de l'en-tête flottant : le fil commence juste dessous, puis défile sous son dégradé.
    var headerHeightPx by remember { mutableIntStateOf(0) }
    val headerHeight = with(LocalDensity.current) { headerHeightPx.toDp() }

    // The viewport extends under both overlays. Only the scroll endpoints need clearance.
    var composerHeightPx by remember { mutableIntStateOf(0) }
    val composerHeight = with(LocalDensity.current) { composerHeightPx.toDp() }
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    val visible = canRead && focused && lifecycle == androidx.lifecycle.Lifecycle.State.RESUMED &&
        menu == null && !roomSheetOpen && !suggestionsOpen
    val currentRows by androidx.compose.runtime.rememberUpdatedState(state.rows)
    LaunchedEffect(visible, agent, activeChat, listState) {
        val id = agent ?: return@LaunchedEffect
        if (!visible) return@LaunchedEffect
        val receipts = AppContainer.agents.repo(id).receipts
        androidx.compose.runtime.snapshotFlow {
            val layout = listState.layoutInfo
            // Reverse layout measures from the composer upwards. Ignore both floating overlays.
            val top = layout.viewportEndOffset - headerHeightPx
            if (listState.isScrollInProgress || headerHeightPx == 0 || composerHeightPx == 0) null
            else layout.visibleItemsInfo.firstNotNullOfOrNull { item ->
                val bubble = currentRows.getOrNull(item.index) as? ChatRow.Bubble
                val shown = minOf(item.offset + item.size, top) - maxOf(item.offset, 0)
                bubble?.message?.seq?.takeIf {
                    item.key == bubble.key && bubble.message.sender == app.dotshermes.data.model.Sender.Agent &&
                        shown >= minOf(item.size, threshold, top / 2) && shown > 0
                }
            }
        }.collectLatest { seq ->
            if (seq != null) {
                kotlinx.coroutines.delay(300)
                receipts.readThrough(activeChat, seq)
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Ink.Surface)) {
        Box(Modifier.fillMaxWidth().height(160.dp).background(Brush.verticalGradient(listOf(palette.light, Ink.Surface))))
        ChatDoodles()
        Box(Modifier.fillMaxSize().imePadding()
            .then(if (menu != null) Modifier.clearAndSetSemantics {} else Modifier)) {
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = headerHeight, bottom = composerHeight + 4.dp),
            ) {
                items(state.rows, key = { it.key }, contentType = { it::class }) { row ->
                    val lifted = menu?.takeIf { row is ChatRow.Bubble && row.message.id == it.message.id }
                    val fade = if (lifted == null) Modifier else Modifier.graphicsLayer {
                        alpha = 1f - (lifted.lift.value * 3f).coerceAtMost(1f)
                    }
                    Box(Modifier.animateItem().fillMaxWidth().then(fade)) {
                        when (row) {
                            is ChatRow.Day -> DaySeparator(dayLabel(row))
                            is ChatRow.Bubble -> MessageRow(
                                headerHeightPx = headerHeightPx,
                                row = row,
                                onMenu = { menu = it },
                                onReply = ::beginReply,
                                speakerLook = if (row.showSpeaker) lookFor(row.message) else null,
                                onReact = { emoji -> onReact(row.message.id, emoji) },
                                onApproval = { approved -> onApproval(row.message.id, approved) },
                                onClarify = { response -> onClarify(row.message.id, response) },
                                playback = voice.playback,
                                onToggleVoice = { voice.onToggle(row.message.id) },
                                onSeekVoice = { fraction -> voice.onSeek(row.message.id, fraction) },
                                attachments = attachments,
                                onTakeover = onTakeover,
                            )
                            is ChatRow.Tools -> ToolTrail(
                                row,
                                screen = screen.takeIf { row.key == newestToolsKey && row.calls.any { it.kind == ToolKind.Web } },
                                onOpenScreen = onOpenScreen,
                            )
                            is ChatRow.Typing -> TypingBubble(speaker = row.speaker?.let { id -> state.speakerLooks[id] })
                            is ChatRow.Older -> OlderMessages(row.hasMore, state.messageCount, onLoadOlder)
                        }
                    }
                }
            }
            ChatHeader(
                state.agentName, state.activity, connection, appearance, onOpenAgent,
                Modifier.onSizeChanged { headerHeightPx = it.height },
                onOpenActivity = onOpenActivity,
                otherUnread = otherUnread,
                heroDots = heroDots,
                activeChat = activeChat,
                onSwitchDot = onSwitchDot,
                speakingName = state.speakingName,
                onOpenAgents = onOpenAgents,
                otherAgentsUnread = otherAgentsUnread,
            )
            AnimatedVisibility(
                visible = !atLatest && menu == null && !suggestionsOpen,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = composerHeight + 6.dp),
                enter = fadeIn(tween(140)) + scaleIn(initialScale = 0.75f),
                exit = fadeOut(tween(110)) + scaleOut(targetScale = 0.75f),
            ) {
                androidx.compose.material3.BadgedBox(badge = {
                    if (chatUnread > 0) androidx.compose.material3.Badge {
                        androidx.compose.material3.Text(if (chatUnread > 99) "99+" else chatUnread.toString())
                    }
                }) {
                    CircleIconButton(Icons.Rounded.KeyboardArrowDown, "Jump to latest", ::jumpToLatest,
                        modifier = Modifier.shadow(4.dp, CircleShape), size = 48.dp, container = Ink.Raised)
                }
            }
            BrowsingPill(
                visible = !appearance.zenMode && browsing && screen.hasFrame,
                agentName = state.agentName,
                onClick = onOpenScreen,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = composerHeight + 4.dp),
            )
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { composerHeightPx = it.height }
                    .background(Brush.verticalGradient(
                        0f to Ink.Surface.copy(alpha = 0f),
                        0.52f to Ink.Surface.copy(alpha = 0.70f),
                        1f to Ink.Surface.copy(alpha = 0.96f),
                    ))
                    .padding(top = 8.dp),
            ) {
                if (uploading) Text("Sending photos…", Modifier.padding(12.dp), color = Ink.Secondary)
                if (audio != null && agent != null) {
                    val id = agent!!
                    val failed = prefs.getBoolean("failed-$agent", false)
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)
                        .clip(RoundedCornerShape(18.dp)).background(Ink.Fill).padding(horizontal = 14.dp, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (!failed) {
                                androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), color = palette.deep, strokeWidth = 2.dp)
                                Spacer(Modifier.width(10.dp))
                            }
                            Text(if (failed) "Couldn’t transcribe" else "Waiting for transcript…",
                                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = Ink.Primary)
                            if (!failed) androidx.compose.material3.TextButton(onClick = { Dictation.discard(context, id) }) {
                                Text("Discard", color = palette.deep)
                            }
                        }
                        if (failed) Row {
                            androidx.compose.material3.TextButton(onClick = {
                                Dictation.queue(context, id, java.io.File(context.filesDir, "dictation/$audio"))
                            }) { Text("Retry", color = palette.deep) }
                            androidx.compose.material3.TextButton(onClick = { Dictation.discard(context, id) }) {
                                Text("Discard", color = Ink.Secondary)
                            }
                        }
                    }
                }
                AnimatedContent(
                    targetState = reply,
                    transitionSpec = { fadeIn(tween(140)) togetherWith fadeOut(tween(100)) },
                    label = "reply-preview",
                ) { quote ->
                    if (quote == null) return@AnimatedContent
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)
                        .background(Ink.AgentBubble, RoundedCornerShape(16.dp)).padding(start = 14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                            Text("Replying to", style = MaterialTheme.typography.labelMedium, color = palette.deep)
                            Text(quote, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium, color = Ink.Primary)
                        }
                        androidx.compose.material3.TextButton(onClick = { reply = null }) { Text("Cancel", color = palette.deep) }
                    }
                }
                Composer(
                    inputFocus = inputFocus,
                    zenSettings = if (appearance.zenMode) ({ suggestionsOpen = false; onOpenAgent() }) else null,
                    draft = draft,
                    onDraftChange = { draft = it },
                    agentName = state.agentName,
                    suggestionsOpen = suggestionsOpen,
                    onToggleSuggestions = { suggestionsOpen = !suggestionsOpen },
                    onSend = ::submit,
                    voice = voice,
                    onAttach = ::attach,
                    onAlbum = { uris ->
                        val id = agent
                        if (id != null && !uploading && activeChat == MAIN_CHAT) {
                            val caption = withReply(draft)
                            suggestionsOpen = false
                            uploading = true
                            scope.launch {
                                if (app.dotshermes.attach.sendAlbum(context, id, uris, caption)) {
                                    if (withReply(draft) == caption) { draft = ""; reply = null }
                                } else Toast.makeText(context, "Couldn’t confirm delivery. Check the chat before retrying.", Toast.LENGTH_LONG).show()
                                uploading = false
                            }
                        }
                    },
                    room = state.room,
                    canOpenRoom = state.roomCandidates.isNotEmpty(),
                    onOpenRoom = {
                        suggestionsOpen = false
                        roomSheetOpen = true
                    },
                    roomBar = {
                        RoomBar(state.room, state.speakerLooks, state.agentName, onOpen = { roomSheetOpen = true }, onClose = { onSetRoom(emptyList()) })
                    },
                )
            }
        }
        menu?.let { target ->
            val owner = agent
            val seq = target.message.seq
            MessageActions(target,
                onDelete = if (owner == null || seq == null) null else ({
                    AppContainer.agents.repo(owner).receipts.deleteForMe(activeChat, seq)
                }),
                onDismiss = { menu = null },
                onReact = { onReact(target.message.id, it) },
                onReply = { beginReply(target.text) },
            )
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

/** En-tête Dots : le personnage au centre, vivant, avec son nom et ce qu'il est en train de faire. */
@Composable
private fun ChatHeader(
    name: String,
    activity: AgentActivity,
    connection: ConnectionState.Connected?,
    appearance: DotAppearance,
    onOpenAgent: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenActivity: () -> Unit = {},
    otherUnread: Int = 0,
    heroDots: List<HeroDot> = emptyList(),
    activeChat: String = MAIN_CHAT,
    onSwitchDot: (String) -> Unit = {},
    speakingName: String? = null,
    onOpenAgents: (() -> Unit)? = null,
    otherAgentsUnread: Int = 0,
) {
    val palette = LocalDotPalette.current
    val shadow = with(LocalDensity.current) {
        Shadow(Color.Black.copy(alpha = if (Ink.dark) 0.95f else 0.24f), Offset(0f, 1.dp.toPx()), 4.dp.toPx())
    }
    Column(
        modifier
            .fillMaxWidth()
            // Blanc franc sous la barre d'état, qui s'évanouit vers le bas : les messages passent dessous.
            .background(Brush.verticalGradient(0f to Ink.Surface, 0.79f to Ink.Surface.copy(alpha = 0.89f), 1f to Ink.Surface.copy(alpha = 0f)))
            .statusBarsPadding()
            .padding(top = 0.dp, bottom = 8.dp),
    ) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (!appearance.zenMode) ConnectionPill(connection)
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .clickable(onClick = onOpenAgent)
                .padding(horizontal = 12.dp, vertical = 0.dp),
        ) {
            if (heroDots.size > 1) {
                HeroDots(heroDots, activeChat, activity.toMood(), 44.dp, onSwitch = onSwitchDot)
            } else {
                ClayDot(palette, Modifier.size(44.dp), mood = activity.toMood(), accessory = appearance.accessory, species = appearance.species)
            }
            if (appearance.zenMode || onOpenAgents == null) {
                Text(name, style = MaterialTheme.typography.titleSmall.copy(shadow = shadow), color = Ink.Primary)
            } else {
                // Changer d'agent (un autre profil Hermes) : par le nom, à part de la mascotte et du « … »,
                // qui restent ceux des dots de l'agent affiché.
                val switchLabel = stringResource(R.string.cd_switch_agent)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClickLabel = switchLabel, onClick = onOpenAgents)
                        .padding(start = 8.dp, end = 2.dp),
                ) {
                    Text(name, style = MaterialTheme.typography.titleSmall.copy(shadow = shadow), color = Ink.Primary)
                    Icon(Icons.Rounded.ExpandMore, switchLabel, tint = Ink.Secondary, modifier = Modifier.size(18.dp))
                    if (otherAgentsUnread > 0) {
                        Box(Modifier.size(8.dp).background(Ink.Danger, CircleShape))
                    }
                }
            }
            AnimatedContent(
                // En plein débat, l'en-tête annonce qui a la parole ; le dot de la conversation reste au centre.
                targetState = when {
                    appearance.zenMode && connection == null -> stringResource(R.string.conn_offline)
                    appearance.zenMode && connection?.online != true -> stringResource(R.string.conn_reconnecting)
                    appearance.zenMode && connection?.demo == true -> stringResource(R.string.conn_demo)
                    else -> speakingName?.let { stringResource(R.string.room_speaking, it) } ?: activity.statusLabel()
                },
                transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(150)) },
                label = "status",
            ) { label ->
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall.copy(shadow = shadow),
                    color = if (activity == AgentActivity.Idle || activity == AgentActivity.Reacting) Ink.Secondary else palette.deep,
                    maxLines = 1,
                )
            }
        }
        if (appearance.zenMode) {
            Spacer(Modifier.weight(1f))
        } else Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            CircleIconButton(Icons.Rounded.Insights, stringResource(R.string.activity_title), onOpenActivity, container = Ink.Raised.copy(alpha = 0.85f))
            Box {
                CircleIconButton(Icons.Rounded.MoreHoriz, stringResource(R.string.cd_my_dots), onOpenAgent, container = Ink.Raised.copy(alpha = 0.85f))
                if (otherUnread > 0) {
                    Box(Modifier.align(Alignment.TopEnd).size(10.dp).background(Ink.Danger, CircleShape).border(1.5.dp, Ink.Surface, CircleShape))
                }
            }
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
        Text(label, style = MaterialTheme.typography.labelMedium, color = Ink.Primary)
    }
}

@Composable
private fun DaySeparator(label: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = Ink.Secondary,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 4.dp),
    )
}

@Composable
private fun Composer(
    inputFocus: FocusRequester,
    zenSettings: (() -> Unit)?,
    draft: String,
    onDraftChange: (String) -> Unit,
    agentName: String,
    suggestionsOpen: Boolean,
    onToggleSuggestions: () -> Unit,
    onSend: (String) -> Unit,
    voice: VoiceControls,
    onAttach: (Uri) -> Unit,
    onAlbum: (List<Uri>) -> Unit,
    room: List<SubDot> = emptyList(),
    canOpenRoom: Boolean = false,
    onOpenRoom: () -> Unit = {},
    roomBar: @Composable () -> Unit = {},
) {
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) {
        if (it.size == 1) onAttach(it.first()) else if (it.isNotEmpty()) onAlbum(it)
    }
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(onAttach) }
    val pickDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(onAttach) }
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
    val plusRotation by animateFloatAsState(if (suggestionsOpen) 45f else 0f, label = "plus-rotation")
    val suggestions = stringArrayResource(R.array.chat_suggestions)

    Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
        AnimatedVisibility(
            visible = suggestionsOpen && voice.recording == null,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            if (zenSettings != null) {
                val photos = { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                val video = { pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }
                val files = { pickDocument.launch(arrayOf("*/*")) }
                val actions = listOf(
                    Triple(Icons.Rounded.PhotoLibrary, "Photos", photos),
                    Triple(Icons.Rounded.Videocam, "Video", video),
                    Triple(Icons.Rounded.AttachFile, "Files", files),
                    Triple(Icons.Rounded.Settings, "Settings", zenSettings),
                )
                val columns = if (LocalDensity.current.fontScale > 1.18f) 2 else 4
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    actions.chunked(columns).forEach { line ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            line.forEach { (icon, label, click) ->
                                Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(Ink.Fill)
                                    .clickable(onClick = click).padding(vertical = 10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(icon, null, Modifier.size(22.dp), tint = palette.deep)
                                    Spacer(Modifier.height(4.dp))
                                    Text(label, style = MaterialTheme.typography.labelMedium, color = Ink.Primary)
                                }
                            }
                        }
                    }
                }
            } else LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp),
            ) {
                item {
                    AttachChip(Icons.Rounded.PhotoLibrary, "Photos") {
                        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                }
                item { AttachChip(Icons.Rounded.Videocam, "Video") {
                    pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                } }
                item { AttachChip(Icons.Rounded.AttachFile, stringResource(R.string.attach_file)) { pickDocument.launch(arrayOf("*/*")) } }
                if (canOpenRoom) item { AttachChip(Icons.Rounded.Groups, stringResource(R.string.room_chip), onClick = onOpenRoom) }
                items(suggestions) { suggestion ->
                    Text(
                        suggestion,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.deep,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(palette.light)
                            .clickable { onSend(suggestion) }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            }
        }
        // Salon ouvert : le bandeau reste visible au-dessus du champ, on sait à qui l'on écrit.
        AnimatedVisibility(visible = room.isNotEmpty(), enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            roomBar()
        }
        // Pendant l'enregistrement, la barre de vocal remplace le champ de saisie.
        voice.recording?.let { recording ->
            RecordingBar(recording, onCancel = voice.onCancelRecording, onSend = voice.onSendRecording)
            return@Column
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            CircleIconButton(
                icon = Icons.Rounded.Add,
                contentDescription = if (zenSettings != null) "Attachments and settings" else stringResource(R.string.cd_suggestions),
                onClick = onToggleSuggestions,
                size = 40.dp,
                modifier = Modifier.shadow(3.dp, CircleShape).graphicsLayer { rotationZ = plusRotation },
            )
            Spacer(Modifier.width(8.dp))
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .shadow(3.dp, RoundedCornerShape(20.dp))
                    .background(Ink.Fill)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Box(Modifier.weight(1f).padding(vertical = 9.dp)) {
                    if (draft.isEmpty()) {
                        Text(
                            if (room.isEmpty()) stringResource(R.string.composer_placeholder, agentName) else stringResource(R.string.room_placeholder),
                            style = MaterialTheme.typography.bodyLarge, color = Ink.Secondary,
                        )
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = onDraftChange,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Ink.Primary),
                        cursorBrush = SolidColor(palette.base),
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth().focusRequester(inputFocus),
                    )
                }
                if (draft.isNotBlank()) {
                    Box(Modifier.padding(bottom = 4.dp).size(32.dp).clip(CircleShape).clickable(onClick = ::startRecording),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Mic, "Continue dictating", tint = palette.deep, modifier = Modifier.size(21.dp))
                    }
                }
                Box(Modifier.padding(bottom = 4.dp).size(32.dp), contentAlignment = Alignment.Center) {
                    AnimatedContent(
                        targetState = draft.isNotBlank(),
                        transitionSpec = { (scaleIn(initialScale = 0.6f) + fadeIn()) togetherWith (scaleOut(targetScale = 0.6f) + fadeOut()) },
                        label = "send-or-mic",
                    ) { canSend ->
                        if (canSend) {
                            Box(
                                Modifier.size(32.dp).clip(CircleShape).background(palette.base).clickable { onSend(draft) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Rounded.ArrowUpward, stringResource(R.string.cd_send), tint = palette.onBase, modifier = Modifier.size(18.dp))
                            }
                        } else {
                            Box(
                                Modifier.size(32.dp).clip(CircleShape).clickable(onClick = ::startRecording),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Rounded.Mic, "Dictate a message", tint = palette.deep, modifier = Modifier.size(22.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Enregistrement en cours : corbeille, point rouge et chrono, onde en direct, envoi. */
@Composable
private fun RecordingBar(recording: RecordingState, onCancel: () -> Unit, onSend: () -> Unit) {
    val palette = LocalDotPalette.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircleIconButton(icon = Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.cd_cancel_voice), onClick = onCancel, size = 40.dp)
        Spacer(Modifier.width(8.dp))
        Row(
            modifier = Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(20.dp)).background(Ink.Fill).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RecordingDot()
            Spacer(Modifier.width(8.dp))
            Text(formatClock(recording.elapsedMs), style = MaterialTheme.typography.labelLarge, color = Ink.Primary)
            Spacer(Modifier.width(12.dp))
            // Les derniers niveaux défilent de droite à gauche, la barre la plus récente au bord.
            Waveform(
                bars = List((48 - recording.levels.size).coerceAtLeast(0)) { 0.06f } + recording.levels,
                progress = 1f,
                played = palette.base,
                pending = palette.base,
                modifier = Modifier.weight(1f).height(24.dp),
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier.size(40.dp).clip(CircleShape).background(palette.base).clickable(onClick = onSend),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Stop, "Stop and transcribe", tint = palette.onBase, modifier = Modifier.size(20.dp))
        }
    }
}

/** Pièce jointe : pastille au début des suggestions du bouton « + ». */
@Composable
private fun AttachChip(icon: ImageVector, label: String, onClick: () -> Unit) {
    val palette = LocalDotPalette.current
    Row(
        Modifier.clip(CircleShape).background(palette.base).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = palette.onBase, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = palette.onBase)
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
            Text(stringResource(R.string.chat_browsing, agentName), style = MaterialTheme.typography.labelLarge, color = Ink.Primary)
        }
    }
}

/**
 * Tête du fil. Tant qu'il reste de l'historique, sa simple apparition à l'écran demande la page
 * précédente ; la clé sur le nombre de messages relance la demande après chaque page reçue.
 */
@Composable
private fun OlderMessages(hasMore: Boolean, messageCount: Int, onLoadOlder: () -> Unit) {
    val palette = LocalDotPalette.current
    if (hasMore) {
        LaunchedEffect(messageCount) { onLoadOlder() }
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
