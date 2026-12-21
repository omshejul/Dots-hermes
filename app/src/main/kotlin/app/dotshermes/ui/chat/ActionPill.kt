package app.dotshermes.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.ui.theme.Ink
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActionPill(row: ChatRow.Action) {
    var expanded by remember(row.key) { mutableStateOf(false) }
    val muted = if (Ink.dark) Ink.Secondary else Color(0xFF67676F)
    Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.clickable(role = Role.Button, onClickLabel = "Show details") { expanded = true }
            .heightIn(min = 40.dp).padding(vertical = 3.dp), contentAlignment = Alignment.Center) {
            Text(row.record.label, color = muted, fontSize = 12.sp, lineHeight = 16.sp,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.background(if (Ink.dark) Color(0xFF17171B) else Color(0xFFF7F7F9), CircleShape)
                    .padding(horizontal = 10.dp, vertical = 3.dp))
        }
    }
    if (expanded) {
        ModalBottomSheet(onDismissRequest = { expanded = false }, containerColor = Ink.Grouped,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = { BottomSheetDefaults.DragHandle(color = Ink.Tertiary) }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 16.dp, bottom = 32.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(row.record.label, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                        color = Ink.Primary)
                    IconButton(onClick = { expanded = false }) {
                        Icon(Icons.Rounded.Close, "Close", tint = Ink.Primary)
                    }
                }
                Text(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.MEDIUM)
                    .format(row.at.atZone(ZoneId.systemDefault())), color = muted,
                    style = MaterialTheme.typography.bodySmall)
                Text(row.record.detail, Modifier.padding(top = 16.dp, end = 8.dp), color = Ink.Primary,
                    style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
