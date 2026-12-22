package app.dotshermes.voice

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.chat.rememberChatConfirm
import app.dotshermes.ui.chat.rememberChatTick
import app.dotshermes.ui.displayName

@Composable
internal fun ActiveCallScreen(
    look: DotAppearance, state: String?, elapsed: Long, muted: Boolean, routes: CallRoutes,
    onMute: () -> Unit, onEnd: () -> Unit, onSelect: (Int) -> Boolean,
) {
    val connected = state == null
    // VoiceCall reports ready only after the microphone and playback track have started.
    val confirm = rememberChatConfirm()
    LaunchedEffect(connected) { if (connected) confirm() }
    val active = routes.active
    val hasPicker = routes.outputs.size > 2
    // A disappearing headset closes the picker, including its Back interception.
    var choosing by remember(connected, hasPicker) { mutableStateOf(false) }
    var rejected by remember(connected, routes.outputs, active) { mutableStateOf(false) }
    BackHandler(choosing) { choosing = false }
    val time = "%02d:%02d".format(elapsed / 60, elapsed % 60)
    val status = when {
        connected && muted -> "$time  ·  Muted"
        connected -> time
        elapsed > 0 -> "$state  ·  $time"
        state == "Connecting…" -> "Calling…"
        else -> state.orEmpty()
    }
    CallSurface(look, status, connected = connected,
        outputError = connected && !choosing && (routes.failed || rejected),
        picker = if (!choosing) null else { { OutputPicker(routes, onSelect) { choosing = false } } }) {
        if (hasPicker) {
            val label = when (active?.kind) {
                OutputKind.Phone -> "Phone"
                OutputKind.Speaker -> "Speaker"
                OutputKind.Wired -> "Headset"
                OutputKind.Bluetooth -> "Bluetooth"
                else -> "Audio"
            }
            CallControl(label, active?.kind.icon(), active = choosing, enabled = connected,
                description = "Audio output, " + (active?.label ?: "System default")) { choosing = !choosing }
        } else {
            // Use actual device IDs. On some phones plugging in a headset replaces the earpiece.
            val speaker = routes.outputs.singleOrNull { it.kind == OutputKind.Speaker }
            val speakerOn = active?.kind == OutputKind.Speaker
            val other = routes.outputs.singleOrNull { it.kind != OutputKind.Speaker }
            val target = if (speakerOn) other else speaker
            CallControl("Speaker", Icons.AutoMirrored.Rounded.VolumeUp, active = speakerOn, toggle = true,
                enabled = connected && speaker != null && other != null && routes.pending == null,
                pending = connected && routes.pending != null) {
                if (target != null) rejected = !onSelect(target.id)
            }
        }
        CallControl("End", Icons.Rounded.CallEnd, danger = true, press = onEnd)
        CallControl(if (muted) "Unmute" else "Mute", Icons.Rounded.MicOff,
            active = muted, toggle = true, enabled = connected, press = onMute)
    }
}

private fun OutputKind?.icon() = when (this) {
    OutputKind.Speaker -> Icons.AutoMirrored.Rounded.VolumeUp
    OutputKind.Phone -> Icons.Rounded.PhoneAndroid
    OutputKind.Wired -> Icons.Rounded.Headset
    OutputKind.Bluetooth -> Icons.Rounded.BluetoothAudio
    else -> Icons.Rounded.SpeakerGroup
}

@Composable
private fun OutputPicker(routes: CallRoutes, onSelect: (Int) -> Boolean, dismiss: () -> Unit) {
    val tick = rememberChatTick()
    var requested by remember { mutableStateOf<Int?>(null) }
    var rejected by remember { mutableStateOf(false) }
    // Keep the picker open until Android confirms the route. CallAudio owns the deadline
    // so closing this view cannot forget a pending switch or extend the timeout.
    LaunchedEffect(requested, routes.active, routes.failed) {
        if (routes.failed) requested = null
        else if (requested != null && routes.active?.id == requested) dismiss()
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(26.dp))
        .background(Color.White.copy(alpha = .09f)).padding(12.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Audio output", Modifier.weight(1f), color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            IconButton(onClick = { tick(); dismiss() }) {
                Icon(Icons.Rounded.Close, "Close audio output", tint = Color.White)
            }
        }
        if (rejected || routes.failed || routes.outputs.isEmpty()) {
            Text("Output unavailable. Choose another device.", Modifier.padding(12.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, color = Color.White)
        }
        routes.outputs.forEach { output ->
            val current = routes.active?.id == output.id
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(16.dp))
                .background(if (current) Color.White.copy(alpha = .13f) else Color.Transparent)
                .selectable(current, enabled = routes.pending != output.id, role = Role.RadioButton) {
                    tick()
                    if (current && routes.pending == null && !routes.failed) {
                        dismiss()
                    } else {
                        rejected = !onSelect(output.id)
                        requested = output.id.takeUnless { rejected }
                    }
                }.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(output.kind.icon(), null, tint = Color.White)
                Text(output.label, Modifier.weight(1f), color = Color.White, fontSize = 16.sp)
                if (current) Icon(Icons.Rounded.Check, null, tint = Color.White)
                if (routes.pending == output.id) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
            }
        }
    }
}

@Composable
internal fun CallSurface(
    look: DotAppearance, status: String, incoming: Boolean = false, connected: Boolean = false,
    outputError: Boolean = false, picker: (@Composable () -> Unit)? = null,
    controls: @Composable RowScope.() -> Unit,
) {
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    // Mirror the larger inset so a side cutout or navigation bar cannot move End off centre.
    val side = maxOf(insets.calculateLeftPadding(direction), insets.calculateRightPadding(direction)) + 12.dp
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
        Color(0xFF252A37), Color(0xFF252D40), Color(0xFF252A37))))
        .padding(horizontal = side).padding(top = insets.calculateTopPadding(),
            bottom = insets.calculateBottomPadding()), contentAlignment = Alignment.Center) {
        val titleOffset = maxHeight * .10f
        val compact = maxHeight < 480.dp
        val pickerNeedsSpace = picker != null && maxHeight < 640.dp
        // Centre the 80 dp buttons near 76% of the usable height. The label sits below them.
        val belowControls = (maxHeight * .24f - 66.dp).coerceAtLeast(8.dp)
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth()
            .padding(bottom = belowControls), horizontalAlignment = Alignment.CenterHorizontally) {
            key(picker != null) {
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!pickerNeedsSpace) {
                        if (!compact) Spacer(Modifier.height(titleOffset))
                        Text(status, Modifier.semantics {
                            if (!incoming && !connected) liveRegion = LiveRegionMode.Polite
                        }, color = Color(0xFFB0B4BE), fontSize = if (compact) 18.sp else 21.sp,
                            lineHeight = 26.sp, fontWeight = FontWeight.Medium,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.Center)
                        Text(look.displayName, Modifier.padding(top = 3.dp), color = Color.White,
                            fontWeight = FontWeight.SemiBold, fontSize = if (compact) 26.sp else 34.sp,
                            lineHeight = 41.sp, textAlign = TextAlign.Center)
                        if (outputError) Text("Output unavailable. Try again.", Modifier.padding(top = 10.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite }, color = Color.White)
                    }
                    if (picker != null) {
                        if (!pickerNeedsSpace) Spacer(Modifier.height(24.dp))
                        picker()
                    }
                }
            }
            // These are fixed physical positions even with a right-to-left system locale.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, content = controls)
            }
        }
    }
}

private val rim = Brush.verticalGradient(listOf(
    Color.White.copy(.4f), Color.White.copy(.08f), Color.Black.copy(.12f), Color.White.copy(.35f)
))

@Composable
internal fun RowScope.CallControl(
    label: String, icon: ImageVector, active: Boolean = false, enabled: Boolean = true,
    danger: Boolean = false, answer: Boolean = false, description: String? = null,
    toggle: Boolean = false, pending: Boolean = false, press: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val tick = rememberChatTick()
    val color = when {
        danger -> Color(0xFFDB090F)
        answer -> Color(0xFF12975A)
        active -> Color.White
        else -> Color(0xFF42495A)
    }
    val tint = if (active) Color(0xFF242937) else Color.White
    val action = if (toggle) Modifier.toggleable(value = active, enabled = enabled, role = Role.Switch) {
        tick()
        press()
    } else Modifier.clickable(enabled = enabled, role = Role.Button) {
        if (danger) haptics.performHapticFeedback(HapticFeedbackType.LongPress) else tick()
        press()
    }
    Column(Modifier.weight(1f).clip(RoundedCornerShape(30.dp)).then(action)
        .semantics {
            if (description != null) {
                contentDescription = description
                selected = active
            }
        }, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.widthIn(max = 80.dp).fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
            Box(Modifier.fillMaxSize().background(color, CircleShape).border(1.dp, rim, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(if (danger || answer) 36.dp else 32.dp),
                    tint = tint.copy(alpha = if (enabled || pending) 1f else .58f))
                if (pending) CircularProgressIndicator(Modifier.fillMaxSize().padding(3.dp),
                    color = tint, strokeWidth = 2.dp)
            }
            if (description != null && enabled) {
                Icon(if (active) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp, null,
                    Modifier.align(Alignment.TopEnd).padding(1.dp).size(22.dp)
                        .background(Color(0xFF42495A), CircleShape).padding(2.dp), tint = Color.White)
            }
        }
        Text(label, Modifier.padding(top = 7.dp), color = Color.White.copy(if (enabled || pending) 1f else .66f),
            fontSize = 15.sp, lineHeight = 19.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center)
    }
}
