package app.dotshermes.ui.agent

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import kotlin.math.sin

@Composable
internal fun rememberSettingsEntrance(): State<Float> {
    val clock = remember { Animatable(0f) }
    LaunchedEffect(clock) { clock.animateTo(808f, tween(808, easing = LinearEasing)) }
    return clock.asState()
}

private fun Float.reveal(start: Int, duration: Int): Float {
    val left = 1f - ((this - start) / duration).coerceIn(0f, 1f)
    return 1f - left * left * left * left
}

internal fun Modifier.settingsEntrance(clock: State<Float>, group: Int) = graphicsLayer {
    val name = group == -1
    val k = if (name) clock.value.reveal(132, 400) else clock.value.reveal(96 + group * 51, 559)
    alpha = k
    translationY = (1f - k) * (if (name) 13.dp else 40.dp).toPx()
}

@Composable
internal fun RowScope.SettingsShortcut(
    clock: State<Float>, index: Int, icon: ImageVector, label: String, onClick: () -> Unit,
) {
    val palette = LocalDotPalette.current
    Column(
        Modifier.weight(1f).graphicsLayer {
            val k = clock.value.reveal(86 + index * 50, 479)
            val t = ((clock.value - 230 - index * 56) / 430f).coerceIn(0f, 1f)
            alpha = k
            translationY = (1f - k) * 32.dp.toPx()
            scaleX = .65f + .35f * k + .055f * sin(Math.PI * t * t * (3 - 2 * t)).toFloat()
            scaleY = scaleX
        }.clip(RoundedCornerShape(18.dp)).clickable(role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(48.dp).background(palette.base.copy(alpha = .15f),
            RoundedCornerShape(18.dp)).padding(12.dp), tint = palette.deep)
        Text(label, Modifier.padding(top = 8.dp), color = Ink.Primary, fontSize = 13.sp,
            lineHeight = 17.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun SettingsRow(
    icon: ImageVector, label: String, value: String? = null,
    expanded: Boolean = false, onClick: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 55.dp).padding(horizontal = 15.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp), tint = Ink.Primary.copy(alpha = .85f))
        Text(label, Modifier.padding(start = 13.dp).weight(1f), color = Ink.Primary,
            fontSize = 16.sp, lineHeight = 20.sp)
        if (value != null) {
            Text(value, Modifier.padding(start = 6.dp).widthIn(max = 104.dp), color = Ink.Secondary, fontSize = 14.sp,
                maxLines = 1, textAlign = TextAlign.End, overflow = TextOverflow.Ellipsis)
        }
        Icon(if (expanded) Icons.Outlined.ExpandMore else Icons.Outlined.ChevronRight, null,
            Modifier.padding(start = 7.dp).size(16.dp), tint = Ink.Tertiary)
    }
}
