package com.example.ui.util

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import androidx.recyclerview.widget.RecyclerView
import com.example.data.settings.SettingsManager
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight, allocation-free motion & physics engine for ZenTV.
 *
 * When "Smooth animations" is ON:
 * - Shared-axis tab transitions use CubicBezier(0.2, 0, 0, 1) decelerate with zero bounce/overshoot.
 * - Portrait: 16–24dp (20dp) slide, 70ms fade-out / 170ms fade-in, 240ms slide, 0ms row stagger,
 *   soft pill fade+scale behind icon (0.9->1.0), 150ms icon+label gold crossfade, touch-down start,
 *   1 light haptic tick on tab change.
 * - Landscape / TV: 32–40dp (36dp) slide, 90ms fade-out / 210ms fade-in, 300ms slide, 35ms stagger
 *   (max 3 rows, alpha+translation only), 250ms sliding+resizing gold pill, D-pad focus ring.
 * - Global animations follow Apple/iOS spring & easing curves:
 *   .smooth (bounce 0, damping 1.0, ~500ms default), .snappy (bounce 0.15, damping 0.85),
 *   .bouncy (bounce 0.30, damping 0.80), keyboard/search spring (mass 3, stiffness 1000, damping 500),
 *   easeOut PathInterpolator(0, 0, 0.58, 1).
 * - RecyclerViews receive weighted deceleration fling projection (0.998 / 0.99 rates) + ultra-lightweight
 *   0.55f rubber-band edge damping (translation-only, safe for 1GB Amlogic 32-bit TVs).
 */
object ZenMotion {

    @Volatile
    var isSmoothEnabled: Boolean = false
        private set

    fun setEnabled(enabled: Boolean) {
        isSmoothEnabled = enabled
    }

    fun syncFromSettings(context: Context) {
        isSmoothEnabled = SettingsManager(context.applicationContext).isSmoothAnimationsEnabled()
    }

    // Core CSS/Material/UIKit curves (singletons = zero allocation)
    val DECELERATE_INTERPOLATOR: Interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    val EASE_OUT_INTERPOLATOR: Interpolator = PathInterpolator(0f, 0f, 0.58f, 1f)

    // Precomputed spring curve presets matching bounce / damping / physics parameters
    val SPRING_SMOOTH_INTERPOLATOR: Interpolator = DampedSpringInterpolator(
        dampingRatio = 1.0f,
        angularFreq = 10.5f,
        maxBounceScale = 0f
    )
    val SPRING_SNAPPY_INTERPOLATOR: Interpolator = DampedSpringInterpolator(
        dampingRatio = 0.85f,
        angularFreq = 13.5f,
        maxBounceScale = 0.15f
    )
    val SPRING_BOUNCY_INTERPOLATOR: Interpolator = DampedSpringInterpolator(
        dampingRatio = 0.78f,
        angularFreq = 15.0f,
        maxBounceScale = 0.30f
    )
    // Keyboard / focus spring: mass=3, stiffness=1000, damping=500 -> zeta = 500 / (2 * sqrt(3000)) ~= 4.56
    val SPRING_KEYBOARD_INTERPOLATOR: Interpolator = OverdampedSpringInterpolator(
        mass = 3.0f,
        stiffness = 1000.0f,
        damping = 500.0f
    )

    // Preset durations (ms)
    const val DURATION_SMOOTH_MS = 500L
    const val DURATION_TRANSITION_DEFAULT_MS = 250L
    const val DURATION_TRANSITION_MAX_MS = 400L

    // Tab transition timings (<= 350ms, strictly alpha + translation)
    const val PORTRAIT_SLIDE_DP = 20f
    const val PORTRAIT_FADE_OUT_MS = 70L
    const val PORTRAIT_FADE_IN_MS = 170L
    const val PORTRAIT_FADE_IN_OVERLAP_DELAY_MS = 25L
    const val PORTRAIT_SLIDE_MS = 240L
    const val PORTRAIT_COLOR_CROSSFADE_MS = 150L
    const val PORTRAIT_PILL_MS = 240L

    const val LANDSCAPE_SLIDE_DP = 36f
    const val LANDSCAPE_FADE_OUT_MS = 90L
    const val LANDSCAPE_FADE_IN_MS = 210L
    const val LANDSCAPE_FADE_IN_OVERLAP_DELAY_MS = 35L
    const val LANDSCAPE_SLIDE_MS = 300L
    const val LANDSCAPE_PILL_SLIDE_MS = 250L
    const val LANDSCAPE_ROW_STAGGER_MS = 35L
    const val LANDSCAPE_MAX_STAGGER_ROWS = 3

    const val TAB_LOAD_DEBOUNCE_MS = 150L
    const val CHROME_ROTATE_CROSSFADE_MS = 150L

    // Weighted fling deceleration constants
    const val FLING_RATE_NORMAL = 0.998f
    const val FLING_RATE_FAST = 0.99f
    const val RUBBER_BAND_CONSTANT = 0.55f

    private const val LUT_STEPS = 64

    /**
     * Exact physics-based spring step interpolator backed by a 65-entry FloatArray LUT
     * (260 bytes) so per-frame lookups perform zero exp/cos/sin transcendental calls.
     */
    class DampedSpringInterpolator(
        dampingRatio: Float,
        angularFreq: Float,
        maxBounceScale: Float
    ) : Interpolator {
        private val zeta = dampingRatio.coerceIn(0.35f, 1.5f)
        private val omega0 = angularFreq.coerceAtLeast(1f)
        private val maxAllowed = 1f + maxBounceScale * 0.25f
        private val lut = FloatArray(LUT_STEPS + 1)

        init {
            val rawEnd = evaluateRaw(1f)
            val norm = if (abs(rawEnd) > 0.001f) 1f / rawEnd else 1f
            lut[0] = 0f
            for (i in 1 until LUT_STEPS) {
                lut[i] = evaluateRaw(i.toFloat() / LUT_STEPS) * norm
            }
            lut[LUT_STEPS] = 1f
        }

        private fun evaluateRaw(t: Float): Float {
            if (t <= 0f) return 0f
            return if (zeta >= 0.999f) {
                val e = exp(-omega0 * t)
                1f - e * (1f + omega0 * t)
            } else {
                val sq = sqrt(1f - zeta * zeta)
                val wd = omega0 * sq
                val e = exp(-zeta * omega0 * t)
                val raw = 1f - e * (cos(wd * t) + (zeta / sq) * sin(wd * t))
                if (raw > maxAllowed) maxAllowed else raw
            }
        }

        override fun getInterpolation(input: Float): Float {
            if (input <= 0f) return 0f
            if (input >= 1f) return 1f
            val scaled = input * LUT_STEPS
            val idx = scaled.toInt().coerceIn(0, LUT_STEPS - 1)
            val frac = scaled - idx
            val v0 = lut[idx]
            return v0 + (lut[idx + 1] - v0) * frac
        }
    }

    /**
     * Closed-form response for mass/stiffness/damping systems such as the keyboard spring
     * backed by a 65-entry FloatArray LUT for zero per-frame math overhead.
     */
    class OverdampedSpringInterpolator(
        mass: Float,
        stiffness: Float,
        damping: Float
    ) : Interpolator {
        private val r1: Float
        private val r2: Float
        private val c1: Float
        private val c2: Float
        private val lut = FloatArray(LUT_STEPS + 1)

        init {
            val omega0 = sqrt(stiffness / mass)
            val zeta = damping / (2f * sqrt(stiffness * mass))
            if (zeta > 1.001f) {
                val root = sqrt(zeta * zeta - 1f)
                r1 = -omega0 * (zeta - root)
                r2 = -omega0 * (zeta + root)
                val denom = r2 - r1
                c1 = r2 / denom
                c2 = -r1 / denom
            } else {
                r1 = -omega0
                r2 = -omega0
                c1 = 1f
                c2 = 0f
            }
            val span = 0.28f
            val endValue = evaluateRaw(span)
            lut[0] = 0f
            for (i in 1 until LUT_STEPS) {
                lut[i] = (evaluateRaw((i.toFloat() / LUT_STEPS) * span) / endValue).coerceIn(0f, 1f)
            }
            lut[LUT_STEPS] = 1f
        }

        private fun evaluateRaw(sec: Float): Float {
            return if (r1 != r2) {
                1f - (c1 * exp(r1 * sec) + c2 * exp(r2 * sec))
            } else {
                val w = -r1
                1f - exp(-w * sec) * (1f + w * sec)
            }
        }

        override fun getInterpolation(input: Float): Float {
            if (input <= 0f) return 0f
            if (input >= 1f) return 1f
            val scaled = input * LUT_STEPS
            val idx = scaled.toInt().coerceIn(0, LUT_STEPS - 1)
            val frac = scaled - idx
            val v0 = lut[idx]
            return v0 + (lut[idx + 1] - v0) * frac
        }
    }

    /**
     * Zero-allocation integer ARGB interpolation (avoids ArgbEvaluator & boxed Float/Int churn).
     */
    fun lerpArgb(startColor: Int, endColor: Int, fraction: Float): Int {
        val t = if (fraction <= 0f) return startColor else if (fraction >= 1f) return endColor else fraction
        val a1 = (startColor ushr 24) and 0xFF
        val r1 = (startColor ushr 16) and 0xFF
        val g1 = (startColor ushr 8) and 0xFF
        val b1 = startColor and 0xFF
        val a2 = (endColor ushr 24) and 0xFF
        val r2 = (endColor ushr 16) and 0xFF
        val g2 = (endColor ushr 8) and 0xFF
        val b2 = endColor and 0xFF
        val a = (a1 + ((a2 - a1) * t + 0.5f).toInt()) and 0xFF
        val r = (r1 + ((r2 - r1) * t + 0.5f).toInt()) and 0xFF
        val g = (g1 + ((g2 - g1) * t + 0.5f).toInt()) and 0xFF
        val b = (b1 + ((b2 - b1) * t + 0.5f).toInt()) and 0xFF
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun uiInterpolator(preferDecelerate: Boolean = false): Interpolator {
        if (!isSmoothEnabled) return DecelerateInterpolator()
        return if (preferDecelerate) DECELERATE_INTERPOLATOR else EASE_OUT_INTERPOLATOR
    }

    fun snappyInterpolator(): Interpolator =
        if (isSmoothEnabled) SPRING_SNAPPY_INTERPOLATOR else DecelerateInterpolator()

    fun bouncyInterpolator(): Interpolator =
        if (isSmoothEnabled) SPRING_BOUNCY_INTERPOLATOR else android.view.animation.OvershootInterpolator(2.2f)

    fun switchDurationMs(): Long = if (isSmoothEnabled) 380L else 280L
    fun switchBounceAmount(): Float = if (isSmoothEnabled) 0.15f else 0.08f
    fun switchDampingFactor(): Float = if (isSmoothEnabled) 8.5f else 10.0f

    fun searchExpandDurationMs(): Long = if (isSmoothEnabled) 250L else 200L
    fun searchCollapseDurationMs(): Long = if (isSmoothEnabled) 230L else 190L
    fun refreshSpinDurationMs(): Long = if (isSmoothEnabled) 450L else 400L

    /**
     * Weighted fling displacement projection matching the physics formula:
     * distance = (velocity / 1000) * decelerationRate / (1 - decelerationRate)
     */
    fun projectFlingDistance(velocityPxPerSec: Float, decelerationRate: Float = FLING_RATE_NORMAL): Float {
        if (velocityPxPerSec == 0f || decelerationRate >= 0.9999f || decelerationRate <= 0f) return 0f
        return (velocityPxPerSec / 1000f) * decelerationRate / (1f - decelerationRate)
    }

    /**
     * Soft iOS-style rubber-band displacement formula:
     * (1 - 1 / ((offset * 0.55 / dim) + 1)) * dim
     */
    fun rubberBandDistance(offsetPx: Float, dimensionPx: Float): Float {
        if (dimensionPx <= 0f || offsetPx == 0f) return 0f
        val absOffset = abs(offsetPx)
        val damped = (1f - (1f / ((absOffset * RUBBER_BAND_CONSTANT / dimensionPx) + 1f))) * dimensionPx
        return if (offsetPx < 0f) -damped else damped
    }

    /**
     * Light single haptic tick for Portrait tab changes (never on re-tap).
     */
    @Suppress("DEPRECATION")
    fun performLightTabHaptic(view: View) {
        val performed = view.performHapticFeedback(
            HapticFeedbackConstants.CLOCK_TICK,
            HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
        )
        if (performed) return
        val ctx = view.context
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(12L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (v?.hasVibrator() == true) {
                    v.vibrate(VibrationEffect.createOneShot(12L, VibrationEffect.DEFAULT_AMPLITUDE))
                }
            }
        }
    }

    /**
     * Smoothly scrolls any RecyclerView back to item 0 on active tab re-tap.
     */
    fun smoothScrollToTop(rv: RecyclerView?) {
        if (rv == null || !rv.isAttachedToWindow) return
        val count = rv.adapter?.itemCount ?: 0
        if (count <= 0) return
        val offsetY = rv.computeVerticalScrollOffset()
        if (offsetY <= 0) return
        if (isSmoothEnabled && rv.height > 0) {
            // Jump close first if very far down (1000s of channels) so smoothScroll takes <= 300ms cleanly
            val maxSmoothDist = (rv.height * 2.5f).toInt().coerceAtLeast(800)
            if (offsetY > maxSmoothDist) {
                rv.scrollToPosition(4)
                rv.post {
                    if (rv.isAttachedToWindow) {
                        val rem = rv.computeVerticalScrollOffset().coerceAtMost(maxSmoothDist)
                        rv.smoothScrollBy(0, -rem, DECELERATE_INTERPOLATOR, 240)
                    }
                }
            } else {
                rv.smoothScrollBy(0, -offsetY, DECELERATE_INTERPOLATOR, 260)
            }
        } else {
            rv.smoothScrollToPosition(0)
        }
    }

    /**
     * Attaches weighted smooth deceleration fling & ultra-lightweight 0.55f rubber-band edge pull
     * to a RecyclerView. Zero allocations per scroll frame, safe for 1GB 32-bit Amlogic TV boxes.
     */
    fun attachSmoothScrollPhysics(rv: RecyclerView) {
        val prevListener = rv.onFlingListener
        if (prevListener is ZenFlingListener) return

        rv.onFlingListener = ZenFlingListener(rv)

        // Lightweight touch over-pull rubber-band on translationY only when Smooth animations is ON
        var downY = 0f
        var dragging = false
        var overPullPx = 0f
        rv.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(recyclerView: RecyclerView, e: MotionEvent): Boolean {
                if (!isSmoothEnabled) {
                    if (dragging || overPullPx != 0f) {
                        dragging = false
                        overPullPx = 0f
                        recyclerView.animate().cancel()
                        recyclerView.translationY = 0f
                    }
                    return false
                }
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (recyclerView.translationY != 0f) {
                            recyclerView.animate().cancel()
                            overPullPx = recyclerView.translationY
                        }
                        downY = e.y
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = e.y - downY
                        if (dy > 8f) {
                            if (!recyclerView.canScrollVertically(-1)) {
                                dragging = true
                                val h = recyclerView.height.toFloat().coerceAtLeast(300f)
                                val clamped = rubberBandDistance(dy * 0.34f, h).coerceAtMost(h * 0.08f)
                                overPullPx = clamped
                                recyclerView.translationY = clamped
                            } else if (overPullPx != 0f) {
                                overPullPx = 0f
                                dragging = false
                                recyclerView.translationY = 0f
                            }
                        } else if (dy < -8f) {
                            if (!recyclerView.canScrollVertically(1)) {
                                dragging = true
                                val h = recyclerView.height.toFloat().coerceAtLeast(300f)
                                val clamped = rubberBandDistance(dy * 0.34f, h).coerceAtLeast(-h * 0.08f)
                                overPullPx = clamped
                                recyclerView.translationY = clamped
                            } else if (overPullPx != 0f) {
                                overPullPx = 0f
                                dragging = false
                                recyclerView.translationY = 0f
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (overPullPx != 0f || recyclerView.translationY != 0f) {
                            overPullPx = 0f
                            dragging = false
                            recyclerView.animate()
                                .translationY(0f)
                                .setDuration(240L)
                                .setInterpolator(SPRING_SNAPPY_INTERPOLATOR)
                                .start()
                        }
                    }
                }
                return false
            }
        })
    }

    private class ZenFlingListener(private val rv: RecyclerView) : RecyclerView.OnFlingListener() {
        override fun onFling(velocityX: Int, velocityY: Int): Boolean {
            if (!isSmoothEnabled) return false
            val lm = rv.layoutManager ?: return false
            val minFling = rv.minFlingVelocity
            val maxFling = rv.maxFlingVelocity
            val canV = lm.canScrollVertically() && abs(velocityY) > minFling
            val canH = lm.canScrollHorizontally() && abs(velocityX) > minFling
            if (!canV && !canH) return false

            val vy = if (canV) velocityY.coerceIn(-maxFling, maxFling) else 0
            val vx = if (canH) velocityX.coerceIn(-maxFling, maxFling) else 0

            val fastThresh = (1400f * rv.resources.displayMetrics.density)
            val rateY = if (abs(vy) > fastThresh) FLING_RATE_FAST else FLING_RATE_NORMAL
            val rateX = if (abs(vx) > fastThresh) FLING_RATE_FAST else FLING_RATE_NORMAL

            // Weighted projection capped gently for TV hardware stability
            val rawDy = projectFlingDistance(vy.toFloat(), rateY) * 0.34f
            val rawDx = projectFlingDistance(vx.toFloat(), rateX) * 0.34f
            val maxDistV = (rv.height * 4.5f).coerceAtLeast(1200f)
            val maxDistH = (rv.width * 4.5f).coerceAtLeast(1200f)
            val dy = rawDy.coerceIn(-maxDistV, maxDistV).roundToInt()
            val dx = rawDx.coerceIn(-maxDistH, maxDistH).roundToInt()
            if (dx == 0 && dy == 0) return false

            val speed = maxOf(abs(vx), abs(vy)).toFloat()
            val durationMs = (280f + (speed / maxFling.coerceAtLeast(1)) * 520f)
                .roundToInt()
                .coerceIn(280, 820)
            rv.smoothScrollBy(dx, dy, DECELERATE_INTERPOLATOR, durationMs)
            return true
        }
    }

    /**
     * Staggers at most the first 3 visual rows of a RecyclerView (Landscape / TV only) using
     * purely alpha + tiny translationY. Single-pass O(N), zero heap allocations.
     */
    fun applyLandscapeRowStagger(rv: RecyclerView?, density: Float) {
        if (rv == null || !isSmoothEnabled || rv.childCount == 0) return
        val maxShiftPx = 10f * density
        val useLayer = rv.isAttachedToWindow
        var lastRowTop = Int.MIN_VALUE
        var rowIdx = -1

        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            val top = child.top
            if (lastRowTop == Int.MIN_VALUE || abs(top - lastRowTop) > 12) {
                rowIdx++
                lastRowTop = top
            }
            if (rowIdx >= LANDSCAPE_MAX_STAGGER_ROWS) {
                if (child.alpha != 1f || child.translationY != 0f) {
                    child.animate().cancel()
                    child.alpha = 1f
                    child.translationY = 0f
                }
                continue
            }
            child.animate().cancel()
            val delayMs = rowIdx * LANDSCAPE_ROW_STAGGER_MS
            child.alpha = 0f
            child.translationY = maxShiftPx
            val anim = child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(delayMs)
                .setDuration(LANDSCAPE_FADE_IN_MS)
                .setInterpolator(DECELERATE_INTERPOLATOR)
            if (useLayer) {
                anim.withLayer()
            }
            anim.start()
        }
    }

    /**
     * Lightweight alpha pulse for skeleton placeholder containers (no spinners, zero shaders).
     */
    fun startSkeletonPulse(container: View?): ObjectAnimator? {
        if (container == null) return null
        val anim = ObjectAnimator.ofFloat(container, View.ALPHA, 0.45f, 0.85f).apply {
            duration = 650L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = EASE_OUT_INTERPOLATOR
        }
        if (ValueAnimator.areAnimatorsEnabled()) {
            anim.start()
        }
        return anim
    }

    /**
     * Smooth lightweight fade+translate entrance for dialog windows when Smooth animations is ON.
     * Strictly animates only alpha + translationY (no scale pop-in).
     */
    fun applyDialogEntrance(dialog: Dialog?) {
        if (dialog == null || !isSmoothEnabled) return
        val decor = dialog.window?.decorView ?: return
        decor.animate().cancel()
        val shiftPx = 12f * decor.resources.displayMetrics.density
        decor.alpha = 0f
        decor.translationY = shiftPx
        decor.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(DURATION_TRANSITION_DEFAULT_MS)
            .setInterpolator(DECELERATE_INTERPOLATOR)
            .withEndAction {
                decor.alpha = 1f
                decor.translationY = 0f
            }
            .start()
    }

    /**
     * Crossfades navigation chrome alpha on rotation when Smooth animations is ON.
     */
    fun crossfadeChrome(view: View?) {
        if (view == null || !isSmoothEnabled || view.visibility != View.VISIBLE) return
        view.animate().cancel()
        view.alpha = 0f
        view.animate()
            .alpha(1f)
            .setDuration(CHROME_ROTATE_CROSSFADE_MS)
            .setInterpolator(EASE_OUT_INTERPOLATOR)
            .start()
    }

    /**
     * Helper to attach a one-shot end/cancel cleanup cleanly.
     */
    inline fun Animator.onFinishOrCancel(crossinline block: () -> Unit) {
        addListener(object : AnimatorListenerAdapter() {
            private var handled = false
            override fun onAnimationEnd(animation: Animator) {
                if (!handled) {
                    handled = true
                    block()
                }
            }
            override fun onAnimationCancel(animation: Animator) {
                if (!handled) {
                    handled = true
                    block()
                }
            }
        })
    }
}
