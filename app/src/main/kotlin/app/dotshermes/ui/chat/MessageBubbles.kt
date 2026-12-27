package app.dotshermes.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.width
import app.dotshermes.ui.theme.readableAccent
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.combinedClickable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material3.Icon
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Star
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Delivery
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.ReminderKind
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.voice.Playback
import androidx.compose.ui.res.stringResource
import app.dotshermes.R
import app.dotshermes.ui.formatTime
import app.dotshermes.ui.DotAppearance
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch


/** One offset for the whole chat. Only the return trip is animated. */
internal class TimestampReveal(private val scope: CoroutineScope, private val width: Float) {
    private var settling: Job? = null
    var offset by mutableFloatStateOf(0f)
        private set
    val fraction get() = offset / width

    fun dragBy(dx: Float) {
        settling?.cancel()
        settling = null
        // Discard overtravel so the first pixel back moves the timestamps, even after a long pull.
        offset = (offset - dx).coerceIn(0f, width)
    }

    fun release() {
        if (offset == 0f) return
        settling = scope.launch {
            animate(offset, 0f, animationSpec = spring(dampingRatio = 1f, stiffness = 800f, visibilityThreshold = 0.5f)) { value, _ ->
                offset = value
            }
        }
    }
}

internal val ChatRow.Bubble.topSpacing get() = if (groupedWithPrev && !showSpeaker) 4.dp else 12.dp

@Composable
internal fun MessageRow(
    headerHeightPx: Int,
    row: ChatRow.Bubble,
    onReact: (String) -> Unit,
    onApproval: (Boolean) -> Unit,
    onClarify: (String) -> Unit,
    playback: Playback = Playback(),
    onToggleVoice: () -> Unit = {},
    onSeekVoice: (Float) -> Unit = {},
    attachments: AttachmentControls? = null,
    onTakeover: () -> Unit = {},
    /** Salon de groupe : la mascotte de qui parle, posée au-dessus de la bulle ; null hors salon. */
    speakerLook: DotAppearance? = null,
    onMenu: (MessageTarget) -> Unit,
    onReply: (ChatMessage) -> Unit,
    replySource: ChatMessage?,
    agentName: String,
    nav: ChatNavigation,
    timeReveal: TimestampReveal,
    recovery: @Composable () -> Unit = {},
    previews: app.dotshermes.data.gateway.LinkPreviews? = null,
    avoidJump: Boolean = false,
    onOpenReminder: (() -> Unit)? = null,
    onChecklist: ((String) -> Unit)? = null,
) {
    val message = row.message
    val fromUser = message.sender == Sender.User
    val latestBody by rememberUpdatedState(message.takeUnless { it.historicalRoom }?.takeIf {
        it.content is MessageContent.Text || it.content is MessageContent.Voice ||
            it.content is MessageContent.File || it.content is MessageContent.AudioCall
    })
    val pinned = message.reference in nav.pins
    val starred = message.reference in nav.stars
    val excerpt: (@Composable () -> Unit)? = message.replyTo?.let { id ->
        @Composable { ReplyExcerpt(replySource, agentName, if (fromUser) LocalDotPalette.current.onBase else Ink.Primary) { nav.jump(id) } }
    }
    val reply by rememberUpdatedState(onReply)
    val showingTimes by remember(timeReveal) { derivedStateOf { timeReveal.offset > 0f } }
    val time = formatTime(message.sentAt)
    val receipt = if (row.showReceipt) receiptLabel(message) else null
    val labelStyle = MaterialTheme.typography.labelSmall
    val labelColor = Ink.Primary.copy(alpha = 0.62f)
    val edited = !fromUser && message.isFinal && (message.content as? MessageContent.Text)?.edited == true
    val footer: (@Composable () -> Unit)? = if (!row.showTime && receipt == null && !pinned && !starred && !edited) null else {
        @Composable {
            val label = when {
                receipt == null -> if (row.showTime) time else ""
                !row.showTime -> receipt
                else -> "$time · $receipt"
            }
            val ink = if (fromUser) LocalDotPalette.current.onBase.copy(alpha = 0.92f) else labelColor
            Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (pinned) Icon(Icons.Rounded.PushPin, "Pinned", Modifier.size(14.dp), tint = ink)
                if (starred) Icon(Icons.Rounded.Star, "Starred", Modifier.size(14.dp), tint = ink)
                if (edited) Text(stringResource(R.string.message_edited), style = labelStyle, color = ink)
                if (label.isNotEmpty()) Text(label, style = labelStyle, color = ink,
                    modifier = Modifier.graphicsLayer { alpha = (1f - 2f * timeReveal.fraction).coerceAtLeast(0f) }
                        .then(if (showingTimes) Modifier.clearAndSetSemantics {} else Modifier))
            }
        }
    }
    val tick = rememberChatTick()
    val threshold = with(LocalDensity.current) { 60.dp.toPx() }
    var drag by remember(message.id) { mutableFloatStateOf(0f) }
    val dragging by remember { derivedStateOf { drag > 0f } }
    val settle by animateFloatAsState(if (dragging) 1f else 0f,
        if (dragging) snap() else spring(dampingRatio = 0.85f, stiffness = 500f), label = "swipe-reply")
    var released by remember { mutableFloatStateOf(0f) }
    fun displacement() = if (dragging) drag else released * settle
    val showReply by remember { derivedStateOf { dragging || settle > 0.01f } }
    val swipe = Modifier.pointerInput(message.id, threshold, timeReveal) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var initial = 0f
            var vertical = false
            val start = awaitTouchSlopOrCancellation(down.id) { change, over ->
                if (abs(over.y) > abs(over.x)) vertical = true
                if (!vertical && abs(over.x) > abs(over.y)) {
                    initial = over.x
                    change.consume()
                }
            } ?: return@awaitEachGesture

            // Choose one action per touch. Reversing a peek can never quote the message.
            val peeking = initial < 0f
            var signalled = false
            fun move(dx: Float) {
                if (peeking) {
                    timeReveal.dragBy(dx)
                } else if (latestBody != null) {
                    drag = (drag + dx).coerceIn(0f, threshold * 1.4f)
                    if (!signalled && drag >= threshold) {
                        signalled = true
                        tick()
                    }
                }
            }
            try {
                move(initial)
                val lifted = horizontalDrag(start.id) { change ->
                    move(change.positionChange().x)
                    change.consume()
                }
                if (lifted && !peeking && drag >= threshold) latestBody?.let { reply(it) }
            } finally {
                if (peeking) timeReveal.release()
                released = drag
                drag = 0f
            }
        }
    }
    Box(Modifier.fillMaxWidth().then(swipe)) {
        if (showReply) {
            Icon(Icons.AutoMirrored.Rounded.Reply, null,
                Modifier.align(Alignment.CenterStart).padding(start = 8.dp).size(26.dp).graphicsLayer {
                    alpha = (displacement() / threshold).coerceIn(0f, 1f)
                    scaleX = 0.6f + 0.4f * alpha
                    scaleY = scaleX
                }, tint = LocalDotPalette.current.deep)
        }
        Column(
            modifier = Modifier.layout { measurable, constraints ->
                // Leave short incoming bubbles in place. Slide longer ones without rewrapping text.
                val bubble = measurable.measure(constraints)
                val space = constraints.maxWidth - bubble.width
                val x = if (fromUser) space else 0
                val rightGap = space - x
                layout(constraints.maxWidth, bubble.height) {
                    bubble.placeWithLayer(x, 0) {
                        translationX = displacement() - (timeReveal.offset - rightGap).coerceAtLeast(0f)
                    }
                }
            }.padding(top = row.topSpacing),
            horizontalAlignment = if (fromUser) Alignment.End else Alignment.Start,
        ) {
            speakerLook?.let { SpeakerHeader(it) }
            when (val content = message.content) {
                is MessageContent.Text -> TextBubble(headerHeightPx, message, content.text, time, fromUser,
                    row.groupedWithPrev, row.groupedWithNext, onReact, onMenu, footer, excerpt, previews, avoidJump, onOpenReminder, onChecklist)
                is MessageContent.Task -> TaskCard(content, Modifier.fillMaxWidth(0.86f), footer)
                is MessageContent.Approval -> ApprovalCard(content, onApproval.takeUnless { message.historicalRoom }, Modifier.fillMaxWidth(0.86f), footer)
                is MessageContent.Action -> Unit // Has its own row, without message gestures.
                is MessageContent.Clarify -> ClarifyCard(content, onClarify.takeUnless { message.historicalRoom }, Modifier.fillMaxWidth(0.86f), footer)
                is MessageContent.Voice, is MessageContent.File, is MessageContent.AudioCall -> {
                    var bounds by remember { mutableStateOf(Rect.Zero) }
                    val hold = { onMenu(MessageTarget(message, message.quote(), bounds)) }
                    Box(Modifier.onGloballyPositioned { bounds = it.boundsInRoot() }) {
                        if (content is MessageContent.AudioCall) {
                            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                                AudioCallBubble(content, message.sentAt, hold)
                                if (pinned || starred) footer?.invoke()
                            }
                        } else if (content is MessageContent.Voice) {
                            VoiceBubble(message.id, content, fromUser, playback, onToggleVoice, onSeekVoice, footer, hold)
                        } else if (content is MessageContent.File && attachments != null) {
                            val links = messagePreviewLinks(previews, message, content.caption)
                            val caption = if (fromUser) content.caption.previewCaption(links) else content.caption
                            val linkMenu = { url: String -> onMenu(MessageTarget(message, message.quote(), bounds, link = url)) }
                            CompositionLocalProvider(LocalLinkMenu provides linkMenu) {
                                FileBubble(message.id, content, fromUser, attachments, footer, hold, excerpt, avoidJump, caption) {
                                    MessageLinkCards(previews, links, fromUser = fromUser, onHold = linkMenu)
                                }
                            }
                        }
                    }
                    if (message.reactions.isNotEmpty()) {
                        val alignment = if (content is MessageContent.AudioCall) Alignment.CenterHorizontally
                            else if (fromUser) Alignment.End else Alignment.Start
                        Box(Modifier.align(alignment)) { ReactionBadge(message.reactions.values.distinct()) }
                    }
                }
                is MessageContent.Takeover -> TakeoverCard(content, onTakeover.takeUnless { message.historicalRoom }, Modifier.fillMaxWidth(0.86f), footer)
            }
            if (message.delivery == Delivery.Failed) recovery()
        }
        if (showingTimes) {
            // Keep the start of the timestamp just behind the moving edge, even for a short 24-hour label.
            Column(Modifier.align(Alignment.CenterEnd).graphicsLayer {
                alpha = (timeReveal.fraction * 1.5f).coerceAtMost(1f)
                translationX = size.width + 10.dp.toPx() - timeReveal.offset
            }) {
                Text(time, style = labelStyle, color = labelColor)
                // The inline receipt has fully faded out at halfway. Never paint Read twice.
                if (receipt != null) Text(receipt, style = labelStyle, color = labelColor,
                    modifier = Modifier.graphicsLayer { alpha = (2f * timeReveal.fraction - 1f).coerceAtLeast(0f) })
            }
        }
    }
}

@Composable
private fun receiptLabel(message: ChatMessage) = when (message.delivery) {
    Delivery.Failed -> null // The recovery controls remain visible even after a newer send.
    Delivery.Sending -> stringResource(R.string.receipt_sending)
    Delivery.Sent -> stringResource(R.string.receipt_sent)
    Delivery.Read -> stringResource(R.string.receipt_read)
}

// The widget uses two quoted lines so the reminder also travels with the message offline.
internal fun reminderAttachment(text: String): String? {
    if (!text.startsWith("> Reminder") || !text.contains("\n\n")) return null
    val quote = text.substringBefore("\n\n")
    val label = quote.substringBefore('\n').removePrefix("> ")
    if (label != "Reminder" && !label.startsWith("Reminder · Due ")) return null
    val title = quote.substringAfter('\n', "").takeIf { it.startsWith("> ") }?.drop(2) ?: return null
    return if (title.isBlank() || '\n' in title) null else "$label\n$title"
}

// White on white and black on black still need a visible bubble edge.
internal fun Modifier.bubbleSurface(shape: Shape, color: Color, mine: Boolean): Modifier {
    val fill = clip(shape).background(color)
    val blendsIn = mine && (if (Ink.dark) color.luminance() < .025f else color.luminance() > .87f)
    return if (blendsIn) fill.border(1.dp, Ink.Separator, shape) else fill
}

/**
 * Bulle de texte. Les coins côté auteur se resserrent quand les bulles sont groupées (façon iMessage).
 * Tap or hold opens message actions. Double tap sends a heart.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TextBubble(
    headerHeightPx: Int,
    message: ChatMessage,
    text: String,
    time: String,
    fromUser: Boolean,
    groupedWithPrev: Boolean,
    groupedWithNext: Boolean,
    onReact: (String) -> Unit,
    onMenu: (MessageTarget) -> Unit,
    footer: (@Composable () -> Unit)?,
    excerpt: (@Composable () -> Unit)?,
    previews: app.dotshermes.data.gateway.LinkPreviews?,
    avoidJump: Boolean,
    onOpenReminder: (() -> Unit)?,
    onChecklist: ((String) -> Unit)?,
) {
    val palette = LocalDotPalette.current

    val kind = message.reminderKind
    val round = 20.dp
    val tight = 6.dp
    val topStart = if (!fromUser && groupedWithPrev) tight else round
    val topEnd = if (fromUser && groupedWithPrev) tight else round
    val shape = RoundedCornerShape(topStart, topEnd,
        bottomEnd = if (fromUser && groupedWithNext) tight else round,
        bottomStart = if (!fromUser && groupedWithNext) tight else round)
    val reactions = message.reactions.values.distinct()

    // Largeur de la bulle : 296.dp sur téléphone, mais on laisse respirer les grands
    // écrans (tablette, paysage) au lieu de garder une colonne étroite au milieu.
    // LocalConfiguration plutôt que BoxWithConstraints : ici on veut la largeur de l'écran,
    // pas la largeur de la bulle, et surtout ne pas toucher à l'alignement Start/End
    // de la Column parente (une bulle fillMaxWidth() casserait l'alignement à droite).
    val screenWidthDp = LocalConfiguration.current.screenWidthDp.dp
    val ink = if (fromUser) palette.onBase else Ink.Primary
    val literal = message.remoteId?.startsWith("review-") == true
    val reminder = remember(text, fromUser, literal) { if (fromUser && !literal) reminderAttachment(text) else null }
    val source = when {
        reminder != null -> text.substringAfter("\n\n")
        // The card heading replaces the standard prefix only on screen. Copy and reply keep the original.
        kind == ReminderKind.Reminder -> text.removePrefix("Reminder: ").ifBlank { text }
        else -> text
    }
    val isFinal = (message.content as MessageContent.Text).isFinal
    val context = androidx.compose.ui.platform.LocalContext.current
    val tasks = remember(message.reference, source, isFinal, fromUser, literal) {
        if (fromUser || literal || !isFinal || '[' !in source) null
        else context.getSharedPreferences("chat-checklists", 0)
    }
    // Store only toggled positions. A replacement message must not inherit old ticks.
    val key = remember(message.reference, source) { "${message.reference}/${source.hashCode()}" }
    var toggles by remember(key, tasks) {
        mutableStateOf(tasks?.getStringSet(key, null).orEmpty().mapNotNull { it.toIntOrNull() }.toSet())
    }
    val body = remember(source, toggles) { checklistText(source, toggles) }
    val toggle: ((Int) -> Unit)? = if (tasks == null) null else { offset ->
        toggles = if (offset in toggles) toggles - offset else toggles + offset
        val editor = tasks.edit()
        if (toggles.isEmpty()) editor.remove(key)
        else editor.putStringSet(key, toggles.map { it.toString() }.toSet())
        editor.apply()
    }
    val accent = if (kind == null) palette.deep else palette.deep.readableAccent(Ink.dark, palette.light.toArgb())
    val colors = MdColors(ink, if (fromUser) ink else accent)
    val blocks = remember(body, colors, literal, fromUser, isFinal) {
        if (fromUser || literal) null else parseMarkdown(body, colors, isFinal)
    }
    val html = remember(blocks) { blocks?.hasHtmlPreview() == true }
    val bubbleMaxWidth = when {
        html || kind != null -> (screenWidthDp - 24.dp).coerceAtMost(720.dp)
        screenWidthDp < 600.dp -> 296.dp
        else -> (screenWidthDp * 0.72f).coerceIn(296.dp, 720.dp)
    }

    var bounds by remember { mutableStateOf(Rect.Zero) }
    var shareCard by remember(message.id) { mutableStateOf<CardShare?>(null) }
    val fullScreen = remember(message.id, html) { mutableStateOf(false) }
    fun openTarget(link: String?) {
        // Never share HTML source when the renderer is unavailable.
        val image = if (html) suspend { checkNotNull(shareCard).invoke() } else null
        val expand = if (html && shareCard != null) ({ fullScreen.value = true }) else null
        val shown = if (body == source) text else text.removeSuffix(source) + body
        onMenu(MessageTarget(message, shown, bounds, image, expand, link, shown.takeIf { it != text }))
    }
    fun openMenu() = openTarget(null)

    // Overlap only the bubble's bottom padding. Reserve the rest of the badge's measured height.
    Column(
        horizontalAlignment = AbsoluteAlignment.Right,
        verticalArrangement = Arrangement.spacedBy((-7).dp),
    ) {
        BubbleLayout(kind, time, accent,
            modifier = Modifier
                .widthIn(max = bubbleMaxWidth)
                .then(if (kind != null) Modifier.clip(shape)
                    else Modifier.bubbleSurface(shape, if (fromUser) palette.base else Ink.AgentBubble, fromUser))
                .onGloballyPositioned { bounds = it.boundsInRoot() }
                .combinedClickable(
                    onClick = onOpenReminder ?: ::openMenu,
                    onLongClick = ::openMenu,
                    onDoubleClick = if (message.historicalRoom) null else ({ onReact("❤️") }),
                )
                .padding(bottom = if (kind != null) 0.dp else if (html) 5.dp else 9.dp),
        ) {
            val candidates = if (literal) emptyList() else messagePreviewLinks(previews, message, body)
            val caption = if (fromUser) body.previewCaption(candidates) else body
            val long = !literal && !html && isFinal && remember(caption) { caption.length > 360 || caption.count { it == '\n' } >= 8 }
            var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
            val top = remember { BringIntoViewRequester() }
            var reveal by remember { mutableStateOf(false) }
            var pending by remember { mutableStateOf(false) }
            LaunchedEffect(reveal) {
                if (reveal) {
                    top.bringIntoView(Rect(0f, -headerHeightPx.toFloat(), 1f, 1f))
                    reveal = false
                }
            }
            val collapsed = long && !expanded
            val links = if (collapsed && caption == body) emptyList() else candidates
            val content = if (long) Modifier.bringIntoViewRequester(top).animateContentSize(
                finishedListener = { initial, target -> if (pending && target.height > initial.height) { pending = false; reveal = true } }
            ) else if (!isFinal) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
            if (excerpt != null) Box(Modifier.padding(start = 14.dp, end = 14.dp, top = 9.dp)) { excerpt() }
            if (links.isNotEmpty()) {
                val edge = 3.dp
                val first = if (excerpt == null && kind == null) RoundedCornerShape(
                    topStart - edge, topEnd - edge, bottomEnd = 12.dp, bottomStart = 12.dp) else null
                Column(Modifier.padding(start = edge, end = edge, top = edge)) {
                    MessageLinkCards(previews, links, above = false, fromUser = fromUser, firstShape = first, onHold = ::openTarget)
                }
            }
            val inset = when {
                links.isNotEmpty() -> if (caption.isEmpty()) 0.dp else 5.dp
                excerpt != null -> 0.dp
                kind != null -> 5.dp
                html -> 12.dp
                else -> 9.dp
            }
            Column(content.padding(start = 14.dp, end = 14.dp, top = inset)) {
                if (reminder != null) {
                    Column(Modifier.padding(bottom = 6.dp).background(ink.copy(alpha = .15f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp)) {
                        Text(reminder.substringBefore('\n'), style = MaterialTheme.typography.labelMedium, color = ink)
                        Text(reminder.substringAfter('\n'), style = MaterialTheme.typography.bodyMedium, color = ink,
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
                CompositionLocalProvider(LocalLinkMenu provides ::openTarget, LocalTaskChange provides toggle) {
                    when {
                        fromUser && caption.isEmpty() -> Unit
                        literal -> Text(body, style = MaterialTheme.typography.bodyLarge, color = ink)
                        blocks != null && html -> CompositionLocalProvider(
                            LocalCardMenu provides CardMenu(::openMenu, fullScreen) { shareCard = it },
                        ) { MarkdownText(blocks, colors, message.id) }
                        blocks != null && !collapsed -> MarkdownText(blocks, colors, message.id)
                        else -> {
                            val value = remember(caption, blocks, ink, collapsed) {
                                blocks?.preview() ?: linkedText(caption, ink).let { if (collapsed) it.shortPreview() else it }
                            }
                            LinkText(value, style = MaterialTheme.typography.bodyLarge, color = ink,
                                maxLines = if (collapsed) 8 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (long) {
                    Text(if (expanded) "Show less" else "Read more",
                        style = MaterialTheme.typography.labelLarge, color = if (fromUser) ink else accent,
                        modifier = Modifier.clickable { pending = !expanded; expanded = !expanded }.padding(top = 10.dp, bottom = 4.dp, end = 12.dp))
                }
                if (body != source && onChecklist != null) {
                    Text("Review checklist update", style = MaterialTheme.typography.labelLarge, color = accent,
                        modifier = Modifier.clickable { onChecklist(body) }.padding(vertical = 10.dp))
                }
                if (html && shareCard != null) HtmlFooter(footer, avoidJump) { fullScreen.value = true }
            }
            if (!html || shareCard == null) BubbleFooter(footer, Modifier.padding(horizontal = 14.dp))
        }
        if (reactions.isNotEmpty()) ReactionBadge(reactions)
    }
}

@Composable
private fun BubbleLayout(
    kind: ReminderKind?, time: String, accent: Color, modifier: Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (kind == null) {
        Column(modifier, content = content)
        return
    }

    val palette = LocalDotPalette.current
    val panel = palette.base.copy(alpha = if (Ink.dark) .19f else .15f).compositeOver(palette.light)
    val timeInk = palette.deep.readableAccent(Ink.dark, panel.toArgb())
    val alarm = kind == ReminderKind.Alarm
    // Keep the device's localized digits and separator. The period may precede the time.
    val clock = time.trim { !it.isDigit() }.ifEmpty { time }
    val period = time.replace(clock, "").trim()
    val size = with(LocalDensity.current) { 22.sp.toDp().coerceAtMost(27.dp) }
    Row(modifier.fillMaxWidth().background(panel), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(size * 3.9f).clearAndSetSemantics { contentDescription = time },
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(clock, style = MaterialTheme.typography.headlineSmall, color = timeInk,
                fontSize = with(LocalDensity.current) { size.toSp() }, fontWeight = FontWeight.Bold)
            if (period.isNotEmpty()) Text(period, style = MaterialTheme.typography.labelSmall,
                color = timeInk, fontWeight = FontWeight.Bold, letterSpacing = .8.sp)
        }
        Column(Modifier.weight(1f).background(palette.light).padding(vertical = 12.dp)) {
            Row(Modifier.padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(if (alarm) Icons.Rounded.Alarm else Icons.Rounded.NotificationsActive,
                    contentDescription = null, modifier = Modifier.size(16.dp), tint = accent)
                Text(stringResource(if (alarm) R.string.chat_alarm else R.string.chat_reminder),
                    style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = accent)
            }
            content()
        }
    }
}

// Align against the bubble itself, even when the caption is shorter than the preview.
@Composable
internal fun ColumnScope.BubbleFooter(footer: (@Composable () -> Unit)?, modifier: Modifier = Modifier) {
    if (footer != null) Box(modifier.align(AbsoluteAlignment.Right)) { footer() }
}

@Composable
private fun ReactionBadge(emojis: List<String>) {
    val pop = remember { Animatable(0.4f) }
    LaunchedEffect(emojis) {
        pop.snapTo(0.4f)
        pop.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 420f))
    }
    Row(
        modifier = Modifier
            .graphicsLayer { scaleX = pop.value; scaleY = pop.value }
            .shadow(4.dp, CircleShape)
            .clip(CircleShape)
            .background(Ink.Raised)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        emojis.forEach { Text(it, fontSize = 15.sp) }
    }
}

@Composable
fun TypingBubble() {
    Column(Modifier.padding(top = 12.dp)) {
        TypingDots()
    }
}

@Composable
private fun TypingDots() {
    val typing = stringResource(R.string.status_typing)
    val transition = rememberInfiniteTransition(label = "typing")
    Row(
        modifier = Modifier
            .semantics { contentDescription = typing }
            .clip(RoundedCornerShape(20.dp))
            .background(Ink.AgentBubble)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        repeat(3) { index ->
            val lift by transition.animateFloat(
                initialValue = 0f,
                targetValue = 0f,
                animationSpec = infiniteRepeatable(
                    keyframes {
                        durationMillis = 1_200
                        0f at index * 160
                        1f at index * 160 + 280
                        0f at index * 160 + 560
                    },
                ),
                label = "typing-dot-$index",
            )
            Box(
                Modifier
                    .size(8.dp)
                    .graphicsLayer {
                        translationY = -lift * 4.dp.toPx()
                        alpha = 0.4f + 0.6f * lift
                    }
                    .background(Ink.Secondary, CircleShape),
            )
        }
    }
}
