package app.dotshermes.voice

import android.app.Activity
import android.content.Context
import android.graphics.*
import android.hardware.input.InputManager
import android.os.Build
import android.provider.Settings
import android.view.*
import android.view.WindowManager.LayoutParams
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.displayName
import androidx.compose.ui.graphics.toArgb
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Only the portrait and the caption can receive taps. The ink sits in its own
 * window, below both. No accessibility service or touch forwarding is involved. */
internal class GuideOverlay(
    private val activity: Activity,
    private val look: DotAppearance,
    private val onReturn: () -> Unit,
) {
    private val context: Context by lazy {
        if (Build.VERSION.SDK_INT >= 30) {
            @Suppress("DEPRECATION")
            activity.createDisplayContext(activity.windowManager.defaultDisplay)
                .createWindowContext(LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else activity.applicationContext
    }
    private val wm by lazy { context.getSystemService(WindowManager::class.java) }
    private val density get() = context.resources.displayMetrics.density
    private val shown = mutableSetOf<View>()
    private var step: GuideHint? = null
    private var captions = true
    private var status = ""
    private var expanded = false
    private var head: GuideHead? = null
    private var dockLeft = false
    private var dockHeight: Float? = null
    private var dragging = false
    private var ink: View? = null
    private var label: CaptionWindow? = null

    // The capture worker samples only the other app, ignoring our own moving lines.
    @Volatile var mask = Region()
        private set

    fun hide() {
        shown.toList().forEach { remove(it) }
        dragging = false
        step = null
        expanded = false
        head = null
        ink = null
        label = null
        mask = Region()
    }

    private fun remove(view: View?) {
        if (view != null && shown.remove(view)) runCatching { wm.removeViewImmediate(view) }
    }

    fun show(hint: GuideHint?, captions: Boolean, status: String = this.status): Boolean {
        if (!Settings.canDrawOverlays(activity)) {
            hide()
            return false
        }
        if (step != hint || !captions) expanded = false
        step = hint
        this.captions = captions
        this.status = status
        return try {
            if (!dragging) position()
            true
        } catch (_: RuntimeException) {
            // Permission can be revoked between the check and addView.
            hide()
            false
        }
    }

    private fun place(view: View, bounds: Rect, drawing: Boolean = false) {
        val params = guideWindow(context, bounds, drawing)
        if (view is CaptionWindow) params.flags = params.flags or LayoutParams.FLAG_SECURE
        if (view in shown) wm.updateViewLayout(view, params) else {
            wm.addView(view, params)
            shown.add(view)
        }
    }

    @Suppress("DEPRECATION")
    private fun position() {
        val full: Rect
        val safe: Rect
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = wm.maximumWindowMetrics
            full = metrics.bounds
            val pad = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            safe = Rect(full.left + pad.left, full.top + pad.top, full.right - pad.right, full.bottom - pad.bottom)
        } else {
            val real = Point().also { wm.defaultDisplay.getRealSize(it) }
            full = Rect(0, 0, real.x, real.y)
            val pad = activity.window.decorView.rootWindowInsets
            safe = Rect(pad?.stableInsetLeft ?: 0, pad?.stableInsetTop ?: 0,
                real.x - (pad?.stableInsetRight ?: 0), real.y - (pad?.stableInsetBottom ?: 0))
        }
        val d = density
        fun dp(n: Int) = (n * d).roundToInt()
        safe.inset(dp(8), dp(8))
        val size = minOf(dp(66), safe.width(), safe.height())
        check(size > 0)
        val target = step?.target?.let {
            RectF(it.left * full.width(), it.top * full.height(), it.right * full.width(), it.bottom * full.height())
        }
        val travel = safe.height() - size
        val preferredTop = dockHeight?.let { safe.top + (travel * it).roundToInt() }
        val area = guideArea(safe, target, size, dp(88), preferredTop)
        val portrait = head ?: GuideHead(context, look, size).apply {
            contentDescription = "Return to call with ${look.displayName}"
            setOnClickListener { onReturn() }
            onRotation = {
                if (head === this) {
                    dragging = false
                    show(null, this@GuideOverlay.captions)
                }
            }
            head = this
        }
        portrait.contentDescription = "$status. Return to call with ${look.displayName}"
        val nextMask = Region()
        fun mark(rect: Rect) {
            nextMask.op(Rect(rect).apply { inset(-dp(4), -dp(4)) }, Region.Op.UNION)
        }
        val h = step
        val space = min(dp(288), area.width() - size - dp(7))
        val above = target == null || area.bottom <= target.top
        val cap = if ((status.isNotEmpty() || h != null && captions) && space >= dp(104)) {
            GuideCaption(context, h.takeIf { captions }, expanded, status) {
                expanded = !expanded
                show(step, this.captions)
            }.also {
                it.measure(View.MeasureSpec.makeMeasureSpec(space, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(minOf(dp(168), area.height()), View.MeasureSpec.AT_MOST))
            }
        } else null
        val height = max(size, cap?.measuredHeight ?: 0)
        val top = when {
            target == null -> area.top + (area.height() - size) / 4
            above -> area.bottom - height
            else -> area.top
        }
        val headTop = preferredTop?.coerceIn(area.top, area.bottom - size)
            ?: (top + if (above && target != null) height - size else 0)
        val x = if (dockLeft) area.left else area.right - size
        val face = Rect(x, headTop, x + size, headTop + size)
        val drag = Rect(face)
        portrait.onMove = { dx, dy ->
            if (!dragging) {
                dragging = true
                remove(label)
                label = null
                remove(ink)
                ink = null
            }
            drag.offsetTo((x + dx).coerceIn(safe.left, safe.right - size),
                (headTop + dy).coerceIn(safe.top, safe.bottom - size))
            mask = Region(drag)
            try { place(portrait, drag) } catch (_: RuntimeException) { hide() }
        }
        portrait.onDrop = { commit ->
            if (dragging) {
                dragging = false
                if (commit) {
                    dockLeft = drag.centerX() < safe.centerX()
                    dockHeight = (drag.top - safe.top).toFloat() / travel.coerceAtLeast(1)
                }
                show(step, this.captions)
            }
        }
        mark(face)
        remove(ink)
        ink = null
        if (target != null) {
            val stroke = GuideInk(context, face, target, look.palette.base.toArgb())
            nextMask.op(stroke.mask(full), Region.Op.UNION)
            val box = stroke.bounds()
            if (box.intersect(full)) {
                ink = stroke
                place(stroke, box, drawing = true)
            }
        }
        place(portrait, face)
        if (cap != null) {
            val right = if (dockLeft) face.right + dp(7) + cap.measuredWidth else face.left - dp(7)
            val y = if (target == null || dockHeight != null) (face.centerY() - cap.measuredHeight / 2)
                .coerceIn(area.top, area.bottom - cap.measuredHeight) else top + (height - cap.measuredHeight) / 2
            val rect = Rect(right - cap.measuredWidth, y, right, y + cap.measuredHeight)
            val window = label ?: CaptionWindow(context).also { label = it }
            var initial = true
            window.replace(cap, rect, area, dockLeft) { box ->
                if (window === label) {
                    val covered = Region(nextMask)
                    covered.op(Rect(box).apply { inset(-dp(4), -dp(4)) }, Region.Op.UNION)
                    mask = covered
                    try {
                        place(window, box, drawing = h == null || !captions)
                    } catch (error: RuntimeException) {
                        if (initial) throw error
                        hide()
                    }
                }
            }
            initial = false
        } else {
            remove(label)
            label = null
            mask = nextMask
        }
    }
}

// Pick the side with more room, keeping at least a finger's width around the target
// when available. With a very tall target, fall back to a side pocket for the head.
internal fun guideArea(safe: Rect, target: RectF?, head: Int, gap: Int, preferredTop: Int? = null): Rect {
    if (target == null) return Rect(safe)
    val above = target.top.toInt() - safe.top
    val topOfLowerArea = kotlin.math.ceil(target.bottom).toInt()
    val below = safe.bottom - topOfLowerArea
    val preferAbove = preferredTop?.let { it + head / 2f <= target.centerY() } ?: (above >= below)
    return Rect(safe).apply {
        when {
            above >= head && (preferAbove || below < head) -> bottom = target.top.toInt() - min(gap, above - head)
            below >= head -> top = topOfLowerArea + min(gap, below - head)
            target.left - left >= head -> right = target.left.toInt()
            right - target.right >= head -> left = kotlin.math.ceil(target.right).toInt()
            else -> error("No clear space for the overlay")
        }
    }
}

@Suppress("RtlHardcoded")
internal fun guideWindow(context: Context, box: Rect, drawing: Boolean): LayoutParams {
    val flags = LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_NOT_FOCUSABLE or
        LayoutParams.FLAG_NOT_TOUCH_MODAL or (if (drawing) LayoutParams.FLAG_NOT_TOUCHABLE else LayoutParams.FLAG_SECURE)
    return LayoutParams(box.width(), box.height(), LayoutParams.TYPE_APPLICATION_OVERLAY, flags,
        PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.LEFT or Gravity.TOP
        x = box.left
        y = box.top
        if (Build.VERSION.SDK_INT >= 30) {
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (drawing) {
            // Android 12+ blocks taps through opaque application overlays.
            alpha = if (Build.VERSION.SDK_INT >= 31)
                min(.76f, context.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch)
            else .76f
        }
    }
}
