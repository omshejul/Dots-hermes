package app.dotshermes.voice

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.chat.rememberChatTick
import app.dotshermes.ui.displayName
import app.dotshermes.ui.dot.ClayDot
import app.dotshermes.ui.dot.DotMood

@Composable
internal fun ActiveCallScreen(
    look: DotAppearance, state: String?, elapsed: Long, muted: Boolean, routes: CallRoutes,
    onMute: () -> Unit, onEnd: () -> Unit, onSelect: (Int) -> Boolean,
) {
    val connected = state == null
    val active = routes.active
    var choosing by remember(connected) { mutableStateOf(false) }
    BackHandler(choosing) { choosing = false }
    val time = "%02d:%02d".format(elapsed / 60, elapsed % 60)
    val status = when {
        connected && muted -> "$time  ·  Muted"
        connected -> time
        elapsed > 0 -> "$state  ·  $time"
        else -> state.orEmpty()
    }
    CallSurface(look, status, connected = connected,
        picker = if (!choosing) null else { { OutputPicker(routes, onSelect) { choosing = false } } }) {
        CallControl(if (muted) "Unmute" else "Mute", if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
            active = muted, enabled = connected, press = onMute)
        CallControl("End", Icons.Rounded.CallEnd, danger = true, press = onEnd)
        val label = when (active?.kind) {
            OutputKind.Phone -> "Phone"
            OutputKind.Speaker -> "Speaker"
            OutputKind.Wired -> "Headset"
            OutputKind.Bluetooth -> "Bluetooth"
            else -> "Audio"
        }
        CallControl(label, active?.kind.icon(), active = choosing,
            enabled = connected && (routes.outputs.isNotEmpty() || choosing),
            description = "Audio output, " + (active?.label ?: "System default")) { choosing = !choosing }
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
    picker: (@Composable () -> Unit)? = null,
    controls: @Composable RowScope.() -> Unit,
) {
    val accent = look.palette.base
    val night = Color(0xFF0D0F16)
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    // Mirror the larger inset so a side cutout or navigation bar cannot move End off centre.
    val side = maxOf(insets.calculateLeftPadding(direction), insets.calculateRightPadding(direction)) + 8.dp
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
        accent.copy(alpha = .28f).compositeOver(night), night)))
        .padding(horizontal = side).padding(top = insets.calculateTopPadding() + 8.dp,
            bottom = insets.calculateBottomPadding() + 16.dp), contentAlignment = Alignment.Center) {
        val compact = maxHeight < 480.dp
        val diameter = minOf(maxWidth * .78f, maxHeight * .42f, 300.dp)
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            key(picker != null) {
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    if (picker != null) picker() else {
                        val title = if (incoming) "Reminder" else "Audio call"
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.Call, null, Modifier.size(16.dp), tint = Color.White.copy(alpha = .75f))
                            Text(title, color = Color.White.copy(alpha = .8f), fontSize = 15.sp)
                        }
                        Spacer(Modifier.height(if (compact) 6.dp else 20.dp))
                        if (!compact) {
                            Box(Modifier.size(diameter).border(1.dp, Color.White.copy(.09f), CircleShape)
                                .background(Color.White.copy(.035f), CircleShape), contentAlignment = Alignment.Center) {
                                Box(Modifier.fillMaxSize(.86f).background(Color.White.copy(.07f), CircleShape))
                                ClayDot(look.palette, Modifier.fillMaxSize(.74f),
                                    if (connected) DotMood.Listening else DotMood.Idle, look.accessory,
                                    species = look.species,
                                    animatePortrait = android.animation.ValueAnimator.areAnimatorsEnabled())
                            }
                            Spacer(Modifier.height(18.dp))
                        }
                        Text(look.displayName, color = Color.White, fontWeight = FontWeight.SemiBold,
                            fontSize = if (compact) 26.sp else 36.sp, lineHeight = 41.sp, textAlign = TextAlign.Center)
                        Text(status, Modifier.padding(top = 6.dp).semantics {
                            if (!incoming && !connected) liveRegion = LiveRegionMode.Polite
                        }, color = Color.White.copy(.8f), fontSize = 18.sp,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.Center)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, content = controls)
        }
    }
}

@Composable
internal fun RowScope.CallControl(
    label: String, icon: ImageVector, active: Boolean = false, enabled: Boolean = true,
    danger: Boolean = false, answer: Boolean = false, description: String? = null, press: () -> Unit,
) {
    val tick = rememberChatTick()
    val color = when {
        danger -> Color(0xFFE73848)
        answer -> Color(0xFF12975A)
        active -> Color.White
        else -> Color.White.copy(alpha = .14f)
    }
    Column(Modifier.weight(1f).clip(RoundedCornerShape(30.dp))
        .clickable(enabled = enabled, role = Role.Button) { tick(); press() }
        .semantics {
            if (active) selected = true
            if (description != null) contentDescription = description
        }, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(76.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(if (danger || answer) 76.dp else 64.dp).background(color, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(if (danger || answer) 34.dp else 27.dp), tint = when {
                    !enabled -> Color.White.copy(.45f)
                    active -> Color.Black
                    else -> Color.White
                })
            }
            if (description != null && enabled) {
                Icon(if (active) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp, null,
                    Modifier.align(Alignment.TopEnd).padding(4.dp).size(21.dp)
                        .background(Color(0xFF424653), CircleShape).padding(2.dp), tint = Color.White)
            }
        }
        Text(label, Modifier.padding(top = 8.dp), color = Color.White.copy(if (enabled) 1f else .52f),
            fontSize = 14.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center)
    }
}
