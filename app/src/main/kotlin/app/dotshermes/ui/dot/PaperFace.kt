package app.dotshermes.ui.dot

import android.content.Context
import android.graphics.*
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import androidx.core.graphics.withSave
import app.dotshermes.LauncherIcon

/**
 * A paper puppet registered to app/art/menaka.png. All cuts use that asset's 1254px
 * coordinates. The round backing stays still while the original portrait turns.
 */
internal class PaperFace private constructor(
    private val side: Int,
    private val paper: Bitmap,
    private val head: Bitmap,
    private val frame: RectF,
    private val backing: Drawable,
) {
    companion object {
        fun create(context: Context, palette: String, side: Int, style: HairStyle): PaperFace? {
            val icon = LauncherIcon.drawable(context, palette) as? AdaptiveIconDrawable ?: return null
            icon.setBounds(0, 0, side, side)
            val foreground = icon.foreground as? InsetDrawable ?: return null
            val photo = foreground.drawable as? BitmapDrawable ?: return null
            // Adaptive icon layers include extra space for launcher parallax.
            val extent = foreground.bounds
            val dx = side / 2f - extent.exactCenterX()
            val dy = side / 2f - extent.exactCenterY()
            val rect = RectF(photo.bounds).apply { offset(dx, dy) }
            val bg = icon.background.mutate()
            bg.setBounds((extent.left + dx).toInt(), (extent.top + dy).toInt(),
                (extent.right + dx).toInt(), (extent.bottom + dy).toInt())
            val head = PaperHair(photo.bitmap).cut(style, (side * 2).coerceIn(220, 1000))
            return PaperFace(side, photo.bitmap, head, rect, bg)
        }
    }

    private val circle = Path().apply { addCircle(side / 2f, side / 2f, side / 2f, Path.Direction.CW) }
    private val art = Rect(0, 0, 1254, 1254)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val cut = Path()
    // Sample the actual paper stock from a clear part of the forehead.
    private val skin = BitmapShader(Bitmap.createBitmap(paper, 313, 510, 60, 68),
        Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)

    private val chin = BitmapShader(Bitmap.createBitmap(paper, 470, 981, 91, 34),
        Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
    private val iris = BitmapShader(Bitmap.createBitmap(paper, 356, 732, 24, 27),
        Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
    private val blush = RadialGradient(0f, 0f, 114f, 0x9cee4b46.toInt(), 0x00ee4b46, Shader.TileMode.CLAMP)
    private val lip = LinearGradient(460f, 932f, 565f, 985f, 0xffff5128.toInt(),
        0xffbe1108.toInt(), Shader.TileMode.CLAMP)

    fun draw(canvas: Canvas, pose: PaperPose) = canvas.withSave {
        clipPath(circle)
        backing.draw(this)
        translate(frame.left, frame.top)
        scale(frame.width() / art.width(), frame.height() / art.height())
        drawForeground(this, pose)
    }

    // The launcher shares these layers, with its own mask and gradient.
    fun drawForeground(canvas: Canvas, pose: PaperPose) = canvas.withSave {
        translate(0f, pose.drop)
        rotate(pose.tilt, 572f, 917f)
        drawBitmap(head, null, art, paint)
        withSave {
            rotate(pose.swing - pose.tilt, 842f, 831f)
            clipPath(bellCut)
            portrait()
        }
        if (pose.leftBrow != 0f || pose.arch != 0f) brow(false, pose.leftBrow, -pose.arch)
        if (pose.rightBrow != 0f || pose.arch != 0f) brow(true, pose.rightBrow, pose.arch)
        // Use the same lids in repose and in motion so the first frame never swaps faces.
        eye(false, pose)
        eye(true, pose)
        mouth(pose)
    }

    private fun Canvas.portrait() = drawBitmap(paper, null, art, paint)

    private fun Canvas.fill(color: Long) {
        paint.color = color.toInt()
        drawPath(cut, paint)
        paint.color = Color.WHITE
    }

    private fun Canvas.patch() {
        paint.shader = skin
        drawPath(cut, paint)
        paint.shader = null
    }

    // The pierced stud stays with the head. The bell and pearl pivot below its connector.
    private val bellCut = Path().apply {
        moveTo(842f, 840f)
        cubicTo(804f, 840f, 780f, 867f, 769f, 896f)
        lineTo(758f, 947f)
        lineTo(922f, 947f)
        lineTo(913f, 891f)
        cubicTo(900f, 857f, 875f, 840f, 842f, 840f)
        close()
        addOval(806f, 927f, 878f, 995f, Path.Direction.CCW)
    }

    private fun Canvas.brow(right: Boolean, rise: Float, angle: Float) {
        cut.rewind()
        if (right) {
            cut.moveTo(514f, 644f)
            cut.cubicTo(506f, 575f, 658f, 546f, 736f, 625f)
            cut.lineTo(734f, 632f)
            cut.cubicTo(655f, 596f, 567f, 610f, 514f, 650f)
        } else {
            cut.moveTo(250f, 660f)
            cut.cubicTo(269f, 585f, 417f, 569f, 418f, 650f)
            cut.quadTo(326f, 597f, 250f, 664f)
        }
        cut.close()
        patch()
        withSave {
            translate(0f, -rise)
            rotate(angle, if (right) 623f else 335f, 620f)
            clipPath(cut)
            portrait()
        }
    }

    // The two eyes have different slopes. Keep both corners pinned and slide the
    // irises behind the lids. On closure the lash rests on the lower paper edge.
    private fun Canvas.eye(right: Boolean, pose: PaperPose) {
        val outer = if (right) 725f else 280f
        val base = if (right) 696f else 722f
        val width = if (right) -198f else 167f
        val slope = if (right) 81f else 59f
        fun x(u: Float) = outer + width * u
        fun y(u: Float) = base + slope * u
        val b = if (right) maxOf(pose.blink, pose.wink) else pose.blink
        val open = pose.wide * (1f - b)
        val happy = pose.smile * b
        val inner = y(1f)
        val down = pose.gazeY.coerceAtLeast(0f) * (1f - b)
        val a = -8f + 83f * b - 121f * happy + .58f * down - open * 38f
        val c = -108f + 133f * b - 74f * happy + .86f * down - open * 40f
        val d = 121f - 46f * b - 121f * happy + open * 13f
        val e = -4f + 29f * b - 74f * happy + open * 14f
        fun lash(lift: Float) {
            cut.cubicTo(x(.26f), y(.26f) + a - lift, x(.64f), y(.64f) + c - lift, x(1f), inner)
        }
        fun lower(extra: Float) {
            cut.cubicTo(x(.64f), y(.64f) + e + extra, x(.26f), y(.26f) + d + extra, outer, base)
        }
        cut.rewind()
        cut.moveTo(x(-.08f), base - 15f)
        cut.cubicTo(x(.23f), y(.23f) - 29f, x(.68f), y(.68f) - 172f, x(1.025f), inner + 6f)
        cut.cubicTo(x(.68f), y(.68f) + 14f, x(.22f), y(.22f) + 150f, x(-.08f), base - 15f)
        patch()
        if (b < .995f) {
            cut.rewind()
            cut.moveTo(outer, base)
            lash(0f)
            lower(14f)
            fill(0xff4e1d11)
            cut.rewind()
            cut.moveTo(outer, base)
            lash(0f)
            lower(0f)
            fill(0xfffff4df)
            withSave {
                clipPath(cut)
                val cx = if (right) 637f + pose.gazeX * 1.13f
                    else (386f + pose.gazeX).coerceAtMost(403f)
                val cy = (if (right) 726f else 741f) + pose.gazeY + (if (right) -0.08f else .1f) * pose.gazeX
                val r = (if (right) 50f else 45f) - open.coerceAtLeast(0f) * 4f
                paint.color = 0xff541805.toInt()
                drawCircle(cx, cy, r, paint)
                paint.shader = iris
                drawCircle(cx, cy, r - 4f, paint)
                paint.shader = null
                paint.color = 0x51320802
                drawCircle(cx, cy, r * .62f, paint)
                paint.color = Color.WHITE
                drawCircle(cx + 11f, cy - 11f - pose.gazeY.coerceAtMost(0f) * .66f, 11f, paint)
            }
        }
        cut.rewind()
        cut.moveTo(outer, base)
        lash(0f)
        cut.cubicTo(x(.64f), y(.64f) + c - 27f, x(.26f), y(.26f) + a - 19f, outer, base - 10f)
        cut.quadTo(x(-.12f), base - 9f, x(-.17f), base - 24f)
        cut.quadTo(x(-.1f), base + 6f, outer, base + 5f)
        cut.close()
        withSave { translate(0f, 6f); fill(0x75390a00) }
        fill(0xff3d1711)
    }

    // All mouth shapes share two corners. The upper and lower cuts can move independently.
    private fun Canvas.mouth(pose: PaperPose) {
        val smile = pose.smile
        val round = pose.purse
        val sad = pose.frown
        val blushAmount = (smile + pose.flush).coerceAtMost(1f)
        if (blushAmount > 0f) {
            paint.shader = blush
            paint.alpha = (225 * blushAmount).toInt()
            withSave { translate(376f, 850f); scale(.7f, .55f); drawCircle(0f, 0f, 114f, paint) }
            withSave { translate(668f, 832f); scale(.86f, .62f); drawCircle(0f, 0f, 114f, paint) }
            paint.alpha = 255
        }
        paint.shader = chin
        drawOval(421f, 896f, 612f, 987f, paint)
        paint.shader = null

        val w = 63f + 23f * smile - 29f * round - sad * 6f
        val left = 517f - w
        val right = 517f + w
        val y = 919f - 19f * smile + 21f * round + 43f * sad
        val ly = y + 6f
        val ry = y - 6f
        val mid = 937f - 13f * smile - 53f * round - 27f * sad
        val base = 988f + 18f * smile + 34f * pose.jaw - 18f * round - 46f * sad
        cut.rewind()
        cut.moveTo(left, ly)
        cut.cubicTo(left + w * .63f, mid + 4f, right - w * .63f, mid - 4f, right, ry)
        cut.cubicTo(right - w * .16f, base, left + w * .16f, base, left, ly)
        withSave { translate(0f, 5f); fill(0x66421501) }
        paint.shader = lip
        drawPath(cut, paint)
        paint.shader = null

        val inset = round * 11f + sad * 6f
        val x1 = left + inset
        val x2 = right - inset
        val top = 949f - 19f * smile - 43f * round - 24f * sad
        val bottom = 952f + 11f * smile + 32f * pose.jaw + 2f * round - 23f * sad
        cut.rewind()
        cut.moveTo(x1, ly)
        cut.cubicTo(x1 + 10f, top + 6f, x2 - 10f, top - 6f, x2, ry)
        cut.cubicTo(x2 - 12f, bottom, x1 + 12f, bottom, x1, ly)
        fill(0xff77140f)
        if (smile > .45f) withSave {
            clipPath(cut)
            val teeth = (smile - .45f) / .55f
            paint.color = 0xfffff4dd.toInt()
            drawOval(left, top - 62f, right, top - 11f + 15f * teeth, paint)
            paint.color = 0xffe64f46.toInt()
            drawOval(476f, bottom - 26f, 561f, bottom + 16f, paint)
            paint.color = Color.WHITE
        }
    }
}
