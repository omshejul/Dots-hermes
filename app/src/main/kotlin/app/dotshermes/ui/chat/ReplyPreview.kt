package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.ui.theme.readableAccent
import okhttp3.HttpUrl.Companion.toHttpUrl

internal data class ReplyPreview(val title: String, val body: String?, val reference: String? = null)

private val spaces = Regex("""\s+""")

// Parse before shortening so even a destination longer than the wire quote keeps its label.
// Only the excerpt is interactive. A URL inside it must never open instead of jumping.
internal fun ChatMessage.replyPreview(agent: String): ReplyPreview {
    val who = if (sender == Sender.User) "You" else speakerName?.takeIf { it.isNotBlank() } ?: agent
    val raw = summary().orEmpty()
    val plain = notificationCardText(raw)?.caption ?: parseMarkdown(raw).preview().text
    val text = linkedText(plain, Color.Transparent)
    val body = StringBuilder(plain)
    for (link in text.getLinkAnnotations(0, text.length).asReversed()) {
        val url = (link.item as LinkAnnotation.Url).url.toHttpUrl()
        body.replace(link.start, link.end, url.host.removePrefix("www."))
    }
    return ReplyPreview(who, spaces.replace(body, " ").trim().ifBlank { "Message" }, reference)
}

@Composable
internal fun ReplyBar(preview: ReplyPreview, onJump: (String) -> Unit, onCancel: () -> Unit) {
    val accent = LocalDotPalette.current.deep.readableAccent(Ink.dark, Ink.AgentBubble.toArgb())
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp).clip(RoundedCornerShape(16.dp))
        .background(Ink.AgentBubble), verticalAlignment = Alignment.CenterVertically) {
        ReplyText(preview, Ink.Primary, accent, Modifier.weight(1f).then(preview.reference?.let { id ->
            Modifier.clickable(onClickLabel = "Jump to original", role = Role.Button) { onJump(id) }
        } ?: Modifier).padding(start = 12.dp, top = 7.dp, bottom = 7.dp))
        IconButton(onClick = onCancel, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Rounded.Close, "Cancel reply", Modifier.size(18.dp), tint = Ink.Primary.copy(alpha = .74f))
        }
    }
}

@Composable
internal fun ReplyExcerpt(source: ChatMessage?, agent: String, ink: Color, onJump: () -> Unit) {
    val preview = remember(source, agent) { source?.replyPreview(agent) ?: ReplyPreview("View original", null) }
    ReplyText(preview, ink, ink, Modifier.padding(bottom = 6.dp).clip(RoundedCornerShape(10.dp))
        .background(ink.copy(alpha = .09f))
        .clickable(onClickLabel = "Jump to original", role = Role.Button, onClick = onJump)
        .padding(horizontal = 9.dp, vertical = 7.dp))
}

@Composable
private fun ReplyText(preview: ReplyPreview, ink: Color, accent: Color, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        Spacer(Modifier.matchParentSize().wrapContentWidth(Alignment.Start).width(3.dp).background(accent, CircleShape))
        Column(Modifier.padding(start = 11.dp)) {
            Text(preview.title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (preview.body != null) Text(preview.body, style = MaterialTheme.typography.bodySmall, color = ink,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
