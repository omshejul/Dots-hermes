package app.dotshermes.voice

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.SecureFlagPolicy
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
import app.dotshermes.ui.components.PortraitViewer
import app.dotshermes.ui.displayName
import app.dotshermes.ui.dot.ClayDot
import app.dotshermes.ui.dot.DotMood
import app.dotshermes.ui.dot.HairStyle
import app.dotshermes.ui.dot.LocalHairStyle

@Composable
internal fun ActiveCallScreen(
    look: DotAppearance, state: String?, elapsed: Long, muted: Boolean, routes: CallRoutes,
    onMute: () -> Unit, onEnd: () -> Unit, onSelect: (Int) -> Boolean,
    guide: CallGuide? = null, onShare: () -> Unit = {}, onStopShare: () -> Unit = {},
    onBackToScreen: () -> Unit = {},
) {
    val connected = state == null
    val controlsEnabled = connected || state == CALL_CONNECTING
    // VoiceCall reports ready only after the microphone and playback track have started.
    val confirm = rememberChatConfirm()
    LaunchedEffect(connected) { if (connected) confirm() }
    val active = routes.active
    val hasPicker = routes.outputs.size > 2
    // Keep the picker open across connection, but close it on failure or headset removal.
    var choosing by remember(controlsEnabled, hasPicker) { mutableStateOf(false) }
    var rejected by remember(controlsEnabled, routes.outputs, active) { mutableStateOf(false) }
    val time = "%02d:%02d".format(elapsed / 60, elapsed % 60)
    val status = when {
        connected && muted -> "$time  ·  Muted"
        connected -> time
        state == CALL_CONNECTING && muted -> "$state  ·  Muted"
        elapsed > 0 -> "$state  ·  $time"
        else -> state.orEmpty()
    }
    val outputError = controlsEnabled && !choosing && (routes.failed || rejected)
    val controls: @Composable RowScope.() -> Unit = {
        if (hasPicker) {
            val label = when (active?.kind) {
                OutputKind.Phone -> "Phone"
                OutputKind.Speaker -> "Speaker"
                OutputKind.Wired -> "Headset"
                OutputKind.Bluetooth -> "Bluetooth"
                else -> "Audio"
            }
            CallControl(label, active?.kind.icon(), active = choosing, enabled = controlsEnabled,
                description = "Audio output, " + (active?.label ?: "System default"),
                menu = { if (choosing) OutputPicker(routes, onSelect) { choosing = false } }) { choosing = true }
        } else {
            // Use actual device IDs. On some phones plugging in a headset replaces the earpiece.
            val speaker = routes.outputs.singleOrNull { it.kind == OutputKind.Speaker }
            val speakerOn = active?.kind == OutputKind.Speaker
            val other = routes.outputs.singleOrNull { it.kind != OutputKind.Speaker }
            val target = if (speakerOn) other else speaker
            CallControl("Speaker", Icons.AutoMirrored.Rounded.VolumeUp, active = speakerOn, toggle = true,
                enabled = controlsEnabled && speaker != null && other != null && routes.pending == null,
                pending = connected && routes.pending != null) {
                if (target != null) rejected = !onSelect(target.id)
            }
        }
        CallControl("End", Icons.Rounded.CallEnd, danger = true, press = onEnd)
        CallControl(if (muted) "Unmute" else "Mute", Icons.Rounded.MicOff,
            active = muted, toggle = true, enabled = controlsEnabled, press = onMute)
    }
    CompositionLocalProvider(LocalHairStyle provides remember { HairStyle.current() }) {
        if (connected && guide?.available == true) {
            GuidedCallSurface(look, status, outputError, guide, onShare, onStopShare, onBackToScreen, controls)
        } else {
            CallSurface(look, status, connected = connected, outputError = outputError, controls = controls)
        }
    }
}

@Composable
internal fun CallPortrait(look: DotAppearance, diameter: Dp, connected: Boolean, interactive: Boolean = true) {
    var open by remember { mutableStateOf(false) }
    var visit by remember { mutableIntStateOf(0) }
    val action = if (interactive) Modifier.clip(CircleShape).clickable(
        onClickLabel = "View portrait", role = Role.Button
    ) { open = true }.semantics { contentDescription = "View ${look.displayName} portrait" } else Modifier
    Box(Modifier.size(diameter).then(action).border(1.dp, Color.White.copy(.09f), CircleShape)
        .background(Color.White.copy(.035f), CircleShape), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize(.86f).background(Color.White.copy(.07f), CircleShape))
        ClayDot(look.palette, Modifier.fillMaxSize(.74f),
            if (connected) DotMood.Listening else DotMood.Idle, look.accessory, species = look.species,
            animatePortrait = android.animation.ValueAnimator.areAnimatorsEnabled())
    }
    if (open) PortraitViewer(look, visit) { open = false; visit++ }
}

private fun OutputKind?.icon() = when (this) {
    OutputKind.Speaker -> Icons.AutoMirrored.Rounded.VolumeUp
    OutputKind.Phone -> Icons.Rounded.PhoneAndroid
    OutputKind.Wired -> Icons.Rounded.Headset
    OutputKind.Bluetooth -> Icons.Rounded.BluetoothAudio
    else -> Icons.Rounded.SpeakerGroup
}

@Composable
private fun BoxScope.OutputPicker(routes: CallRoutes, onSelect: (Int) -> Boolean, dismiss: () -> Unit) {
    val tick = rememberChatTick()
    var requested by remember { mutableStateOf<Int?>(null) }
    var rejected by remember { mutableStateOf(false) }
    // Keep the picker open until Android confirms the route. CallAudio owns the deadline
    // so closing this view cannot forget a pending switch or extend the timeout.
    LaunchedEffect(requested, routes.active, routes.failed) {
        if (routes.failed) requested = null
        else if (requested != null && routes.active?.id == requested) dismiss()
    }
    // The popup belongs to the output circle. Its height is bounded by the room above
    // that button so extra routes scroll without covering the call controls.
    val density = LocalDensity.current
    var room by remember { mutableStateOf(0.dp) }
    Box(Modifier.matchParentSize().onGloballyPositioned { coordinates ->
        room = with(density) { (coordinates.boundsInWindow().top.toDp() - 60.dp).coerceAtLeast(96.dp) }
    }) {
        if (room > 0.dp) DropdownMenu(
            expanded = true, onDismissRequest = dismiss, offset = DpOffset(0.dp, (-10).dp),
            modifier = Modifier.width(244.dp).heightIn(max = room),
            properties = PopupProperties(focusable = true, securePolicy = SecureFlagPolicy.SecureOn),
            shape = RoundedCornerShape(22.dp), containerColor = Color(0xFF2D3342),
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Audio output", Modifier.weight(1f), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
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
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp).heightIn(min = 50.dp).clip(RoundedCornerShape(16.dp))
                    .background(if (current) Color.White.copy(alpha = .13f) else Color.Transparent)
                    .selectable(current, enabled = routes.pending != output.id, role = Role.RadioButton) {
                        tick()
                        if (current && routes.pending == null && !routes.failed) {
                            dismiss()
                        } else {
                            rejected = !onSelect(output.id)
                            requested = output.id.takeUnless { rejected }
                        }
                    }.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(output.kind.icon(), null, tint = Color.White)
                    Text(output.label, Modifier.weight(1f), color = Color.White, fontSize = 16.sp)
                    if (current) Icon(Icons.Rounded.Check, null, tint = Color.White)
                    if (routes.pending == output.id) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                }
            }
        }
    }
}

@Composable
internal fun CallSurface(
    look: DotAppearance, status: String, incoming: Boolean = false, connected: Boolean = false,
    outputError: Boolean = false,
    controls: @Composable RowScope.() -> Unit,
) {
    val accent = look.palette.base
    val night = Color(0xFF0D0F16)
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    // Mirror the larger inset so a side cutout or navigation bar cannot move End off centre.
    val side = maxOf(insets.calculateLeftPadding(direction), insets.calculateRightPadding(direction)) + 12.dp
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
        accent.copy(alpha = .28f).compositeOver(night), night)))
        .padding(horizontal = side).padding(top = insets.calculateTopPadding() + 8.dp,
            bottom = insets.calculateBottomPadding()), contentAlignment = Alignment.Center) {
        val compact = maxHeight < 480.dp
        // The circle centre sits about three quarters down the usable screen.
        val belowControls = (maxHeight * .24f - 66.dp).coerceAtLeast(8.dp)
        val typeSpace = with(LocalDensity.current) { 108.sp.toDp() }
        val portraitSpace = (maxHeight - belowControls - 182.dp - typeSpace).coerceAtLeast(88.dp)
        val diameter = minOf(maxWidth * .78f, maxHeight * .42f, 300.dp, portraitSpace)
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(bottom = belowControls),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                val title = if (incoming) "Reminder" else "Audio call"
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Rounded.Call, null, Modifier.size(16.dp), tint = Color.White.copy(alpha = .75f))
                    Text(title, color = Color.White.copy(alpha = .8f), fontSize = 15.sp)
                }
                Spacer(Modifier.height(if (compact) 6.dp else 20.dp))
                if (!compact) {
                    CallPortrait(look, diameter, connected, interactive = !incoming)
                    Spacer(Modifier.height(18.dp))
                }
                Text(look.displayName, color = Color.White, fontWeight = FontWeight.SemiBold,
                    fontSize = if (compact) 26.sp else 36.sp, lineHeight = 41.sp, textAlign = TextAlign.Center)
                Text(status, Modifier.padding(top = 6.dp).semantics {
                    if (!incoming && !connected) liveRegion = LiveRegionMode.Polite
                }, color = Color.White.copy(.8f), fontSize = 18.sp,
                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.Center)
                if (outputError) Text("Output unavailable. Try again.", Modifier.padding(top = 10.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }, color = Color.White)
            }
            // These are fixed physical positions even with a right-to-left system locale.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, content = controls)
            }
        }
    }
}

internal val LocalCallDiameter = staticCompositionLocalOf { 80.dp }

private val rim = Brush.verticalGradient(listOf(
    Color.White.copy(.4f), Color.White.copy(.08f), Color.Black.copy(.12f), Color.White.copy(.35f)
))

@Composable
internal fun RowScope.CallControl(
    label: String, icon: ImageVector, active: Boolean = false, enabled: Boolean = true,
    danger: Boolean = false, answer: Boolean = false, description: String? = null,
    toggle: Boolean = false, pending: Boolean = false,
    menu: (@Composable BoxScope.() -> Unit)? = null, press: () -> Unit,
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
    // The caption is tappable too. Keep the pressed and focus feedback inside the disc.
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    val fill = when {
        !enabled -> color
        pressed -> tint.copy(alpha = .22f).compositeOver(color)
        focused || hovered -> tint.copy(alpha = .13f).compositeOver(color)
        else -> color
    }
    val action = if (toggle) Modifier.toggleable(value = active, enabled = enabled, role = Role.Switch,
        interactionSource = interactions, indication = null) {
        tick()
        press()
    } else Modifier.clickable(enabled = enabled, role = Role.Button, interactionSource = interactions, indication = null) {
        if (danger) haptics.performHapticFeedback(HapticFeedbackType.LongPress) else tick()
        press()
    }
    Column(Modifier.weight(1f).then(action)
        .semantics {
            if (description != null) {
                contentDescription = description
                selected = active
            }
        }, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.widthIn(max = LocalCallDiameter.current).fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
            Box(Modifier.fillMaxSize().background(fill, CircleShape).border(1.dp, rim, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(if (danger || answer) 36.dp else 32.dp),
                    tint = tint.copy(alpha = if (enabled || pending) 1f else .58f))
                if (pending) CircularProgressIndicator(Modifier.fillMaxSize().padding(3.dp),
                    color = tint, strokeWidth = 2.dp)
            }
            menu?.invoke(this)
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
