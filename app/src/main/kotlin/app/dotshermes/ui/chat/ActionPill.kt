package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.device.ChangeProgress
import app.dotshermes.ui.theme.Ink
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val changeKey = Regex("action-support-[a-f0-9]{64}")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActionPill(row: ChatRow.Action, readProgress: suspend (String) -> ChangeProgress?) {
    val change = row.record.label == "Change request sent" && changeKey.matches(row.key)
    val support = change || row.record.label == "Problem report sent"
    var expanded by remember(row.key) { mutableStateOf(false) }
    val muted = if (Ink.dark) Ink.Secondary else Color(0xFF67676F)
    Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.clickable(role = Role.Button, onClickLabel = if (change) "Show request progress" else "Show details") { expanded = true }
            .heightIn(min = if (support) 48.dp else 40.dp).padding(vertical = 3.dp), contentAlignment = Alignment.Center) {
            Row(Modifier.background(if (Ink.dark) Color(0xFF17171B) else Color(0xFFF7F7F9), CircleShape)
                .padding(start = 10.dp, end = if (support) 6.dp else 10.dp, top = 3.dp, bottom = 3.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(row.record.label, Modifier.weight(1f, fill = false), color = muted, fontSize = 12.sp, lineHeight = 16.sp,
                    textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (support) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(16.dp), tint = muted)
            }
        }
    }
    if (expanded) {
        ModalBottomSheet(onDismissRequest = { expanded = false }, containerColor = Ink.Grouped,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = { BottomSheetDefaults.DragHandle(color = Ink.Tertiary) }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 16.dp, bottom = 32.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (change) "Change request" else row.record.label, Modifier.weight(1f).semantics { heading() },
                        style = if (support) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
                        color = Ink.Primary)
                    IconButton(onClick = { expanded = false }) {
                        Icon(Icons.Rounded.Close, "Close", tint = Ink.Primary)
                    }
                }
                Text(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.MEDIUM)
                    .format(row.at.atZone(ZoneId.systemDefault())), color = muted,
                    style = MaterialTheme.typography.bodySmall)
                if (change) RequestProgress(row.key, muted, readProgress)
                if (support) Text(if (change) "Your request" else "Report details", Modifier.padding(top = 20.dp),
                    color = muted, style = MaterialTheme.typography.labelMedium)
                Text(row.record.detail, Modifier.padding(top = if (support) 6.dp else 16.dp, end = 8.dp), color = Ink.Primary,
                    style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun RequestProgress(id: String, muted: Color, read: suspend (String) -> ChangeProgress?) {
    var refresh by remember(id) { mutableIntStateOf(0) }
    var checking by remember(id) { mutableStateOf(true) }
    var update by remember(id) { mutableStateOf<ChangeProgress?>(null) }
    LaunchedEffect(id, refresh) {
        update = read(id)
        checking = false
    }
    Row(Modifier.fillMaxWidth().padding(top = 16.dp, end = 8.dp)
        .background(Ink.Surface, MaterialTheme.shapes.large).padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Latest progress", style = MaterialTheme.typography.labelMedium, color = muted)
            Text(when {
                checking -> "Checking…"
                else -> update?.label ?: "Couldn’t load progress"
            }, style = MaterialTheme.typography.titleMedium, color = Ink.Primary)
            if (!checking) {
                val detail = when (val at = update?.at) {
                    null -> if (update == null) "Your request was sent. Refresh to check again."
                        else "No updates yet."
                    else -> DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                        .format(at.atZone(ZoneId.systemDefault()))
                }
                Text(detail, style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
        IconButton(onClick = { checking = true; refresh++ }, enabled = !checking) {
            Icon(Icons.Rounded.Refresh, "Refresh progress", tint = if (checking) muted else Ink.Primary)
        }
    }
}
