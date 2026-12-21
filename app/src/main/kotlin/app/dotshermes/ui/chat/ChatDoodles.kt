package app.dotshermes.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.core.graphics.PathParser
import app.dotshermes.ui.theme.DoodleDensity
import app.dotshermes.ui.theme.Ink
import kotlin.math.roundToInt

@Composable
internal fun ChatDoodles(doodles: DoodleDensity, thumbnail: Boolean = false) {
    val density = LocalDensity.current.density * if (thumbnail) .52f else 1f
    val dark = Ink.dark
    val pattern = remember(density, dark, doodles, thumbnail) {
        // Bring the centers closer together without shrinking the illustrations.
        val spacing = doodles.spacing
        val tile = Bitmap.createBitmap((252 * density * spacing).roundToInt(),
            (231 * density * spacing).roundToInt(), Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(tile)
        canvas.scale(density, density)
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = if (dark) 0x23FFC9AB else 0x26904266
            if (thumbnail) alpha = 104
        }
        fun motif(path: String, x: Float, y: Float, angle: Float, scale: Float) {
            canvas.save()
            canvas.translate(x * spacing, y * spacing)
            canvas.rotate(angle)
            canvas.scale(scale, scale)
            canvas.drawPath(requireNotNull(PathParser.createPathFromPathData(path)), pen)
            canvas.restore()
        }
        motif("M-3 -13a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M0 -10v3 M-11 4Q-10 -7 0 -7Q10 -7 11 4Z M-5 4Q-4 -5 0 -7Q4 -5 5 4 M-11 4q3 8 7 0q4 9 8 0q4 8 7 0 M0 9q-5 6 0 7q5 -1 0 -7", 23f, 28f, -14f, 0.9f)
        motif("M0 -9Q1 -1 8 0Q1 1 0 9Q-1 1 -8 0Q-1 -1 0 -9Z M9 -10v5 M7 -7.5h4", 85f, 19f, 16f, 0.69f)
        motif("M-10 17Q-7 7 3 -2 M-6 9C-18 -2 2 -17 12 -18C15 -8 14 11 -6 9Z M-3 4C-10 -3 -1 -9 6 -10C10 -5 9 7 -3 4Z M0 0q-2 -5 3 -5q3 5 -3 5 M-9 6l-2 -9 M-2 9l9 1", 148f, 33f, 9f, 0.96f)
        motif("M0 -5C-7 -15 -15 -4 -6 0C-16 3 -7 16 0 6C4 16 17 6 7 0C17 -6 5 -15 0 -5Z M-2 0a2 2 0 1 0 4 0a2 2 0 1 0 -4 0", 215f, 20f, 15f, 0.75f)
        motif("M5 -13C-16 -14 -15 17 7 12Q14 10 15 4C0 12 -8 -4 5 -13Z M9 -9v7 M6 -5h6", 54f, 80f, 14f, 0.83f)
        motif("M0 11C-26 -5 -7 -18 0 -6C8 -18 24 -6 0 11Z", 116f, 76f, -19f, 0.68f)
        motif("M0 10C-9 3 -9 -3 0 -13C9 -3 9 3 0 10Z M-6 -4L-15 -7Q-14 10 0 10Q14 10 15 -7L6 -4 M-14 1l-6 -1q6 15 20 10q14 5 20 -10l-6 1", 180f, 92f, -12f, 1f)
        motif("M0 -9Q1 -1 8 0Q1 1 0 9Q-1 1 -8 0Q-1 -1 0 -9Z M9 -10v5 M7 -7.5h4", 230f, 73f, -18f, 0.62f)
        motif("M0 -5C-7 -15 -15 -4 -6 0C-16 3 -7 16 0 6C4 16 17 6 7 0C17 -6 5 -15 0 -5Z M-2 0a2 2 0 1 0 4 0a2 2 0 1 0 -4 0", 18f, 137f, 13f, 0.8f)
        motif("M9 -16C-2 -11 17 0 9 10C-1 22 -18 9 -10 -5Q-4 -15 9 -16Z M-5 -3C-13 9 5 15 5 5Q4 1 0 2Q-4 4 -1 7 M3 -11Q-3 -8 -2 -4", 85f, 143f, -19f, 1f)
        motif("M0 -9Q1 -1 8 0Q1 1 0 9Q-1 1 -8 0Q-1 -1 0 -9Z M9 -10v5 M7 -7.5h4", 146f, 131f, 17f, 0.69f)
        motif("M-3 -13a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M0 -10v3 M-11 4Q-10 -7 0 -7Q10 -7 11 4Z M-5 4Q-4 -5 0 -7Q4 -5 5 4 M-11 4q3 8 7 0q4 9 8 0q4 8 7 0 M0 9q-5 6 0 7q5 -1 0 -7", 214f, 153f, 14f, 0.84f)
        motif("M-12 14Q-5 1 9 -9 M-6 6Q-15 -9 14 -14Q13 9 -6 6Z M-6 5l2 -9 M-1 0l8 1", 48f, 194f, -12f, 0.76f)
        motif("M0 10C-9 3 -9 -3 0 -13C9 -3 9 3 0 10Z M-6 -4L-15 -7Q-14 10 0 10Q14 10 15 -7L6 -4 M-14 1l-6 -1q6 15 20 10q14 5 20 -10l-6 1", 115f, 201f, 17f, 0.9f)
        motif("M5 -13C-16 -14 -15 17 7 12Q14 10 15 4C0 12 -8 -4 5 -13Z M9 -9v7 M6 -5h6", 173f, 190f, -11f, 0.74f)
        motif("M0 11C-26 -5 -7 -18 0 -6C8 -18 24 -6 0 11Z", 232f, 214f, -14f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 53f, 42f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 106f, 46f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 190f, 56f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 24f, 97f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 145f, 99f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 59f, 128f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 110f, 164f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 165f, 152f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 207f, 195f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 12f, 182f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 80f, 215f, 0f, 0.65f)
        motif("M-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0", 248f, 122f, 0f, 0.65f)
        Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
    }
    Canvas(Modifier.fillMaxSize()) {
        drawIntoCanvas { it.nativeCanvas.drawRect(0f, 0f, size.width, size.height, pattern) }
    }
}
