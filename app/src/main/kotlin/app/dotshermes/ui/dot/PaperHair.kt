package app.dotshermes.ui.dot

import android.graphics.*
import androidx.compose.runtime.compositionLocalOf
import androidx.core.graphics.PathParser
import androidx.core.graphics.withSave
import app.dotshermes.ui.localDay
import java.time.LocalDate
import java.time.LocalDateTime

internal enum class HairStyle {
    SideKnot, CrownPlait, HighLoop, LooseWaves, Jasmine, DoubleRoll,
    SidePlait, FanKnot, LowCoil, HalfUp, TwinPlaits, BraidedBun;

    companion object {
        const val START_HOUR = 6
        fun current(now: LocalDateTime = LocalDateTime.now()) = on(localDay(now, START_HOUR))
        fun on(day: LocalDate): HairStyle {
            // The Monday of the Unix epoch week was three days before January 1.
            val week = Math.floorDiv(day.toEpochDay() + 3L, 7L)
            return entries[Math.floorMod(week, entries.size.toLong()).toInt()]
        }
    }
}

// Null is the unstyled launcher portrait.
internal val LocalHairStyle = compositionLocalOf<HairStyle?> { null }

/**
 * Cut once per style and size, behind the moving features. The shapes use paper
 * sampled from her original forelock, with narrow lit edges and contact shadows.
 */
internal class PaperHair(private val art: Bitmap) {
    private val stock = BitmapShader(Bitmap.createBitmap(art, 575, 222, 138, 94),
        Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x710e0302 }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = 0x40ffe0b1
    }
    private fun path(svg: String) = PathParser.createPathFromPathData(svg)
    private val leaf = path("M0,0 C-92,-42 -115,-137 0,-209 C111,-143 92,-47 0,0Z")
    private val fold = path("M-73,-96 C-44,-58 151,-36 78,88 C47,44 -123,43 -73,-96Z")

    fun cut(style: HairStyle, pixels: Int): Bitmap {
        val result = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.scale(pixels / 1254f, pixels / 1254f)
        canvas.back(style)
        // Trace the top sweep, ear, stud and cheek. The original bun is outside
        // this cut. The bell hangs on a separate layer from the gold bead.
        canvas.withSave {
            clipPath(path("M0,0 H1240 V514 L1035,523 Q1006,613 902,653 C969,704 911,810 856,829 Q854,846 832,844 L794,834 Q762,930 707,970 L750,1098 H0Z"))
            drawBitmap(art, null, Rect(0, 0, 1254, 1254), paint)
        }
        canvas.front(style)
        return result
    }

    private fun Canvas.piece(shape: Path, light: Float) {
        withSave { translate(0f, 11f); drawPath(shape, shadow) }
        paint.shader = stock
        paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(light, light, light, 1f) })
        drawPath(shape, paint)
        paint.shader = null
        paint.colorFilter = null
        drawPath(shape, rim)
    }

    private fun Canvas.oval(x: Float, y: Float, rx: Float, ry: Float, light: Float) {
        piece(Path().apply { addOval(x-rx, y-ry, x+rx, y+ry, Path.Direction.CW) }, light)
    }

    private fun Canvas.knot(x: Float, y: Float, scale: Float, coil: Boolean = true) = withSave {
        translate(x, y)
        scale(scale, scale)
        oval(0f, 0f, 191f, 195f, .75f)
        if (coil) {
            piece(path("M-174,-49 C-65,-281 207,-96 174,74 Q161,126 98,150 C193,-53 -56,-130 -174,-49Z"), 1.14f)
            piece(path("M-135,130 C15,191 175,21 45,-44 C226,-2 152,244 -50,181Z"), .98f)
        }
    }

    private fun Canvas.pleats(x: Float, y: Float, n: Int, angle: Float, step: Float, scale: Float) = withSave {
        translate(x, y)
        scale(scale, scale)
        rotate(angle)
        repeat(n) { i ->
            piece(leaf, .88f + .14f * (i % 3))
            rotate(step)
        }
    }

    // Alternate overlapping tapered strips, following either a curve or the hanging plait.
    private fun Canvas.weave(i: Int, taper: Float) = withSave {
        scale(if (i % 2 == 0) taper else -taper, taper)
        piece(fold, if (i % 2 == 0) 1.18f else .84f)
    }

    private fun Canvas.braid(x: Float, y: Float, angle: Float, count: Int, scale: Float) = withSave {
        translate(x, y)
        rotate(angle)
        scale(scale, scale)
        for (i in 0 until count * 2) {
            val taper = 1f - .032f * i
            weave(i, taper)
            translate(0f, 52f * taper)
        }
        oval(0f, 15f, 51f, 49f, .77f)
        bud(0f, 2f, 23f, 0xffffb42c.toInt())
    }

    private fun Canvas.bud(x: Float, y: Float, r: Float, color: Int = 0xffffeac2.toInt()) {
        drawCircle(x, y + 7f, r + 2f, shadow)
        paint.color = color
        drawCircle(x, y, r, paint)
        paint.color = 0xfffffbe5.toInt()
        drawCircle(x - r * .23f, y - r * .28f, r * .55f, paint)
        paint.color = Color.WHITE
    }

    private fun Canvas.waves() {
        piece(path("M219,522 C117,688 262,830 207,914 Q301,1001 407,954 L329,603Z"), .77f)
        piece(path("M791,383 Q1158,437 1062,710 C1006,864 1089,890 1037,967 Q913,1090 733,987 L699,730Z"), .72f)
        piece(path("M983,497 C1178,592 919,863 1063,945 C889,942 923,811 956,711Z"), .98f)
        piece(path("M224,590 Q129,688 239,802 Q264,840 229,916 Q316,854 274,765Z"), 1.02f)
    }

    private fun Canvas.back(style: HairStyle) {
        when (style) {
            HairStyle.SideKnot -> knot(938f, 729f, .97f, coil = false)
            HairStyle.CrownPlait -> knot(911f, 710f, .84f)
            HairStyle.HighLoop -> {
                knot(893f, 320f, .93f)
                oval(948f, 290f, 84f, 98f, .77f)
                oval(932f, 313f, 78f, 72f, 1.04f)
            }
            HairStyle.LooseWaves -> waves()
            HairStyle.Jasmine -> {
                knot(935f, 654f, 1.04f)
                withSave {
                    translate(936f, 656f)
                    rotate(-72f)
                    repeat(9) {
                        bud(164f, 0f, 30f)
                        bud(190f, 18f, 24f)
                        rotate(17f)
                    }
                }
            }
            HairStyle.DoubleRoll -> oval(870f, 763f, 151f, 206f, .71f)
            HairStyle.SidePlait -> braid(939f, 558f, -3f, 6, .93f)
            HairStyle.FanKnot -> pleats(845f, 434f, 6, -42f, 21f, 1.51f)
            HairStyle.LowCoil -> knot(889f, 764f, .92f)
            HairStyle.HalfUp -> {
                waves()
                pleats(958f, 493f, 4, -18f, 26f, .92f)
            }
            HairStyle.TwinPlaits -> {
                braid(204f, 626f, -12f, 5, .79f)
                braid(997f, 576f, 9f, 6, .87f)
            }
            HairStyle.BraidedBun -> {
                knot(947f, 636f, .92f, coil = false)
                pleats(950f, 636f, 9, 5f, 40f, 1f)
                oval(951f, 637f, 68f, 68f, .65f)
            }
        }
    }

    private fun Canvas.front(style: HairStyle) {
        when (style) {
            HairStyle.SideKnot -> piece(path("M325,325 C527,117 784,440 980,252 C820,514 558,210 325,325Z"), 1.12f)
            HairStyle.CrownPlait -> withSave {
                translate(600f, 586f)
                rotate(-53f)
                repeat(20) { i ->
                    withSave {
                        translate(0f, -371f)
                        rotate(-90f)
                        weave(i, .65f)
                    }
                    rotate(5.6f)
                }
            }
            HairStyle.HighLoop -> {
                piece(path("M418,316 C555,185 892,440 946,247 Q965,531 418,316Z"), .88f)
                bud(913f, 287f, 21f, 0xffffb839.toInt())
                bud(966f, 301f, 15f)
            }
            HairStyle.LooseWaves -> piece(path("M347,232 C566,109 718,457 968,284 C758,492 571,237 347,232Z"), 1.18f)
            HairStyle.Jasmine -> piece(path("M268,420 C484,269 653,697 972,421 C739,760 536,318 268,420Z"), .88f)
            HairStyle.DoubleRoll, HairStyle.TwinPlaits -> {
                piece(path("M481,340 C478,78 1022,185 1025,493 Q1009,594 793,580 C692,549 644,497 534,526 Q412,548 390,445Z"), .94f)
                piece(path("M471,339 C521,437 726,248 984,437 C840,371 697,579 497,472 Q459,422 471,339Z"), 1.20f)
                piece(path("M470,336 C403,186 204,354 236,535 C315,397 446,529 470,336Z"), 1.07f)
                if (style == HairStyle.DoubleRoll) {
                    piece(path("M471,339 Q531,531 812,449 Q941,409 978,485 Q863,449 813,516 Q561,605 471,339Z"), .8f)
                    piece(path("M469,331 Q412,450 302,400 Q213,449 248,544 Q365,424 414,467Z"), 1.22f)
                }
            }
            HairStyle.SidePlait, HairStyle.BraidedBun -> withSave {
                translate(376f, 199f)
                rotate(-87f)
                repeat(16) { i ->
                    val taper = .69f - .016f * i
                    weave(i, taper)
                    translate(0f, 60f * taper)
                    rotate(3.8f)
                }
            }
            HairStyle.FanKnot -> piece(path("M295,326 C518,245 725,501 937,292 C827,592 558,261 295,326Z"), 1.26f)
            HairStyle.LowCoil -> {
                piece(path("M302,343 C556,160 755,657 1001,412 C849,678 573,328 302,343Z"), 1.20f)
                withSave { translate(975f, 522f); rotate(-24f); repeat(3) { bud(0f, 0f, 16f); translate(-45f, 0f) } }
            }
            HairStyle.HalfUp -> piece(path("M410,182 C520,161 916,489 968,350 C935,554 530,233 410,182Z"), 1.24f)
        }
    }
}
