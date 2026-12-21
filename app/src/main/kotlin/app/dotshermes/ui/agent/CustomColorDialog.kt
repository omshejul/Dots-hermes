package app.dotshermes.ui.agent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import app.dotshermes.R
import app.dotshermes.places.ReminderEditor
import app.dotshermes.ui.theme.*
import kotlin.math.roundToInt

private fun Color.hsv() = FloatArray(3).also { android.graphics.Color.colorToHSV(toArgb(), it) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CustomColorDialog(initial: Color, onDismiss: () -> Unit, apply: (DotPalette) -> Unit) {
    // Keep hue independent of the hex string so dragging through black or gray never resets it.
    var hsv by rememberSaveable { mutableStateOf(initial.hsv()) }
    var digits by rememberSaveable { mutableStateOf(initial.hex().drop(1)) }
    val candidate = remember(digits) { DotPalettes.custom("#$digits") }
    val preview = candidate?.base ?: Color.hsv(hsv[0], hsv[1], hsv[2])
    val dark = Ink.dark
    val highlight = remember(preview, dark) { preview.readableAccent(dark) }
    fun pick(hue: Float, saturation: Float, value: Float) {
        hsv = floatArrayOf(hue, saturation, value)
        digits = Color.hsv(hue, saturation, value).hex().drop(1)
    }
    ReminderEditor(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.color_editor), color = Ink.Primary) },
        text = {
            Column {
                Spectrum(hsv) { saturation, value -> pick(hsv[0], saturation, value) }
                val hueLabel = stringResource(R.string.color_hue)
                Slider(
                    value = hsv[0], valueRange = 0f..360f,
                    onValueChange = { pick(it, hsv[1], hsv[2]) },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = hueLabel },
                    thumb = {
                        Box(Modifier.size(24.dp).shadow(2.dp, CircleShape)
                            .background(Color.hsv(hsv[0], 1f, 1f), CircleShape).border(3.dp, Color.White, CircleShape))
                    },
                    track = {
                        Box(Modifier.fillMaxWidth().height(14.dp).background(Brush.horizontalGradient(hueStops), CircleShape))
                    },
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Box(Modifier.size(50.dp).background(preview, CircleShape).border(1.dp, Ink.Separator, CircleShape))
                    OutlinedTextField(
                        value = digits,
                        onValueChange = { text ->
                            digits = text.trim().removePrefix("#").take(7).uppercase()
                            DotPalettes.custom("#$digits")?.let { hsv = it.base.hsv() }
                        },
                        singleLine = true, modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = highlight, focusedLabelColor = highlight, cursorColor = highlight),
                        label = { Text(stringResource(R.string.color_hex)) },
                        prefix = { Text("#") },
                        isError = candidate == null,
                        supportingText = if (candidate == null) ({ Text(stringResource(R.string.color_invalid)) }) else null,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Done),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel), color = Ink.Primary) }
        },
        confirmButton = {
            Button(onClick = { candidate?.let(apply) }, enabled = candidate != null,
                border = BorderStroke(1.dp, Ink.Separator),
                colors = ButtonDefaults.buttonColors(containerColor = preview, contentColor = preview.onAccent())) {
                Text(stringResource(R.string.color_apply))
            }
        },
    )
}

@Composable
private fun Spectrum(hsv: FloatArray, pick: (Float, Float) -> Unit) {
    val onPick by rememberUpdatedState(pick)
    val label = stringResource(R.string.color_spectrum)
    val color = Color.hsv(hsv[0], 1f, 1f)
    val shape = RoundedCornerShape(14.dp)
    Box(Modifier.fillMaxWidth().height(164.dp)
        .background(Brush.horizontalGradient(listOf(Color.White, color)), shape)
        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)), shape)
        .semantics {
            contentDescription = label
            stateDescription = "${(hsv[1] * 100).roundToInt()}%, ${(hsv[2] * 100).roundToInt()}%"
        }
        .pointerInput(Unit) {
            fun select(point: Offset) {
                onPick((point.x / size.width).coerceIn(0f, 1f), 1f - (point.y / size.height).coerceIn(0f, 1f))
            }
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                select(down.position)
                drag(down.id) { change -> change.consume(); select(change.position) }
            }
        }
        .drawWithContent {
            drawContent()
            val r = 9.dp.toPx()
            val point = Offset((size.width * hsv[1]).coerceIn(r, size.width - r),
                (size.height * (1f - hsv[2])).coerceIn(r, size.height - r))
            drawCircle(Color.Black.copy(.48f), r - 1.dp.toPx(), point, style = Stroke(3.dp.toPx()))
            drawCircle(Color.White, r - 1.dp.toPx(), point, style = Stroke(2.dp.toPx()))
        })
}
