package app.dotshermes.ui

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import app.dotshermes.ui.components.ProfilePortrait
import app.dotshermes.ui.theme.Ink
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import app.dotshermes.ui.theme.ThemeMode
import app.dotshermes.ui.dots.DotEditor
import app.dotshermes.ui.dots.DotsSheet
import app.dotshermes.ui.dots.DotsCarousel
import app.dotshermes.ui.dots.heroDots
import androidx.compose.runtime.remember
import androidx.compose.runtime.key

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.device.sendSupport
import app.dotshermes.device.supportPreview
import app.dotshermes.device.containsConnectionToken
import app.dotshermes.device.DeviceAccess
import app.dotshermes.device.DeviceAccessDialog
import app.dotshermes.ui.agent.AgentSettings
import app.dotshermes.analytics.Analytics
import app.dotshermes.ui.chat.ChatScreen
import app.dotshermes.ui.chat.SupportDialog
import app.dotshermes.ui.chat.SupportOutboxSheet
import app.dotshermes.device.SupportOutbox
import app.dotshermes.ui.chat.VoiceControls
import app.dotshermes.voice.Dictation
import app.dotshermes.ui.chat.AttachmentControls
import app.dotshermes.ui.activity.ActivitySheet
import app.dotshermes.ui.screen.ScreenViewer
import app.dotshermes.ui.screen.LiveBrowserViewer
import app.dotshermes.ui.screen.BrowserDialog
import app.dotshermes.data.gateway.browserRequest
import okhttp3.Request
import app.dotshermes.ui.connect.ConnectScreen
import app.dotshermes.ui.agents.AgentMenu
import app.dotshermes.ui.webpair.WebPairScreen
import app.dotshermes.ui.webpair.WebPairViewModel
import app.dotshermes.ui.webpair.WebSessionsSheet
import app.dotshermes.ui.theme.DotsTheme
import androidx.compose.ui.res.stringResource
import app.dotshermes.R
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.dotshermes.update.UpdateState
import app.dotshermes.ui.update.UpdateDialog
import app.dotshermes.ui.update.shouldPrompt
import app.dotshermes.ui.update.updateStatusText
import kotlinx.coroutines.launch

@Composable
internal fun Startup(look: DotAppearance, connection: ConnectionState, saved: Boolean, adding: Boolean, pairing: @Composable () -> Unit) {
    var setup by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = setup && !adding) { setup = false }
    if (adding || setup) {
        pairing()
        return
    }
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(saved) {
        if (saved) {
            kotlinx.coroutines.delay(8000)
            slow = true
        }
    }
    Column(Modifier.fillMaxSize().background(Ink.Surface),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        ProfilePortrait(look.displayName, look, 64.dp)
        if (!saved || connection is ConnectionState.Failed || slow) {
            if (saved) Text(if (connection is ConnectionState.Failed) "Couldn’t connect" else "Reconnecting…", color = Ink.Secondary)
            TextButton(onClick = { setup = true }) { Text(if (saved) "Connection settings" else "Connect") }
        }
    }
}

@Composable
fun HermesApp(
    allowDeviceSetup: Boolean,
    opening: Boolean = false,
    onOpened: () -> Unit = {},
    viewModel: HermesViewModel = viewModel {
        HermesViewModel(AppContainer.chatRepository, AppContainer.agents, AppContainer.voiceRecorder, AppContainer.voicePlayer, AppContainer.attachments)
    },
    demoBrowser: (suspend () -> Request?)? = null,
) {
    val connection by viewModel.connection.collectAsStateWithLifecycle()
    val appearance by viewModel.appearance.collectAsStateWithLifecycle()
    val profile by viewModel.profile.collectAsStateWithLifecycle()
    val chat by viewModel.chat.collectAsStateWithLifecycle()
    val recording = viewModel.recording.collectAsStateWithLifecycle()
    val recordingActive by remember(recording) { androidx.compose.runtime.derivedStateOf { recording.value != null } }
    KeepAwakeDuringDictation(recordingActive)
    val playback by viewModel.playback.collectAsStateWithLifecycle()
    val screen by viewModel.screen.collectAsStateWithLifecycle()
    val snapshot by viewModel.activitySnapshot.collectAsStateWithLifecycle()
    val usage by viewModel.usage.collectAsStateWithLifecycle()
    val turns by viewModel.turns.collectAsStateWithLifecycle()
    val liveTools by viewModel.liveTools.collectAsStateWithLifecycle()
    val browsing by viewModel.browsing.collectAsStateWithLifecycle()
    var agentSheetOpen by rememberSaveable { mutableStateOf(false) }
    var agentMenuOpen by rememberSaveable { mutableStateOf(false) }
    var activityOpen by rememberSaveable { mutableStateOf(false) }
    var screenOpen by rememberSaveable { mutableStateOf(false) }
    var screenTakeover by rememberSaveable { mutableStateOf(false) }
    // App web : scanner du QR code d'un navigateur, et liste des navigateurs appairés.
    var webPairOpen by rememberSaveable { mutableStateOf(false) }
    var webSessionsOpen by rememberSaveable { mutableStateOf(false) }
    val webPair: WebPairViewModel = viewModel { WebPairViewModel(AppContainer.agents, AppContainer.webPairer) }
    fun openWebPair() {
        webPair.reset()
        webPairOpen = true
    }
    val look by viewModel.activeLook.collectAsStateWithLifecycle()
    val dots by viewModel.dots.collectAsStateWithLifecycle()
    val activeChat by viewModel.activeChat.collectAsStateWithLifecycle()
    var placeInput by rememberSaveable { mutableStateOf<String?>(null) }
    val chatActivity by viewModel.chatActivity.collectAsStateWithLifecycle()
    val unread by viewModel.unread.collectAsStateWithLifecycle()
    val agentList by viewModel.agentList.collectAsStateWithLifecycle()
    val activeAgent by viewModel.activeAgent.collectAsStateWithLifecycle()
    val addingAgent by viewModel.addingAgent.collectAsStateWithLifecycle()
    val requested by app.dotshermes.push.Notifications.requestedChat.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(requested) {
        if (requested != null) {
            agentSheetOpen = false
            agentMenuOpen = false
            activityOpen = false
            screenOpen = false
        }
    }
    val otherAgentsUnread by viewModel.otherAgentsUnread.collectAsStateWithLifecycle()
    val demo = (connection as? ConnectionState.Connected)?.demo == true
    var creatingDot by rememberSaveable { mutableStateOf(false) }
    // Apparence saisie dans l'éditeur d'un sous-dot (ou du nouveau) : le carrousel l'affiche en direct.
    var editPreview by remember { mutableStateOf<DotAppearance?>(null) }

    val updater = AppContainer.updater
    val updateState by updater.state.collectAsStateWithLifecycle()
    var deferredVersion by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val paired by AppContainer.agents.store.agents.collectAsStateWithLifecycle()
    val showChat = connection is ConnectionState.Connected ||
        (!addingAgent && connection !is ConnectionState.Failed && paired.any { it.id == activeAgent })
    val link = paired.firstOrNull { it.id == activeAgent && it.url == BuildConfig.DEFAULT_GATEWAY_URL }
    LifecycleResumeEffect(link) {
        if (link != null && !demo) app.dotshermes.device.PhoneHistory.observe(context, link.id)
        onPauseOrDispose { }
    }
    val supportLink = link?.takeIf { showChat && !demo && activeChat == MAIN_CHAT && chat.room.isEmpty() }
    // Bind the viewer to this agent and page. Never restore control from saved UI state.
    val browser = remember(supportLink) { supportLink?.let { AppContainer.agents.repo(it.id).browser } }
    val browserPage = browser?.page?.collectAsStateWithLifecycle()?.value
    var liveOpen by remember(browser, browserPage?.session, requested) { mutableStateOf(false) }
    val watchBrowser: (() -> Unit)? = if (browserPage != null) {
        { activityOpen = false; liveOpen = true }
    } else null
    val openTab: (suspend () -> Request?)? = when {
        demo && activeChat == MAIN_CHAT && chat.room.isEmpty() -> demoBrowser
        supportLink?.remoteId != null -> ({ browserRequest(supportLink) })
        else -> null
    }
    var manualOpen by remember(supportLink, activeChat, demo, requested) { mutableStateOf(false) }
    val viewing = liveOpen || manualOpen
    var secretsOpen by remember(supportLink) { mutableStateOf(false) }
    var memoriesOpen by remember(supportLink, agentSheetOpen) { mutableStateOf(false) }
    var outboxOpen by remember(supportLink, agentSheetOpen) { mutableStateOf(false) }
    val outbox = if (agentSheetOpen && supportLink != null) key(supportLink) {
        remember(supportLink) { SupportOutbox.entries(context.applicationContext, supportLink) }
            .collectAsStateWithLifecycle(initialValue = emptyList()).value
    } else emptyList()
    var supportOpen by remember(supportLink) { mutableStateOf(false) }
    var selectedMessage by remember(supportLink) { mutableStateOf<ChatMessage?>(null) }
    var needsSetup by remember(link?.id, link?.config) {
        mutableStateOf(link != null && DeviceAccess(context, link.id).needsSetup())
    }
    var review by remember(link?.id, link?.config) {
        mutableStateOf(link != null && app.dotshermes.widget.TaskWidget.owner()?.id == link.id &&
            DeviceAccess(context, link.id).needsReview())
    }
    val showSetup = (needsSetup || review) && allowDeviceSetup && !demo && !addingAgent && !recordingActive &&
        !agentSheetOpen && !agentMenuOpen && !activityOpen && !screenOpen && !viewing && !webPairOpen &&
        !webSessionsOpen && placeInput == null
    val showUpdate = !viewing && !showSetup && updateState.shouldPrompt(deferredVersion, recordingActive)
    // Retour des réglages « sources inconnues » : si l'accord est donné, l'installation reprend seule.
    val waiting = updateState as? UpdateState.NeedsPermission
    LifecycleResumeEffect(waiting, recordingActive) {
        if (waiting != null && !recordingActive && updater.canInstall()) scope.launch { updater.install(waiting.release) }
        onPauseOrDispose { }
    }
    val onUpdate: () -> Unit = {
        deferredVersion = null
        if (updateState !is UpdateState.Available) scope.launch { updater.check() }
    }

    // Statistiques d'usage : l'écran au premier plan (le plus haut des panneaux ouverts).
    val analyticsScreen = when {
        webPairOpen -> "web_pair"
        screenOpen || viewing -> "live_screen"
        activityOpen -> "activity"
        webSessionsOpen -> "web_sessions"
        agentSheetOpen -> if (creatingDot || look.subDot != null) "dot_editor" else "agent_settings"
        agentMenuOpen -> "agent_menu"
        !showChat -> "connect"
        demo -> "demo_chat"
        else -> "chat"
    }
    LaunchedEffect(analyticsScreen) { Analytics.screen(context, analyticsScreen) }

    val dark = when (appearance.theme) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }
    SystemBarsFor(dark)
    // La conversation affichée donne sa couleur à toute l'interface : on sait toujours à quel dot on parle.
    DotsTheme(look.appearance.palette, dark) {
        AnimatedContent(
            targetState = showChat,
            transitionSpec = { (fadeIn(tween(450)) + scaleIn(tween(450), initialScale = 0.97f)) togetherWith fadeOut(tween(200)) },
            label = "root",
        ) { inChat ->
            if (inChat) {
                val uncovered = !agentSheetOpen && !agentMenuOpen && !activityOpen && !screenOpen && !viewing &&
                    !webPairOpen && !webSessionsOpen && placeInput == null && !showUpdate && !showSetup
                ChatScreen(
                    onReport = if (supportLink == null) null else ({ selectedMessage = it; supportOpen = true }),
                    chatLoaded = transition.currentState == androidx.compose.animation.EnterExitState.Visible &&
                        !transition.isRunning && showChat,
                    chatUnread = unread[activeChat] ?: 0,
                    canRead = uncovered && !demo,
                    chatUncovered = uncovered && !opening,
                    updateState = if (showUpdate || recordingActive) UpdateState.Idle else updateState,
                    onUpdate = onUpdate,
                    state = chat,
                    connection = connection as? ConnectionState.Connected,
                    appearance = look.appearance,
                    onSend = viewModel::send,
                    onQueue = { text, visibleReview, replyTo, dismissPreview, complete ->
                        if (replyTo == null && !demo && (connection as? ConnectionState.Connected)?.online != true && activeChat == app.dotshermes.data.model.MAIN_CHAT &&
                            app.dotshermes.places.parsePlaceCommand(text) != null) {
                            placeInput = text
                            complete(true)
                        } else if (demo) {
                            viewModel.send(text, replyTo)
                            complete(true)
                        } else {
                            val id = activeAgent
                            if (id != null && paired.any { it.id == id })
                                AppContainer.agents.repo(id).sendTyped(activeChat, text.trim(), visibleReview, replyTo, dismissPreview, complete)
                            else complete(false)
                        }
                    },
                    onReact = viewModel::toggleReaction,
                    onApproval = viewModel::answerApproval,
                    onClarify = viewModel::answerClarify,
                    onOpenAgent = { agentSheetOpen = true },
                    onOpenActivity = { activityOpen = true },
                    onOpenScreen = { screenOpen = true },
                    screen = screen,
                    browsing = browsing,
                    onWatchBrowser = watchBrowser,
                    onOpenBrowser = watchBrowser ?: if (openTab != null) ({ manualOpen = true }) else null,
                    onLoadOlder = viewModel::loadOlder,
                    otherUnread = unread.filterKeys { it != activeChat }.values.sum(),
                    onOpenAgents = if (!demo && agentList.size > 1) ({ agentMenuOpen = true }) else null,
                    otherAgentsUnread = otherAgentsUnread,
                    heroDots = emptyList(),
                    activeChat = activeChat,
                    onSwitchDot = viewModel::selectChat,
                    onTakeover = {
                        screenTakeover = true
                        screenOpen = true
                    },
                    onSendFile = viewModel::sendAttachment,
                    onSetRoom = viewModel::setRoom,
                    attachments = AttachmentControls(load = viewModel::attachmentFile, open = viewModel::openAttachment,
                        historyAgent = supportLink?.id),
                    voice = VoiceControls(
                        recording = recording,
                        playback = playback,
                        onStartRecording = { AppContainer.voicePlayer.stop(); Dictation.start(context) },
                        onSendRecording = { Dictation.finish(context, false) },
                        onCancelRecording = { Dictation.finish(context, true) },
                        onToggle = viewModel::toggleVoice,
                        onSeek = viewModel::seekVoice,
                    ),
                )
            } else {
                Startup(appearance, connection, activeAgent != null, addingAgent) {
                    ConnectScreen(
                        connection = connection,
                        appearance = appearance,
                        initialUrl = remember(activeAgent, addingAgent) { viewModel.gatewayUrlHint() },
                        onConnect = viewModel::connect,
                        adding = addingAgent,
                        onCancelAdd = viewModel::cancelAddAgent,
                        otherAgents = agentList.filter { it.id != activeAgent && it.connection is ConnectionState.Connected },
                        onSelectAgent = viewModel::selectAgent,
                    )
                }
            }
        }


        if (opening) {
            if (allowDeviceSetup && !showSetup && !showUpdate && !recordingActive && showChat &&
                activeChat == MAIN_CHAT && appearance.species == app.dotshermes.ui.dot.DotSpecies.Menaka
            ) app.dotshermes.ui.components.LaunchGreeting(appearance, onOpened)
            else LaunchedEffect(Unit) { onOpened() }
        }

        if (showSetup && link != null) key(link.id, link.config) {
            val access = DeviceAccess(context, link.id)
            if (needsSetup) DeviceAccessDialog(link.id, setup = true) {
                needsSetup = false
                review = review && access.needsReview()
            } else DeviceAccessDialog(link.id, review = true) {
                access.reviewed()
                review = false
            }
        }
        val chatPin by app.dotshermes.places.ChatPin.pending.collectAsStateWithLifecycle()
        chatPin?.let { pin ->
            key(pin) {
                if (activeChat == app.dotshermes.data.model.MAIN_CHAT && !agentSheetOpen && !addingAgent && !demo)
                    app.dotshermes.places.MapPicker(pin.initial, close = { pin.result.complete(null) }, chatOnly = true) { name, point ->
                        pin.result.complete(app.dotshermes.places.ChatPlace(name, point))
                    }
                else LaunchedEffect(pin) { pin.result.complete(null) }
            }
        }
        val remotePlace by app.dotshermes.places.PlaceRequest.pending.collectAsStateWithLifecycle()
        remotePlace?.let { request -> key(request) { app.dotshermes.places.PlacePrompt(request) } }
        val screenshot by app.dotshermes.device.ScreenRequest.pending.collectAsStateWithLifecycle()
        val draft by app.dotshermes.device.DraftReview.pending.collectAsStateWithLifecycle()
        draft?.let { request ->
            if (request.agent == activeAgent && activeChat == app.dotshermes.data.model.MAIN_CHAT &&
                (connection as? ConnectionState.Connected)?.online == true && !demo && !addingAgent &&
                !agentSheetOpen && !activityOpen && !screenOpen && !viewing && !showSetup && !showUpdate &&
                screenshot == null && remotePlace == null && !agentMenuOpen && !webPairOpen && !webSessionsOpen) {
                key(request) { app.dotshermes.device.DraftPrompt(request) }
            } else LaunchedEffect(request) { request.cancel() }
        }
        screenshot?.let { request ->
            if (request.agent == activeAgent && activeChat == app.dotshermes.data.model.MAIN_CHAT && connection is ConnectionState.Connected && !demo) {
                key(request) { app.dotshermes.device.ScreenshotPrompt(request) }
            } else LaunchedEffect(request) { request.answer.complete(null) }
        }
        placeInput?.let { input ->
            app.dotshermes.places.parsePlaceCommand(input)?.let { command ->
                if (command.task.isNullOrBlank()) app.dotshermes.places.PlaceDialog(command) { placeInput = null }
                else LaunchedEffect(input) {
                    val args = org.json.JSONObject().put("action", "add").put("place", command.place)
                        .put("task", command.task).put("repeat", command.repeat)
                        .put("transition", if (command.leave) "leave" else "arrive")
                    app.dotshermes.places.PlaceRequest.accept(context, args, { placeInput == input }) {
                        placeInput = null
                        if (it.optString("status") == "saved") android.widget.Toast.makeText(
                            context, "Reminder set", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        if (activityOpen) {
            ActivitySheet(
                agentName = chat.agentName,
                appearance = appearance,
                activity = chat.activity,
                snapshot = snapshot,
                liveTools = liveTools,
                turns = turns,
                screen = screen,
                usage = usage,
                onUsage = viewModel::requestUsage,
                onRefresh = viewModel::refreshActivity,
                onCron = viewModel::cronAction,
                onStop = viewModel::stopTurn,
                onOpenScreen = { screenOpen = true },
                onWatchBrowser = watchBrowser,
                onDismiss = { activityOpen = false },
            )
        }

        if (manualOpen && openTab != null) {
            BrowserDialog(openTab) { manualOpen = false }
        }
        if (liveOpen && browser != null && browserPage != null) {
            LiveBrowserViewer(browser, browserPage.session, chat.agentName) { liveOpen = false }
        }
        if (screenOpen) {
            val handBackAnswer = stringResource(R.string.takeover_done_answer)
            val handBackMessage = stringResource(R.string.takeover_done_message)
            ScreenViewer(
                screen, chat.agentName, appearance,
                onWatch = viewModel::watchScreen,
                onInput = viewModel::screenInput,
                onHandBack = { viewModel.handBackScreen(handBackAnswer, handBackMessage) },
                startInTakeover = screenTakeover,
                onClose = {
                    screenOpen = false
                    screenTakeover = false
                },
            )
        }

        if (agentSheetOpen) {
            DotsSheet(
                onDismiss = {
                    agentSheetOpen = false
                    creatingDot = false
                    editPreview = null
                },
                strip = {
                    // Les sous-dots demandent le gateway : pas de bande en démo.
                    if (creatingDot || look.subDot != null) DotsCarousel(
                        main = appearance, dots = dots, activeChat = activeChat, creating = creatingDot,
                        preview = editPreview.takeIf { creatingDot || look.subDot != null },
                        activities = chatActivity, unread = unread,
                        showSubDots = false,
                        onSelect = { chat ->
                            creatingDot = false
                            editPreview = null
                            viewModel.selectChat(chat)
                        },
                        onCreate = {
                            editPreview = null
                            creatingDot = true
                        },
                    )
                },
            ) {
                val sub = look.subDot
                when {
                    // La clé repart de zéro à chaque dot : le formulaire ne garde pas la saisie d'un autre.
                    creatingDot -> key("new-dot") {
                        DotEditor(existing = null, theme = appearance, onSave = { draft ->
                            viewModel.createDot(draft)
                            creatingDot = false
                            editPreview = null
                        }, onDelete = null, onPreview = { editPreview = it })
                    }
                    sub != null -> key(sub.id) {
                        DotEditor(existing = sub, theme = appearance, onSave = { draft -> viewModel.updateDot(sub.id, draft) },
                            onDelete = { viewModel.deleteDot(sub.id) }, onPreview = { editPreview = it })
                    }
                    else -> AgentSettings(
                        onMemories = if (supportLink == null) null else ({ memoriesOpen = true }),
                        onSecrets = if (supportLink?.url == BuildConfig.DEFAULT_GATEWAY_URL) ({ secretsOpen = true }) else null,
                        onSupportOutbox = { outboxOpen = true },
                        outboxCount = outbox.size,
                        onRequestChange = if (supportLink == null) null else ({ selectedMessage = null; supportOpen = true }),
                        agentId = activeAgent.orEmpty(),
                        scheduled = AppContainer.agents.activeRepo.collectAsStateWithLifecycle().value.scheduled.collectAsStateWithLifecycle().value,
                        profile = profile,
                        connection = connection,
                        appearance = appearance,
                        onName = viewModel::setAgentName,
                        onTheme = viewModel::setTheme,
                        onOpenActivity = { agentSheetOpen = false; activityOpen = true },
                        onPalette = viewModel::setPalette,
                        onDoodles = viewModel::setDoodles,
                        appVersion = updater.currentVersion,
                        updateStatus = updateStatusText(updateState, updater.enabled),
                        onUpdateRow = onUpdate,
                        onDisconnect = {
                            agentSheetOpen = false
                            viewModel.disconnect()
                        },
                    )
                }
            }
        }
        if (agentSheetOpen && memoriesOpen && supportLink != null) {
            val repo = AppContainer.agents.repo(supportLink.id)
            val state by repo.connection.collectAsStateWithLifecycle()
            app.dotshermes.ui.agent.MemoriesDialog(repo.memoryFiles, (state as? ConnectionState.Connected)?.online == true) {
                memoriesOpen = false
            }
        }
        val secret by app.dotshermes.device.SecretPrompt.pending.collectAsStateWithLifecycle()
        val prompt = secret
        val canEnter = supportLink != null && !addingAgent && !recordingActive && !agentMenuOpen &&
            !supportOpen && !activityOpen && !screenOpen && !viewing && !showSetup && !showUpdate &&
            screenshot == null && remotePlace == null && draft == null && !webPairOpen && !webSessionsOpen
        if (prompt != null && (!canEnter || agentSheetOpen || secretsOpen || prompt.agent != activeAgent || !prompt.current())) {
            LaunchedEffect(prompt) { prompt.close(true) }
        } else if (canEnter && supportLink != null && (prompt != null || secretsOpen)) {
            key(supportLink.id, prompt) {
                app.dotshermes.device.SecretsDialog(prompt, { cancel ->
                    secretsOpen = false
                    prompt?.close(cancel)
                }) { action, info, value ->
                    app.dotshermes.device.secretExchange(context, supportLink, prompt, action, info, value)
                }
            }
        }
        if (outboxOpen && supportLink != null) {
            SupportOutboxSheet(outbox, { outboxOpen = false }) { id ->
                SupportOutbox.discard(context, supportLink, id)
            }
        }
        if (supportOpen && supportLink != null) {
            val target = selectedMessage
            val preview = target?.let { supportPreview(it.content).orEmpty() }
            SupportDialog(preview, referenceOnly = preview != null && containsConnectionToken(supportLink, preview), onDismiss = {
                supportOpen = false
                selectedMessage = null
            }) { comment -> sendSupport(context, supportLink, target, comment) }
        }
        if (agentMenuOpen) {
            AgentMenu(
                agents = agentList, activeId = activeAgent,
                onSelect = { id ->
                    agentMenuOpen = false
                    viewModel.selectAgent(id)
                },
                onAdd = {
                    agentMenuOpen = false
                    viewModel.addAgent()
                },
                onDismiss = { agentMenuOpen = false },
                onConnectBrowser = {
                    agentMenuOpen = false
                    openWebPair()
                },
            )
        }
        if (webSessionsOpen) {
            WebSessionsSheet(
                viewModel = webPair,
                onConnectBrowser = {
                    webSessionsOpen = false
                    openWebPair()
                },
                onDismiss = { webSessionsOpen = false },
            )
        }
        if (webPairOpen) {
            WebPairScreen(webPair, appearance, onClose = { webPairOpen = false })
        }
        if (showUpdate) {
            UpdateDialog(
                state = updateState,
                onInstall = {
                    (updateState as? UpdateState.Available)?.let { ready ->
                        deferredVersion = ready.release.version
                        scope.launch { updater.install(ready.release) }
                    }
                },
                onOpenSettings = { context.startActivity(updater.permissionSettingsIntent()) },
                onLater = {
                    deferredVersion = waiting?.release?.version ?: (updateState as? UpdateState.Available)?.release?.version
                    if (waiting != null) updater.onInstallAborted()
                },
            )
        }
        if (!recordingActive) app.dotshermes.push.DueReminders.Present(appearance)
    }
}

/** Icônes de la barre d'état et de navigation : sombres sur fond clair, claires sur fond sombre. */
@Composable
private fun SystemBarsFor(dark: Boolean) {
    val activity = LocalContext.current as? ComponentActivity ?: return
    LaunchedEffect(dark) {
        val style = if (dark) SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        else SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
        activity.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }
}

@Composable
internal fun KeepAwakeDuringDictation(recording: Boolean) {
    if (!recording) return
    val view = androidx.compose.ui.platform.LocalView.current
    LifecycleResumeEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onPauseOrDispose { view.keepScreenOn = previous }
    }
}
