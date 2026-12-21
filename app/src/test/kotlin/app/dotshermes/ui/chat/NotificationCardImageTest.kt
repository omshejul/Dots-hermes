package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.webkit.WebView
import app.dotshermes.ui.theme.DotPalettes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationCardImageTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun invalidOrOversizeInputDoesNotOpenAWebView() = runBlocking {
        for (html in listOf(" ", "<b>\u0000", "₹".repeat(MAX_HTML_BYTES / 2))) {
            assertNull(renderNotificationCard(app, html, DotPalettes.Sky))
        }
    }

    @Test fun backgroundCardsKeepTheThemeAndCannotRunScriptsOrEscapeTheFrame() {
        val view = WebView(app)
        try {
            var ready = false
            val html = """<h1>Inbox</h1>"></iframe><script>alert(1)</script><img src="https://example.org">"""
            view.loadNotificationCard(html, htmlTheme(DotPalettes.Sky)) { ready = it }
            val shadow = shadowOf(view)
            assertFalse(view.isAttachedToWindow)
            assertEquals(View.LAYER_TYPE_SOFTWARE, view.layerType)
            assertTrue(shadow.webViewClient is PreviewClient)
            assertFalse(view.settings.javaScriptEnabled)
            assertTrue(view.settings.blockNetworkLoads)
            assertFalse(view.settings.allowFileAccess)
            assertFalse(view.settings.allowContentAccess)
            val document = shadow.lastLoadDataWithBaseURL.data
            assertTrue(document.contains("--foreground:"))
            assertTrue(document.contains("script-src 'none'"))
            assertTrue(document.contains("sandbox=\"\""))
            assertFalse(document.contains("allow-scripts"))
            assertFalse(document.contains("<script"))
            assertTrue(document.contains("&lt;h1&gt;Inbox"))
            assertTrue(document.contains("&quot;&gt;&lt;/iframe&gt;"))
            shadow.webChromeClient.onProgressChanged(view, 80)
            assertFalse(ready)
            shadow.webChromeClient.onProgressChanged(view, 100)
            assertTrue(ready)
        } finally {
            view.destroy()
        }
    }

    @Test fun aBlankDrawCanRetryAndTheTopSliceKeepsBothEdgesAtLowDensity() {
        // Robolectric stubs Chromium. Simulate the initial empty frame and then paint a tall card.
        var loaded = false
        val view = object : WebView(app) {
            override fun draw(canvas: Canvas) {
                if (!loaded) return
                val paint = Paint().apply { color = Color.BLUE }
                canvas.drawRect(0f, 0f, 8f, 16f, paint)
                canvas.drawRect(332f, 0f, 340f, 16f, paint)
                paint.color = Color.RED
                canvas.drawRect(0f, 170f, 340f, 12000f, paint)
            }
        }
        val bitmap = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888)
        try {
            view.right = 340
            view.bottom = 170
            assertFalse(bitmap.paintNotificationCard(view, Color.WHITE))
            loaded = true
            assertTrue(bitmap.paintNotificationCard(view, Color.WHITE))
            assertEquals(Color.BLUE, bitmap.getPixel(1, 1))
            assertEquals(Color.BLUE, bitmap.getPixel(638, 1))
            assertEquals(Color.WHITE, bitmap.getPixel(1, 319))
        } finally {
            bitmap.recycle()
            view.destroy()
        }
    }
}
