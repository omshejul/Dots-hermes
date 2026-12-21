package app.dotshermes.ui.chat

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Preview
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
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.theme.Ink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Base64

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
internal fun MessageLinkCards(previews: LinkPreviews?, message: ChatMessage, body: String) {
    if (previews == null || !message.isFinal || !body.contains("https://", true)) return
    val enabled by previews.enabled.collectAsStateWithLifecycle()
    val mine = message.sender == Sender.User
    if (!enabled || (mine && previews.dismissed(message.clientId ?: message.id))) return
    val links = remember(body, mine) {
        // A quoted message is not part of the owner's draft.
        val source = if (mine && body.startsWith("> ")) body.substringAfter("\n\n", body) else body
        previewLinks(source, if (mine) 1 else 3)
    }
    if (links.isEmpty()) return
    val entries by previews.entries.collectAsStateWithLifecycle()
    for (link in links) key(link.url) {
        LinkCard(link, entries[link.lookup], Modifier.padding(top = 7.dp), load = { previews.request(link, retry = true) })
    }
}

private fun decodeThumbnail(data: String): ImageBitmap? = runCatching {
    val bytes = Base64.getDecoder().decode(data.substringAfter(','))
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
    if (info.outMimeType != "image/jpeg" || info.outWidth !in 1..256 || info.outHeight !in 1..256) return null
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
}.getOrNull()

@Composable
private fun LinkCard(
    link: PreviewLink,
    metadata: LinkMetadata?,
    modifier: Modifier,
    dismiss: (() -> Unit)? = null,
    load: (() -> Unit)? = null,
) {
    val uri = LocalUriHandler.current
    val context = LocalContext.current
    val title = metadata?.title.orEmpty().ifBlank { link.label }
    val description = metadata?.description.orEmpty()
    val image = metadata?.image.orEmpty()
    val loading = metadata?.loading == true
    val empty = metadata?.title.isNullOrBlank() && description.isBlank() && image.isEmpty()
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (dismiss == null) Ink.Raised else Ink.Fill)
            .clickable(onClickLabel = stringResource(R.string.link_preview_open, link.domain)) {
                runCatching { uri.openUri(link.url) }.onFailure {
                    Toast.makeText(context, R.string.link_preview_open_failed, Toast.LENGTH_SHORT).show()
                }
            }.padding(start = 10.dp, end = if (dismiss != null || empty) 0.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (image.isNotEmpty()) key(image) {
            val bitmap by produceState<ImageBitmap?>(null) {
                value = withContext(Dispatchers.Default) { decodeThumbnail(image) }
            }
            bitmap?.let {
                Image(it, null, Modifier.padding(end = 9.dp, top = 7.dp, bottom = 7.dp).size(52.dp)
                    .clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
            }
        }
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(link.domain, style = MaterialTheme.typography.labelMedium, color = Ink.Primary.copy(alpha = .76f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (title.isNotBlank() && title != link.domain) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = Ink.Primary,
                    maxLines = if (dismiss == null) 2 else 1, overflow = TextOverflow.Ellipsis)
            }
            if (description.isNotBlank() && description != title) {
                Text(description, style = MaterialTheme.typography.bodySmall, color = Ink.Primary.copy(alpha = .8f),
                    maxLines = if (dismiss == null) 2 else 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (loading) CircularProgressIndicator(Modifier.padding(12.dp).size(16.dp), color = Ink.Primary, strokeWidth = 2.dp)
        if (dismiss != null) {
            IconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, stringResource(R.string.link_preview_remove), tint = Ink.Primary) }
        } else if (empty && !loading && load != null) {
            IconButton(onClick = load) {
                Icon(Icons.Rounded.Preview, stringResource(R.string.link_preview_load, link.domain), tint = Ink.Primary)
            }
        }
    }
}
