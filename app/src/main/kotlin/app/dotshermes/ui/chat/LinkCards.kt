package app.dotshermes.ui.chat

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.R
import app.dotshermes.data.gateway.LinkMetadata
import app.dotshermes.data.gateway.LinkPreviews
import app.dotshermes.data.gateway.PreviewLink
import app.dotshermes.data.gateway.previewLinks
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.theme.Ink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun LinkPreviewSetting(previews: LinkPreviews) {
    val enabled by previews.enabled.collectAsStateWithLifecycle()
    val label = stringResource(R.string.link_previews)
    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, color = Ink.Primary)
            Text(stringResource(R.string.link_previews_privacy),
                style = MaterialTheme.typography.bodySmall, color = Ink.Primary.copy(alpha = .72f))
        }
        Switch(checked = enabled, onCheckedChange = previews::enable, modifier = Modifier.semantics { contentDescription = label })
    }
}

@Composable
internal fun DraftLinkCard(previews: LinkPreviews, link: PreviewLink, auto: Boolean, dismiss: () -> Unit) {
    val enabled by previews.enabled.collectAsStateWithLifecycle()
    if (!enabled) return
    LaunchedEffect(previews, link.lookup, auto) {
        if (auto) {
            delay(550)
            previews.request(link)
        }
    }
    val entries by previews.entries.collectAsStateWithLifecycle()
    key(link.url) {
        LinkCard(link, entries[link.lookup], Modifier.padding(horizontal = 14.dp, vertical = 3.dp), dismiss)
    }
}

@Composable
internal fun messagePreviewLinks(previews: LinkPreviews?, message: ChatMessage, body: String): List<PreviewLink> {
    if (previews == null || !message.isFinal || !body.contains("https://", true)) return emptyList()
    val enabled by previews.enabled.collectAsStateWithLifecycle()
    val mine = message.sender == Sender.User
    if (!enabled || (mine && previews.dismissed(message.clientId ?: message.id))) return emptyList()
    return remember(body, mine) {
        val source = if (mine && body.startsWith("> ")) body.substringAfter("\n\n", body) else body
        previewLinks(source, if (mine) 1 else 3)
    }
}

@Composable
internal fun MessageLinkCards(
    previews: LinkPreviews?,
    links: List<PreviewLink>,
    above: Boolean = true,
    labelInBody: Boolean = false,
    onHold: () -> Unit,
) {
    if (previews == null || links.isEmpty()) return
    val entries by previews.entries.collectAsStateWithLifecycle()
    for ((index, link) in links.withIndex()) key(link.url) {
        val source = if (labelInBody && link.label.isNotEmpty()) link.copy(label = "") else link
        LinkCard(source, entries[link.lookup], Modifier.padding(top = if (above || index > 0) 7.dp else 0.dp, bottom = 3.dp),
            load = { previews.request(link, retry = true) }, onHold = onHold)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun LinkCard(
    link: PreviewLink,
    metadata: LinkMetadata?,
    modifier: Modifier,
    dismiss: (() -> Unit)? = null,
    load: (() -> Unit)? = null,
    onHold: (() -> Unit)? = null,
) {
    val uri = LocalUriHandler.current
    val context = LocalContext.current
    val title = remember(metadata, link) { link.cardTitle(metadata) }
    val description = metadata?.description.orEmpty().takeUnless {
        it.equals(title, true) || (link.instagram && title.isNotBlank())
    }.orEmpty()
    val image = metadata?.image.orEmpty()
    val thumbnail = if (image.isEmpty()) null else key(image) {
        produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.Default) { decodeThumbnail(image)?.asImageBitmap() }
        }.value
    }
    val loading = metadata?.loading == true
    val empty = metadata == null || metadata.empty
    val compact = dismiss != null
    val muted = Ink.Primary.copy(alpha = .74f)
    val icon = when {
        link.instagram -> Icons.Rounded.PhotoCamera
        link.domain == "maps.google.com" || link.domain == "maps.app.goo.gl" -> Icons.Rounded.LocationOn
        else -> Icons.Rounded.Link
    }
    BoxWithConstraints(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .background(if (compact) Ink.Fill else Ink.Raised)) {
        val small = maxWidth < 246.dp || LocalDensity.current.fontScale > 1.2f
        val thumbWidth = when {
            compact -> 52.dp
            small -> 60.dp
            else -> 86.dp
        }
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min)
                .combinedClickable(onClickLabel = stringResource(R.string.link_preview_open, link.domain),
                    onLongClick = onHold, onClick = {
                        runCatching { uri.openUri(link.url) }.onFailure {
                            Toast.makeText(context, R.string.link_preview_open_failed, Toast.LENGTH_SHORT).show()
                        }
                    }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (thumbnail != null) Image(thumbnail, null, Modifier.width(thumbWidth).fillMaxHeight(),
                contentScale = ContentScale.Crop)
            Column(Modifier.weight(1f).heightIn(min = if (thumbnail != null && !compact) 80.dp else 48.dp)
                .padding(start = 10.dp, end = if (empty || compact) 0.dp else 10.dp, top = 8.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (!small || !empty) Icon(icon, null, Modifier.size(15.dp), tint = muted)
                    val host = link.hostLabel
                    Text(if (host.length > 32) "…" + host.takeLast(31) else host, Modifier.weight(1f),
                        style = if (!small && title.isBlank() && description.isBlank()) MaterialTheme.typography.bodyMedium
                            else MaterialTheme.typography.labelMedium,
                        color = if (title.isBlank()) Ink.Primary else muted)
                    if (!compact && !empty) Icon(Icons.Rounded.NorthEast, null, Modifier.size(14.dp), tint = muted)
                }
                if (title.isNotBlank()) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                        color = Ink.Primary, maxLines = if (compact) 1 else if (small) 3 else 2, overflow = TextOverflow.Ellipsis)
                }
                if (description.isNotBlank() && (title.isBlank() || (!compact && image.isEmpty()))) {
                    Text(description, style = MaterialTheme.typography.bodySmall, color = muted,
                        maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (loading) CircularProgressIndicator(Modifier.padding(14.dp).size(18.dp), color = Ink.Primary, strokeWidth = 2.dp)
            if (dismiss != null) {
                IconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, stringResource(R.string.link_preview_remove), tint = Ink.Primary) }
            } else if (empty && !loading && load != null) {
                if (metadata != null) {
                    IconButton(onClick = load) {
                        Icon(Icons.Rounded.Refresh, stringResource(R.string.link_preview_retry, link.hostLabel), tint = Ink.Primary)
                    }
                } else {
                    val label = stringResource(R.string.link_preview_load, link.domain)
                    Text(stringResource(R.string.link_preview_show),
                        Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = load)
                            .semantics { contentDescription = label }.padding(horizontal = 10.dp, vertical = 14.dp),
                        style = MaterialTheme.typography.labelMedium, color = Ink.Primary)
                }
            }
        }
    }
}
