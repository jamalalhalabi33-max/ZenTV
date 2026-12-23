package com.example.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion
import kotlin.math.abs
import kotlin.math.min

/**
 * Obsidian-Gold dark-themed liquid spring toggle switch.
 *
 * Driven by a continuous, zero-allocation sub-stepped damped spring solver over
 * [Choreographer] for stable 60fps performance even on low-end Android TVs, with
 * instant pointer/key response, seamless mid-flight velocity-preserving reversal,
 * and a spam-resistant 1.03x click pulse locked to 75% of the switch duration.
 */
class ZenRiveSwitchView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val isTvDevice = MobileScreenHelper.isTelevisionDevice(context)

    private val trackOffPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_TRACK_OFF
    }
    private val trackOffBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = COLOR_TRACK_OFF_BORDER
    }
    private val trackOnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_TRACK_ON
    }
    private val trackOnBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = COLOR_TRACK_ON_BORDER
    }
    private val knobShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_KNOB_SHADOW
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_KNOB_OFF
    }
    private val knobRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = COLOR_KNOB_RIM_OFF
    }

    private val trackRect = RectF()
    private val trackBorderRect = RectF()
    private val knobRect = RectF()
    private val knobShadowRect = RectF()

    private var checkedState: Boolean = false

    // Live spring physics state in artboard units (centered at 0,0)
    private var curX: Float = OFF_REST_X
    private var velX: Float = 0f
    private var targetX: Float = OFF_REST_X

    private var curSize: Float = OFF_REST_SIZE
    private var velSize: Float = 0f
    private var targetSize: Float = OFF_REST_SIZE

    private var curW: Float = OFF_REST_SIZE
    private var curH: Float = OFF_REST_SIZE
    private var curR: Float = OFF_REST_RADIUS
    private var curAlpha: Float = 0f

    // Spam-resistant critically damped click scale pulse (1.0f -> 1.03f -> 1.0f in 240ms = 75% of 320ms)
    private var curClickScale: Float = 1.0f
    private var velClickScale: Float = 0f
    private var pulseExpandRemainingSec: Float = 0f

    private var animating: Boolean = false
    private var lastFrameNanos: Long = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!animating) return
            val prevNanos = lastFrameNanos
            lastFrameNanos = frameTimeNanos
            val rawDt = if (prevNanos == 0L) {
                FIXED_FRAME_DT
            } else {
                ((frameTimeNanos - prevNanos).coerceAtLeast(1_000_000L)) / 1_000_000_000f
            }
            val dt = rawDt.coerceIn(0.001f, MAX_FRAME_DT)
            stepPhysics(dt)
            applyClickScaleToView()
            invalidate()

            if (isAllSettled()) {
                animating = false
                lastFrameNanos = 0L
                applyRestPose(checkedState)
                resetClickPulse()
                invalidate()
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    var isChecked: Boolean
        get() = checkedState
        set(value) {
            setChecked(value, animate = false)
        }

    init {
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        applyRestPose(checkedState)
    }

    fun setChecked(checked: Boolean, animate: Boolean) {
        val changed = checkedState != checked
        checkedState = checked

        if (!animate || !isAttachedToWindow) {
            stopAnimation()
            applyRestPose(checked)
            resetClickPulse()
            invalidate()
            return
        }

        if (!changed && !animating) {
            applyRestPose(checked)
            invalidate()
            return
        }

        targetX = if (checked) ON_REST_X else OFF_REST_X
        targetSize = if (checked) ON_REST_SIZE else OFF_REST_SIZE

        if (!animating) {
            lastFrameNanos = System.nanoTime()
            stepPhysics(INITIAL_KICK_DT)
            applyClickScaleToView()
            animating = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
        invalidate()
    }

    /**
     * Triggers a smooth, spam-resistant 1.03x pulse whose total expand+settle span is
     * 75% of the switch's own toggle animation duration (~240ms vs ~320ms).
     * Repeated rapid clicks keep live scale and velocity continuous without overshooting
     * past 1.03x or ever getting stuck scaled up.
     */
    fun triggerClickPulse() {
        if (!isAttachedToWindow) {
            resetClickPulse()
            return
        }
        pulseExpandRemainingSec = PULSE_EXPAND_HOLD_SEC
        if (!animating) {
            lastFrameNanos = System.nanoTime()
            stepPhysics(INITIAL_KICK_DT)
            applyClickScaleToView()
            animating = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    fun pauseIfRunning() {
        if (animating || curClickScale != 1.0f) {
            stopAnimation()
            applyRestPose(checkedState)
            resetClickPulse()
            invalidate()
        }
    }

    private fun stopAnimation() {
        animating = false
        lastFrameNanos = 0L
        runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
    }

    private fun resetClickPulse() {
        pulseExpandRemainingSec = 0f
        curClickScale = 1.0f
        velClickScale = 0f
        applyClickScaleToView()
    }

    private fun applyClickScaleToView() {
        if (scaleX != curClickScale) scaleX = curClickScale
        if (scaleY != curClickScale) scaleY = curClickScale
    }

    private fun applyRestPose(checked: Boolean) {
        velX = 0f
        velSize = 0f
        if (checked) {
            curX = ON_REST_X
            targetX = ON_REST_X
            curSize = ON_REST_SIZE
            targetSize = ON_REST_SIZE
            curW = ON_REST_SIZE
            curH = ON_REST_SIZE
            curR = ON_REST_RADIUS
            curAlpha = 1f
        } else {
            curX = OFF_REST_X
            targetX = OFF_REST_X
            curSize = OFF_REST_SIZE
            targetSize = OFF_REST_SIZE
            curW = OFF_REST_SIZE
            curH = OFF_REST_SIZE
            curR = OFF_REST_RADIUS
            curAlpha = 0f
        }
    }

    private fun stepPhysics(dt: Float) {
        val stiffnessX = if (isTvDevice) TV_STIFFNESS_X else MOBILE_STIFFNESS_X
        val dampingX = if (isTvDevice) TV_DAMPING_X else MOBILE_DAMPING_X
        val stiffnessS = if (isTvDevice) TV_STIFFNESS_SIZE else MOBILE_STIFFNESS_SIZE
        val dampingS = if (isTvDevice) TV_DAMPING_SIZE else MOBILE_DAMPING_SIZE

        // Sub-step physics so dropped frames on low-end TV hardware never alter damping or stability.
        var remaining = dt
        while (remaining > 0f) {
            val step = min(remaining, MAX_SUB_STEP_DT)

            val accX = stiffnessX * (targetX - curX) - dampingX * velX
            velX += accX * step
            curX += velX * step

            val accS = stiffnessS * (targetSize - curSize) - dampingS * velSize
            velSize += accS * step
            curSize += velSize * step

            if (pulseExpandRemainingSec > 0f) {
                pulseExpandRemainingSec = (pulseExpandRemainingSec - step).coerceAtLeast(0f)
                val accScale = PULSE_UP_STIFFNESS * (CLICK_PULSE_SCALE - curClickScale) -
                    PULSE_UP_DAMPING * velClickScale
                velClickScale += accScale * step
                curClickScale = (curClickScale + velClickScale * step).coerceIn(1.0f, CLICK_PULSE_SCALE)
            } else if (abs(curClickScale - 1.0f) > SCALE_EPSILON || abs(velClickScale) > SCALE_VEL_EPSILON) {
                val accScale = PULSE_DOWN_STIFFNESS * (1.0f - curClickScale) -
                    PULSE_DOWN_DAMPING * velClickScale
                velClickScale += accScale * step
                curClickScale = (curClickScale + velClickScale * step).coerceIn(1.0f, CLICK_PULSE_SCALE)
            } else {
                curClickScale = 1.0f
                velClickScale = 0f
            }

            remaining -= step
        }

        // Clamp extreme bounds defensively while still permitting natural spring cushion.
        val clampedSize = curSize.coerceIn(OFF_REST_SIZE * 0.90f, ON_REST_SIZE * 1.07f)
        curX = curX.coerceIn(OFF_REST_X - 3.5f, ON_REST_X + 3.5f)

        val travelU = ((curX - OFF_REST_X) / (ON_REST_X - OFF_REST_X)).coerceIn(0f, 1f)
        // Smooth cubic tint ramp locked to live knob displacement
        curAlpha = travelU * travelU * (3f - 2f * travelU)

        // Velocity-driven liquid droplet elongation + subtle mid-flight volume swell
        val velNorm = (abs(velX) / STRETCH_VEL_REF).coerceIn(0f, 1f)
        val stretchCurve = velNorm * (2f - velNorm)
        val midFlight = (4f * travelU * (1f - travelU)).coerceIn(0f, 1f)

        val rawW = clampedSize * (1f + MAX_STRETCH_X * stretchCurve + 0.04f * midFlight)
        val rawH = clampedSize * (1f - MAX_SQUASH_Y * stretchCurve)
        curW = rawW.coerceIn(OFF_REST_SIZE * 0.88f, TRACK_W - 18f)
        curH = rawH.coerceIn(OFF_REST_SIZE * 0.82f, TRACK_H - 14f)
        curR = min(curW, curH) * 0.5f
    }

    private fun isKnobSettled(): Boolean {
        return abs(targetX - curX) < POS_EPSILON &&
            abs(velX) < VEL_EPSILON &&
            abs(targetSize - curSize) < POS_EPSILON &&
            abs(velSize) < VEL_EPSILON
    }

    private fun isPulseSettled(): Boolean {
        return pulseExpandRemainingSec <= 0f &&
            abs(curClickScale - 1.0f) < SCALE_EPSILON &&
            abs(velClickScale) < SCALE_VEL_EPSILON
    }

    private fun isAllSettled(): Boolean = isKnobSettled() && isPulseSettled()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = resources.displayMetrics.density
        val defaultW = (DEFAULT_WIDTH_DP * d + 0.5f).toInt()
        val defaultH = (DEFAULT_HEIGHT_DP * d + 0.5f).toInt()
        setMeasuredDimension(
            resolveSize(defaultW, widthMeasureSpec),
            resolveSize(defaultH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        if (availW <= 0f || availH <= 0f) return

        // Fit 360x240 Squash Toggle artboard (CONTAIN) and apply baked ViewModel scale=2.3f.
        val artboardFit = min(availW / ARTBOARD_W, availH / ARTBOARD_H)
        val unitScale = artboardFit * DEFAULT_TRACK_SCALE
        val cx = paddingLeft + availW * 0.5f
        val cy = paddingTop + availH * 0.5f

        val halfTrackW = TRACK_W * 0.5f * unitScale
        val halfTrackH = TRACK_H * 0.5f * unitScale
        val trackRadius = TRACK_RADIUS * unitScale
        trackRect.set(cx - halfTrackW, cy - halfTrackH, cx + halfTrackW, cy + halfTrackH)

        // 1. Dark Obsidian OFF Track + crisp subtle hairline rim
        canvas.drawRoundRect(trackRect, trackRadius, trackRadius, trackOffPaint)
        val offBorderAlpha = ((1f - curAlpha) * 255f + 0.5f).toInt().coerceIn(0, 255)
        if (offBorderAlpha > 0) {
            val strokePx = (1.35f * unitScale / 0.345f).coerceAtLeast(1f)
            val halfStroke = strokePx * 0.5f
            trackOffBorderPaint.strokeWidth = strokePx
            trackOffBorderPaint.alpha = offBorderAlpha
            trackBorderRect.set(
                trackRect.left + halfStroke,
                trackRect.top + halfStroke,
                trackRect.right - halfStroke,
                trackRect.bottom - halfStroke
            )
            canvas.drawRoundRect(
                trackBorderRect,
                (trackRadius - halfStroke).coerceAtLeast(0f),
                (trackRadius - halfStroke).coerceAtLeast(0f),
                trackOffBorderPaint
            )
        }

        // 2. Saturated Obsidian Gold ON Track + subtle specular rim
        val onAlphaInt = (curAlpha * 255f + 0.5f).toInt().coerceIn(0, 255)
        if (onAlphaInt > 0) {
            trackOnPaint.alpha = onAlphaInt
            canvas.drawRoundRect(trackRect, trackRadius, trackRadius, trackOnPaint)

            val rimAlpha = (curAlpha * 145f + 0.5f).toInt().coerceIn(0, 255)
            if (rimAlpha > 0) {
                val strokePx = (0.9f * unitScale / 0.345f).coerceAtLeast(0.75f)
                val halfStroke = strokePx * 0.5f
                trackOnBorderPaint.strokeWidth = strokePx
                trackOnBorderPaint.alpha = rimAlpha
                trackBorderRect.set(
                    trackRect.left + halfStroke,
                    trackRect.top + halfStroke,
                    trackRect.right - halfStroke,
                    trackRect.bottom - halfStroke
                )
                canvas.drawRoundRect(
                    trackBorderRect,
                    (trackRadius - halfStroke).coerceAtLeast(0f),
                    (trackRadius - halfStroke).coerceAtLeast(0f),
                    trackOnBorderPaint
                )
            }
        }

        // 3. High-contrast liquid knob with cheap Y-offset contact shadow (no GPU blur shaders)
        val knobCx = cx + curX * unitScale
        val halfKnobW = curW * 0.5f * unitScale
        val halfKnobH = curH * 0.5f * unitScale
        val knobRadius = curR * unitScale
        val shadowOffsetY = 2.6f * unitScale

        knobShadowRect.set(
            knobCx - halfKnobW,
            cy - halfKnobH + shadowOffsetY,
            knobCx + halfKnobW,
            cy + halfKnobH + shadowOffsetY
        )
        canvas.drawRoundRect(knobShadowRect, knobRadius, knobRadius, knobShadowPaint)

        knobRect.set(
            knobCx - halfKnobW,
            cy - halfKnobH,
            knobCx + halfKnobW,
            cy + halfKnobH
        )
        knobPaint.color = ZenMotion.lerpArgb(COLOR_KNOB_OFF, COLOR_KNOB_ON, curAlpha)
        canvas.drawRoundRect(knobRect, knobRadius, knobRadius, knobPaint)

        val rimStrokePx = (0.75f * unitScale / 0.345f).coerceAtLeast(0.6f)
        val halfRim = rimStrokePx * 0.5f
        knobRimPaint.strokeWidth = rimStrokePx
        knobRimPaint.color = ZenMotion.lerpArgb(COLOR_KNOB_RIM_OFF, COLOR_KNOB_RIM_ON, curAlpha)
        knobShadowRect.set(
            knobRect.left + halfRim,
            knobRect.top + halfRim,
            knobRect.right - halfRim,
            knobRect.bottom - halfRim
        )
        canvas.drawRoundRect(
            knobShadowRect,
            (knobRadius - halfRim).coerceAtLeast(0f),
            (knobRadius - halfRim).coerceAtLeast(0f),
            knobRimPaint
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animating) {
            applyRestPose(checkedState)
            resetClickPulse()
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        resetClickPulse()
        super.onDetachedFromWindow()
    }

    companion object {
        const val ARTBOARD_NAME = "Squash Toggle"
        const val STATE_MACHINE_NAME = "State Machine"
        const val PROP_ON = "on"
        const val PROP_SCALE = "scale"
        const val DEFAULT_TRACK_SCALE = 2.3f

        const val DEFAULT_WIDTH_DP = 54f
        const val DEFAULT_HEIGHT_DP = 36f

        const val SWITCH_ANIMATION_DURATION_MS = 320L
        const val CLICK_PULSE_DURATION_MS = (SWITCH_ANIMATION_DURATION_MS * 3L) / 4L // 240ms = 75%
        const val CLICK_PULSE_SCALE = 1.05f

        // Thicker & shorter Obsidian pill geometry (140x92 -> ~48.3dp x 31.7dp, 1.52:1 aspect)
        private const val ARTBOARD_W = 360f
        private const val ARTBOARD_H = 240f
        private const val TRACK_W = 140f
        private const val TRACK_H = 92f
        private const val TRACK_RADIUS = 46f

        private const val OFF_REST_X = -24f
        private const val OFF_REST_SIZE = 54f
        private const val OFF_REST_RADIUS = 27f
        private const val ON_REST_X = 24f
        private const val ON_REST_SIZE = 70f
        private const val ON_REST_RADIUS = 35f

        // Obsidian Gold dark-mode switch palette: saturated royal gold ON, dark obsidian OFF, crisp high contrast
        const val COLOR_TRACK_ON = 0xFFE3B923.toInt()
        const val COLOR_TRACK_ON_BORDER = 0xFFF4D35E.toInt()
        const val COLOR_TRACK_OFF = 0xFF282520.toInt()
        const val COLOR_TRACK_OFF_BORDER = 0xFF564F43.toInt()
        const val COLOR_KNOB_OFF = 0xFFE5DFD3.toInt()
        const val COLOR_KNOB_ON = 0xFF14120E.toInt()
        const val COLOR_KNOB = COLOR_KNOB_OFF
        private const val COLOR_KNOB_RIM_OFF = 0x33FFFFFF
        private const val COLOR_KNOB_RIM_ON = 0x2E382E18
        private const val COLOR_KNOB_SHADOW = 0x42000000

        // Tuned underdamped liquid spring constants (~320ms visual + physical settle, zeta ~0.78)
        private const val MOBILE_STIFFNESS_X = 625f
        private const val MOBILE_DAMPING_X = 39.0f
        private const val MOBILE_STIFFNESS_SIZE = 500f
        private const val MOBILE_DAMPING_SIZE = 33.1f

        private const val TV_STIFFNESS_X = 576f
        private const val TV_DAMPING_X = 37.44f
        private const val TV_STIFFNESS_SIZE = 460f
        private const val TV_DAMPING_SIZE = 31.7f

        // Critically damped 1.0f -> 1.03f -> 1.0f pulse (~80ms rise + ~160ms settle = 240ms = 75% of 320ms)
        private const val PULSE_EXPAND_HOLD_SEC = 0.080f
        private const val PULSE_UP_STIFFNESS = 4225f // omega = 65, zeta = 1.0
        private const val PULSE_UP_DAMPING = 130f
        private const val PULSE_DOWN_STIFFNESS = 1024f // omega = 32, zeta = 1.0
        private const val PULSE_DOWN_DAMPING = 64f

        private const val STRETCH_VEL_REF = 520f
        private const val MAX_STRETCH_X = 0.34f
        private const val MAX_SQUASH_Y = 0.11f

        private const val FIXED_FRAME_DT = 1f / 60f
        private const val INITIAL_KICK_DT = 1f / 120f
        private const val MAX_FRAME_DT = 0.033f
        private const val MAX_SUB_STEP_DT = 1f / 180f
        private const val POS_EPSILON = 0.04f
        private const val VEL_EPSILON = 0.25f
        private const val SCALE_EPSILON = 0.0004f
        private const val SCALE_VEL_EPSILON = 0.004f
    }
}
