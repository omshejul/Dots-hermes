package app.dotshermes.ui.chat

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.compose.ui.graphics.toArgb
import app.dotshermes.AppContainer
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.ThemeMode
import app.dotshermes.data.AgentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

// Keep the first phone-width slice legible even for long cards. The caller owns the result.
internal suspend fun renderNotificationCard(context: Context, html: String, agent: String = AgentStore.PRIMARY_ID): Bitmap? {
    if (!html.isCardContent()) return null
    var pending: Bitmap? = null
    try {
        val result = withContext(Dispatchers.Main.immediate) {
            val view = WebView(context.applicationContext)
            try {
                // A cold push can arrive before Compose has ever set Ink.dark.
                val config = context.resources.configuration
                val dark = when (AppContainer.agents.theme.state.value.theme) {
                    ThemeMode.System -> config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                    ThemeMode.Light -> false
                    ThemeMode.Dark -> true
                }
                val background = Ink.agentBubble(dark).toArgb()
                val theme = htmlTheme(AppContainer.agents.appearance(agent).state.value.palette, dark, config.fontScale)
                val ready = CompletableDeferred<Boolean>()
                view.loadNotificationCard(html, theme) { ready.complete(it) }
                withTimeoutOrNull(2_500) {
                    if (!ready.await()) return@withTimeoutOrNull null
                    val bitmap = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888)
                    pending = bitmap
                    // A detached WebView has no frame callbacks. Its first software draw
                    // can precede Chromium's first paint even after loading completes.
                    for (attempt in 1..5) {
                        delay(80L * attempt)
                        if (bitmap.paintNotificationCard(view, background)) return@withTimeoutOrNull bitmap
                    }
                    null
                }
            } finally {
                view.destroy()
            }
        }
        if (result != null) pending = null
        return result
    } catch (e: CancellationException) {
        throw e
    } catch (_: RuntimeException) {
        return null
    } finally {
        pending?.recycle()
    }
}

internal fun WebView.loadNotificationCard(html: String, theme: String, ready: (Boolean) -> Unit) {
    configurePreview({}, { ready(false) })
    settings.javaScriptEnabled = false
    webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (newProgress == 100) ready(true)
        }
    }
    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
    isHorizontalScrollBarEnabled = false
    isVerticalScrollBarEnabled = false
    val height = (170 * resources.displayMetrics.density).roundToInt()
    fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
    measure(exact(height * 2), exact(height))
    layout(0, 0, height * 2, height)
    loadDataWithBaseURL(null, notificationDocument(html, theme), "text/html", "utf-8", null)
}

internal fun Bitmap.paintNotificationCard(view: WebView, background: Int): Boolean {
    if (view.width <= 0 || view.height <= 0) return false
    eraseColor(background)
    val canvas = Canvas(this)
    canvas.scale(width.toFloat() / view.width, height.toFloat() / view.height)
    view.draw(canvas)
    return hasContent()
}
