package app.dotshermes.places

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.dotshermes.ui.chat.rememberChatTick
import app.dotshermes.ui.theme.*

// A second, one-time reminder. Never edit the source schedule or a message monitor.
@Composable
internal fun ArrivalActions(
    title: String, description: String = "", checkin: String = "", enabled: Boolean = true,
    onSaved: () -> Unit,
) {
    val app = LocalContext.current.applicationContext
    val tick = rememberChatTick()
    val accent = LocalDotPalette.current.deep.readableAccent(Ink.dark)
    var menu by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<PlaceCommand?>(null) }
    val ready = enabled && title.isNotBlank() && selected == null
    fun choose(place: String) {
        if (!ready || selected != null) return
        tick()
        menu = false
        selected = PlaceCommand(place, task = title.trim(), description = description, checkin = checkin)
    }
    Surface(shape = RoundedCornerShape(24.dp), color = accent.copy(alpha = .08f),
        border = BorderStroke(1.dp, accent.copy(alpha = .3f))) {
        Row(Modifier.width(IntrinsicSize.Max), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { choose("home") }, enabled = ready, modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = accent)) {
                Icon(Icons.Outlined.Home, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("When I get home")
            }
            VerticalDivider(Modifier.height(22.dp), color = accent.copy(alpha = .28f))
            Box {
                IconButton(onClick = { tick(); menu = true }, enabled = ready,
                    colors = IconButtonDefaults.iconButtonColors(contentColor = accent)) {
                    Icon(Icons.Outlined.ExpandMore, "Other arrival places")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("When I reach work") }, onClick = { choose("work") })
                    for (name in remember { Places(app).names() }) {
                        if (name != "home" && name != "work") DropdownMenuItem(
                            text = { Text("When I reach ${name.replaceFirstChar { it.uppercase() }}") },
                            onClick = { choose(name) })
                    }
                    DropdownMenuItem(text = { Text("Choose another place…") }, onClick = { choose("a location") })
                }
            }
        }
    }
    selected?.let { command ->
        PlaceDialog(command, quickArrival = true, onSaved = {
            selected = null
            onSaved()
        }) { selected = null }
    }
}
