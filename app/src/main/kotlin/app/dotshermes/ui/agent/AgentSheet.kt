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
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.graphics.lerp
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
import app.dotshermes.ui.components.ProfilePortrait
import app.dotshermes.ui.theme.DotPalette
import app.dotshermes.ui.theme.DotPalettes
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
    onZenMode: (Boolean) -> Unit,
    onClear: suspend (Boolean) -> String,
    onCleared: () -> Unit,
    onTheme: (ThemeMode) -> Unit,
    onPalette: (DotPalette) -> Unit,
    /** Version installée et état de la mise à jour, pour la ligne « Version » ; un appui vérifie ou ouvre le dialogue. */
    appVersion: String,
    updateStatus: String,
    onUpdateRow: () -> Unit,
    onDisconnect: () -> Unit,
    /** Appairer un autre agent Hermes (un autre profil, un autre gateway). */
    onAddAgent: (() -> Unit)? = null,
    /** Plusieurs agents : « Se déconnecter » devient « Retirer cet agent » (les autres restent). */
    multipleAgents: Boolean = false,
    /** App web : scanner le QR code d'un navigateur, et la liste des navigateurs appairés (null : section masquée). */
    onConnectBrowser: (() -> Unit)? = null,
    onBrowserSessions: (() -> Unit)? = null,
    agentId: String = "",
    scheduled: List<app.dotshermes.data.gateway.ScheduledReminder>? = null,
) {
    val palette = LocalDotPalette.current
    val connected = connection as? ConnectionState.Connected

    run {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            ProfilePortrait(appearance.displayName, appearance, 72.dp)
            if (!appearance.zenMode) Text(profile.tagline, style = MaterialTheme.typography.bodyMedium, color = Ink.Secondary)

            if (connected?.demo == false) {
                SectionLabel("Reminders")
                ProfileReminders(agentId, scheduled, connected.online)
            }
            Spacer(Modifier.height(20.dp))
            GroupedCard {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Zen mode", color = Ink.Primary)
                        Spacer(Modifier.height(3.dp))
                        Text("Hide technical details in chat.",
                            style = MaterialTheme.typography.bodySmall, color = Ink.Secondary)
                    }
                    androidx.compose.material3.Switch(checked = appearance.zenMode, onCheckedChange = onZenMode)
                }
                Hairline()
                val prefs = LocalContext.current.getSharedPreferences("reminders", 0)
                var personal by remember { mutableStateOf(app.dotshermes.push.PersonalCheck.enabled(prefs)) }
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Personal check-ins", color = Ink.Primary)
                        Spacer(Modifier.height(3.dp))
                        Text("With unlock detection on, let Menaka know when your phone stays unlocked. She may check in about a routine or a late night.",
                            style = MaterialTheme.typography.bodySmall, color = Ink.Secondary)
                    }
                    androidx.compose.material3.Switch(checked = personal, onCheckedChange = {
                        personal = it
                        prefs.edit().putBoolean("personal", it).apply()
                        if (!it) app.dotshermes.push.PersonalCheck.cancel()
                    })
                }
                Hairline()
                var placesOpen by remember { mutableStateOf(false) }
                LinkRow("Places") { placesOpen = true }
                if (placesOpen) app.dotshermes.places.PlacesDialog { placesOpen = false }
                Hairline()
                SoundPicker()
                Hairline()
                SoundPicker(true)
                AlarmAccess()
                Hairline()
                LinkRow(stringResource(R.string.activity_title), onOpenActivity)
            }

            if (connected?.demo == false) {
                SectionLabel("Main chat")
                GroupedCard {
                    var choice by remember { mutableStateOf<Boolean?>(null) }
                    var busy by remember { mutableStateOf(false) }
                    var error by remember { mutableStateOf<String?>(null) }
                    val scope = rememberCoroutineScope()
                    LinkRow("Clear conversation") { choice = false }
                    Hairline()
                    LinkRow("Start fresh") { choice = true }
                    error?.let { Text(it, Modifier.padding(16.dp), color = Ink.Secondary) }
                    choice?.let { fresh ->
                        val title = if (fresh) "Start fresh" else "Clear conversation"
                        AlertDialog(
                            onDismissRequest = { if (!busy) choice = null },
                            title = { Text("$title?") },
                            text = { Text(if (fresh)
                                "Delete the main chat and Menaka’s saved memories and reminders? Shared T3 memory and other chats will stay. This can’t be undone."
                            else "Delete the main chat on all connected devices? Menaka will keep her saved memories. This can’t be undone.") },
                            dismissButton = { TextButton(enabled = !busy, onClick = { choice = null }) { Text("Cancel") } },
                            confirmButton = {
                                TextButton(enabled = !busy, onClick = {
                                    busy = true
                                    scope.launch {
                                        val result = onClear(fresh)
                                        busy = false
                                        choice = null
                                        error = when (result) {
                                            "ok" -> { onCleared(); null }
                                            "busy" -> "Wait for the current reply to finish, then try again."
                                            "changed" -> "New messages arrived. Review them before clearing."
                                            "offline" -> "Reconnect before clearing this chat."
                                            else -> "Couldn’t confirm the reset. Check your chat before trying again."
                                        }
                                    }
                                }) { Text(if (busy) "Clearing…" else title, color = MaterialTheme.colorScheme.error) }
                            }
                        )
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

            SectionLabel("Appearance")
            GroupedCard {
                NameField(appearance.name, onName)
                Hairline()
                ThemePicker(appearance.theme, onTheme)
                Hairline()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    DotPalettes.all.forEach { option ->
                        Swatch(option, selected = option.id == appearance.palette.id) { onPalette(option) }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            GroupedCard {
                Box(Modifier.fillMaxWidth().clickable(onClick = onUpdateRow)) {
                    InfoRow(stringResource(R.string.settings_version, appVersion), updateStatus)
                }
            }

            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(if (multipleAgents) R.string.agents_remove else R.string.settings_disconnect),
                style = MaterialTheme.typography.labelLarge,
                color = Ink.Danger,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().clickable(onClick = onDisconnect).padding(16.dp),
            )
        }
    }
}

@Composable
private fun SectionLabel(label: String) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = Ink.Secondary,
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 22.dp, bottom = 8.dp))
}

/** Nom affiché dans l'en-tête, le champ de saisie et les notifications ; vide = nom par défaut. */
@Composable
private fun NameField(name: String, onName: (String) -> Unit) {
    val palette = LocalDotPalette.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.settings_name), style = MaterialTheme.typography.bodyLarge, color = Ink.Primary)
        Spacer(Modifier.weight(1f).padding(horizontal = 8.dp))
        Box(Modifier.weight(1.4f), contentAlignment = Alignment.CenterEnd) {
            if (name.isEmpty()) {
                Text(DEFAULT_AGENT_NAME, style = MaterialTheme.typography.bodyLarge, color = Ink.Tertiary, textAlign = TextAlign.End)
            }
            BasicTextField(
                value = name,
                onValueChange = onName,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = palette.deep, textAlign = TextAlign.End),
                cursorBrush = SolidColor(palette.base),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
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

@Composable
private fun Swatch(palette: DotPalette, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .border(2.dp, if (selected) palette.base else Color.Transparent, CircleShape)
            .clickable(onClick = onClick)
            .padding(5.dp)
            .background(
                Brush.radialGradient(listOf(lerp(palette.base, Color.White, 0.4f), palette.base, palette.deep)),
                CircleShape,
            ),
    )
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
private fun AlarmAccess() {
    val context = LocalContext.current
    var revision by remember { mutableStateOf(0) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) { revision++; onPauseOrDispose {} }
    androidx.compose.runtime.key(revision) {
        fun open(action: String) {
            runCatching { context.startActivity(android.content.Intent(action, android.net.Uri.parse("package:" + context.packageName))) }
                .onFailure { android.widget.Toast.makeText(context,"Open Menaka in Android settings",android.widget.Toast.LENGTH_SHORT).show() }
        }
        if (!Alarms.exact(context)) TextButton(onClick={ open("android.settings.REQUEST_SCHEDULE_EXACT_ALARM") }) { Text("Allow exact alarms") }
        if (android.os.Build.VERSION.SDK_INT >= 34 && !context.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent())
            TextButton(onClick={ open("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT") }) { Text("Allow full-screen alarms") }
    }
}

@Composable
private fun SoundPicker(alarm: Boolean = false) {
    val label = if (alarm) "Alarm sound" else "Notification sound"
    val context = LocalContext.current
    var saved by remember { mutableStateOf(if(alarm) Alarms.sound(context) else ChatSound.current(context)) }
    var system by remember { mutableStateOf(if (alarm) null else ChatSound.systemUri(context)) }
    var open by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable { open = true }.padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = Ink.Primary)
        Text(saved?.name ?: systemToneName(system), color = LocalDotPalette.current.deep,
            modifier = Modifier.fillMaxWidth(.44f), textAlign = TextAlign.End,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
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
                        Text(tone.name, Modifier.padding(start = 16.dp))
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
