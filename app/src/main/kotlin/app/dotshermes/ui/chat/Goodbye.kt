package app.dotshermes.ui.chat

import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

@Composable
internal fun rememberChatFeature(key: String): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("optional_features", Context.MODE_PRIVATE) }
    var enabled by remember(prefs, key) { mutableStateOf(prefs.getBoolean(key, true)) }
    DisposableEffect(prefs, key) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { store, changed ->
            if (changed == key || changed == null) enabled = store.getBoolean(key, true)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = prefs.getBoolean(key, true)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}

@Composable
internal fun rememberGoodbye(visible: Boolean): Modifier {
    if (Build.VERSION.SDK_INT < 34) return Modifier
    val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher ?: return Modifier
    val scope = rememberCoroutineScope()
    val enabled = visible && rememberChatFeature("goodbye") &&
        (scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f && ValueAnimator.areAnimatorsEnabled()
    val progress = remember { mutableFloatStateOf(0f) }
    // Register once before the chat's own handlers so overlays always get first refusal.
    val callback = remember(dispatcher) {
        object : OnBackPressedCallback(false) {
            var rewind: Job? = null

            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                rewind?.cancel()
                handleOnBackProgressed(backEvent)
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                progress.floatValue = backEvent.progress.coerceIn(0f, 1f)
            }

            override fun handleOnBackCancelled() {
                rewind = scope.launch {
                    animate(progress.floatValue, 0f, animationSpec = tween(180)) { value, _ ->
                        progress.floatValue = value
                    }
                }
            }

            override fun handleOnBackPressed() {
                // Let the activity decide whether to background the task or finish.
                isEnabled = false
                try {
                    dispatcher.onBackPressed()
                } finally {
                    reset()
                    isEnabled = true
                }
            }

            fun reset() {
                rewind?.cancel()
                progress.floatValue = 0f
            }
        }
    }
    DisposableEffect(callback) {
        dispatcher.addCallback(callback)
        onDispose { callback.remove(); callback.reset() }
    }
    SideEffect {
        callback.isEnabled = enabled
        if (!enabled) callback.reset()
    }
    return if (enabled) Modifier.goodbyePortrait(progress) else Modifier
}

private fun Modifier.goodbyePortrait(progress: State<Float>) = graphicsLayer {
    rotationZ = -10f * progress.value
    translationX = -size.width * .05f * progress.value
}.drawWithContent {
    drawContent()
    val p = progress.value
    if (p <= 0f) return@drawWithContent
    val unit = size.width / 62f
    val wrist = Offset(55f, 54f - 7f * p) * unit
    val lift = (p * 4f).coerceAtMost(1f)
    // The palm rises beside the cheek. Oscillate around the wrist, retracing on reversal.
    rotate(14f + 25f * sin(4 * PI * p).toFloat(), wrist) {
        scale(lift, wrist) {
            fun hand(color: Color, border: Float) {
                fun finger(x: Float, y: Float, length: Float) {
                    val base = wrist + Offset(x, -6f) * unit
                    drawLine(color, base, base + Offset(y, -length) * unit, (3f + border * 2) * unit, StrokeCap.Round)
                }
                finger(-4f, -4f, 4f)
                finger(-3f, -1.5f, 8f)
                finger(0f, 0f, 10f)
                finger(3f, 1f, 8f)
                finger(5f, 2f, 5f)
                drawCircle(color, (6f + border) * unit, wrist + Offset(0f, -5f) * unit)
            }
            hand(Color(0xFF693D34), 1f)
            hand(Color(0xFFFFBF91), 0f)
        }
    }
}
