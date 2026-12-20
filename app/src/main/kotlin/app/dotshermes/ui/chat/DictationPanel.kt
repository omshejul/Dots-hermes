package app.dotshermes.ui.chat

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.dotshermes.R
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.voice.RecordingState
import kotlin.math.PI
import kotlin.math.cos

internal enum class DictationPhase { Idle, Recording, Finishing, Queued, Failed }

@Composable
internal fun DictationHeader(
    phase: DictationPhase,
    recording: State<RecordingState?>,
    discard: () -> Unit,
    retry: () -> Unit,
) {
    val palette = LocalDotPalette.current
    val active = phase != DictationPhase.Idle
    var confirmDiscard by remember(phase) { mutableStateOf(false) }
    if (active && confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.dictation_discard_title)) },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; discard() }) {
                    Text(stringResource(R.string.dictation_discard), color = Ink.Danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.dictation_keep)) }
            },
        )
    }
    AnimatedVisibility(
        visible = active,
        enter = expandVertically(tween(260, easing = LinearOutSlowInEasing), expandFrom = Alignment.Bottom) +
            fadeIn(tween(180, 40)),
        exit = shrinkVertically(tween(215), shrinkTowards = Alignment.Bottom) + fadeOut(tween(115)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 15.dp, end = 2.dp, top = 2.dp).heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnimatedContent(
                targetState = phase,
                modifier = Modifier.weight(1f),
                transitionSpec = { fadeIn(tween(170, 60)) togetherWith fadeOut(tween(100)) },
                label = "dictation-stage",
            ) { current ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    when (current) {
                        DictationPhase.Recording -> {
                            val seconds by remember(recording) { derivedStateOf { (recording.value?.elapsedMs ?: 0) / 1000 } }
                            val offline by remember(recording) { derivedStateOf { recording.value?.offline == true } }
                            RecordingDot()
                            Text(formatClock(seconds * 1000), color = Ink.Primary,
                                style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"))
                            if (offline) Icon(Icons.Rounded.CloudOff, stringResource(R.string.dictation_local),
                                Modifier.size(18.dp), tint = Ink.Primary)
                            SoundTrace(recording, Modifier.weight(1f).height(26.dp))
                        }
                        DictationPhase.Failed -> {
                            Text(stringResource(R.string.dictation_saved), modifier = Modifier.weight(1f)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                                color = Ink.Primary, style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = retry, enabled = phase == current,
                                contentPadding = PaddingValues(horizontal = 6.dp)) {
                                Text(stringResource(R.string.update_action_retry), color = palette.deep)
                            }
                        }
                        DictationPhase.Finishing, DictationPhase.Queued -> {
                            val label = if (current == DictationPhase.Finishing) R.string.dictation_finishing
                                else R.string.dictation_queued
                            SoundTrace(null, Modifier.size(20.dp, 22.dp))
                            Text(stringResource(label), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                color = Ink.Primary, style = MaterialTheme.typography.bodyMedium)
                        }
                        DictationPhase.Idle -> Unit
                    }
                }
            }
            Box(Modifier.size(40.dp).clip(CircleShape).clickable(enabled = active, role = Role.Button) {
                confirmDiscard = true
            }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(24.dp).background(Ink.Primary.copy(alpha = .075f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.dictation_discard),
                        modifier = Modifier.size(16.dp), tint = Ink.Primary)
                }
            }
        }
    }
}

/** Only this drawing reads every audio sample. Interpolate the scrolling trace between reads. */
@Composable
private fun SoundTrace(recording: State<RecordingState?>?, modifier: Modifier) {
    val color = LocalDotPalette.current.base
    val levels = recording?.value?.levels.orEmpty()
    val step = remember { Animatable(1f) }
    if (recording != null) {
        LaunchedEffect(levels) {
            step.snapTo(0f)
            step.animateTo(1f, tween(95, easing = LinearEasing))
        }
    }
    val pulse = if (recording == null) rememberInfiniteTransition(label = "transcribing")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(1050, easing = LinearEasing)), label = "wave") else null
    Canvas(modifier) {
        val count = (size.width / 5.dp.toPx()).toInt().coerceIn(1, 46)
        val stride = size.width / count
        val stroke = minOf(stride * .58f, 3.5.dp.toPx())
        for (i in 0 until count) {
            val value = if (pulse != null) {
                .15f + .7f * (.5f + .5f * cos((pulse.value - i * .125f) * 2 * PI).toFloat())
            } else {
                val j = levels.size - count + i
                val from = levels.getOrElse(j - 1) { 0f }
                val to = levels.getOrElse(j) { 0f }
                from + step.value * (to - from)
            }
            val x = stride * (i + .5f)
            val h = (size.height - stroke) * value * .5f
            drawLine(color.copy(alpha = if (pulse != null) 1f else .28f + .72f * (i + 1f) / count),
                Offset(x, center.y - h), Offset(x, center.y + h), stroke, StrokeCap.Round)
        }
    }
}

/** Deltas never enter the editable draft. Highlight only the newest word, then let it settle. */
@Composable
internal fun LivePreview(recording: State<RecordingState?>) {
    val text by remember(recording) { derivedStateOf { recording.value?.preview.orEmpty().trimStart() } }
    val offline by remember(recording) { derivedStateOf { recording.value?.offline == true } }
    val finishing by remember(recording) { derivedStateOf { recording.value?.finishing == true } }
    val scroll = rememberScrollState()
    val highlight = remember { Animatable(0f) }
    LaunchedEffect(scroll.maxValue) {
        if (scroll.maxValue in 1 until Int.MAX_VALUE) scroll.animateScrollTo(scroll.maxValue, tween(145))
    }
    LaunchedEffect(text) {
        highlight.snapTo(1f)
        highlight.animateTo(0f, tween(380))
    }
    val start = text.trimEnd().lastIndexOf(' ') + 1
    val accent = LocalDotPalette.current.deep
    val label = stringResource(if (offline) R.string.dictation_local else R.string.dictation_listening)
    Text(
        buildAnnotatedString {
            if (text.isBlank()) append(if (finishing) "" else label)
            else {
                append(text.substring(0, start))
                withStyle(SpanStyle(color = lerp(Ink.Primary, accent, highlight.value))) {
                    append(text.substring(start))
                }
            }
        },
        style = MaterialTheme.typography.bodyLarge,
        color = if (text.isBlank()) Ink.Secondary else Ink.Primary,
        modifier = Modifier.fillMaxWidth().heightIn(max = 96.dp).verticalScroll(scroll),
    )
}
