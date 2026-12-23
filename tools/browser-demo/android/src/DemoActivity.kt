package app.dotshermes

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.data.model.GatewayConfig
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.HermesApp
import app.dotshermes.ui.Startup
import app.dotshermes.ui.components.ProfilePortrait
import app.dotshermes.ui.screen.LiveBrowserViewer
import app.dotshermes.ui.theme.DotsTheme
import kotlinx.coroutines.delay

class DemoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppContainer.init(this)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            var chat by remember { mutableStateOf(false) }
            val look by AppContainer.agents.activeAppearance.collectAsStateWithLifecycle()
            if (!chat) {
                DotsTheme(look.palette, isSystemInDarkTheme()) {
                    BrowserHome(look) { chat = true }
                }
            } else {
                BackHandler { chat = false }
                val repo = AppContainer.chatRepository
                val connection by repo.connection.collectAsStateWithLifecycle()
                if ((connection as? ConnectionState.Connected)?.demo == true) {
                    HermesApp(allowDeviceSetup = false)
                } else {
                    DotsTheme(look.palette, isSystemInDarkTheme()) {
                        Startup(look, connection, saved = true, adding = false) {}
                    }
                    LaunchedEffect(Unit) { repo.connect(GatewayConfig(GatewayConfig.DEMO_URL, "")) }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        runCatching { LauncherIcon.sync(this, AppContainer.agents.activeAppearance.value.palette.id) }
    }
}

@Composable
private fun BrowserHome(look: DotAppearance, chat: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val focus = LocalFocusManager.current
    var address by remember { mutableStateOf("https://www.wikipedia.org/") }
    var error by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf<DemoBrowser?>(null) }
    fun open() {
        if (tab != null) return
        val url = site(address)
        if (url == null) {
            error = "Enter a public HTTPS address."
            return
        }
        focus.clearFocus()
        error = null
        tab = DemoBrowser(url)
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally) {
            ProfilePortrait("Mac mini browser", look, 72.dp)
            OutlinedTextField(address, { address = it; error = null }, singleLine = true,
                modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
                label = { Text("Website") }, enabled = tab == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { open() }))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = { open() }, enabled = tab == null,
                modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth().heightIn(min = 50.dp)) {
                Text(if (tab == null) "Open browser" else "Opening…")
            }
            if (tab != null) TextButton(onClick = { tab = null }) { Text("Cancel") }
            else TextButton(onClick = chat) { Text("Demo chat") }
        }
    }

    tab?.let { current ->
        val page by current.browser.page.collectAsStateWithLifecycle()
        val failed by current.failure.collectAsStateWithLifecycle()
        val frame by current.browser.view.collectAsStateWithLifecycle()
        BackHandler { tab = null }
        LifecycleStartEffect(current) {
            onStopOrDispose { current.close(); if (tab === current) tab = null }
        }
        LaunchedEffect(current) { current.open(context) }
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
        page?.let { LiveBrowserViewer(current.browser, it.session, "Mac mini") { tab = null } }
    }
}
