package app.dotshermes.ui.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dotshermes.R
import app.dotshermes.ui.chat.ChatDoodles
import app.dotshermes.ui.theme.*

@Composable
internal fun DoodlePicker(current: DoodleDensity, onSelect: (DoodleDensity) -> Unit) {
    val accent = LocalDotPalette.current.deep
    Text(stringResource(R.string.doodles_label), Modifier.padding(start = 16.dp, top = 14.dp),
        style = MaterialTheme.typography.bodyLarge, color = Ink.Primary)
    Row(Modifier.fillMaxWidth().selectableGroup().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DoodleDensity.entries.forEach { option ->
            val selected = current == option
            val corners = RoundedCornerShape(12.dp)
            Column(
                Modifier.weight(1f).clip(corners)
                    .selectable(selected, role = Role.RadioButton) { onSelect(option) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.height(60.dp).fillMaxWidth().clip(corners).background(Ink.Surface)
                    .border(if (selected) 2.dp else 1.dp, if (selected) accent else Ink.Separator, corners)) {
                    ChatDoodles(option, thumbnail = true)
                    if (selected) {
                        Icon(Icons.Rounded.Check, null, Modifier.align(Alignment.BottomEnd).padding(6.dp)
                            .size(20.dp).background(accent, CircleShape).padding(3.dp), tint = accent.onAccent())
                    }
                }
                Text(stringResource(option.label), color = if (selected) accent else Ink.Primary,
                    style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

internal val hueStops = (0..6).map { Color.hsv(60f * it, 1f, 1f) }

@Composable
internal fun AccentPicker(current: DotPalette, onSelect: (DotPalette) -> Unit) {
    var editing by rememberSaveable(current.id) { mutableStateOf(false) }
    val custom = current.custom
    val editor = stringResource(R.string.color_editor)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.accent_color), Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge, color = Ink.Primary)
        Row(Modifier.heightIn(min = 48.dp).clip(CircleShape)
            .clickable(role = Role.Button) { editing = true }
            .semantics { contentDescription = editor }
            .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Box(Modifier.size(22.dp).background(Brush.sweepGradient(hueStops), CircleShape)
                .padding(3.dp).background(Ink.Raised, CircleShape).padding(2.dp)
                .background(if (custom) current.base else Ink.Raised, CircleShape))
            Text(if (custom) current.id else stringResource(R.string.color_custom),
                style = MaterialTheme.typography.labelLarge, color = LocalDotPalette.current.deep)
        }
    }
    Row(Modifier.fillMaxWidth().selectableGroup().padding(start = 8.dp, end = 8.dp, bottom = 10.dp)) {
        DotPalettes.all.forEach { option ->
            val selected = option.id == current.id
            val label = stringResource(option.name)
            Box(Modifier.weight(1f).height(48.dp).clip(CircleShape)
                .selectable(selected, role = Role.RadioButton) { onSelect(option) }
                .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(44.dp).border(2.dp, if (selected) option.base else Color.Transparent, CircleShape)
                    .padding(5.dp).background(Brush.radialGradient(listOf(
                        lerp(option.base, Color.White, .4f), option.base, option.deep)), CircleShape),
                    contentAlignment = Alignment.Center) {
                    if (selected) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = option.onBase)
                }
            }
        }
    }
    if (editing) CustomColorDialog(current.base, onDismiss = { editing = false }) {
        editing = false
        onSelect(it)
    }
}
