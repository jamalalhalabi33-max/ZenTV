package com.example.ui.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.example.R
import kotlin.math.cos
import kotlin.math.exp

/**
 * Tactile Material-3-inspired toggle switch with physical underdamped spring motion
 * on thumb translation and smooth track color interpolation.
 */
class ZenSpringSwitch @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var isChecked: Boolean = false
        private set

    private var progress: Float = 0f
    private var stretchFactor: Float = 0f
    private var springAnimator: ValueAnimator? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x33000000
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val trackRect = RectF()
    private val borderRect = RectF()

    private val offTrackColor = 0xFF282520.toInt()
    private val onTrackColor = ContextCompat.getColor(context, R.color.zen_gold)
    private val offBorderColor = 0xFF3E3931.toInt()
    private val offThumbColor = 0xFFC5C0B6.toInt()
    private val onThumbColor = 0xFF141311.toInt()

    private val isTvDevice = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context)
    private val density = resources.displayMetrics.density
    private val desiredWidthPx = (48f * density + 0.5f).toInt()
    private val desiredHeightPx = (28f * density + 0.5f).toInt()

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun cancelActiveAnimator() {
        val active = springAnimator ?: return
        springAnimator = null
        active.removeAllUpdateListeners()
        active.removeAllListeners()
        active.cancel()
    }

    fun setChecked(checked: Boolean, animate: Boolean) {
        if (isChecked == checked && springAnimator == null) {
            progress = if (checked) 1f else 0f
            stretchFactor = 0f
            invalidate()
            return
        }
        isChecked = checked
        cancelActiveAnimator()

        val target = if (checked) 1f else 0f
        if (!animate || !isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            progress = target
            stretchFactor = 0f
            invalidate()
            return
        }

        val start = progress
        val delta = target - start
        val animator = if (isTvDevice) {
            val dur = com.example.ui.util.ZenMotion.switchDurationMs()
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = dur
                interpolator = com.example.ui.util.ZenMotion.SPRING_SNAPPY_INTERPOLATOR
                addUpdateListener { anim ->
                    val f = anim.animatedFraction
                    progress = start + delta * f
                    stretchFactor = (4f * f * (1f - f)).coerceAtLeast(0f) * 0.12f
                    invalidate()
                }
                doOnEndOrCancel {
                    progress = target
                    stretchFactor = 0f
                    if (springAnimator === this) {
                        springAnimator = null
                    }
                    invalidate()
                }
            }
        } else {
            val dur = com.example.ui.util.ZenMotion.switchDurationMs()
            val dampingFactor = com.example.ui.util.ZenMotion.switchDampingFactor()
            val bounceAmt = com.example.ui.util.ZenMotion.switchBounceAmount()
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = dur
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedFraction
                    // Damped spring response: natural bounce & swift settle without oscillation tail
                    val damping = exp(-dampingFactor * t)
                    val spring = 1f - damping * cos(12.5f * t)
                    progress = (start + delta * spring).coerceIn(-bounceAmt * 0.5f, 1f + bounceAmt * 0.5f)
                    stretchFactor = (damping * kotlin.math.sin(9.0f * t)).coerceIn(-0.18f, 0.18f)
                    invalidate()
                }
                doOnEndOrCancel {
                    progress = target
                    stretchFactor = 0f
                    if (springAnimator === this) {
                        springAnimator = null
                    }
                    invalidate()
                }
            }
        }
        springAnimator = animator
        animator.start()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (springAnimator == null) {
            progress = if (isChecked) 1f else 0f
            stretchFactor = 0f
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelActiveAnimator()
        progress = if (isChecked) 1f else 0f
        stretchFactor = 0f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(desiredWidthPx, widthMeasureSpec)
        val h = resolveSize(desiredHeightPx, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val clampedProgress = progress.coerceIn(0f, 1f)
        val strokeW = 1.1f * density
        val radius = h / 2f

        trackRect.set(0f, 0f, w, h)
        trackPaint.color = blendColor(offTrackColor, onTrackColor, clampedProgress)
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        val borderAlpha = ((1f - clampedProgress) * 255f).toInt().coerceIn(0, 255)
        if (borderAlpha > 0) {
            borderPaint.strokeWidth = strokeW
            borderPaint.color = (offBorderColor and 0x00FFFFFF) or (borderAlpha shl 24)
            val halfStroke = strokeW / 2f
            borderRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)
            canvas.drawRoundRect(borderRect, radius - halfStroke, radius - halfStroke, borderPaint)
        }

        // Thumb grows subtly from 20dp (off) -> 22dp (on) + mild spring stretch while sliding
        val baseThumbR = lerp(10.0f * density, 11.0f * density, clampedProgress)
        val inset = (h / 2f)
        val travel = w - inset * 2f
        val thumbCx = inset + travel * progress
        val thumbCy = h / 2f

        val stretchRx = baseThumbR * (1f + kotlin.math.abs(stretchFactor) * 0.35f)
        val stretchRy = baseThumbR * (1f - kotlin.math.abs(stretchFactor) * 0.14f)

        canvas.drawOval(
            thumbCx - stretchRx,
            thumbCy - stretchRy + 0.9f * density,
            thumbCx + stretchRx,
            thumbCy + stretchRy + 0.9f * density,
            thumbShadowPaint
        )

        thumbPaint.color = blendColor(offThumbColor, onThumbColor, clampedProgress)
        canvas.drawOval(
            thumbCx - stretchRx,
            thumbCy - stretchRy,
            thumbCx + stretchRx,
            thumbCy + stretchRy,
            thumbPaint
        )
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun blendColor(from: Int, to: Int, t: Float): Int =
        com.example.ui.util.ZenMotion.lerpArgb(from, to, t)

    private inline fun ValueAnimator.doOnEndOrCancel(crossinline block: () -> Unit) {
        addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) = block()
            override fun onAnimationCancel(animation: android.animation.Animator) = block()
        })
    }
}
