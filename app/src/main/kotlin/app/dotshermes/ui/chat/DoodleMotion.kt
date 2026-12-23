package app.dotshermes.ui.chat

import android.animation.ValueAnimator
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal const val TumbleMs = 4_200

internal class DoodleMotion {
    var tilt by mutableStateOf(Offset.Zero)
    var elapsed by mutableFloatStateOf(0f)
}

// One accelerometer supplies both gravity and the short impulses left after subtracting it.
// Samples are in g. Three opposing strokes keep walking and a single bump from triggering a fall.
internal class DoodleGesture {
    private var gravityX = 0f
    private var gravityY = 0f
    private var gravityZ = 0f
    private var origin: Offset? = null
    private var lastStroke = 0L
    private var strokes = 0
    private var lastX = 0f
    private var lastY = 0f
    private var lastZ = 0f
    var tilt = Offset.Zero
        private set

    fun sample(ms: Long, x: Float, y: Float, z: Float, rotation: Int): Boolean {
        val dx = x - gravityX
        val dy = y - gravityY
        val dz = z - gravityZ
        if (origin != null && dx * dx + dy * dy + dz * dz > 1.3f * 1.3f) {
            val gap = ms - lastStroke
            if (gap > 320) strokes = 0
            if (strokes == 0 || gap >= 70 && dx * lastX + dy * lastY + dz * lastZ < -1f) {
                lastX = dx
                lastY = dy
                lastZ = dz
                lastStroke = ms
                if (++strokes == 3) {
                    strokes = 0
                    return true
                }
            }
        }

        // Only track the resting force. Keep the wallpaper still through jolts and sensor noise.
        if (x * x + y * y + z * z !in .75f..1.25f) return false
        val weight = if (origin == null) 1f else .2f
        gravityX += dx * weight
        gravityY += dy * weight
        gravityZ += dz * weight
        val down = when (rotation) {
            Surface.ROTATION_90 -> Offset(gravityY, gravityX)
            Surface.ROTATION_180 -> Offset(gravityX, -gravityY)
            Surface.ROTATION_270 -> Offset(-gravityY, -gravityX)
            else -> Offset(-gravityX, gravityY)
        }
        val baseline = origin ?: down.also { origin = it }
        val delta = down - baseline
        val next = Offset(delta.x.coerceIn(-1f, 1f), delta.y.coerceIn(-1f, 1f)) * 9f
        if ((next - tilt).getDistanceSquared() > .04f) tilt = next
        return false
    }
}

@Composable
internal fun rememberDoodleMotion(): DoodleMotion? {
    val scope = rememberCoroutineScope()
    val scale = scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    if (scale <= 0f || !ValueAnimator.areAnimatorsEnabled()) return null
    val view = LocalView.current
    val sensors = remember(view) { view.context.getSystemService(SensorManager::class.java) } ?: return null
    val sensor = remember(sensors) { sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) } ?: return null
    val motion = remember { DoodleMotion() }
    LifecycleResumeEffect(view, sensor) {
        val gesture = DoodleGesture()
        var tumble: Job? = null
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                if (tumble?.isActive == true) return
                val g = SensorManager.GRAVITY_EARTH
                val v = event.values
                val rotation = view.display?.rotation ?: Surface.ROTATION_0
                if (gesture.sample(event.timestamp / 1_000_000, v[0] / g, v[1] / g, v[2] / g, rotation)) {
                    tumble = scope.launch {
                        animate(0f, TumbleMs.toFloat(), animationSpec = tween(TumbleMs, easing = LinearEasing)) { value, _ ->
                            motion.elapsed = value
                        }
                    }
                } else motion.tilt = gesture.tilt
            }
        }
        sensors.registerListener(listener, sensor, 40_000) // 25 Hz, no frame clock while still.
        onPauseOrDispose {
            sensors.unregisterListener(listener)
            tumble?.cancel()
            motion.elapsed = 0f
            motion.tilt = Offset.Zero
        }
    }
    return motion
}
