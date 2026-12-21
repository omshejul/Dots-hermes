package app.dotshermes.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.dotshermes.data.gateway.LinkMetadata
import app.dotshermes.data.gateway.PreviewLink
import java.util.Base64

// Only replace a bare URL on its own line when its card is actually present.
// The underlying message still supplies copy, search, quotes and replies.
internal fun String.previewCaption(links: List<PreviewLink>): String {
    val url = links.singleOrNull()?.url ?: return this
    val trimmed = trim()
    return when {
        trimmed == url -> ""
        trimmed.substringBefore('\n').trimEnd() == url -> trimmed.substringAfter('\n').trimStart()
        trimmed.substringAfterLast('\n').trimStart() == url -> trimmed.substringBeforeLast('\n').trimEnd()
        else -> this
    }
}

internal val PreviewLink.hostLabel get() = domain.removePrefix("www.").takeIf { it.contains('.') } ?: domain
internal val PreviewLink.instagram get() = domain == "www.instagram.com" || domain == "instagram.com"

private val trailingTags = Regex("""(?:\s+#[^\s#]+)+$""")

internal fun PreviewLink.cardTitle(metadata: LinkMetadata?): String {
    val raw = metadata?.title.orEmpty().trim()
    val title = if (instagram) {
        val caption = raw.substringAfter(" on Instagram: ").trim().removeSurrounding("\"")
        caption.replace(trailingTags, "").ifBlank { caption }.takeUnless { it.equals("Instagram", true) }.orEmpty()
    } else raw
    return title.ifBlank { label }
        .takeUnless { it.equals(domain, true) || it.equals(hostLabel, true) || it == url }.orEmpty()
}

internal fun decodeThumbnail(data: String): Bitmap? = runCatching {
    val bytes = Base64.getDecoder().decode(data.substringAfter(','))
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
    if (info.outMimeType != "image/jpeg" || info.outWidth !in 1..560 || info.outHeight !in 1..560) return null
    val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    image.withoutLetterbox()
}.getOrNull()

// Some portrait video covers contain a landscape still between two baked-in black bars.
internal fun Bitmap.withoutLetterbox(): Bitmap {
    if (height <= width || width < 24) return this
    fun blackRow(y: Int) = (0 until width step 3).all { x -> (getPixel(x, y) and 0x00f0f0f0) == 0 }
    val top = (0 until height / 2).firstOrNull { !blackRow(it) } ?: return this
    if (top < height / 8) return this
    val bottom = (0 until height / 2).firstOrNull { !blackRow(height - 1 - it) } ?: return this
    val visible = height - top - bottom
    if (kotlin.math.abs(top - bottom) > height / 20 || visible < width / 3) return this
    return Bitmap.createBitmap(this, 0, top, width, visible)
}
