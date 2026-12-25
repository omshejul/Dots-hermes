package app.dotshermes.voice

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** One overlay surface. The text always has its final wrapping, even mid-resize. */
internal class CaptionWindow(context: Context) : FrameLayout(context) {
    private var animation: ValueAnimator? = null
    private var shell: Drawable? = null
    private val clip = Path()
    private val local = RectF()
    private val radius = 23f * resources.displayMetrics.density
    private val radii = FloatArray(8)
    val visibleBox = Rect()
    val current get() = getChildAt(childCount - 1) as? GuideCaption

    fun replace(next: GuideCaption, bounds: Rect, area: Rect, dockLeft: Boolean, place: (Rect) -> Unit) {
        stop()
        val old = current
        val start = Rect(visibleBox)
        // Moving to the other side of a target must never sweep across the control.
        val resize = old != null && (start.right == bounds.right || start.left == bounds.left) && area.contains(start) &&
            Rect.intersects(start, bounds) &&
            ValueAnimator.areAnimatorsEnabled()
        if (!resize) removeAllViews()
        val envelope = Rect(bounds)
        if (resize) envelope.union(start)
        // Keep the small corner next to the portrait on either edge.
        val corner = if (dockLeft) 6 else 4
        radii.fill(radius)
        radii.fill(radius * 7 / 23, corner, corner + 2)
        (next.background as android.graphics.drawable.GradientDrawable).cornerRadii = radii
        shell = next.background
        next.background = null
        next.clipToOutline = false
        old?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        old?.getChildAt(0)?.isClickable = false
        addView(next, LayoutParams(bounds.width(), bounds.height(), Gravity.LEFT or Gravity.TOP))
        fun drawAt(box: Rect) {
            visibleBox.set(box)
            local.set(box)
            local.offset(-envelope.left.toFloat(), -envelope.top.toFloat())
            next.translationX = (box.left - envelope.left).toFloat()
            next.translationY = (box.top - envelope.top).toFloat()
            invalidate()
        }
        place(Rect(envelope))
        next.reveal(old?.captionText)
        if (!resize) {
            drawAt(bounds)
            return
        }
        val outgoing = requireNotNull(old)
        // A shared status line belongs to the incoming layout only. Two copies
        // would briefly pass through each other as the left edge moves.
        val shared = outgoing.captionText.toString().substringBefore('\n') ==
            next.captionText.toString().substringBefore('\n')
        if (shared) outgoing.visibility = INVISIBLE else next.alpha = 0f
        outgoing.translationX = (start.left - envelope.left).toFloat()
        outgoing.translationY = (start.top - envelope.top).toFloat()
        outgoing.isEnabled = false
        drawAt(start)
        val frame = Rect()
        animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 230
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener {
                val t = it.animatedValue as Float
                fun mix(a: Int, b: Int) = a + ((b - a) * t).roundToInt()
                frame.set(mix(start.left, bounds.left), mix(start.top, bounds.top),
                    mix(start.right, bounds.right), mix(start.bottom, bounds.bottom))
                if (!shared) {
                    outgoing.alpha = (1f - t * 2.2f).coerceAtLeast(0f)
                    next.alpha = 1f - outgoing.alpha
                }
                drawAt(frame)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(anim: Animator) {
                    animation = null
                    removeView(outgoing)
                    envelope.set(bounds)
                    drawAt(bounds)
                    if (isAttachedToWindow) place(bounds)
                }
            })
        }
        animation?.start()
    }

    private fun stop() {
        animation?.apply { removeAllListeners(); cancel() }
        animation = null
        while (childCount > 1) removeViewAt(0)
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun dispatchDraw(canvas: Canvas) {
        shell?.apply {
            setBounds(local.left.roundToInt(), local.top.roundToInt(), local.right.roundToInt(), local.bottom.roundToInt())
            draw(canvas)
        }
        clip.rewind()
        clip.addRoundRect(local, radii, Path.Direction.CW)
        val saved = canvas.save()
        canvas.clipPath(clip)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(saved)
    }
}
