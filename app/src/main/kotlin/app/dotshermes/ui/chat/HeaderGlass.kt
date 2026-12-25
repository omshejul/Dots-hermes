package app.dotshermes.ui.chat

import android.os.Build
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.withSaveLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

internal val PortraitSize = 62.dp
internal val NameOverlap = 5.dp
// The launcher foreground shifts the portrait down slightly inside the adaptive mask.
internal val PortraitEye = PortraitSize * 0.62f

/** Only filter the message layer. The wallpaper, avatar and controls stay sharp. */
internal fun Modifier.chatGlass(
    portraitTop: Dp,
    headerHeight: Dp,
    glass: GraphicsLayer,
    pillCenter: () -> Int,
) = drawWithCache {
    val eye = (portraitTop + PortraitEye).roundToPx().toFloat().coerceAtMost(size.height)
    val strip = Rect(0f, 0f, size.width, eye)
    val fade = Brush.verticalGradient(listOf(Color.Transparent, Color.Black),
        startY = (portraitTop - 28.dp).toPx().coerceAtLeast(0f), endY = eye)
    val sharp = Brush.verticalGradient(listOf(Color.Transparent, Color.Black),
        startY = portraitTop.toPx(), endY = eye)
    val soft = Brush.verticalGradient(listOf(Color.Black, Color.Transparent),
        startY = portraitTop.toPx(), endY = eye)
    val paint = Paint()
    val add = Paint().apply { blendMode = BlendMode.Plus }
    val messages = obtainGraphicsLayer()
    val radius = 5.dp.toPx()
    val sampleHeight = headerHeight.roundToPx() + (radius * 3).toInt()
    val sample = IntSize(size.width.toInt(), sampleHeight.coerceAtMost(size.height.toInt()))
    val bottom = pillCenter().takeIf { it > eye && it < size.height }?.toFloat() ?: size.height
    val footer = Rect(0f, bottom, size.width, size.height)
    val footerGlass = obtainGraphicsLayer()
    val sampleTop = (bottom - radius * 3).toInt().coerceAtLeast(0)
    val footerSample = IntSize(sample.width, size.height.toInt() - sampleTop)
    val end = minOf(bottom + PortraitEye.toPx(), size.height).coerceAtLeast(bottom + 1f)
    val clearToBlur = Brush.verticalGradient(listOf(Color.Transparent, Color.White), bottom, end)
    val blurToClear = Brush.verticalGradient(listOf(Color.White, Color.Transparent), bottom, end)
    if (Build.VERSION.SDK_INT >= 31) {
        footerGlass.clip = true
        footerGlass.renderEffect = BlurEffect(radius, radius)
        glass.clip = true
        glass.renderEffect = BlurEffect(radius, radius)
    }

    onDrawWithContent {
        val blur = Build.VERSION.SDK_INT >= 31 && drawContext.canvas.nativeCanvas.isHardwareAccelerated
        if (blur) {
            // Reuse the list display commands. Only the narrow strip needs a blur texture.
            messages.record { this@onDrawWithContent.drawContent() }
            glass.record(size = sample) { drawLayer(messages) }
        }
        if (blur && !footer.isEmpty) {
            footerGlass.record(size = footerSample) {
                translate(top = -sampleTop.toFloat()) { drawLayer(messages) }
            }
            clipRect(top = bottom) {
                drawContext.canvas.withSaveLayer(footer, paint) {
                    drawLayer(messages)
                    drawRect(blurToClear, blendMode = BlendMode.DstIn)
                    drawContext.canvas.withSaveLayer(footer, add) {
                        translate(top = sampleTop.toFloat()) { drawLayer(footerGlass) }
                        drawRect(clearToBlur, blendMode = BlendMode.DstIn)
                    }
                }
            }
        }
        clipRect(top = eye, bottom = if (blur) bottom else size.height) {
            if (blur) drawLayer(messages) else this@onDrawWithContent.drawContent()
        }
        clipRect(bottom = eye) {
            drawContext.canvas.withSaveLayer(strip, paint) {
                if (blur) {
                    drawLayer(messages)
                    drawRect(sharp, blendMode = BlendMode.DstIn)
                    drawContext.canvas.withSaveLayer(strip, add) {
                        drawLayer(glass)
                        drawRect(soft, blendMode = BlendMode.DstIn)
                    }
                } else {
                    this@onDrawWithContent.drawContent()
                }
                drawRect(fade, blendMode = BlendMode.DstIn)
            }
        }
    }
}

/** Sample the same blurred messages only inside the centered name capsule. */
internal fun Modifier.nameGlass(glass: GraphicsLayer, portraitTop: Dp, tint: Color, surface: Color) =
    drawWithCache {
        val top = (portraitTop + PortraitSize - NameOverlap).roundToPx()
        onDrawBehind {
            if (Build.VERSION.SDK_INT >= 31 && drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                drawRect(surface)
                translate((size.width - glass.size.width) / 2f, -top.toFloat()) { drawLayer(glass) }
                drawRect(tint)
            } else {
                drawRect(tint.copy(alpha = 0.96f))
            }
        }
    }
