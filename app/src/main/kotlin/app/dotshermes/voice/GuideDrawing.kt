package app.dotshermes.voice

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.PathParser
import app.dotshermes.LauncherIcon
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.dot.HairStyle
import app.dotshermes.ui.dot.PaperFace
import app.dotshermes.ui.dot.PaperPose
import kotlin.math.roundToInt

private val CALL_SURFACE = 0xFF202124.toInt()
private val CALL_MINT = 0xFF94E5BB.toInt()

internal class GuideHead(context: Context, look: DotAppearance, side: Int) : View(context) {
    var onMove: (Int, Int) -> Unit = { _, _ -> }
    var onDrop: (Boolean) -> Unit = {}
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var moving = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Raw coordinates stay stable while the overlay window moves beneath the finger.
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                moving = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - startX
                val dy = event.rawY - startY
                if (moving || dx * dx + dy * dy > slop * slop) {
                    moving = true
                    onMove(dx.roundToInt(), dy.roundToInt())
                }
            }
            MotionEvent.ACTION_UP -> if (moving) onDrop(true) else performClick()
            MotionEvent.ACTION_CANCEL -> if (moving) onDrop(false)
        }
        return true
    }

    var onRotation: () -> Unit = {}
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Projection re-measures its own bounds. Never keep pointing at old coordinates.
        post { onRotation() }
    }

    private val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val call = PathParser.createPathFromPathData(
        "M6.65 10.8A15 15 0 0 0 13.2 17.35L15.35 15A1 1 0 0 1 16.35 14.96Q18.2 15.6 20.3 15.6Q21.5 15.6 21.5 16.8V20Q21.5 21.5 20 21.5A17.5 17.5 0 0 1 2.5 4Q2.5 2.5 4 2.5H7.4Q8.4 2.5 8.4 3.5Q8.4 5.6 9 7.5Q9.2 8 8.8 8.5Z")
    private val image = PaperFace.create(context, look.palette.id, side, HairStyle.current())?.let {
        Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { it.draw(Canvas(this), PaperPose.Rest) }
    } ?: LauncherIcon.portrait(context, look.palette.id, side)
    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        brush.color = CALL_SURFACE
        canvas.drawCircle(w / 2, w / 2, w / 2, brush)
        canvas.drawBitmap(image, null, RectF(.06f * w, .06f * w, .94f * w, .94f * w), brush)
        canvas.drawCircle(.8f * w, .8f * w, .21f * w, brush)
        brush.color = CALL_MINT
        canvas.drawCircle(.8f * w, .8f * w, .165f * w, brush)
        brush.color = CALL_SURFACE
        canvas.translate(.68f * w, .68f * w)
        canvas.scale(w / 100f, w / 100f)
        canvas.drawPath(call, brush)
    }
}

// Lay out and announce the full string once. Only drawing opacity changes during the reveal.
internal class CaptionWords(text: SpannableStringBuilder) {
    private val words = Regex("\\S+").findAll(text).map { it.range }.toList()
    private var first = words.size
    private var stagger = 0f
    var elapsed = 0f

    init {
        words.forEachIndexed { index, range ->
            text.setSpan(object : CharacterStyle() {
                override fun updateDrawState(paint: TextPaint) {
                    if (index < first) return
                    val fraction = ((elapsed - (index - first) * stagger) / 130f).coerceIn(0f, 1f)
                    paint.alpha = (paint.alpha * fraction).roundToInt()
                }
            }, range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    fun begin(text: CharSequence, previous: CharSequence?): Long {
        val old = previous?.toString().orEmpty()
        val common = text.toString().commonPrefixWith(old).length
        val prefix = if (old.getOrNull(common)?.isWhitespace() == false) common - 1 else common
        first = words.count { it.last < prefix }
        val count = words.size - first
        if (count == 0) return 0
        elapsed = 0f
        stagger = if (count < 4) 0f else minOf(36f, 450f / (count - 1))
        return 130L + ((count - 1) * stagger).roundToInt()
    }
}

internal class GuideCaption(
    context: Context, hint: GuideHint?, expanded: Boolean, status: String = "", toggle: () -> Unit,
) : ScrollView(context) {
    private lateinit var words: CaptionWords
    private var animator: ValueAnimator? = null
    val captionText: CharSequence get() = (getChildAt(0) as TextView).text

    fun reveal(previous: CharSequence?) {
        animator?.end()
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val length = words.begin(captionText, previous)
        if (length == 0L) return
        animator = ValueAnimator.ofFloat(0f, length.toFloat()).apply {
            duration = length
            startDelay = if (previous.isNullOrEmpty()) 0L else 45L
            interpolator = LinearInterpolator()
            addUpdateListener {
                words.elapsed = it.animatedValue as Float
                getChildAt(0).invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.end()
        animator = null
        super.onDetachedFromWindow()
    }

    init {
        val d = resources.displayMetrics.density
        fun dp(x: Int) = (x * d).roundToInt()
        val textView = object : TextView(context) {
            val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = CALL_MINT
                strokeWidth = 2.5f * d
                strokeCap = Paint.Cap.ROUND
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val y = if (expanded) paddingTop + lineHeight * .5f else height * .5f
                intArrayOf(2, 5, 8, 4, 2).forEachIndexed { i, h ->
                    val x = (13 + i * 4) * d
                    canvas.drawLine(x, y - h * d, x, y + h * d, brush)
                }
                if (hint == null) return
                val x = width - 18 * d
                val rise = if (expanded) 2 * d else -2 * d
                canvas.drawLine(x - 5 * d, y - rise, x, y + rise, brush)
                canvas.drawLine(x, y + rise, x + 5 * d, y - rise, brush)
            }
        }.apply {
            textSize = 16.5f
            setTextColor(Color.WHITE)
            setPadding(dp(38), dp(10), dp(if (hint == null) 14 else 32), dp(10))
            minHeight = dp(51)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = if (expanded) Int.MAX_VALUE else if (status.isEmpty()) 2 else 3
            ellipsize = if (expanded) null else TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            text = SpannableStringBuilder(status).apply label@{
                if (status == "Screen visible") {
                    setSpan(ForegroundColorSpan(CALL_MINT), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (hint == null) return@label
                if (isNotEmpty()) append("\n")
                val titleStart = length
                append(hint.title)
                setSpan(StyleSpan(Typeface.BOLD), titleStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (expanded && hint.detail.isNotBlank()) {
                    append("\n")
                    val start = length
                    append(hint.detail)
                    setSpan(ForegroundColorSpan(0xFFD6D7DB.toInt()), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(RelativeSizeSpan(.93f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }.also { words = CaptionWords(it) }
            if (hint != null) setOnClickListener { toggle() }
        }
        background = GradientDrawable().apply {
            setColor(CALL_SURFACE)
            setStroke(dp(1), 0x30FFFFFF)
            val r = 23 * d
            cornerRadii = floatArrayOf(r, r, r, r, 7 * d, 7 * d, r, r)
        }
        clipToOutline = true
        addView(textView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }
}

/** Both paths use real display coordinates, as does the capture mask. */
internal class GuideInk(context: Context, head: Rect, target: RectF, accent: Int) : View(context) {
    private val d = resources.displayMetrics.density
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4 * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = accent
    }
    private val edge = Paint(pen).apply {
        color = if (ColorUtils.calculateLuminance(accent) > .46) 0xA0000000.toInt() else 0xBEFFFFFF.toInt()
        strokeWidth += 2 * d
    }
    private val arrow = Path()
    private val loop = Path()
    private val origin = IntArray(2)
    private val part = Path()
    private var start = 0L
    private val animate = ValueAnimator.areAnimatorsEnabled()

    init {
        val box = RectF(target).apply { inset(-8 * d, -7 * d) }
        val direction = if (head.exactCenterY() < box.centerY()) 1f else -1f
        val x = head.exactCenterX()
        val y = if (direction > 0) head.bottom.toFloat() else head.top.toFloat()
        val tipX = box.centerX() + box.width() * .22f
        val tipY = if (direction > 0) box.top else box.bottom
        // Short, offset second pass at the top edge gives the loop a hand-drawn finish.
        loop.arcTo(box, 304f, -359f, true)
        loop.arcTo(RectF(box).apply { offset(-3 * d, 2 * d) }, 305f, -49f, false)
        if ((tipY - y) * direction > 32 * d) {
            arrow.moveTo(x, y)
            arrow.cubicTo(x - 3 * d, y + (tipY - y) * .55f, tipX + 20 * d, tipY - direction * 20 * d, tipX, tipY)
            arrow.lineTo(tipX + 16 * d, tipY - direction * 2 * d)
            arrow.lineTo(tipX, tipY)
            arrow.lineTo(tipX + 2 * d, tipY - direction * 16 * d)
        }
    }

    private val path = Path().apply { addPath(arrow); addPath(loop) }
    private val outline = Path().also { Paint(edge).apply { strokeWidth += 8 * d }.getFillPath(path, it) }

    fun mask(display: Rect) = Region().apply { setPath(outline, Region(display)) }
    @Suppress("DEPRECATION")
    fun bounds() = Rect().also { dst -> RectF().apply { outline.computeBounds(this, true) }.roundOut(dst) }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(origin)
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
        if (start == 0L) start = SystemClock.uptimeMillis()
        val elapsed = if (animate) SystemClock.uptimeMillis() - start else 1000
        stroke(canvas, arrow, elapsed / 330f)
        stroke(canvas, loop, (elapsed - 330) / 450f)
        if (elapsed < 780) postInvalidateOnAnimation()
    }

    private fun stroke(canvas: Canvas, line: Path, fraction: Float) {
        if (fraction <= 0 || line.isEmpty) return
        val visible = if (fraction >= 1) line else {
            val length = PathMeasure(line, false)
            part.rewind()
            length.getSegment(0f, length.length * fraction, part, true)
            part
        }
        canvas.drawPath(visible, edge)
        canvas.drawPath(visible, pen)
    }
}
