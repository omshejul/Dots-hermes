package app.dotshermes.ui.components

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.PathParser
import androidx.core.graphics.withSave
import app.dotshermes.ui.chat.doodlePaths
import app.dotshermes.ui.theme.Ink
import kotlin.math.*

private val motifs = listOf(
    listOf(3, 1, 3, 6, 3, 8), listOf(5, 1, 5, 3, 5, 1), listOf(4, 1, 1, 4, 1, 1),
    listOf(2, 1, 7, 1, 8, 1), listOf(5, 5, 3, 5, 1, 5), listOf(1, 0, 1, 7, 1, 3),
    listOf(6, 8, 6, 1, 6, 8), listOf(1, 3, 1, 5, 0, 1), listOf(6, 5, 1, 2, 3, 1, 7, 5)
)
private val tones = listOf(
    listOf(0xff8bb9, 0xffd076, 0xffb99f), listOf(0xff6bab, 0xf5a9ff, 0xfff3d6),
    listOf(0xb9bcff, 0xfedda3, 0xede7ff), listOf(0x8fe3dd, 0xf7d981, 0xceb4ff),
    listOf(0xff81aa, 0xffaea5, 0xff6694), listOf(0xffd184, 0xf791a4, 0xfff1d9),
    listOf(0xb1ddca, 0xffbed7, 0xdddbfb), listOf(0xff926f, 0xfa84ca, 0xffea84),
    listOf(0xff91b8, 0xffda92, 0xffb998)
)

@Composable
internal fun GreetingDoodles(mood: Int, seed: Float, progress: State<Float>) {
    val settings = mood == 8
    val dark = Ink.dark
    val colors = remember(mood, dark) {
        tones[mood].map { Color(it or 0xff000000.toInt()) }.map {
            if (dark) it else androidx.compose.ui.graphics.lerp(it, Color(0xff862c54), .34f)
        }
    }
    val paths = remember { doodlePaths.map { requireNotNull(PathParser.createPathFromPathData(it)) } }
    val pen = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.7f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    } }
    Canvas(Modifier.fillMaxSize()) {
        val t = progress.value
        val origin = Offset(center.x, size.height * if (settings) .5f else .44f)
        val unit = minOf(density, size.width / 354f, if (settings) density else size.height / 450f)
        if (!settings) {
            drawCircle(Brush.radialGradient(listOf(colors.first().copy(alpha = if (dark) .24f else .19f),
                Color.Transparent), origin, 260 * unit), 260 * unit, origin)
            drawCircle(colors[1], (73 + 48 * t.ease(0f, .53f)) * unit, origin,
                alpha = .6f * (1 - t.ease(.12f, .42f)), style = Stroke(unit))
        }
        fun stamp(id: Int, x: Float, y: Float, scale: Float, rotation: Float, color: Color, opacity: Float) {
            if (opacity <= 0 || scale <= 0) return
            pen.color = color.toArgb()
            pen.alpha = (255 * opacity).roundToInt().coerceIn(0, 255)
            drawContext.canvas.nativeCanvas.withSave {
                translate(origin.x + x * unit, origin.y + y * unit)
                rotate(rotation)
                scale(unit * scale, unit * scale)
                drawPath(paths[id], pen)
            }
        }
        if (settings) {
            repeat(8) { i ->
                val k = t.ease(.05f + i * .015f, .35f + i * .015f)
                val x = (72 + (i % 4) * 23) * (if (i < 4) -1f else 1f)
                val y = (if (i % 2 == 0) -19f else 19f) + 6 * sin(i * 4f)
                stamp(motifs[8][i], x * (.74f + .26f*k), y*k, (.66f + .19f * (i%3))*k,
                    17f * sin(i.toFloat()) + 42*(k-1), colors[i%3], k * (.83f - .45f*t))
            }
            return@Canvas
        }
        repeat(12) { i ->
            val jitter = sin(i * 17f + seed)
            val u = t - i*.0075f - jitter*.016f
            val grow = u.ease(0f, if (mood == 5) .19f else .32f)
            val fade = u.ease(.44f, .71f)
            val angle = i * PI.toFloat()/6 + .14f + .05f*jitter
            val radius = (if (i%2 == 0) 142f else 127f) * (.76f + .24f*grow + .14f*fade)
            var x = cos(angle)*radius
            var y = sin(angle)*radius*1.18f + if (i == 3) 36f else 0f
            var spin = 24f*(grow-1)
            var zoom = 1f
            when (mood) {
                0 -> { spin *= 4; y += 7*sin(angle+t*7) }
                1 -> { y += 38*(1-grow)-24*fade; x += 9*sin(t*10+i) }
                2 -> { y += 16*sin(i+u*3); zoom = .88f + .22f*sin(i+u*7) }
                3 -> { zoom = .69f; x += 10*sin(t*9+i) }
                4 -> { y += 45*(1-grow)-38*u.ease(.08f, .66f); x += 10*cos(i+t*7) }
                5 -> { zoom += .52f*sin(PI.toFloat()*u.ease(.06f, .38f)); spin *= 3 }
                6 -> { y += 10*sin(t*4+angle); spin = -20+26*grow }
                7 -> { zoom += .29f*cos(i+t*16); spin = 105*(grow-1)+fade*50 }
            }
            stamp(motifs[mood][(i+seed.toInt())%6], x, y, zoom*grow, -32+i*23%66+spin,
                colors[i%3], (1-fade)*grow)
        }
        if (mood == 3) {
            val fly = t.ease(.06f, .63f)
            stamp(1, -121+242*fly, -25-93*sin(PI.toFloat()*fly), 1.65f, fly*120,
                colors[1], t.ease(0f, .13f)*(1-t.ease(.57f, .7f)))
        }
    }
}
