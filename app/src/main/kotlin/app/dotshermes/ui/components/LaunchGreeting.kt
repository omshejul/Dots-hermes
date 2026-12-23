package app.dotshermes.ui.components

import android.animation.ValueAnimator
import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.chat.PortraitSize
import app.dotshermes.ui.displayName
import app.dotshermes.ui.dot.DotSpecies
import app.dotshermes.ui.dot.EntrancePortrait
import app.dotshermes.ui.theme.Ink
import java.time.LocalTime
import kotlin.math.sin
import kotlin.random.Random

internal fun nextGreeting(hour: Int, recent: String): Int {
    val pool = when (hour) {
        in 5..11 -> listOf(2, 0, 3, 7)
        in 12..16 -> listOf(1, 5, 7, 3)
        in 17..21 -> listOf(0, 4, 6, 1)
        else -> listOf(2, 6, 4, 3)
    }
    return pool.filterNot { it.digitToChar() in recent.take(3) }.random()
}

internal fun Float.ease(start: Float, end: Float): Float {
    val x = ((this - start) / (end - start)).coerceIn(0f, 1f)
    return x * x * (3 - 2 * x)
}

@Composable
internal fun LaunchGreeting(look: DotAppearance, finish: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("greetings", Context.MODE_PRIVATE) }
    val recent = remember { prefs.getString("recent", "").orEmpty() }
    val mood = remember { nextGreeting(LocalTime.now().hour, recent) }
    val seed = remember { Random.nextFloat() * 6f }
    val clock = remember { Animatable(0f) }
    val done by rememberUpdatedState(finish)
    LaunchedEffect(Unit) {
        prefs.edit().putString("recent", "$mood" + recent.take(2)).apply()
        clock.animateTo(1f, tween(1200, easing = LinearEasing))
        done()
    }
    val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 7.dp + PortraitSize / 2
    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { done() } },
        contentAlignment = Alignment.Center) {
        val center = maxHeight * .44f
        val diameter = minOf(170.dp, maxHeight * .39f, maxWidth * .48f)
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = 1 - clock.value.ease(.72f, .97f) }
            .background(Ink.Surface)) {
            GreetingDoodles(mood, seed, clock.asState())
        }
        Box(Modifier.graphicsLayer {
            val t = clock.value
            val land = t.ease(.55f, .89f)
            val bounce = sin(Math.PI.toFloat() * t.ease(.13f, .48f))
            val rise = when (mood) { 7 -> 22; 6 -> -8; else -> 6 }
            translationY = (center - maxHeight / 2 + (top - center) * land - rise.dp * bounce).toPx()
            val zoom = .68f + .32f * t.ease(0f, .28f) + .04f * bounce
            scaleX = zoom + (PortraitSize / diameter - zoom) * land
            scaleY = scaleX
            alpha = 1 - t.ease(.89f, 1f)
        }) { EntrancePortrait(look, diameter, mood, clock.asState()) }
        Text(look.displayName, color = Ink.Primary, fontSize = 19.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 24.dp).graphicsLayer {
                val t = clock.value
                alpha = t.ease(.18f, .32f) * (1 - t.ease(.48f, .62f))
                translationY = (center - maxHeight / 2 + diameter / 2 + 28.dp * alpha).toPx()
            })
    }
}

@Composable
internal fun SettingsPortrait(look: DotAppearance) {
    if (look.species != DotSpecies.Menaka) {
        Portrait(look, Modifier.size(87.dp))
        return
    }
    val clock = remember { Animatable(if (ValueAnimator.areAnimatorsEnabled()) 0f else 1f) }
    LaunchedEffect(Unit) { clock.animateTo(1f, tween(1650, easing = LinearEasing)) }
    Box(Modifier.fillMaxWidth().height(87.dp), contentAlignment = Alignment.Center) {
        GreetingDoodles(8, 0f, clock.asState())
        Box(Modifier.graphicsLayer {
            val t = clock.value
            val lift = 1 - t.ease(0f, .29f)
            translationY = -24.dp.toPx() * lift
            scaleX = 1 - .29f * lift + .09f * sin(Math.PI.toFloat() * t.ease(0f, .32f))
            scaleY = scaleX
        }) { EntrancePortrait(look, 87.dp, 8, clock.asState()) }
    }
}
