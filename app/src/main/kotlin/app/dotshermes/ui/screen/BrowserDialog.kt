package app.dotshermes.ui.screen

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.dotshermes.places.ReminderEditor
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.data.gateway.ManualBrowser
import app.dotshermes.data.gateway.site
import app.dotshermes.ui.theme.LocalDotPalette
import kotlinx.coroutines.delay
import okhttp3.Request

@Composable
internal fun BrowserDialog(request: suspend () -> Request?, close: () -> Unit) {
    BrowserForm(request, heading = { Text("Browser", style = MaterialTheme.typography.titleLarge) },
        footer = { TextButton(onClick = close) { Text("Cancel") } }, onViewerClose = close)
}

@Composable
internal fun BrowserForm(
    request: suspend () -> Request?,
    initialAddress: String = "",
    heading: @Composable () -> Unit,
    footer: @Composable () -> Unit,
    onViewerClose: (() -> Unit)? = null,
) {
    val focus = LocalFocusManager.current
    val palette = LocalDotPalette.current
    var address by remember { mutableStateOf(initialAddress) }
    var error by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf<ManualBrowser?>(null) }
    fun open() {
        if (tab != null) return
        val url = site(address)
        if (url == null) {
            error = "Enter a public HTTPS address."
            return
        }
        focus.clearFocus()
        error = null
        tab = ManualBrowser(url)
    }

    val website: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.widthIn(max = 420.dp)) {
            Text("Opens a new tab in the signed-in Chrome profile on the Mac mini.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(address, { address = it; error = null }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), label = { Text("Website") }, enabled = tab == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { open() }))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    val page = tab?.browser?.page?.collectAsStateWithLifecycle()?.value
    val label = if (tab == null) "Open browser" else "Opening…"
    if (onViewerClose == null) {
        Column(Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally) {
            heading()
            website()
            Button(onClick = { open() }, enabled = tab == null,
                colors = ButtonDefaults.buttonColors(containerColor = palette.base, contentColor = palette.onBase),
                modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth().heightIn(min = 50.dp)) { Text(label) }
            if (tab != null) TextButton(onClick = { tab = null }) { Text("Cancel") } else footer()
        }
    } else if (page == null) {
        ReminderEditor(onDismissRequest = onViewerClose, title = heading, text = website,
            dismissButton = footer, securePolicy = SecureFlagPolicy.SecureOn,
            confirmButton = { TextButton(onClick = { open() }, enabled = tab == null) { Text(label) } })
    }

    tab?.let { current ->
        val failed by current.failure.collectAsStateWithLifecycle()
        val frame by current.browser.view.collectAsStateWithLifecycle()
        BackHandler { tab = null }
        LifecycleStartEffect(current) {
            onStopOrDispose { current.close(); if (tab === current) tab = null }
        }
        LaunchedEffect(current) { current.open(request()) }
        LaunchedEffect(current, failed) {
            failed?.let { error = it; tab = null }
        }
        LaunchedEffect(current, frame?.jpeg == null) {
            if (frame?.jpeg == null) {
                delay(45_000)
                error = "The page took too long to load. Try again."
                tab = null
            }
        }
        page?.let {
            LiveBrowserViewer(current.browser, it.session, "Mac mini") {
                tab = null
                onViewerClose?.invoke()
            }
        }
    }
}
