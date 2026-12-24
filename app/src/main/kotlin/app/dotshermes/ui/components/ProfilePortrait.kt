package app.dotshermes.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.dotshermes.R
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.displayName
import app.dotshermes.ui.dot.ClayDot
import app.dotshermes.ui.dot.DotMood
import app.dotshermes.ui.dot.DotSpecies
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette

@Composable
fun ProfilePortrait(name: String, look: DotAppearance, size: Dp, modifier: Modifier = Modifier, status: String? = null) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Portrait(look, Modifier.size(size))
        Spacer(Modifier.height(5.dp))
        Text(name, style = MaterialTheme.typography.titleMedium, color = Ink.Primary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (status != null) {
            Text(status, style = MaterialTheme.typography.labelMedium, color = LocalDotPalette.current.deep)
        }
    }
}

@Composable
internal fun Portrait(look: DotAppearance, modifier: Modifier, greeting: DotMood? = null) {
    ClayDot(look.palette, if (look.species == DotSpecies.Menaka) modifier
        else modifier.clip(CircleShape).background(Color(0xFFF9E4CF)),
        accessory = look.accessory, species = look.species,
        mood = greeting ?: DotMood.Idle, animatePortrait = greeting != null)
}

private val greetings = listOf(DotMood.Delighted, DotMood.Playful, DotMood.Happy, DotMood.Loved)

@Composable
internal fun PortraitViewer(look: DotAppearance, visit: Int, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding(), contentAlignment = Alignment.Center) {
            var zoom by remember { mutableFloatStateOf(1f) }
            var offset by remember { mutableStateOf(Offset.Zero) }
            Box(Modifier.padding(24.dp).aspectRatio(1f).pointerInput(Unit) {
                detectTransformGestures { centroid, pan, factor, _ ->
                    val next = (zoom * factor).coerceIn(1f, 3f)
                    val focus = centroid - Offset(size.width / 2f, size.height / 2f)
                    val moved = focus + (offset - focus) * (next / zoom) + pan
                    val limit = size.width * (next - 1f) / 2f
                    offset = Offset(moved.x.coerceIn(-limit, limit), moved.y.coerceIn(-limit, limit))
                    zoom = next
                }
            }) {
                Portrait(look, Modifier.fillMaxSize().semantics {
                    contentDescription = "${look.displayName} portrait"
                }.graphicsLayer {
                    scaleX = zoom
                    scaleY = zoom
                    translationX = offset.x
                    translationY = offset.y
                }, greeting = greetings[visit % greetings.size])
            }
            IconButton(onClick = close, modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)
                .background(Color.Black.copy(alpha = .55f), CircleShape)) {
                Icon(Icons.Rounded.Close, stringResource(R.string.action_close), tint = Color.White)
            }
        }
    }
}
