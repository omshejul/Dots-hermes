package app.dotshermes.ui.chat

import android.widget.Toast
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Refresh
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.R
import app.dotshermes.data.gateway.LinkMetadata
import app.dotshermes.data.gateway.LinkPreviews
import app.dotshermes.data.gateway.PreviewLink
import app.dotshermes.data.gateway.previewLinks
import app.dotshermes.data.gateway.isMapsLink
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
    messageId: String,
    links: List<PreviewLink>,
    above: Boolean = true,
    onHold: (String) -> Unit,
) {
    if (previews == null || links.isEmpty()) return
    val entries by previews.entries.collectAsStateWithLifecycle()
    val active by previews.activeIds.collectAsStateWithLifecycle()
    for ((index, link) in links.withIndex()) key(link.url) {
        var visible by remember { mutableStateOf(false) }
        if (visible && messageId in active && !link.isThreadLink) {
            LaunchedEffect(previews, messageId, link.lookup) { previews.requestVisible(messageId, link) }
        }
        LinkCard(link, entries[link.lookup], Modifier
            .padding(top = if (above || index > 0) 7.dp else 0.dp, bottom = 3.dp)
            .onGloballyPositioned { visible = !it.boundsInRoot().isEmpty },
            load = { previews.request(link, retry = true) }, onHold = { onHold(link.url) })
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
    val compact = dismiss != null
    val hold = onHold ?: rememberCopyLinkMenu(link.url)
    val surface = modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .background(if (compact) Ink.Fill else Ink.Raised)
        .combinedClickable(onClickLabel = stringResource(R.string.link_preview_open, link.domain),
            onLongClickLabel = stringResource(R.string.copy_link), onLongClick = hold, onClick = {
                runCatching { uri.openUri(link.url) }.onFailure {
                    Toast.makeText(context, R.string.link_preview_open_failed, Toast.LENGTH_SHORT).show()
                }
            })
    val maps = remember(link) { isMapsLink(link) }
    if (maps && !compact) {
        PlaceLinkCard(link, metadata, modifier = surface)
        return
    }
    val title = remember(metadata, link) {
        when {
            maps -> placeText(link, metadata).title
            else -> link.cardTitle(metadata)
        }
    }
    val image = metadata?.image.orEmpty()
    val muted = Ink.Primary.copy(alpha = .72f)
    val description = metadata?.description.orEmpty().takeUnless {
        it.equals(title, true) || (title.isNotBlank() && (link.instagram || image.isNotEmpty() || compact))
    }.orEmpty()
    val retry = !compact && !link.isThreadLink && metadata?.empty == true && !metadata.loading && load != null
    val picture = thumbnail(image)
    val inset = picture != null && (compact || maxOf(picture.width, picture.height) < 220 ||
        picture.width.toFloat() / picture.height < .8f)
    Column(surface) {
        if (picture != null && !inset) Cover(picture)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 11.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (link.isThreadLink) {
                Image(painterResource(R.drawable.t3_mark), null,
                    Modifier.padding(end = 10.dp).size(38.dp).clip(RoundedCornerShape(8.dp)))
            } else if (picture != null && inset) {
                Image(picture, null, Modifier.padding(end = 10.dp, top = 7.dp, bottom = 7.dp)
                    .size(if (compact) 42.dp else 59.dp).clip(RoundedCornerShape(7.dp)), contentScale = ContentScale.Crop)
            }
            Column(Modifier.weight(1f).padding(vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!link.isThreadLink) Icon(when {
                        link.instagram -> Icons.Rounded.PhotoCamera
                        maps -> Icons.Rounded.LocationOn
                        else -> Icons.Rounded.Link
                    }, null, Modifier.size(15.dp), tint = muted)
                    val host = if (link.isThreadLink) "T3 Code" else link.hostLabel
                    Text(if (host.length > 32) "…" + host.takeLast(31) else host,
                        style = if (title.isBlank()) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                        color = if (title.isBlank()) Ink.Primary else muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (title.isNotBlank()) Text(title, style = MaterialTheme.typography.titleSmall, color = Ink.Primary,
                    maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
                if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodySmall,
                    color = muted, maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
            }
            when {
                dismiss != null -> IconButton(onClick = dismiss) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.link_preview_remove), tint = Ink.Primary)
                }
                retry -> IconButton(onClick = checkNotNull(load)) {
                    Icon(Icons.Rounded.Refresh, stringResource(R.string.link_preview_retry, link.hostLabel), tint = muted)
                }
                else -> Icon(Icons.Rounded.NorthEast, null, Modifier.padding(horizontal = 10.dp).size(16.dp), tint = muted)
            }
        }
    }
}

@Composable
private fun thumbnail(image: String): ImageBitmap? {
    if (image.isEmpty()) return null
    return key(image) {
        produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.Default) { decodeThumbnail(image)?.asImageBitmap() }
        }.value
    }
}

@Composable
internal fun LinkImage(image: String) {
    thumbnail(image)?.let { Cover(it) }
}

@Composable
private fun Cover(cover: ImageBitmap) {
    val ratio = cover.width.toFloat() / cover.height
    Image(cover, null, Modifier.fillMaxWidth().aspectRatio(ratio.coerceIn(1.2f, 2.15f)),
        contentScale = if (ratio < .95f || ratio > 2.6f) ContentScale.Fit else ContentScale.Crop)
}

// Use the same public streets in both themes. The marker tip is the center of the verified tile crop.
@Composable
internal fun LinkMap(metadata: LinkMetadata) {
    val tile = thumbnail(metadata.mapImage)
    if (tile == null) {
        LinkImage(metadata.image)
        return
    }
    val night = remember {
        ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
            -.50f,-.36f,-.12f,0f,255f, -.24f,-.56f,-.15f,0f,255f, -.19f,-.36f,-.33f,0f,255f, 0f,0f,0f,1f,0f
        )))
    }
    BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(2f)) {
        Image(tile, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop,
            colorFilter = if (Ink.dark) night else null)
        Box(Modifier.align(Alignment.Center).offset(y = (-16).dp), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.LocationOn, null, Modifier.size(44.dp), tint = Color.White)
            Icon(Icons.Rounded.LocationOn, null, Modifier.size(38.dp), tint = Color(0xffeb4655))
        }
        val room = maxWidth.value > 76f + 146f * LocalDensity.current.fontScale
        if (room) thumbnail(metadata.image)?.let {
            val shape = RoundedCornerShape(9.dp)
            Image(it, null, Modifier.align(Alignment.BottomStart).padding(9.dp).size(50.dp)
                .clip(shape).border(2.dp, Color.White, shape), contentScale = ContentScale.Crop)
        }
        Text("© OpenStreetMap contributors", color = Color.White, fontSize = 10.sp, lineHeight = 12.sp,
            modifier = Modifier.align(Alignment.BottomEnd).background(Color.Black.copy(alpha = .78f)).padding(3.dp))
    }
}
