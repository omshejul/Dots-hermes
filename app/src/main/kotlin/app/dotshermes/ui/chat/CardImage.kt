package app.dotshermes.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.content.FileProvider
import androidx.core.view.doOnLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.sqrt

// The inline holder is capped, and scrolling happens inside a 100vh sandboxed iframe.
// Enlarge only its WebView while the message is hidden behind the menu. This also
// captures the live page without loading a second copy or running its scripts again.
internal suspend fun WebView.captureCardImage(cssHeight: Int, background: Int): Uri {
    check(isAttachedToWindow && width > 0 && cssHeight in MIN_HTML_HEIGHT until MAX_HTML_HEIGHT)
    val fullHeight = ceil(cssHeight * resources.displayMetrics.density).toInt()
    val original = layoutParams
    val bitmap = try {
        layoutParams = FrameLayout.LayoutParams(width, fullHeight)
        check(withTimeoutOrNull(3_000) { awaitCardLayout(cssHeight) } == true)
        check(isAttachedToWindow && height == fullHeight)
        // Replace the chat bubble's inset so text doesn't touch the exported image edges.
        val inset = ceil(14 * resources.displayMetrics.density).toInt()
        drawCard(width + 2 * inset, height + 2 * inset, background) { canvas ->
            canvas.translate(inset.toFloat(), inset.toFloat())
            draw(canvas)
        }
    } finally {
        if (isAttachedToWindow) layoutParams = original
    }
    return try {
        bitmap.writeCardPng(context)
    } finally {
        bitmap.recycle()
    }
}

private suspend fun WebView.awaitCardLayout(cssHeight: Int) = suspendCancellableCoroutine { ready ->
    doOnLayout {
        if (!ready.isActive || !isAttachedToWindow) return@doOnLayout
        postVisualStateCallback(0, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (!ready.isActive || !isAttachedToWindow) return
                evaluateJavascript(
                    "document.readyState === 'complete' && document.querySelector('iframe').clientHeight >= $cssHeight",
                ) { ready.resume(it == "true") }
            }
        })
    }
}

// Limit the bitmap to 24 MB. Scale the entire card, never crop the bottom.
private fun drawCard(width: Int, height: Int, background: Int, draw: (Canvas) -> Unit): Bitmap {
    val scale = minOf(1.0, 8192.0 / maxOf(width, height), sqrt(6_000_000.0 / width / height))
    val bitmap = Bitmap.createBitmap((width * scale).toInt(), (height * scale).toInt(), Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(background)
    canvas.scale(bitmap.width.toFloat() / width, bitmap.height.toFloat() / height)
    draw(canvas)
    return bitmap
}

internal fun Bitmap.hasContent(): Boolean {
    val first = getPixel(0, 0)
    val row = IntArray(width)
    for (y in height - 1 downTo 0) {
        getPixels(row, 0, width, 0, y, width, 1)
        if (row.any { it != first }) return true
    }
    return false
}

internal suspend fun Bitmap.writeCardPng(context: Context): Uri = withContext(Dispatchers.IO) {
    check(hasContent())
    val dir = File(context.cacheDir, "cards").apply { mkdirs() }
    val file = File(dir, "${UUID.randomUUID()}.png")
    val uri = try {
        file.outputStream().use { check(compress(Bitmap.CompressFormat.PNG, 100, it)) }
        ensureActive()
        FileProvider.getUriForFile(context, "${context.packageName}.files", file, "Menaka.png")
    } catch (e: Exception) {
        file.delete()
        throw e
    }
    // Keep recent copies for readers still opening them. Never prune on failure.
    val cutoff = System.currentTimeMillis() - 86_400_000L
    dir.listFiles().orEmpty().filter { it != file && it.extension == "png" }
        .sortedByDescending { it.lastModified() }.forEachIndexed { i, old ->
            if (i >= 2 || old.lastModified() < cutoff) old.delete()
        }
    uri
}
