package app.dotshermes.voice

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.chat.rememberChatTick
import app.dotshermes.ui.displayName
import app.dotshermes.ui.theme.onAccent

@Composable
internal fun GuidedCallSurface(
    look: DotAppearance, status: String, outputError: Boolean, guide: CallGuide,
    onShare: () -> Unit, onStopShare: () -> Unit, onBackToScreen: () -> Unit,
    controls: @Composable RowScope.() -> Unit,
) {
    val night = Color(0xFF0D0F16)
    val fill = Brush.verticalGradient(listOf(look.palette.base.copy(alpha = .28f).compositeOver(night), night))
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val dir = LocalLayoutDirection.current
    val sides = maxOf(insets.calculateLeftPadding(dir), insets.calculateRightPadding(dir)) + 12.dp
    val chat = guide.showChat
    val tick = rememberChatTick()
    val focus = LocalFocusManager.current
    val error = guide.error ?: if (outputError) "Output unavailable. Try again." else null

    BoxWithConstraints(Modifier.fillMaxSize().background(fill).padding(horizontal = sides)
        .padding(top = insets.calculateTopPadding() + 8.dp, bottom = insets.calculateBottomPadding()),
        contentAlignment = Alignment.Center) {
        // Leave the same space below End as a regular call, fitting chat input in that space.
        // A landscape keyboard may leave less than one row. Let the content scroll then.
        val height = maxOf(maxHeight, 352.dp)
        val small = height < 490.dp
        val diameter = if (small) 52.dp else 80.dp
        val footer = maxOf(if (chat) 67.dp else 8.dp, height * .24f - 66.dp)
        val scroll = if (maxHeight < height) Modifier.verticalScroll(rememberScrollState()) else Modifier
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth().then(scroll).height(height),
            horizontalAlignment = Alignment.CenterHorizontally) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val room = maxHeight
                val limit = minOf(300.dp, maxWidth * .72f).coerceAtLeast(50.dp)
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    val font = LocalDensity.current.fontScale
                    val cramped = room < (154 * font).dp
                    if (chat) {
                        val side = when {
                            cramped -> 46.dp
                            room < 315.dp -> 67.dp
                            else -> minOf(120.dp, room * .28f)
                        }
                        if (!cramped) Spacer(Modifier.height(if (room < 350.dp) 6.dp else 17.dp))
                        CallPortrait(look, side, true)
                        if (!cramped) {
                            Text(look.displayName, Modifier.padding(top = 5.dp), fontSize = if (room < 315.dp) 21.sp else 28.sp,
                                fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(Icons.Rounded.Call, null, Modifier.size(15.dp), tint = Color(0xFF82DFAD))
                                Text(if (guide.sharing) "Sharing paused · $status" else status, fontSize = 15.sp, color = Color(0xFFD7E2F0), maxLines = 1)
                            }
                        }
                        CallTranscript(guide, look, Modifier.weight(1f))
                    } else {
                        val minimum = with(LocalDensity.current) { 105.sp.toDp() }
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            if (!cramped) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (guide.sharing) Icons.Rounded.Cast else Icons.Rounded.Call, null,
                                        Modifier.size(16.dp), tint = Color.White.copy(.75f))
                                    Text(if (guide.sharing) "Sharing paused" else "Audio call",
                                        color = Color.White.copy(.8f), fontSize = 15.sp)
                                }
                                Spacer(Modifier.height(14.dp))
                            }
                            CallPortrait(look, (room - minimum - 60.dp).coerceIn(50.dp, limit), true)
                            Text(look.displayName, Modifier.padding(top = 8.dp), color = Color.White, fontSize = if (small) 24.sp else 36.sp,
                                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(status, color = Color.White.copy(.8f), fontSize = 18.sp)
                        }
                    }
                }
                IconButton(onClick = {
                    tick()
                    focus.clearFocus()
                    guide.showChat = !chat
                }, modifier = Modifier.align(Alignment.TopStart).padding(5.dp).background(Color.White.copy(.09f), CircleShape)) {
                    Icon(if (chat) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.ChatBubbleOutline,
                        if (chat) "Hide chat" else "Show chat", tint = Color.White)
                }
                IconToggleButton(checked = guide.captions, onCheckedChange = {
                    tick()
                    guide.toggleCaptions()
                }, modifier = Modifier.align(Alignment.TopEnd).padding(5.dp)
                    .background(if (guide.captions) look.palette.light else Color.White.copy(.09f), CircleShape)) {
                    Icon(Icons.Rounded.ClosedCaption, "Show floating instructions",
                        tint = if (guide.captions) night else Color.White)
                }
            }
            if (!error.isNullOrBlank()) Text(error, Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                .heightIn(max = if (small) 45.dp else 68.dp).verticalScroll(rememberScrollState())
                .semantics { liveRegion = LiveRegionMode.Polite }, color = Color(0xFFFFC8C9),
                fontSize = 15.sp, textAlign = TextAlign.Center)
            ShareActions(guide.sharing, look.palette.light,
                onShare = { focus.clearFocus(); onShare() },
                onStop = { focus.clearFocus(); onStopShare() },
                onBack = { focus.clearFocus(); onBackToScreen() })
            Spacer(Modifier.height(if (small) 6.dp else 16.dp))
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, LocalCallDiameter provides diameter) {
                Row(Modifier.fillMaxWidth(), content = controls)
            }
            Box(Modifier.height(footer).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (chat) CallComposer(look, guide)
            }
        }
    }
}

@Composable
private fun ShareActions(sharing: Boolean, light: Color, onShare: () -> Unit, onStop: () -> Unit, onBack: () -> Unit) {
    val tick = rememberChatTick()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth / LocalDensity.current.fontScale < 320.dp
        Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 12.dp)) {
            val padding = PaddingValues(horizontal = if (compact) 10.dp else 18.dp, vertical = 10.dp)
            Button(onClick = { tick(); if (sharing) onBack() else onShare() },
                colors = ButtonDefaults.buttonColors(containerColor = light, contentColor = Color(0xFF10223C)),
                contentPadding = padding, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(if (sharing) Icons.AutoMirrored.Rounded.ArrowBack else Icons.AutoMirrored.Rounded.ScreenShare, null, Modifier.size(20.dp))
                Spacer(Modifier.width(7.dp))
                Text(if (!sharing) "Share screen" else if (compact) "Return" else "Back to screen",
                    fontSize = 16.sp, maxLines = 1)
            }
            if (sharing) Button(onClick = { tick(); onStop() },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0x21FFA6B0), contentColor = Color(0xFFFFBEC0)),
                contentPadding = padding, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Stop sharing", fontSize = 16.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun CallTranscript(guide: CallGuide, look: DotAppearance, modifier: Modifier) {
    val lines = guide.messages
    if (lines.isEmpty()) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text("Speak or type a message", color = Color.White.copy(.7f), fontSize = 16.sp)
        }
        return
    }
    // Reverse layout anchors the newest line at the bottom as its transcript grows.
    val state = rememberLazyListState()
    val hint = guide.hint
    LazyColumn(modifier.fillMaxWidth(), state = state, reverseLayout = true,
        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)) {
        items(lines.size) { i ->
            val line = lines[lines.lastIndex - i]
            val color = if (line.mine) look.palette.deep else Color.White.copy(.09f)
            val shape = RoundedCornerShape(22.dp, 22.dp, if (line.mine) 6.dp else 22.dp, if (line.mine) 22.dp else 6.dp)
            Box(Modifier.fillMaxWidth(), contentAlignment = if (line.mine) Alignment.CenterEnd else Alignment.CenterStart) {
                Column(Modifier.widthIn(max = 316.dp).background(color, shape).padding(horizontal = 16.dp, vertical = 12.dp)) {
                    if (line.instruction || (!line.mine && hint != null && line.text.startsWith(hint.title))) {
                        Row(Modifier.padding(bottom = 5.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.GraphicEq, null, Modifier.size(20.dp), tint = look.palette.light)
                            Text("On screen", color = look.palette.light, fontSize = 14.sp)
                        }
                    }
                    Text(line.text, color = if (line.mine) color.onAccent() else Color.White, fontSize = 17.sp, lineHeight = 23.sp)
                }
            }
        }
    }
}

@Composable
private fun CallComposer(look: DotAppearance, guide: CallGuide) {
    val tick = rememberChatTick()
    val submit: () -> Unit = {
        val text = guide.draft.trim()
        if (text.isNotBlank() && guide.sendText(text)) {
            guide.draft = ""
            tick()
        }
    }
    Row(Modifier.padding(horizontal = 7.dp).fillMaxWidth().clip(CircleShape)
        .background(Color.White.copy(.075f)).border(1.dp, Color.White.copy(.14f), CircleShape)
        .padding(start = 15.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Icon(Icons.Rounded.ChatBubbleOutline, null, Modifier.size(20.dp), tint = Color.White.copy(.72f))
        BasicTextField(guide.draft, { if (it.length <= 1200) guide.draft = it },
            Modifier.weight(1f).semantics { contentDescription = "Message ${look.displayName}" },
            singleLine = true, textStyle = TextStyle(color = Color.White, fontSize = 17.sp),
            cursorBrush = SolidColor(look.palette.light), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }),
            decorationBox = { inner ->
                if (guide.draft.isEmpty()) Text("Message ${look.displayName}", maxLines = 1,
                    overflow = TextOverflow.Ellipsis, fontSize = 17.sp, color = Color.White.copy(.67f))
                inner()
            })
        val enabled = guide.draft.isNotBlank()
        IconButton(onClick = submit, enabled = enabled,
            modifier = Modifier.size(46.dp).background(if (enabled) look.palette.deep else Color.White.copy(.08f), CircleShape)) {
            Icon(Icons.Rounded.ArrowUpward, "Send", tint = if (enabled) look.palette.deep.onAccent() else Color.White.copy(.68f))
        }
    }
}
