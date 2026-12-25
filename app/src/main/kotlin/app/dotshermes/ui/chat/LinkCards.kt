package app.dotshermes.ui.chat

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.R
import app.dotshermes.data.gateway.LinkMetadata
import app.dotshermes.data.gateway.LinkPreviews
import app.dotshermes.data.gateway.PreviewLink
import app.dotshermes.data.gateway.isMapsLink
import app.dotshermes.data.gateway.previewLinks
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.ui.theme.onAccent
import kotlinx.coroutines.delay

@Composable
internal fun DraftLinkCard(previews: LinkPreviews, link: PreviewLink, auto: Boolean, dismiss: () -> Unit) {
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
    if (previews == null || message.workResult || !message.isFinal) return emptyList()
    val mine = message.sender == Sender.User
    if (mine && previews.dismissed(message.clientId ?: message.id)) return emptyList()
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
    fromUser: Boolean = false,
    firstShape: Shape? = null,
    onHold: (String) -> Unit,
) {
    if (previews == null || links.isEmpty()) return
    val entries by previews.entries.collectAsStateWithLifecycle()
    for ((index, link) in links.withIndex()) key(link.url) {
        var visible by remember { mutableStateOf(false) }
        if (visible) LaunchedEffect(previews, link.lookup) {
            delay(250)
            previews.request(link)
        }
        LinkCard(link, entries[link.lookup], Modifier
            .padding(top = if (above || index > 0) 7.dp else 0.dp, bottom = 3.dp)
            .onGloballyPositioned { visible = !it.boundsInRoot().isEmpty },
            fromUser = fromUser, shape = if (index == 0) firstShape else null, onHold = { onHold(link.url) })
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun LinkCard(
    link: PreviewLink,
    metadata: LinkMetadata?,
    modifier: Modifier,
    dismiss: (() -> Unit)? = null,
    fromUser: Boolean = false,
    shape: Shape? = null,
    onHold: (() -> Unit)? = null,
) {
    val uri = LocalUriHandler.current
    val context = LocalContext.current
    val compact = dismiss != null
    val hold = onHold ?: rememberCopyLinkMenu(link.url)
    val background = when {
        compact -> Ink.Fill
        fromUser -> Color.Black.copy(alpha = .16f).compositeOver(LocalDotPalette.current.base)
        else -> Ink.Raised
    }
    val ink = if (fromUser) background.onAccent() else Ink.Primary
    val muted = if (fromUser) ink else ink.copy(alpha = .78f)
    val surface = modifier.fillMaxWidth().clip(shape ?: RoundedCornerShape(12.dp))
        .background(background)
        .combinedClickable(onClickLabel = stringResource(R.string.link_preview_open, link.domain),
            onLongClickLabel = stringResource(R.string.copy_link), onLongClick = hold, onClick = {
                runCatching { uri.openUri(link.url) }.onFailure {
                    Toast.makeText(context, R.string.link_preview_open_failed, Toast.LENGTH_SHORT).show()
                }
            })
    val maps = remember(link) { isMapsLink(link) }
    val place = if (maps) remember(link, metadata) { placeText(link, metadata) } else null
    val title = place?.title ?: remember(link, metadata) { link.cardTitle(metadata) }
    val description = place?.description ?: metadata?.description.orEmpty().takeUnless {
        it.equals(title, true) || it.equals(link.hostLabel, true) || (link.instagram && metadata?.title?.contains(" on Instagram: ") == true)
    }.orEmpty()
    val picture = thumbnail(metadata?.image)
    val inset = picture != null && (compact || (!maps && (maxOf(picture.width, picture.height) < 220 ||
        picture.width.toFloat() / picture.height < .8f)))
    val host = if (link.isThreadLink) "T3 Code" else link.hostLabel
    Column(surface) {
        if (picture != null && !inset) {
            Image(picture, null, Modifier.fillMaxWidth().aspectRatio(
                (picture.width.toFloat() / picture.height).coerceAtLeast(1f)), contentScale = ContentScale.Crop)
        } else if (maps && !compact && picture == null && metadata?.mapImage != null) {
            LinkMap(metadata)
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 10.dp, end = if (compact) 0.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (link.isThreadLink) {
                Image(painterResource(R.drawable.t3_mark), null,
                    Modifier.padding(end = 10.dp).size(38.dp).clip(RoundedCornerShape(8.dp)))
            } else if (picture != null && inset) {
                Image(picture, null, Modifier.padding(end = 10.dp, top = 7.dp, bottom = 7.dp)
                    .size(60.dp).clip(RoundedCornerShape(7.dp)), contentScale = ContentScale.Crop)
            }
            Column(Modifier.weight(1f).padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (title.isNotBlank()) Text(title, style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold, color = ink, maxLines = if (compact) 1 else 3, overflow = TextOverflow.Ellipsis)
                if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodySmall,
                    color = muted, maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
                val gap = if (!compact && !link.isThreadLink && (title.isNotBlank() || description.isNotBlank())) 10.dp else 0.dp
                Row(Modifier.padding(top = gap), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!link.isThreadLink) Icon(if (link.instagram) Icons.Rounded.PhotoCamera else Icons.Rounded.Link,
                        null, Modifier.size(16.dp), tint = muted)
                    Text(if (host.length > 32) "…" + host.takeLast(31) else host, Modifier.weight(1f),
                        style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.titleSmall,
                        color = if (compact) muted else ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (maps) Icon(Icons.Rounded.LocationOn, null, Modifier.size(18.dp),
                        tint = if (fromUser) ink else Color(0xffef525a))
                }
            }
            if (dismiss != null) IconButton(onClick = dismiss) {
                Icon(Icons.Rounded.Close, stringResource(R.string.link_preview_remove), tint = Ink.Primary)
            }
        }
    }
}

@Composable
private fun thumbnail(image: Bitmap?) = remember(image) { image?.withoutLetterbox()?.asImageBitmap() }

// Use the same public streets in both themes. The marker tip is the center of the verified tile crop.
@Composable
private fun LinkMap(metadata: LinkMetadata) {
    val tile = metadata.mapImage?.asImageBitmap() ?: return
    val night = remember {
        ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
            -.50f,-.36f,-.12f,0f,255f, -.24f,-.56f,-.15f,0f,255f, -.19f,-.36f,-.33f,0f,255f, 0f,0f,0f,1f,0f
        )))
    }
    Box(Modifier.fillMaxWidth().aspectRatio(2f)) {
        Image(tile, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop,
            colorFilter = if (Ink.dark) night else null)
        Box(Modifier.align(Alignment.Center).offset(y = (-16).dp), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.LocationOn, null, Modifier.size(44.dp), tint = Color.White)
            Icon(Icons.Rounded.LocationOn, null, Modifier.size(38.dp), tint = Color(0xffeb4655))
        }
        Text("© OpenStreetMap contributors", color = Color.White, fontSize = 10.sp, lineHeight = 12.sp,
            modifier = Modifier.align(Alignment.BottomEnd).background(Color.Black.copy(alpha = .78f)).padding(3.dp))
    }
}
