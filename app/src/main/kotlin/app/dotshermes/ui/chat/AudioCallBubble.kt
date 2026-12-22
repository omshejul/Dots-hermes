package app.dotshermes.ui.chat

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.data.model.MessageContent
import app.dotshermes.ui.dayLabel
import app.dotshermes.ui.formatTime
import app.dotshermes.ui.rememberToday
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.ui.theme.readableAccent
import java.time.Instant
import java.time.ZoneId

private fun duration(seconds: Int) = when {
    seconds < 60 -> "${seconds}s"
    seconds % 60 == 0 -> "${seconds / 60}m"
    else -> "${seconds / 60}m ${seconds % 60}s"
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun AudioCallBubble(call: MessageContent.AudioCall, endedAt: Instant, onHold: () -> Unit) {
    var expanded by remember(endedAt) { mutableStateOf(false) }
    val tick = rememberChatTick()
    val title = if (call.missed) "Missed audio call" else "Audio call"
    val icon = if (call.missed) Icons.Rounded.CallMissed else Icons.Rounded.Call
    val accent = (if (call.missed) Ink.Danger else LocalDotPalette.current.base).readableAccent(Ink.dark)
    val muted = Ink.Primary.copy(.68f)
    val shape = RoundedCornerShape(24.dp)
    Box(Modifier.clip(shape).combinedClickable(role = Role.Button, onClickLabel = "Show call details",
        onClick = { tick(); expanded = true }, onLongClick = onHold)
        .heightIn(min = 48.dp).padding(2.dp), contentAlignment = Alignment.Center) {
        Row(Modifier.width(IntrinsicSize.Max).shadow(1.dp, shape).background(Ink.Raised, shape).border(1.dp, Ink.Separator, shape)
            .padding(vertical = 9.dp, horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(17.dp), tint = accent)
            Text(title, Modifier.weight(1f), color = if (call.missed) accent else Ink.Primary,
                fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
            if (!call.missed) {
                Text("·", color = muted, fontSize = 13.sp)
                Text(duration(call.seconds), Modifier.width(IntrinsicSize.Max), color = muted, fontSize = 13.sp)
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), tint = muted)
        }
    }
    if (!expanded) return
    ModalBottomSheet(onDismissRequest = { expanded = false }, containerColor = Ink.Raised,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { BottomSheetDefaults.DragHandle(color = Ink.Tertiary) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 16.dp, bottom = 28.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(40.dp).background(accent.copy(.12f), CircleShape), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(20.dp), tint = accent)
                }
                Text(title, Modifier.weight(1f), color = Ink.Primary, fontSize = 21.sp,
                    lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = { tick(); expanded = false }) {
                    Icon(Icons.Rounded.Close, "Close call details", tint = muted)
                }
            }
            val zone = ZoneId.systemDefault()
            val start = endedAt.minusSeconds(call.seconds.toLong())
            val today = rememberToday()
            val first = start.atZone(zone).toLocalDate()
            val last = endedAt.atZone(zone).toLocalDate()
            val from = dayLabel(first, today) + ", " + formatTime(start)
            val until = (if (first == last) "" else dayLabel(last, today) + ", ") + formatTime(endedAt)
            val range = if (call.missed) from else "$from to $until"
            Detail(Icons.Rounded.Schedule, range)
            val direction = if (call.incoming) "Incoming" else "Outgoing"
            Detail(if (call.incoming) Icons.Rounded.SouthWest else Icons.Rounded.NorthEast,
                if (call.missed) direction else "$direction · " + duration(call.seconds))
            Text(call.summary.ifBlank { "No summary available." }, Modifier.padding(top = 16.dp, end = 4.dp),
                color = Ink.Primary, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun Detail(icon: ImageVector, label: String) {
    val tint = Ink.Primary.copy(.68f)
    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, null, Modifier.size(16.dp), tint = tint)
        Text(label, color = tint, style = MaterialTheme.typography.bodyMedium)
    }
}
