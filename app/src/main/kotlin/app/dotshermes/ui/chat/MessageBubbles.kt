package app.dotshermes.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Delivery
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.voice.Playback
import androidx.compose.ui.res.stringResource
import app.dotshermes.R
import app.dotshermes.ui.formatTime
import app.dotshermes.ui.DotAppearance


@Composable
fun MessageRow(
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
) {
    val message = row.message
    val fromUser = message.sender == Sender.User
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = if ((row.groupedWithPrev || row.afterTools) && speakerLook == null) 4.dp else 12.dp),
        horizontalAlignment = if (fromUser) Alignment.End else Alignment.Start,
    ) {
        speakerLook?.let { SpeakerHeader(it) }
        when (val content = message.content) {
            is MessageContent.Text -> TextBubble(message, content.text, fromUser, row.groupedWithPrev, row.groupedWithNext, onReact, onMenu)
            is MessageContent.Task -> TaskCard(content, Modifier.fillMaxWidth(0.86f))
            is MessageContent.Approval -> ApprovalCard(content, onApproval, Modifier.fillMaxWidth(0.86f))
            is MessageContent.Clarify -> ClarifyCard(content, onClarify, Modifier.fillMaxWidth(0.86f))
            is MessageContent.Voice -> VoiceBubble(message.id, content, fromUser, playback, onToggleVoice, onSeekVoice)
            is MessageContent.File -> attachments?.let { FileBubble(message.id, content, fromUser, it) }
            is MessageContent.Takeover -> TakeoverCard(content, onTakeover, Modifier.fillMaxWidth(0.86f))
        }
        if (row.showReceipt) {
            Text(
                text = receiptLabel(message),
                style = MaterialTheme.typography.labelSmall,
                color = Ink.Secondary,
                modifier = Modifier.padding(top = 4.dp, end = 4.dp),
            )
        }
    }
}

@Composable
private fun receiptLabel(message: ChatMessage) = when (message.delivery) {
    Delivery.Sending -> stringResource(R.string.receipt_sending)
    Delivery.Sent -> stringResource(R.string.receipt_sent)
    Delivery.Read -> stringResource(R.string.receipt_read, formatTime(message.sentAt))
}

/**
 * Bulle de texte. Les coins côté auteur se resserrent quand les bulles sont groupées (façon iMessage).
 * Tap or hold opens message actions. Double tap sends a heart.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TextBubble(
    message: ChatMessage,
    text: String,
    fromUser: Boolean,
    groupedWithPrev: Boolean,
    groupedWithNext: Boolean,
    onReact: (String) -> Unit,
    onMenu: (MessageTarget) -> Unit,
) {
    val palette = LocalDotPalette.current

    val round = 20.dp
    val tight = 6.dp
    val shape = if (fromUser) {
        RoundedCornerShape(topStart = round, topEnd = if (groupedWithPrev) tight else round, bottomEnd = if (groupedWithNext) tight else round, bottomStart = round)
    } else {
        RoundedCornerShape(topStart = if (groupedWithPrev) tight else round, topEnd = round, bottomEnd = round, bottomStart = if (groupedWithNext) tight else round)
    }
    val reactions = message.reactions.values.distinct()

    // Largeur de la bulle : 296.dp sur téléphone, mais on laisse respirer les grands
    // écrans (tablette, paysage) au lieu de garder une colonne étroite au milieu.
    // LocalConfiguration plutôt que BoxWithConstraints : ici on veut la largeur de l'écran,
    // pas la largeur de la bulle, et surtout ne pas toucher à l'alignement Start/End
    // de la Column parente (une bulle fillMaxWidth() casserait l'alignement à droite).
    val screenWidthDp = LocalConfiguration.current.screenWidthDp.dp
    val bubbleMaxWidth = if (screenWidthDp < 600.dp) 296.dp else (screenWidthDp * 0.72f).coerceIn(296.dp, 720.dp)

    var bounds by remember { mutableStateOf(Rect.Zero) }
    fun openMenu() = onMenu(MessageTarget(message, text, bounds))

    Box {
        Box(
            modifier = Modifier
                .padding(top = if (reactions.isNotEmpty()) 16.dp else 0.dp)
                .widthIn(max = bubbleMaxWidth)
                .clip(shape)
                .background(if (fromUser) palette.base else Ink.AgentBubble)
                .onGloballyPositioned { bounds = it.boundsInRoot() }
                .combinedClickable(
                    onClick = ::openMenu,
                    onLongClick = ::openMenu,
                    onDoubleClick = { onReact("❤️") },
                )
                .padding(horizontal = 14.dp, vertical = 9.dp),
        ) {
            val ink = if (fromUser) palette.onBase else Ink.Primary
            // L'utilisateur tape du texte simple ; l'agent répond en markdown complet.
            if (fromUser) Text(text, style = MaterialTheme.typography.bodyLarge, color = ink)
            else MarkdownText(text, ink = ink, link = palette.deep)
        }
        if (reactions.isNotEmpty()) {
            // Comme dans Dots : la réaction mord sur le coin supérieur, côté opposé à l'alignement.
            ReactionBadge(
                emojis = reactions,
                modifier = Modifier
                    .align(if (fromUser) Alignment.TopStart else Alignment.TopEnd)
                    .offset(x = if (fromUser) (-8).dp else 8.dp),
            )
        }

    }
}

@Composable
private fun ReactionBadge(emojis: List<String>, modifier: Modifier = Modifier) {
    val pop = remember { Animatable(0.4f) }
    LaunchedEffect(emojis) {
        pop.snapTo(0.4f)
        pop.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 420f))
    }
    Row(
        modifier = modifier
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

/** Les trois points qui rebondissent pendant que l'agent écrit ; en salon, sous la mascotte de [speaker] qui parle. */
@Composable
fun TypingBubble(speaker: DotAppearance? = null) {
    Column(Modifier.padding(top = 12.dp)) {
        speaker?.let { SpeakerHeader(it, talking = true) }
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
