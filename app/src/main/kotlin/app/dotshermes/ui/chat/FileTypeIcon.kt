package app.dotshermes.ui.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import app.dotshermes.R

// T3's mobile set covers developer files. Fill in phone attachments and extensionless shares.
internal fun attachmentFormat(name: String, mime: String): String {
    val type = mime.substringBefore(';').trim().lowercase()
    val suffix = name.substringAfterLast('.', "").lowercase()
    return when (suffix) {
        "pdf", "doc", "docx", "odt", "rtf", "ppt", "pptx", "odp", "xls", "xlsx", "ods",
        "apk", "vcf", "ics", "epub", "xml", "java", "log", "markdown", "mdown", "heic", "heif" -> suffix
        "mp3", "flac", "aac", "opus", "wav", "m4a", "ogg", "oga", "amr", "aiff", "wma" -> "audio"
        else -> when {
            type.startsWith("audio/") -> "audio"
            type.startsWith("image/") -> if (type == "image/svg+xml") "svg" else "image"
            type.startsWith("video/") -> "video"
            type == "application/pdf" -> "pdf"
            type == "application/msword" -> "doc"
            type == "application/vnd.ms-powerpoint" -> "ppt"
            type == "application/vnd.ms-excel" -> "xls"
            type == "application/vnd.android.package-archive" -> "apk"
            type == "text/calendar" -> "ics"
            type == "text/vcard" -> "vcf"
            type == "text/html" -> "html"
            type.endsWith("/xml") -> "xml"
            else -> documentName("", type).removePrefix(".").ifEmpty { if (type.startsWith("text/")) "txt" else "" }
        }
    }
}

@Composable
internal fun FileTypeIcon(
    name: String, mime: String = "", modifier: Modifier = Modifier.size(22.dp), description: String? = null,
) {
    val resource = remember(name) { t3FileIcon(name) }
    if (resource != null) {
        Image(painterResource(resource), description, modifier)
        return
    }
    val format = remember(name, mime) { attachmentFormat(name, mime) }
    val (icon, color) = when (format) {
        "pdf" -> Icons.Rounded.PictureAsPdf to Color(0xFFD52C36)
        "doc", "docx", "odt", "rtf" -> Icons.Rounded.Description to Color(0xFF1A85D4)
        "xls", "xlsx", "ods" -> Icons.Rounded.TableChart to Color(0xFF199F43)
        "ppt", "pptx", "odp" -> Icons.Rounded.Slideshow to Color(0xFFD47628)
        "audio" -> Icons.Rounded.MusicNote to Color(0xFFA631BE)
        "epub" -> Icons.Rounded.MenuBook to Color(0xFF1A85D4)
        "apk" -> Icons.Rounded.Android to Color(0xFF199F43)
        "ics" -> Icons.Rounded.CalendarMonth to Color(0xFF1A85D4)
        "vcf" -> Icons.Rounded.Contacts to Color(0xFF17A5AF)
        "java", "xml" -> Icons.Rounded.Code to Color(0xFFD47628)
        else -> {
            val fallback = when (format) {
                "markdown", "mdown", "md" -> R.drawable.pierre_markdown
                "log", "txt" -> R.drawable.pierre_text
                "heic", "heif", "image" -> R.drawable.pierre_image
                "video" -> R.drawable.pierre_video
                else -> t3FileIcon("file.$format") ?: R.drawable.pierre_default
            }
            Image(painterResource(fallback), description, modifier)
            return
        }
    }
    Icon(icon, description, modifier, tint = color)
}

@Composable
internal fun FileFolderIcon(description: String, modifier: Modifier = Modifier.size(24.dp)) {
    Icon(painterResource(R.drawable.ic_pierre_folder), description, modifier, tint = MaterialTheme.colorScheme.secondary)
}
