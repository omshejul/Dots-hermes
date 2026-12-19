package app.dotshermes

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.dotshermes.data.AgentLink
import app.dotshermes.data.AgentStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.content.Intent
import android.os.Bundle
import app.dotshermes.push.Notifications
import app.dotshermes.update.UpdateNotifications
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import app.dotshermes.ui.HermesApp

class MainActivity : ComponentActivity() {

    /** Notification touchée : on ouvre la conversation du dot qui a écrit. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openChatFrom(intent)
    }

    private fun openChatFrom(intent: Intent?) {
        // L'agent d'abord (sa conversation est choisie sur sa propre connexion, pas sur celle affichée).
        val agent = intent?.getStringExtra(Notifications.EXTRA_AGENT)
        val chat = intent?.getStringExtra(Notifications.EXTRA_CHAT)
        if (agent != null && AppContainer.agents.store.get(agent) != null) {
            AppContainer.agents.select(agent)
            chat?.let { AppContainer.agents.repo(agent).selectChat(it) }
        } else {
            chat?.let { AppContainer.chatRepository.selectChat(it) }
        }
        // Notification « mise à jour disponible » : l'interface ouvre le dialogue.
        if (intent?.getBooleanExtra(UpdateNotifications.EXTRA_OPEN_UPDATE, false) == true) AppContainer.updater.requestPrompt()
    }

    // Refus sans conséquence : l'app marche, on ne reçoit simplement pas de push.
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        // Barres système transparentes à icônes sombres : l'interface reste claire de bord à bord.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContent {
            var ready by remember { mutableStateOf(BuildConfig.PHONE_INVITE.isEmpty() ||
                AppContainer.agents.store.agents.value.isNotEmpty()) }
            if (ready) HermesApp() else Activate { ready = true }
        }
        openChatFrom(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun Activate(onReady: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(attempt) {
        error = null
        try {
            val token = withContext(Dispatchers.IO) {
                val prefs = context.getSharedPreferences("activation", 0)
                val device = prefs.getString("device", null) ?: java.util.UUID.randomUUID().toString().also {
                    if (!prefs.edit().putString("device", it).commit()) throw java.io.IOException()
                }
                val request = Request.Builder().url("https://menaka.theom.app/dots/activate")
                    .header("Authorization", "Bearer " + BuildConfig.PHONE_INVITE)
                    .post(device.toRequestBody()).build()
                OkHttpClient.Builder().followRedirects(false).build().newCall(request).execute().use {
                    if (it.code == 410) return@withContext null
                    if (!it.isSuccessful) throw java.io.IOException()
                    it.body?.string()?.takeIf { key -> key.matches(Regex("[A-Za-z0-9_-]{32,128}")) }
                        ?: throw java.io.IOException()
                }
            }
            if (token == null) {
                error = "This invite has expired or was already used. Ask Om for a new one."
            } else {
                val agents = AppContainer.agents
                agents.store.upsert(AgentLink(AgentStore.PRIMARY_ID, BuildConfig.DEFAULT_GATEWAY_URL, token))
                agents.select(AgentStore.PRIMARY_ID)
                onReady()
            }
        } catch (_: java.io.IOException) {
            error = "Couldn’t reach Menaka. Check your connection and try again."
        }
    }
    Surface(Modifier.fillMaxSize(), color = androidx.compose.ui.graphics.Color(0xFFFFE5EE)) {
        Column(Modifier.padding(32.dp), verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Menaka", style = MaterialTheme.typography.headlineLarge)
            Spacer(Modifier.height(16.dp))
            Text(error ?: "Getting your chat ready…")
            if (error != null) Button(onClick = { attempt++ }) { Text("Try again") }
        }
    }
}
