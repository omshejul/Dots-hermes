package app.dotshermes.attach

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import app.dotshermes.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Même limite que le plugin : au-delà, la trame WebSocket serait refusée. */
const val MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024

class ImportedFile(val file: File, val name: String, val mime: String)

internal class AttachmentTooLarge : java.io.IOException()
private val unsafeName = Regex("""[/\\\p{Cc}\p{Cf}]""")
private val contentType = Regex("""[a-z0-9.+_-]+/[a-z0-9.+_-]+""")

internal fun safeAttachmentName(value: String, fallback: String): String =
    value.substringAfterLast('/').substringAfterLast('\\').replace(unsafeName, "_").trim(' ', '.')
        .takeIf { it.isNotBlank() && it.toByteArray().size <= 240 } ?: fallback

internal fun attachmentMime(value: String?): String =
    value?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.length <= 127 && contentType.matches(it) }
        ?: "application/octet-stream"

/**
 * Pièces jointes côté appareil : copie des fichiers choisis dans le stockage privé (le contenu
 * d'un `content://` peut disparaître), aperçus d'images et ouverture dans l'app adaptée.
 */
class Attachments(private val context: Context) {

    /** null si illisible ou trop lourd ; [onTooBig] prévient l'utilisateur. */
    suspend fun import(uri: Uri, onTooBig: () -> Unit): ImportedFile? = import(uri, {}, onTooBig)

    suspend fun import(uri: Uri, onName: (String) -> Unit, onTooBig: () -> Unit): ImportedFile? = withContext(Dispatchers.IO) {
        val imported = try {
            copyInto(uri, File(context.filesDir, "attachments"), onName)
        } catch (_: AttachmentTooLarge) {
            withContext(Dispatchers.Main) { onTooBig() }
            return@withContext null
        } catch (_: java.io.IOException) {
            return@withContext null
        }
        // Only the in-app camera path may remove a provider's original.
        if (uri.authority == "${context.packageName}.files" && uri.pathSegments.firstOrNull() == "camera") {
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
        imported
    }

    /** Call on IO. The provider can omit SIZE or lie about it. Stop at the limit even for pipes. */
    internal suspend fun copyInto(uri: Uri, root: File, onName: (String) -> Unit = {}): ImportedFile {
        val resolver = context.contentResolver
        val fallback = context.getString(R.string.file_default_name)
        var name = fallback
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val size = c.getColumnIndex(OpenableColumns.SIZE)
                val index = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) name = safeAttachmentName(c.getString(index).orEmpty().take(120), fallback)
                onName(name)
                if (size >= 0 && !c.isNull(size) && c.getLong(size) > MAX_ATTACHMENT_BYTES) throw AttachmentTooLarge()
            }
        }
        val mime = attachmentMime(resolver.getType(uri))
        val dir = File(root, UUID.randomUUID().toString())
        if (!dir.mkdirs()) throw java.io.IOException()
        val target = File(dir, name)
        var copied = false
        try {
            val stream = resolver.openInputStream(uri) ?: throw java.io.IOException()
            stream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) throw java.io.IOException()
                        total += count
                        if (total > MAX_ATTACHMENT_BYTES) throw AttachmentTooLarge()
                        output.write(buffer, 0, count)
                    }
                    if (total == 0L) throw java.io.IOException()
                }
            }
            copied = true
            return ImportedFile(target, name, mime)
        } finally {
            if (!copied) dir.deleteRecursively()
        }
    }

    /** Ouvre le fichier dans l'app qui sait le lire (galerie, lecteur PDF…). */
    fun open(file: File, mime: String) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(Intent.createChooser(intent, file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, R.string.file_no_app, Toast.LENGTH_SHORT).show()
        }
    }
}

/** Aperçu réduit (jamais l'image pleine résolution en mémoire pour une bulle). */
fun decodePreview(file: File, maxSide: Int = 720): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
    val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    if (bounds.outMimeType != "image/jpeg") return bitmap
    // Camera JPEGs commonly carry orientation in metadata instead of rotating pixels.
    val exif = runCatching { ExifInterface(file) }.getOrNull() ?: return bitmap
    if (!exif.isFlipped && exif.rotationDegrees == 0) return bitmap
    val matrix = Matrix().apply {
        if (exif.isFlipped) postScale(-1f, 1f)
        postRotate(exif.rotationDegrees.toFloat())
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also {
        if (it !== bitmap) bitmap.recycle()
    }
}

/** « 12 kB », « 1.4 MB » / « 12 ko », « 1,4 Mo » : unités et séparateur décimal de la langue du téléphone. */
fun formatSize(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

/** Bound decoded dimensions and total frame size for OkHttp's outgoing queue. */
internal suspend fun importAlbum(context: Context, photos: List<Uri>): List<File>? = withContext(Dispatchers.IO) {
    val dir = File(context.filesDir, "attachments/${UUID.randomUUID()}")
    val files = mutableListOf<File>()
    try {
        require(photos.size in 2..10)
        check(dir.mkdirs())
        for (uri in photos) {
            val file = File.createTempFile("photo-", ".tmp", context.cacheDir)
            try {
                context.contentResolver.openInputStream(uri)!!.use { src -> file.outputStream().use { src.copyTo(it) } }
                val bitmap = requireNotNull(decodePreview(file, 1152))
                val bytes = java.io.ByteArrayOutputStream()
                try {
                    for (quality in listOf(90, 76, 60, 42)) {
                        bytes.reset()
                        check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bytes))
                        if (bytes.size() <= 1000000) break
                    }
                    require(bytes.size() <= 1000000)
                    val photo = File(dir, "Photo-${files.size + 1}.jpg")
                    photo.outputStream().use { bytes.writeTo(it) }
                    files.add(photo)
                } finally { bitmap.recycle() }
            } finally { file.delete() }
        }
    } catch (_: Exception) {
        dir.deleteRecursively()
        return@withContext null
    }
    files
}

suspend fun sendAlbum(context: Context, agent: String, photos: List<Uri>, caption: String, replyTo: String? = null, dismissPreview: Boolean = false) = withContext(Dispatchers.IO) {
    val repo = app.dotshermes.AppContainer.agents.repo(agent)
    val files = importAlbum(context, photos)
    val committed = kotlinx.coroutines.CompletableDeferred<Boolean>()
    if (files == null) {
        repo.failedImport(app.dotshermes.data.model.MAIN_CHAT, context.getString(R.string.delivery_album),
            caption, tooLarge = false, album = true, replyTo = replyTo, dismissPreview = dismissPreview) { committed.complete(it) }
    } else repo.sendAlbum(files, caption, replyTo, dismissPreview) { committed.complete(it) }
    committed.await().also { if (!it) files?.firstOrNull()?.parentFile?.deleteRecursively() }
}
