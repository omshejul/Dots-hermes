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
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Même limite que le plugin : au-delà, la trame WebSocket serait refusée. */
const val MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024

class ImportedFile(val file: File, val name: String, val mime: String)

/**
 * Pièces jointes côté appareil : copie des fichiers choisis dans le stockage privé (le contenu
 * d'un `content://` peut disparaître), aperçus d'images et ouverture dans l'app adaptée.
 */
class Attachments(private val context: Context) {

    /** null si illisible ou trop lourd ; [onTooBig] prévient l'utilisateur. */
    suspend fun import(uri: Uri, onTooBig: () -> Unit): ImportedFile? = import(uri, {}, onTooBig)

    suspend fun import(uri: Uri, onName: (String) -> Unit, onTooBig: () -> Unit): ImportedFile? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var name = context.getString(R.string.file_default_name)
        var size = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0)?.takeIf { it.isNotBlank() } ?: name
                size = if (c.isNull(1)) -1 else c.getLong(1)
            }
        }
        onName(name)
        if (size > MAX_ATTACHMENT_BYTES) {
            withContext(Dispatchers.Main) { onTooBig() }
            return@withContext null
        }
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val dir = File(context.filesDir, "attachments/${UUID.randomUUID()}").apply { mkdirs() }
        val target = File(dir, name.replace('/', '_'))
        val copied = runCatching {
            resolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var written = 0L
                    while (written <= MAX_ATTACHMENT_BYTES) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        written += count
                    }
                }
            }
        }.isSuccess && target.length() > 0L
        when {
            !copied -> {
                dir.deleteRecursively()
                null
            }
            target.length() > MAX_ATTACHMENT_BYTES -> {
                dir.deleteRecursively()
                withContext(Dispatchers.Main) { onTooBig() }
                null
            }
            else -> {
                // Delete only our own temporary camera output, after the private copy succeeds.
                if (uri.authority == "${context.packageName}.files" && uri.pathSegments.firstOrNull() == "camera") {
                    runCatching { resolver.delete(uri, null, null) }
                }
                ImportedFile(target, name, mime)
            }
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
