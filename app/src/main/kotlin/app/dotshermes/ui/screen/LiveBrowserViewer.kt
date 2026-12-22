package app.dotshermes.ui.screen

import android.graphics.BitmapFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material.icons.rounded.ZoomOut
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.R
import app.dotshermes.data.gateway.BrowserView
import app.dotshermes.data.gateway.LiveBrowserClient
import app.dotshermes.data.model.ScreenInput
import app.dotshermes.ui.theme.LocalDotPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The dialog has no chat callbacks. Handing back releases this page and continues watching. */
@Composable
internal fun LiveBrowserViewer(client: LiveBrowserClient, session: String, name: String, close: () -> Unit) {
    LifecycleResumeEffect(client, session) {
        client.watch(session)
        onPauseOrDispose { client.stop(session) }
    }
    val current by client.view.collectAsStateWithLifecycle()
    val view = current?.takeIf { it.page.session == session } ?: return
    Dialog(onDismissRequest = close, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn,
    )) {
        key(view.page, view.epoch, view.desktop, view.control) {
            BrowserSurface(view, name, close, { client.control(view, it) }, { client.input(view, it) })
        }
    }
}

@Composable
private fun BrowserSurface(
    view: BrowserView,
    name: String,
    close: () -> Unit,
    control: (Boolean) -> Unit,
    input: (ScreenInput) -> Boolean,
) {
    val palette = LocalDotPalette.current
    val driving = view.control && !view.releasing
    var enlarged by remember { mutableStateOf(false) }
    val jpeg = view.jpeg
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, jpeg) {
        value = withContext(Dispatchers.Default) {
            if (jpeg == null) return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            if (bounds.outWidth !in 1..2560 || bounds.outHeight !in 1..2560) return@withContext null
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.asImageBitmap()
        }
    }
    Column(
        Modifier.fillMaxSize().background(Color(0xFF111114)).statusBarsPadding().navigationBarsPadding().imePadding(),
    ) {
        Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            RoundButton(Icons.Rounded.Close, stringResource(R.string.action_close), onClick = close)
            Column(Modifier.weight(1f)) {
                Text(view.page.host, style = MaterialTheme.typography.titleSmall, color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(when {
                    view.releasing -> stringResource(R.string.browser_releasing)
                    driving -> stringResource(R.string.screen_you_drive)
                    else -> stringResource(R.string.screen_of, name)
                }, style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.7f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (view.desktop) {
                RoundButton(if (enlarged) Icons.Rounded.ZoomOut else Icons.Rounded.ZoomIn,
                    stringResource(if (enlarged) R.string.browser_fit else R.string.browser_enlarge)) { enlarged = !enlarged }
            }
            if (driving && bitmap != null) {
                RoundButton(if (view.desktop) Icons.Rounded.PhoneAndroid else Icons.Rounded.DesktopWindows,
                    stringResource(if (view.desktop) R.string.browser_mobile else R.string.browser_desktop)) {
                    input(ScreenInput.Viewport(!view.desktop))
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
            val image = bitmap
            if (image == null) {
                CircularProgressIndicator(color = palette.base)
            } else {
                val ratio = image.width / image.height.toFloat()
                val fit = minOf(maxWidth, maxHeight * ratio)
                val width = if (enlarged) maxHeight * ratio else fit
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    Box(Modifier.width(width)) { PageImage(image, driving, { input(it) }, palette.base) }
                }
            }
        }
        when {
            view.releasing -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = palette.base)
            driving && bitmap != null -> TakeoverControls(input) { control(false) }
            else -> Button(
                onClick = { control(!driving) }, enabled = driving || bitmap != null,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = palette.base, contentColor = palette.onBase),
            ) { Text(stringResource(if (driving) R.string.screen_hand_back else R.string.action_take_over)) }
        }
    }
}
