package app.dotshermes

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.data.model.GatewayConfig
import app.dotshermes.ui.HermesApp
import app.dotshermes.ui.Startup
import app.dotshermes.ui.components.ProfilePortrait
import app.dotshermes.ui.screen.BrowserForm
import app.dotshermes.ui.theme.DotsTheme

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
                    Surface(Modifier.fillMaxSize()) {
                        BrowserForm({ demoRequest(applicationContext) }, initialAddress = "https://www.wikipedia.org/",
                            heading = { ProfilePortrait("Mac mini browser", look, 72.dp) },
                            footer = { TextButton(onClick = { chat = true }) { Text("Demo chat") } })
                    }
                }
            } else {
                BackHandler { chat = false }
                val repo = AppContainer.chatRepository
                val connection by repo.connection.collectAsStateWithLifecycle()
                if ((connection as? ConnectionState.Connected)?.demo == true) {
                    HermesApp(allowDeviceSetup = false, demoBrowser = { demoRequest(applicationContext) })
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
