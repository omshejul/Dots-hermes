package app.dotshermes.ui.agent

import android.media.MediaPlayer
import android.media.RingtoneManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.RadioButton
import app.dotshermes.push.ChatSound
import app.dotshermes.push.Alarms
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.data.model.AgentProfile
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.ui.DEFAULT_AGENT_NAME
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.displayName
import app.dotshermes.ui.components.GroupedCard
import app.dotshermes.ui.components.Hairline
import app.dotshermes.ui.components.SettingsPortrait
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.dotshermes.ui.components.PortraitViewer
import app.dotshermes.ui.theme.DotPalette
import app.dotshermes.ui.theme.DoodleDensity
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.ui.theme.ThemeMode
import androidx.compose.ui.res.stringResource
import app.dotshermes.R

/** Réglages du dot principal (dans la fiche des dots) : nom, connexion, affichage, apparence, déconnexion. */
@Composable
fun AgentSettings(
    profile: AgentProfile,
    connection: ConnectionState,
    appearance: DotAppearance,
    onName: (String) -> Unit,
    onOpenActivity: () -> Unit,
    onTheme: (ThemeMode) -> Unit,
    onPalette: (DotPalette) -> Unit,
    /** Version installée et état de la mise à jour, pour la ligne « Version » ; un appui vérifie ou ouvre le dialogue. */
    appVersion: String,
    updateStatus: String,
    onUpdateRow: () -> Unit,
    onDisconnect: () -> Unit,
    onDoodles: (DoodleDensity) -> Unit,
    /** Appairer un autre agent Hermes (un autre profil, un autre gateway). */
    onAddAgent: (() -> Unit)? = null,
    /** Plusieurs agents : « Se déconnecter » devient « Retirer cet agent » (les autres restent). */
    multipleAgents: Boolean = false,
    /** App web : scanner le QR code d'un navigateur, et la liste des navigateurs appairés (null : section masquée). */
    onConnectBrowser: (() -> Unit)? = null,
    onBrowserSessions: (() -> Unit)? = null,
    agentId: String = "",
    scheduled: List<app.dotshermes.data.gateway.ScheduledReminder>? = null,
    onRequestChange: (() -> Unit)? = null,
    onSecrets: (() -> Unit)? = null,
    onMemories: (() -> Unit)? = null,
    onSupportOutbox: (() -> Unit)? = null,
    outboxCount: Int = 0,
) {
    val palette = LocalDotPalette.current
    val connected = connection as? ConnectionState.Connected

    val entrance = rememberSettingsEntrance()
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        var portraitVisit by rememberSaveable(agentId) { androidx.compose.runtime.mutableIntStateOf(0) }
        var viewingPortrait by rememberSaveable(agentId) { mutableStateOf(false) }
        var editingName by rememberSaveable(agentId) { mutableStateOf(false) }
        var placesOpen by rememberSaveable { mutableStateOf(false) }
        var remindersOpen by rememberSaveable(agentId) { mutableStateOf(false) }
        var appearanceOpen by rememberSaveable(agentId) { mutableStateOf(false) }

        Box(contentAlignment = Alignment.Center) {
            SettingsPortrait(appearance)
            Box(Modifier.size(87.dp).clip(CircleShape).clickable(
                onClickLabel = "View portrait", role = Role.Button,
            ) { viewingPortrait = true }.semantics { contentDescription = "View portrait" })
        }
        if (viewingPortrait) PortraitViewer(appearance, portraitVisit) { viewingPortrait = false; portraitVisit++ }
        Row(Modifier.settingsEntrance(entrance, -1).clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClickLabel = "Edit name") { editingName = true }
            .heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(appearance.displayName, Modifier.weight(1f, fill = false), fontSize = 25.sp,
                fontWeight = FontWeight.Bold, color = Ink.Primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.Edit, null, Modifier.padding(start = 7.dp).size(16.dp), tint = Ink.Secondary)
        }
        if (editingName) {
            var draft by rememberSaveable(agentId) { mutableStateOf(appearance.name) }
            val save = { onName(draft); editingName = false }
            app.dotshermes.places.ReminderEditor(onDismissRequest = { editingName = false }, title = { Text("Edit name") },
                text = {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it.take(app.dotshermes.ui.AGENT_NAME_MAX) },
                        label = { Text(stringResource(R.string.settings_name)) },
                        placeholder = { Text(DEFAULT_AGENT_NAME) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { save() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = { TextButton(onClick = save) { Text("Save") } },
                dismissButton = { TextButton(onClick = { editingName = false }) { Text("Cancel") } })
        }
        if (!appearance.zenMode) Text(profile.tagline, style = MaterialTheme.typography.bodyMedium, color = Ink.Secondary)

        Row(Modifier.fillMaxWidth().padding(top = 13.dp, bottom = 25.dp)) {
            if (connected?.demo == false) {
                SettingsShortcut(entrance, 0, Icons.Outlined.CalendarToday, "Reminders") { remindersOpen = true }
            }
            SettingsShortcut(entrance, 1, Icons.Outlined.LocationOn, "Places") { placesOpen = true }
            SettingsShortcut(entrance, 2, Icons.Outlined.History, stringResource(R.string.activity_title), onOpenActivity)
        }
        if (placesOpen) app.dotshermes.places.PlacesDialog { placesOpen = false }
        if (remindersOpen && connected?.demo == false) {
            AlertDialog(onDismissRequest = { remindersOpen = false }, title = { Text("Reminders") },
                text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProfileReminders(agentId, scheduled, connected.online)
                } },
                confirmButton = { TextButton(onClick = { remindersOpen = false }) { Text("Done") } })
        }
        GroupedCard(Modifier.settingsEntrance(entrance, 0)) {
            SettingsRow(Icons.Outlined.Palette, "Appearance", expanded = appearanceOpen) { appearanceOpen = !appearanceOpen }
            if (appearanceOpen) {
                ThemePicker(appearance.theme, onTheme)
                Hairline()
                AccentPicker(appearance.palette, onPalette)
                Hairline()
                DoodlePicker(appearance.doodles, onDoodles)
            }
            Hairline(49.dp)
            if (connected?.demo != true) {
                VoiceStylePicker()
                Hairline(49.dp)
            }
            SoundPicker()
            Hairline(49.dp)
            SoundPicker(true)
            Hairline(49.dp)
            OptionalFeatures()
        }

        val device = agentId.isNotEmpty() &&
            app.dotshermes.AppContainer.agents.store.get(agentId)?.url == app.dotshermes.BuildConfig.DEFAULT_GATEWAY_URL
        val secrets = onSecrets.takeIf { connected?.demo == false }
        val memories = onMemories.takeIf { connected?.demo == false }
        if (device || secrets != null || memories != null) {
            Spacer(Modifier.height(15.dp))
            GroupedCard(Modifier.settingsEntrance(entrance, 1)) {
                if (memories != null) {
                    SettingsRow(Icons.Outlined.FolderOpen, "Memories", onClick = memories)
                    if (device || secrets != null) Hairline(49.dp)
                }
                if (device) {
                    var deviceOpen by rememberSaveable(agentId) { mutableStateOf(false) }
                    SettingsRow(Icons.Outlined.Smartphone, "Device access") { deviceOpen = true }
                    if (deviceOpen) app.dotshermes.device.DeviceAccessDialog(agentId) { deviceOpen = false }
                }
                if (secrets != null) {
                    if (device) Hairline(49.dp)
                    SettingsRow(Icons.Outlined.Lock, "Secrets", onClick = secrets)
                }
            }
        }
        if (connected?.demo != true && onRequestChange != null) {
            Spacer(Modifier.height(15.dp))
            GroupedCard(Modifier.settingsEntrance(entrance, 2)) {
                SettingsRow(Icons.Outlined.ChatBubbleOutline, "Request a change", onClick = onRequestChange)
                if (onSupportOutbox != null && outboxCount > 0) {
                    Hairline(49.dp)
                    SettingsRow(Icons.Outlined.Outbox, "Support outbox", outboxCount.toString(), onClick = onSupportOutbox)
                }
            }
        }

        if (!appearance.zenMode) {
            SectionLabel(stringResource(R.string.settings_connection))
            GroupedCard {
                InfoRow(stringResource(R.string.connect_gateway), connected?.gatewayUrl ?: "—")
                Hairline()
                InfoRow(stringResource(R.string.settings_latency), connected?.let { stringResource(R.string.latency_ms, it.latencyMs) } ?: "—")
                Hairline()
                InfoRow(stringResource(R.string.settings_encryption), if (connected?.demo == false) "TLS · Let's Encrypt" else "—")
                Hairline()
                InfoRow(stringResource(R.string.settings_source), stringResource(if (connected?.demo == false) R.string.settings_source_gateway else R.string.settings_source_demo))
                if (connected?.demo == false && onAddAgent != null) {
                    Hairline()
                    Text(
                        stringResource(R.string.agents_add_row),
                        style = MaterialTheme.typography.bodyLarge,
                        color = palette.deep,
                        modifier = Modifier.fillMaxWidth().clickable(onClick = onAddAgent).padding(horizontal = 16.dp, vertical = 13.dp),
                    )
                }
            }
        }

        if (connected?.demo == false && onConnectBrowser != null && onBrowserSessions != null) {
            // Un navigateur reçoit tous les agents connectés, pas seulement celui-ci : section à part.
            SectionLabel(stringResource(R.string.web_section))
            GroupedCard {
                LinkRow(stringResource(R.string.web_connect_row), onConnectBrowser)
                Hairline()
                LinkRow(stringResource(R.string.web_sessions_row), onBrowserSessions)
            }
        }

        Text("Menaka $appVersion · $updateStatus", color = Ink.Secondary,
            fontSize = 13.sp, textAlign = TextAlign.Center,
            modifier = Modifier.settingsEntrance(entrance, 3).fillMaxWidth()
                .clickable(role = Role.Button, onClick = onUpdateRow).padding(vertical = 18.dp))

        Text(
            stringResource(if (multipleAgents) R.string.agents_remove else R.string.settings_disconnect),
            style = MaterialTheme.typography.labelLarge,
            color = Ink.Danger,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().clickable(onClick = onDisconnect).padding(16.dp),
        )
    }
}

@Composable
private fun SectionLabel(label: String) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = Ink.Secondary,
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 22.dp, bottom = 8.dp))
}

@Composable
private fun LinkRow(label: String, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.bodyLarge,
        color = LocalDotPalette.current.deep,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 13.dp),
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = Ink.Primary)
        Spacer(Modifier.weight(1f).padding(horizontal = 8.dp))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = Ink.Secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(2f, fill = false),
        )
    }
}

/** Clair / sombre / auto (suit le réglage du téléphone), en contrôle segmenté façon iOS. */
@Composable
private fun ThemePicker(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(10.dp).clip(RoundedCornerShape(12.dp)).background(Ink.Fill).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        ThemeMode.entries.forEach { mode ->
            val on = mode == selected
            Text(
                stringResource(mode.label),
                style = MaterialTheme.typography.labelLarge,
                color = if (on) Ink.Primary else Ink.Secondary,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (on) Ink.Raised else Color.Transparent)
                    .clickable { onSelect(mode) }
                    .padding(vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun VoiceStylePicker() {
    val prefs = LocalContext.current.getSharedPreferences("voice", 0)
    val styles = mapOf("warm" to "Warm and clear", "calm" to "Soft and calm", "bright" to "Bright and lively")
    var choice by remember { mutableStateOf(prefs.getString("style", "warm")) }
    var open by remember { mutableStateOf(false) }
    SettingsRow(Icons.Outlined.GraphicEq, "Voice style", styles[choice]) { open = true }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text("Voice style") },
        text = { Column {
            styles.forEach { (id, label) ->
                Row(Modifier.fillMaxWidth().clickable {
                    choice = id
                    prefs.edit().putString("style", id).apply()
                    open = false
                }.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.RadioButton(selected = id == choice, onClick = null)
                    Text(label, Modifier.padding(start = 12.dp))
                }
            }
        } }, confirmButton = {})
}

@Composable
private fun SoundPicker(alarm: Boolean = false) {
    val label = if (alarm) "Alarm sound" else "Notification sound"
    val context = LocalContext.current
    var saved by remember { mutableStateOf(if(alarm) Alarms.sound(context) else ChatSound.current(context)) }
    var system by remember { mutableStateOf(if (alarm) null else ChatSound.systemUri(context)) }
    var open by rememberSaveable { mutableStateOf(false) }
    SettingsRow(if (alarm) Icons.Outlined.Alarm else Icons.Outlined.Notifications,
        label, saved?.label ?: systemToneName(system)) { open = true }
    if (!open) return
    var choice by rememberSaveable { mutableStateOf(saved) }
    var picked by rememberSaveable { mutableStateOf(system) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val uri = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            if (uri?.scheme == "content") {
                picked = uri
                choice = null
            }
        }
    }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    DisposableEffect(Unit) { onDispose { player?.release() } }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (!alarm) Row(Modifier.fillMaxWidth().clickable {
                    player?.release()
                    player = null
                    val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
                        .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                        .putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, Settings.System.DEFAULT_NOTIFICATION_URI)
                        .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, picked ?: Settings.System.DEFAULT_NOTIFICATION_URI)
                    runCatching { picker.launch(intent) }.onFailure {
                        picked = Settings.System.DEFAULT_NOTIFICATION_URI
                        choice = null
                        android.widget.Toast.makeText(context, "Picker unavailable. Using phone default if saved.", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(choice == null && picked != null, onClick = null)
                    Column(Modifier.padding(start = 16.dp)) {
                        Text("System sounds")
                        if (choice == null && picked != null) Text(systemToneName(picked), style = MaterialTheme.typography.bodySmall)
                    }
                }
                ChatSound.entries.forEach { tone ->
                    Row(Modifier.fillMaxWidth().selectable(choice == tone, role = androidx.compose.ui.semantics.Role.RadioButton) {
                        choice = tone
                        player?.release()
                        player = null
                        try {
                            player = MediaPlayer.create(context, tone.resource, if(alarm) Alarms.audio else ChatSound.attributes, 0)
                            player?.start()
                        } catch (_: RuntimeException) {
                            player?.release()
                            player = null
                        }
                        if (player == null) android.widget.Toast.makeText(context, "Preview unavailable", android.widget.Toast.LENGTH_SHORT).show()
                    }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(choice == tone, onClick = null)
                        Text(tone.label, Modifier.padding(start = 16.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = choice != null || picked != null, onClick = {
                if (!alarm && choice == null) picked?.let {
                    ChatSound.selectSystem(context, it)
                    system = it
                }
                choice?.let { if(alarm) Alarms.sound(context,it) else it.select(context) }
                saved = choice
                open = false
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } },
    )
}

@Composable
private fun systemToneName(uri: Uri?): String {
    if (uri == null) return "System"
    if (uri == Settings.System.DEFAULT_NOTIFICATION_URI) return "Phone default"
    val context = LocalContext.current
    return produceState("System", uri) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { RingtoneManager.getRingtone(context, uri)?.getTitle(context) }.getOrNull() ?: "System"
        }
    }.value
}
