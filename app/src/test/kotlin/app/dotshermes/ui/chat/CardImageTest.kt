package app.dotshermes.ui.chat

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebView
import android.widget.FrameLayout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CardImageTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)

    @Test fun fullCardSurvivesTheViewportAndSharesAsOneReadablePng() {
        // Robolectric has no Chromium. Stand in for its layout callbacks and paint
        // distinct marks at both ends of a card much taller than the chat viewport.
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val holder = FrameLayout(activity)
        val view = object : WebView(activity) {
            override fun setLayoutParams(params: ViewGroup.LayoutParams) {
                super.setLayoutParams(params)
                // The WebView shadow stubs setFrame and doesn't request layout.
                right = params.width
                bottom = params.height
                layout(0, 0, right, bottom)
            }
            override fun postVisualStateCallback(requestId: Long, callback: VisualStateCallback) {
                callback.onComplete(requestId)
            }
            override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
                resultCallback?.onReceiveValue("true")
            }
            override fun draw(canvas: Canvas) {
                val paint = Paint()
                paint.color = Color.BLUE
                canvas.drawRect(0f, 0f, 120f, 40f, paint)
                paint.color = Color.RED
                canvas.drawRect(0f, 11960f, 120f, 12000f, paint)
            }
        }
        activity.setContentView(holder)
        holder.addView(view, FrameLayout.LayoutParams(320, 400))
        view.layout(0, 0, 320, 400)
        assertEquals(400, view.height)
        val dir = File(app.cacheDir, "cards").apply { mkdirs() }
        val other = File(app.cacheDir, "other.png").apply { writeText("other") }
        val stale = File(dir, "stale.png").apply { writeText("old"); setLastModified(1_000) }
        repeat(4) { File(dir, "$it.png").writeText("recent") }
        clipboard.setPrimaryClip(ClipData.newPlainText("last", "previous"))
        val uri = runBlocking { view.captureCardImage(12_000, Color.WHITE) }
        assertTrue(other.exists())
        assertFalse(stale.exists())
        assertEquals(3, dir.listFiles()!!.size)
        assertEquals(400, view.height)
        assertEquals("previous", clipboard.primaryClip!!.getItemAt(0).text)
        val chooser = shareFileIntent(uri, "image/png", "Menaka.png")
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/png", send.type)
        assertEquals(uri, send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertFalse(send.hasExtra(Intent.EXTRA_TEXT))
        assertEquals(uri, send.clipData!!.getItemAt(0).uri)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        assertEquals("content", uri.scheme)
        assertEquals("${app.packageName}.files", uri.authority)
        assertEquals("cards", uri.pathSegments.first())
        assertEquals("image/png", app.contentResolver.getType(uri))
        val bitmap = app.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it)!! }
        assertTrue(bitmap.height in 401..8192 && bitmap.width * bitmap.height <= 6_000_000)
        assertEquals(Color.WHITE, bitmap.getPixel(5, 5))
        assertEquals(Color.BLUE, bitmap.getPixel(16, 16))
        assertEquals(Color.RED, bitmap.getPixel(16, bitmap.height - 16))
        assertEquals(Color.WHITE, bitmap.getPixel(16, bitmap.height / 2))
        assertEquals(Color.WHITE, bitmap.getPixel(5, bitmap.height - 5))
        bitmap.recycle()
        holder.removeAllViews()
        view.destroy()
    }

    @Test fun blankFrameKeepsThePreviousClipboard() {
        clipboard.setPrimaryClip(ClipData.newPlainText("last", "previous"))
        val blank = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        assertThrows(IllegalStateException::class.java) { runBlocking { blank.writeCardPng(app) } }
        assertEquals("previous", clipboard.primaryClip!!.getItemAt(0).text)
        blank.recycle()
    }
}
