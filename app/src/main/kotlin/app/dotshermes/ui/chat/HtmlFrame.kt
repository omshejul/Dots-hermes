package app.dotshermes.ui.chat

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewRenderProcess
import android.webkit.WebViewRenderProcessClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.dotshermes.ui.theme.Ink
import kotlinx.coroutines.delay

// Only the rendered inline frame in a chat bubble participates in message actions.
internal typealias CardCopy = suspend () -> Unit
internal class CardMenu(val open: () -> Unit, val expanded: MutableState<Boolean>, val bind: (CardCopy?) -> Unit)
internal val LocalCardMenu = compositionLocalOf<CardMenu?> { null }

// WebView does not handle navigation, downloads, file selection or permission prompts for previews.
internal class PreviewClient(private val onFailure: () -> Unit) : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        request.isForMainFrame || request.url.toString() != "about:srcdoc"

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        if (request.url.scheme == "data") return null
        return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), null)
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        onFailure()
        return true
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Suppress("DEPRECATION")
internal fun WebView.configurePreview(onHeight: (Int) -> Unit, onFailure: () -> Unit) {
    setBackgroundColor(Color.TRANSPARENT)
    isSaveEnabled = false
    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    if (Build.VERSION.SDK_INT >= 29) {
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        webViewRenderProcessClient = object : WebViewRenderProcessClient() {
            override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) = onFailure()
            override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) = Unit
        }
    }
    settings.apply {
        blockNetworkLoads = true
        allowFileAccess = false
        allowContentAccess = false
        allowFileAccessFromFileURLs = false
        allowUniversalAccessFromFileURLs = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        cacheMode = WebSettings.LOAD_NO_CACHE
        domStorageEnabled = false
        setGeolocationEnabled(false)
        mediaPlaybackRequiresUserGesture = true
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(true) // New windows are refused by the default onCreateWindow.
        builtInZoomControls = true
        displayZoomControls = false
        textZoom = 100 // The preview theme already applies the system font scale.
        javaScriptEnabled = true
    }
    setDownloadListener { _, _, _, _, _ -> }
    webViewClient = PreviewClient(onFailure)
    webChromeClient = object : WebChromeClient() {
        override fun onReceivedTitle(view: WebView, title: String?) {
            htmlHeight(title)?.let(onHeight)
        }
    }
}

@Composable
internal fun HtmlFrame(document: String, onFailure: () -> Unit, zoom: Int? = null) = key(document) {
    val maxHeight = (LocalConfiguration.current.screenHeightDp * .65f).toInt().coerceIn(MIN_HTML_HEIGHT, 2000)
    var measured by remember { mutableStateOf<Int?>(null) }
    val scrolls by rememberUpdatedState((measured ?: 0) > maxHeight)
    var browser by remember { mutableStateOf<WebView?>(null) }
    val fail by rememberUpdatedState(onFailure)
    val menu by rememberUpdatedState(LocalCardMenu.current.takeIf { zoom == null })

    // Stop waiting if the system renderer never reports a usable size.
    LaunchedEffect(Unit) {
        delay(8_000)
        if (measured == null) fail()
    }
    LifecycleResumeEffect(browser) {
        val current = browser
        current?.onResume()
        onPauseOrDispose { current?.onPause() }
    }
    LaunchedEffect(zoom, measured != null) {
        if (zoom != null && measured != null) browser?.evaluateJavascript("zoom(${zoom.coerceIn(50, 200)})", null)
    }
    AndroidView(
        modifier = if (zoom != null) Modifier.fillMaxSize()
            else Modifier.fillMaxWidth().height((measured ?: MIN_HTML_HEIGHT).coerceAtMost(maxHeight).dp),
        factory = { context ->
            val holder = FrameLayout(context)
            try {
                val view = WebView(context)
                holder.addView(view)
                view.configurePreview({ measured = it }, { fail() })
                menu?.let { card ->
                    view.setOnLongClickListener {
                        menu?.open()
                        true
                    }
                    card.bind { view.copyCardImage(checkNotNull(measured), Ink.AgentBubble.toArgb()) }
                }
                view.setOnTouchListener { target, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN && scrolls) {
                        target.parent.requestDisallowInterceptTouchEvent(true)
                    }
                    false
                }
                view.loadDataWithBaseURL(null, document, "text/html", "utf-8", null)
                browser = view
            } catch (_: RuntimeException) {
                fail()
            }
            holder
        },
        onRelease = { holder ->
            menu?.bind(null)
            val view = holder.getChildAt(0) as? WebView
            holder.removeAllViews()
            view?.destroy()
        },
    )
}
