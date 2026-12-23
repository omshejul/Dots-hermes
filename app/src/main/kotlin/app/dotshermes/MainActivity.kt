package app.dotshermes

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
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
import app.dotshermes.push.*
import android.provider.Settings
import app.dotshermes.update.UpdateNotifications
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import app.dotshermes.ui.HermesApp
import app.dotshermes.widget.TaskWidget

class MainActivity : ComponentActivity() {

    private var opening by mutableStateOf(false)

    override fun onPause() {
        opening = false
        super.onPause()
    }

    /** Notification touchée : on ouvre la conversation du dot qui a écrit. */
    override fun onNewIntent(intent: Intent) {
        opening = false
        super.onNewIntent(intent)
        openChatFrom(intent)
    }

    private fun openChatFrom(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE) return
        // L'agent d'abord (sa conversation est choisie sur sa propre connexion, pas sur celle affichée).
        val agent = intent?.getStringExtra(Notifications.EXTRA_AGENT)
        val chat = intent?.getStringExtra(Notifications.EXTRA_CHAT)
        if (agent != null && AppContainer.agents.store.get(agent) != null) {
            AppContainer.agents.select(agent)
            chat?.let {
                AppContainer.agents.repo(agent).selectChat(it)
                val ownerChat = it == app.dotshermes.data.model.MAIN_CHAT && TaskWidget.owner()?.id == agent
                Notifications.requestedChat.value = Notifications.OpenChat(agent, it,
                    reminderKey = if (ownerChat && intent?.action == TaskWidget.MESSAGE)
                        intent.getStringExtra(TaskWidget.REMINDER_KEY) else null,
                    addReminder = ownerChat && intent?.action == TaskWidget.ADD,
                    completion = if (ownerChat && intent?.action == TaskWidget.DONE)
                        TaskWidget.delivery?.openOnce(intent.getStringExtra(TaskWidget.DELIVERY_ID)) else null)
                intent?.removeExtra(Notifications.EXTRA_CHAT)
            }
        } else {
            chat?.let { AppContainer.chatRepository.selectChat(it) }
        }
        // Notification « mise à jour disponible » : l'interface ouvre le dialogue.
        if (intent?.getBooleanExtra(UpdateNotifications.EXTRA_OPEN_UPDATE, false) == true) AppContainer.checkOnOpen()
    }

    private var prompt by mutableStateOf<Access?>(null)
    private var returning by mutableStateOf(false)
    private val asked = mutableSetOf<Access>()
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        returning = false
        checkAccess()
    }
    private val settings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        returning = false
        checkAccess()
    }

    override fun onStart() {
        super.onStart()
        app.dotshermes.places.RoutinePlaces.refresh(this)
        // Returning from Usage access must not restart the reminder prompts over device setup.
        if (!returning && prompt == null) checkAccess()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArray("asked", asked.filterNot { it == prompt }.map { it.name }.toTypedArray())
        outState.putBoolean("returning", returning)
        super.onSaveInstanceState(outState)
    }

    private fun checkAccess() {
        val alerts = reminderAlertsEnabled()
        val enabled = PresenceService.enabled(this)
        if (enabled && alerts && !PresenceService.ensure(this)) {
            android.widget.Toast.makeText(this, "Couldn’t start unlock detection. Reopen Menaka to retry.", android.widget.Toast.LENGTH_LONG).show()
        }
        val battery = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val offerOverlay = !Settings.canDrawOverlays(this) &&
            !getSharedPreferences("reminders", 0).getBoolean("overlayOffered", false)
        prompt = missingAccess(alerts, enabled, battery, offerOverlay).firstOrNull { it !in asked }
        prompt?.let { asked.add(it) }
    }

    private fun rememberOffer(access: Access) {
        if (access == Access.OVERLAY)
            getSharedPreferences("reminders", 0).edit().putBoolean("overlayOffered", true).apply()
    }

    private fun grant(access: Access) {
        rememberOffer(access)
        prompt = null
        if (access == Access.DETECTION) {
            PresenceService.enable(this, true)
            checkAccess()
            return
        }
        returning = true
        val prefs = getSharedPreferences("reminders", 0)
        if (access == Access.ALERTS && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            (!prefs.getBoolean("requested", false) || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            prefs.edit().putBoolean("requested", true).apply()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val target = when {
            access == Access.OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName"))
            access == Access.BATTERY -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled() ->
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, ChatSound.channel(this))
            else -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        }.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        try {
            settings.launch(target)
        } catch (_: android.content.ActivityNotFoundException) {
            settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Barres système transparentes à icônes sombres : l'interface reste claire de bord à bord.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        savedInstanceState?.getStringArray("asked")?.forEach { name ->
            Access.entries.find { it.name == name }?.let { asked.add(it) }
        }
        opening = savedInstanceState == null && intent.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER) && !intent.hasExtra(Notifications.EXTRA_CHAT) &&
            AppContainer.agents.store.agents.value.isNotEmpty() && android.animation.ValueAnimator.areAnimatorsEnabled()
        returning = savedInstanceState?.getBoolean("returning") == true
        setContent {
            val appearance by AppContainer.agents.activeAppearance.collectAsState()
            val palette = appearance.palette
            LaunchedEffect(palette.id) {
                // Recents can accept a runtime bitmap. The system splash requires a packaged theme.
                @Suppress("DEPRECATION")
                val description = android.app.ActivityManager.TaskDescription(
                    getString(R.string.app_name), LauncherIcon.portrait(this@MainActivity, palette.id, 128), palette.base.toArgb()
                )
                setTaskDescription(description)
                if (Build.VERSION.SDK_INT >= 31) runCatching {
                    splashScreen.setSplashScreenTheme(LauncherIcon.splashTheme(palette.id))
                }
            }
            var ready by remember { mutableStateOf(BuildConfig.PHONE_INVITE.isEmpty() ||
                AppContainer.agents.store.agents.value.isNotEmpty()) }
            if (ready) HermesApp(allowDeviceSetup = prompt == null && !returning,
                opening = opening, onOpened = { opening = false }) else Activate { ready = true }
            prompt?.let { access ->
                val (title, detail, button) = when (access) {
                    Access.ALERTS -> Triple("Allow reminders?", "Turn on notifications so Menaka can remind you when a task is due.", "Continue")
                    Access.DETECTION -> Triple("Remind you on unlock?", "Menaka checks for due tasks when you unlock or use your phone. A quiet notification lets you pause checks. You control app usage sharing separately in Device access.", "Turn on")
                    Access.OVERLAY -> Triple("Show reminders over other apps?", "To see full-screen reminders while using your unlocked phone, choose Menaka and allow Display over other apps. You can keep using notifications instead.", "Open settings")
                    Access.BATTERY -> Triple("Keep reminders running?", "For more reliable unlock checks, choose All apps, then Menaka, then Don’t optimize. This may use more battery.", "Open settings")
                }
                AlertDialog(onDismissRequest = { rememberOffer(access); prompt = null },
                    title = { Text(title) }, text = { Text(detail) },
                    confirmButton = { TextButton(onClick = { grant(access) }) { Text(button) } },
                    dismissButton = { TextButton(onClick = { rememberOffer(access); checkAccess() }) { Text(if (access == Access.OVERLAY) "No thanks" else "Later") } })
            }
        }
        openChatFrom(intent)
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
