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
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight, allocation-free motion & physics engine for ZenTV.
 *
 * - Shared-axis tab transitions use CubicBezier(0.2, 0, 0, 1) decelerate with zero bounce/overshoot.
 * - Portrait: 16–24dp (20dp) slide, 70ms fade-out / 170ms fade-in, 240ms slide, 0ms row stagger,
 *   soft pill fade+scale behind icon (0.9->1.0), 150ms icon+label gold crossfade, touch-down start,
 *   1 light haptic tick on tab change.
 * - Landscape / TV: 32–40dp (36dp) slide, 90ms fade-out / 210ms fade-in, 300ms slide, 35ms stagger
 *   (max 3 rows, alpha+translation only), 250ms–260ms sliding+resizing gold pill, D-pad gliding focus pill.
 * - Global animations follow Apple/iOS spring & easing curves:
 *   .smooth (bounce 0, damping 1.0, ~500ms default), .snappy (bounce 0.15, damping 0.85),
 *   .bouncy (bounce 0.30, damping 0.80), keyboard/search spring (mass 3, stiffness 1000, damping 500),
 *   easeOut PathInterpolator(0, 0, 0.58, 1).
 * - RecyclerViews receive weighted deceleration fling projection (0.998 / 0.99 rates) + ultra-lightweight
 *   0.55f rubber-band edge damping (translation-only, safe for 1GB Amlogic 32-bit TVs).
 */
object ZenMotion {

    interface ZeroScaleAnimHandle {
        val isRunning: Boolean
        fun cancel()
    }

    /**
     * Runs only when Android's global Animator duration scale is set to 0 (`!ValueAnimator.areAnimatorsEnabled()`).
     * When animators are enabled (default scale = 1), callers branch directly to platform animators with zero overhead.
     */
    fun animateZeroScale(
        durationMs: Long,
        interpolator: Interpolator,
        startDelayMs: Long = 0L,
        repeatInfinite: Boolean = false,
        onUpdate: (fraction: Float, interpolated: Float) -> Unit,
        onRepeat: (() -> Boolean)? = null,
        onEnd: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ): ZeroScaleAnimHandle {
        val safeDur = durationMs.coerceAtLeast(1L)
        val choreographer = Choreographer.getInstance()
        val handle = object : ZeroScaleAnimHandle, Choreographer.FrameCallback {
            @Volatile
            override var isRunning: Boolean = true
                private set
            private var startUptimeMs: Long = android.os.SystemClock.uptimeMillis() + startDelayMs.coerceAtLeast(0L)

            override fun doFrame(frameTimeNanos: Long) {
                if (!isRunning) return
                val nowMs = android.os.SystemClock.uptimeMillis()
                if (nowMs < startUptimeMs) {
                    choreographer.postFrameCallback(this)
                    return
                }
                val elapsed = nowMs - startUptimeMs
                if (elapsed >= safeDur) {
                    if (repeatInfinite) {
                        val stopNow = onRepeat?.invoke() == true
                        if (stopNow || !isRunning) {
                            isRunning = false
                            return
                        }
                        startUptimeMs = nowMs - (elapsed % safeDur)
                        val cycleFrac = ((nowMs - startUptimeMs).toFloat() / safeDur).coerceIn(0f, 1f)
                        onUpdate(cycleFrac, interpolator.getInterpolation(cycleFrac))
                        choreographer.postFrameCallback(this)
                    } else {
                        onUpdate(1f, 1f)
                        isRunning = false
                        onEnd?.invoke()
                    }
                    return
                }
                val raw = (elapsed.toFloat() / safeDur).coerceIn(0f, 1f)
                onUpdate(raw, interpolator.getInterpolation(raw))
                if (isRunning) {
                    choreographer.postFrameCallback(this)
                }
            }

            override fun cancel() {
                if (!isRunning) return
                isRunning = false
                choreographer.removeFrameCallback(this)
                onCancel?.invoke()
            }
        }
        choreographer.postFrameCallback(handle)
        return handle
    }

    fun cancelViewZeroScale(view: View?) {
        val tagAnim = view?.getTag(R.id.tag_zero_scale_anim) as? ZeroScaleAnimHandle ?: return
        view.setTag(R.id.tag_zero_scale_anim, null)
        tagAnim.cancel()
    }

    fun trackViewZeroScale(view: View, handle: ZeroScaleAnimHandle) {
        cancelViewZeroScale(view)
        view.setTag(R.id.tag_zero_scale_anim, handle)
    }

    fun clearViewZeroScaleIfSame(view: View, handle: ZeroScaleAnimHandle) {
        if (view.getTag(R.id.tag_zero_scale_anim) === handle) {
            view.setTag(R.id.tag_zero_scale_anim, null)
        }
    }

    // Core CSS/Material/UIKit curves (singletons = zero allocation)
    val DECELERATE_INTERPOLATOR: Interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    val EASE_OUT_INTERPOLATOR: Interpolator = PathInterpolator(0f, 0f, 0.58f, 1f)
    val CUBIC_BEZIER_GLIDE_INTERPOLATOR: Interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    val EASE_IN_OUT_INTERPOLATOR: Interpolator = PathInterpolator(0.42f, 0f, 0.58f, 1f)
    val SPLASH_FADE_INTERPOLATOR: Interpolator = PathInterpolator(0.3f, 0f, 0.2f, 1f)
    const val SPLASH_FADE_DURATION_MS = 900L
    // Precomputed 65-entry ease-in-out -> CubicBezier(0.22, 1, 0.36, 1) LUT (0 allocs per frame, calm launch + velvety glide settle)
    val MOBILE_NAV_GLIDE_INTERPOLATOR: Interpolator = MobileNavGlideInterpolator()
    // Precomputed 65-entry 1s Matches loading ball curve: fastest [0..30%], fast a little slower [30..60%], normal & slower [60..100%]
    val MATCHES_BALL_SPIN_INTERPOLATOR: Interpolator = MatchesBallSpinInterpolator()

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
    // Authentic lightweight Apple UIKit-style springs backed by 65-entry LUTs (0 trig calls per frame)
    val SPRING_APPLE_GLIDE_INTERPOLATOR: Interpolator = DampedSpringInterpolator(
        dampingRatio = 0.88f,
        angularFreq = 16.5f,
        maxBounceScale = 0.08f
    )
    val SPRING_APPLE_PILL_INTERPOLATOR: Interpolator = DampedSpringInterpolator(
        dampingRatio = 0.84f,
        angularFreq = 18.0f,
        maxBounceScale = 0.14f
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

    // Hybrid Shared-Axis + iOS Focus Cross-Dissolve tab transition timings (zero blur/glass, strictly alpha+scale+translation)
    const val PORTRAIT_SLIDE_DP = 14f
    const val PORTRAIT_FADE_OUT_MS = 105L
    const val PORTRAIT_FADE_IN_MS = 200L
    const val PORTRAIT_FADE_IN_OVERLAP_DELAY_MS = 20L
    const val PORTRAIT_SLIDE_MS = 260L
    const val PORTRAIT_COLOR_CROSSFADE_MS = 150L
    const val PORTRAIT_PILL_MS = 250L

    const val LANDSCAPE_SLIDE_DP = 18f
    const val LANDSCAPE_FADE_OUT_MS = 160L
    const val LANDSCAPE_FADE_IN_MS = 280L
    const val LANDSCAPE_FADE_IN_OVERLAP_DELAY_MS = 20L
    const val LANDSCAPE_SLIDE_MS = 340L
    const val LANDSCAPE_PILL_SLIDE_MS = 320L
    const val LANDSCAPE_ROW_STAGGER_MS = 35L
    const val LANDSCAPE_MAX_STAGGER_ROWS = 3

    // Ultra-lightweight TV tab glide constants (calm settle synchronized with nav pill + zero GPU stall)
    const val TV_SLIDE_DP = 14f
    const val TV_FADE_OUT_MS = 135L
    const val TV_SLIDE_MS = 300L
    const val TV_PILL_GLIDE_MS = 300L

    /**
     * Compensates TV transition durations when the user runs Android TV at reduced animator scales
     * (e.g. 0.5x) so transitions don't collapse into 2-3 dropped frames on low-end Cortex-A53/Mali-450.
     * Leaves 0x (handled by animateZeroScale) and >=0.75x untouched.
     */
    fun compensateTvDurationMs(baseMs: Long, animatorScale: Float, isTv: Boolean): Long {
        if (!isTv || animatorScale <= 0.01f || animatorScale >= 0.75f) return baseMs
        return (baseMs / animatorScale).toLong().coerceAtMost(baseMs * 2L)
    }

    fun effectiveDurationMs(context: Context, baseMs: Long, isTv: Boolean): Long {
        if (!isTv) return baseMs
        val scale = try {
            android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        } catch (_: Throwable) {
            1f
        }
        return compensateTvDurationMs(baseMs, scale, isTv = true)
    }

    // Subtle Focus Cross-Dissolve depth scales (no blur, pure compositor transform)
    const val TAB_FOCUS_ENTER_SCALE_MOBILE = 0.976f
    const val TAB_FOCUS_EXIT_SCALE_MOBILE = 0.986f
    const val TAB_FOCUS_ENTER_SCALE_TV = 0.986f
    const val TAB_FOCUS_EXIT_SCALE_TV = 0.992f

    const val TAB_LOAD_DEBOUNCE_MS = 150L
    const val CHROME_ROTATE_CROSSFADE_MS = 150L

    // Weighted fling deceleration constants
    const val FLING_RATE_NORMAL = 0.998f
    const val FLING_RATE_FAST = 0.99f
    const val RUBBER_BAND_CONSTANT = 0.55f

    private const val LUT_STEPS = 64

    // Precomputed 65-entry 4-phase soft-liquid-under-tension LUTs (0 trig, 0 allocs per frame on Mali-450/Cortex-A53)
    private val liquidStretchLut = FloatArray(LUT_STEPS + 1).apply {
        for (i in 1 until LUT_STEPS) {
            val t = i.toFloat() / LUT_STEPS
            // Phase 1 & 2: pulls sharply during acceleration (0..0.24), peaks at fast glide (~0.34), releases by 0.58
            val v = if (t < 0.58f) {
                val u = t / 0.58f
                val rise = sin(u * Math.PI).toFloat()
                // Skew peak earlier toward u≈0.58 (t≈0.34) for snappy acceleration pull
                val skew = sin((u * 1.12f).coerceAtMost(1f) * Math.PI * 0.5f).toFloat()
                (rise * (0.62f + 0.48f * skew)).coerceIn(0f, 1.0f)
            } else {
                0f
            }
            this[i] = v
        }
        // Normalize exact peak to 1.0 so caller stretchAmt maps 1:1
        val peak = this.maxOrNull()?.takeIf { it > 0.001f } ?: 1f
        for (i in 1 until LUT_STEPS) this[i] /= peak
        this[0] = 0f
        this[LUT_STEPS] = 0f
    }

    private val liquidCompressLut = FloatArray(LUT_STEPS + 1).apply {
        for (i in 1 until LUT_STEPS) {
            val t = i.toFloat() / LUT_STEPS
            // Phase 3: brief arrival compression window (0.52..0.80), peaks around t=0.67
            val v = if (t in 0.52f..0.80f) {
                val u = (t - 0.52f) / 0.28f
                val bell = sin(u * Math.PI).toFloat()
                bell * bell
            } else {
                0f
            }
            this[i] = v
        }
        this[0] = 0f
        this[LUT_STEPS] = 0f
    }

    private val liquidReboundLut = FloatArray(LUT_STEPS + 1).apply {
        for (i in 1 until LUT_STEPS) {
            val t = i.toFloat() / LUT_STEPS
            // Phase 4: elastic surface-tension rebound (0.76..1.00), peaks around t=0.86, exact 0 at 1.0
            val v = if (t in 0.76f..1.00f) {
                val u = (t - 0.76f) / 0.24f
                val bell = sin(u * Math.PI).toFloat()
                bell * (1f - 0.28f * u)
            } else {
                0f
            }
            this[i] = v
        }
        val peak = this.maxOrNull()?.takeIf { it > 0.001f } ?: 1f
        for (i in 1 until LUT_STEPS) this[i] /= peak
        this[0] = 0f
        this[LUT_STEPS] = 0f
    }

    private val liquidLagBiasLut = FloatArray(LUT_STEPS + 1).apply {
        for (i in 1 until LUT_STEPS) {
            val t = i.toFloat() / LUT_STEPS
            // Negative while trailing edge drags behind during acceleration; positive as it catches up & squashes at arrival
            val v = when {
                t < 0.46f -> -sin((t / 0.46f) * Math.PI).toFloat()
                t < 0.84f -> sin(((t - 0.46f) / 0.38f) * Math.PI).toFloat() * 0.78f
                else -> 0f
            }
            this[i] = v
        }
        this[0] = 0f
        this[LUT_STEPS] = 0f
    }

    private fun sampleLut(lut: FloatArray, t: Float): Float {
        if (t <= 0f || t >= 1f) return 0f
        val scaled = t * LUT_STEPS
        val idx = scaled.toInt().coerceIn(0, LUT_STEPS - 1)
        val frac = scaled - idx
        val v0 = lut[idx]
        return v0 + (lut[idx + 1] - v0) * frac
    }

    /**
     * Zero-allocation 4-phase soft-liquid-under-tension curve driven by raw normalized TIME `t ∈ [0, 1]`.
     * - Acceleration (0.00..0.24): begins to pull & elongate with trailing edge lag.
     * - Fast glide (0.24..0.56): stretches along travel axis and squashes perpendicularly.
     * - Arrival (0.56..0.78): briefly compresses & swells perpendicularly against destination edge.
     * - Rebound & rest (0.78..1.00): rebounds subtly past 1.0 then settles to exact (1f, 1f, 0f).
     *
     * Outputs:
     * - [out][0] = primary (travel-axis) scale
     * - [out][1] = volume-preserving perpendicular scale
     * - Optional [out][2] (when `out.size >= 3`) = signed trailing-edge lag bias in [-1..+0.78]
     */
    fun evaluateLiquidPillScale(
        timeFraction: Float,
        stretchAmt: Float,
        compressAmt: Float,
        out: FloatArray,
        reboundAmt: Float = compressAmt * 0.40f
    ) {
        val t = timeFraction.coerceIn(0f, 1f)
        if (t <= 0f || t >= 1f) {
            out[0] = 1f
            out[1] = 1f
            if (out.size >= 3) out[2] = 0f
            return
        }
        val stretch = sampleLut(liquidStretchLut, t)
        val compress = sampleLut(liquidCompressLut, t)
        val rebound = sampleLut(liquidReboundLut, t)

        out[0] = 1f + stretchAmt * stretch - compressAmt * compress + reboundAmt * rebound
        out[1] = 1f - (stretchAmt * 0.48f) * stretch + (compressAmt * 0.56f) * compress - (reboundAmt * 0.52f) * rebound
        if (out.size >= 3) {
            out[2] = sampleLut(liquidLagBiasLut, t)
        }
    }

    /**
     * Exact closed-form damped harmonic oscillator evaluator (zero allocations).
     * Writes position to `out[0]` and instantaneous velocity (units/sec) to `out[1]`.
     * Handles underdamped (0 < zeta < 1), critically damped (zeta == 1), and overdamped (zeta > 1)
     * cleanly so mid-flight gesture/tap interruptions preserve exact live position & velocity.
     */
    fun evalDampedSpring(
        x0: Float,
        v0: Float,
        target: Float,
        angularFreq: Float,
        dampingRatio: Float,
        elapsedSec: Float,
        out: FloatArray
    ) {
        val t = if (elapsedSec < 0f) 0f else elapsedSec
        val disp = x0 - target
        val w = angularFreq.coerceAtLeast(0.01f)
        val z = dampingRatio.coerceAtLeast(0f)

        if (z < 0.999f) {
            val sqrtTerm = sqrt(1f - z * z)
            val wd = w * sqrtTerm
            val b = (v0 + z * w * disp) / wd
            val decay = exp((-z * w * t).toDouble()).toFloat()
            val cosT = cos((wd * t).toDouble()).toFloat()
            val sinT = sin((wd * t).toDouble()).toFloat()
            out[0] = target + decay * (disp * cosT + b * sinT)
            out[1] = decay * ((-z * w * disp + wd * b) * cosT + (-z * w * b - wd * disp) * sinT)
        } else if (z <= 1.001f) {
            val b = v0 + w * disp
            val decay = exp((-w * t).toDouble()).toFloat()
            out[0] = target + decay * (disp + b * t)
            out[1] = decay * (b - w * (disp + b * t))
        } else {
            val s = sqrt(z * z - 1f)
            val r1 = -w * (z - s)
            val r2 = -w * (z + s)
            val c2 = (v0 - r1 * disp) / (r2 - r1)
            val c1 = disp - c2
            val e1 = exp((r1 * t).toDouble()).toFloat()
            val e2 = exp((r2 * t).toDouble()).toFloat()
            out[0] = target + c1 * e1 + c2 * e2
            out[1] = c1 * r1 * e1 + c2 * r2 * e2
        }
    }

    @Volatile
    internal var isWarmedUp: Boolean = false
        private set

    /**
     * Eagerly initializes all precomputed spring & liquid LUTs, interpolators, and core animator
     * classes during startup so the very first tap/open/close animation feels immediately warm
     * with zero class-init or trig-table latency on low-end CPUs.
     */
    fun warmUp() {
        SPRING_SMOOTH_INTERPOLATOR.getInterpolation(0.5f)
        SPRING_SNAPPY_INTERPOLATOR.getInterpolation(0.5f)
        SPRING_BOUNCY_INTERPOLATOR.getInterpolation(0.5f)
        SPRING_APPLE_GLIDE_INTERPOLATOR.getInterpolation(0.5f)
        SPRING_APPLE_PILL_INTERPOLATOR.getInterpolation(0.5f)
        SPRING_KEYBOARD_INTERPOLATOR.getInterpolation(0.5f)
        MOBILE_NAV_GLIDE_INTERPOLATOR.getInterpolation(0.5f)
        CUBIC_BEZIER_GLIDE_INTERPOLATOR.getInterpolation(0.5f)
        DECELERATE_INTERPOLATOR.getInterpolation(0.5f)
        EASE_OUT_INTERPOLATOR.getInterpolation(0.5f)
        EASE_IN_OUT_INTERPOLATOR.getInterpolation(0.5f)
        SPLASH_FADE_INTERPOLATOR.getInterpolation(0.5f)
        MATCHES_BALL_SPIN_INTERPOLATOR.getInterpolation(0.5f)
        // Touch liquid LUTs so class init finishes before first touch/D-pad event
        val _ignored = liquidStretchLut[1] + liquidCompressLut[1] + liquidReboundLut[1] + liquidLagBiasLut[1]
        if (_ignored.isNaN()) return
        // Warm analytical damped spring paths used by liquid search pill expand/collapse
        val springProbe = FloatArray(2)
        evalDampedSpring(0f, 0f, 1f, 18f, 0.78f, 0.016f, springProbe)
        evalDampedSpring(0f, 0f, 1f, 18f, 1.0f, 0.016f, springProbe)
        evalDampedSpring(0f, 0f, 1f, 18f, 1.25f, 0.016f, springProbe)
        // Touch spring curves at multiple phases for tab, popup, dialog, and press/focus interactions
        val phases = floatArrayOf(0f, 0.18f, 0.45f, 0.78f, 1f)
        for (p in phases) {
            SPRING_SMOOTH_INTERPOLATOR.getInterpolation(p)
            SPRING_SNAPPY_INTERPOLATOR.getInterpolation(p)
            SPRING_BOUNCY_INTERPOLATOR.getInterpolation(p)
            SPRING_APPLE_GLIDE_INTERPOLATOR.getInterpolation(p)
            SPRING_APPLE_PILL_INTERPOLATOR.getInterpolation(p)
            SPRING_KEYBOARD_INTERPOLATOR.getInterpolation(p)
            CUBIC_BEZIER_GLIDE_INTERPOLATOR.getInterpolation(p)
            MOBILE_NAV_GLIDE_INTERPOLATOR.getInterpolation(p)
            EASE_OUT_INTERPOLATOR.getInterpolation(p)
            EASE_IN_OUT_INTERPOLATOR.getInterpolation(p)
            DECELERATE_INTERPOLATOR.getInterpolation(p)
            SPLASH_FADE_INTERPOLATOR.getInterpolation(p)
        }
        // Prime ValueAnimator / ObjectAnimator / FloatEvaluator / Choreographer metadata with zero visible work
        runCatching {
            val probe = ValueAnimator.ofFloat(0f, 1f)
            probe.interpolator = CUBIC_BEZIER_GLIDE_INTERPOLATOR
            probe.duration = 16L
            probe.setCurrentFraction(0.5f)
            probe.cancel()

            val dialogProbe = ValueAnimator.ofFloat(0.94f, 1f)
            dialogProbe.interpolator = SPRING_APPLE_GLIDE_INTERPOLATOR
            dialogProbe.duration = 260L
            dialogProbe.setCurrentFraction(0.65f)
            dialogProbe.cancel()
        }
        runCatching {
            val argbEval = android.animation.ArgbEvaluator()
            argbEval.evaluate(0.5f, 0xFF1A1A1A.toInt(), 0xFFD4AF37.toInt())
        }
        isWarmedUp = true
    }

    /**
     * Lightweight one-shot warm-up scheduled after the first rendered frame so Choreographer
     * vsync dispatch and view property animator paths are ready before the first user interaction.
     * Performs zero persistent work and consumes negligible CPU/RAM/power.
     */
    fun warmUpAfterFirstFrame(anchorView: View) {
        if (!isWarmedUp) {
            warmUp()
        }
        runCatching {
            android.view.Choreographer.getInstance().postFrameCallback {
                if (!anchorView.isAttachedToWindow) return@postFrameCallback
                runCatching {
                    val alphaNow = anchorView.alpha
                    val probe = ValueAnimator.ofFloat(alphaNow, alphaNow)
                    probe.interpolator = SPRING_SNAPPY_INTERPOLATOR
                    probe.duration = 1L
                    probe.setCurrentFraction(1f)
                    probe.cancel()
                    // Touch ViewPropertyAnimator lazily initialized holder without starting a transition
                    anchorView.animate().setInterpolator(SPRING_APPLE_GLIDE_INTERPOLATOR)
                }
            }
        }
    }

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
     * Smooth ease-in-out -> CubicBezier(0.22, 1, 0.36, 1) curve backed by a 65-entry LUT:
     * keeps the exact animation duration while slowing the initial launch and feathering
     * the tail settle with zero overshoot and zero per-frame allocations or exp() math.
     */
    class MobileNavGlideInterpolator : Interpolator {
        private val lut = FloatArray(LUT_STEPS + 1)

        init {
            lut[0] = 0f
            var prev = 0f
            for (i in 1 until LUT_STEPS) {
                val x = i.toFloat() / LUT_STEPS
                val easeInOut = solveCubicBezierY(x, 0.42f, 0f, 0.58f, 1f)
                val appleCubicOut = solveCubicBezierY(x, 0.22f, 1f, 0.36f, 1f)
                // Smoothstep weight transitions gently from ease-in launch into (0.22, 1, 0.36, 1) tail settle
                val w = (x * x * (3f - 2f * x)) * 0.72f
                val blended = (easeInOut + (appleCubicOut - easeInOut) * w).coerceIn(prev, 1f)
                lut[i] = blended
                prev = blended
            }
            lut[LUT_STEPS] = 1f
        }

        private fun sampleCubic(u: Float, p1: Float, p2: Float): Float {
            val inv = 1f - u
            return 3f * inv * inv * u * p1 + 3f * inv * u * u * p2 + u * u * u
        }

        private fun sampleCubicDeriv(u: Float, p1: Float, p2: Float): Float {
            val inv = 1f - u
            return 3f * inv * inv * p1 + 6f * inv * u * (p2 - p1) + 3f * u * u * (1f - p2)
        }

        private fun solveCubicBezierY(x: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
            var lo = 0f
            var hi = 1f
            var u = x
            for (iter in 0 until 8) {
                val err = sampleCubic(u, x1, x2) - x
                if (abs(err) < 1e-5f) break
                val d = sampleCubicDeriv(u, x1, x2)
                u = if (abs(d) > 1e-5f) (u - err / d).coerceIn(lo, hi) else 0.5f * (lo + hi)
                if (sampleCubic(u, x1, x2) < x) lo = u else hi = u
            }
            return sampleCubic(u, y1, y2)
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
     * C2-smooth 65-entry LUT for the 1-second Matches loading ball rotation:
     * - First 30% [0.00..0.30]: fastest angular speed (~1.68x -> ~1.30x avg ~1.56x normalized)
     * - Second 30% [0.30..0.60]: fast, slightly slower (~1.30x -> ~0.78x avg ~1.08x normalized)
     * - Remaining 40% [0.60..1.00]: normal transitioning smoothly into slower settle (~0.78x -> ~0.22x)
     * Uses smoothstep segments so speed transitions are silky smooth with zero runtime math allocations.
     */
    class MatchesBallSpinInterpolator : Interpolator {
        private val lut = FloatArray(LUT_STEPS + 1)

        init {
            val subSteps = 512
            val dt = 1f / subSteps
            val cumulative = FloatArray(subSteps + 1)
            var total = 0f
            var prevSpeed = speedAt(0f)
            for (i in 1..subSteps) {
                val t = i * dt
                val s = speedAt(t)
                total += 0.5f * (prevSpeed + s) * dt
                cumulative[i] = total
                prevSpeed = s
            }
            lut[0] = 0f
            val invTotal = if (total > 0f) 1f / total else 1f
            val stride = subSteps / LUT_STEPS
            for (i in 1 until LUT_STEPS) {
                lut[i] = (cumulative[i * stride] * invTotal).coerceIn(lut[i - 1], 1f)
            }
            lut[LUT_STEPS] = 1f
        }

        private fun smoothstep(u: Float): Float {
            val c = u.coerceIn(0f, 1f)
            return c * c * (3f - 2f * c)
        }

        private fun speedAt(t: Float): Float {
            return when {
                t < 0.30f -> {
                    val u = smoothstep(t / 0.30f)
                    1.88f + (1.44f - 1.88f) * u
                }
                t < 0.60f -> {
                    val u = smoothstep((t - 0.30f) / 0.30f)
                    1.44f + (0.86f - 1.44f) * u
                }
                else -> {
                    val u = smoothstep((t - 0.60f) / 0.40f)
                    0.86f + (0.24f - 0.86f) * u
                }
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
        return if (preferDecelerate) DECELERATE_INTERPOLATOR else EASE_OUT_INTERPOLATOR
    }

    fun snappyInterpolator(): Interpolator = SPRING_SNAPPY_INTERPOLATOR

    fun bouncyInterpolator(): Interpolator = SPRING_BOUNCY_INTERPOLATOR

    fun switchDurationMs(): Long = 380L
    fun switchBounceAmount(): Float = 0.15f
    fun switchDampingFactor(): Float = 8.5f

    fun searchExpandDurationMs(): Long = 480L
    fun searchCollapseDurationMs(): Long = 440L
    fun refreshSpinDurationMs(): Long = 450L

    /**
     * Weighted fling displacement projection matching the physics formula:
     * distance = (velocity / 1000) * decelerationRate / (1 - decelerationRate)
     */
    fun projectFlingDistance(velocityPxPerSec: Float, decelerationRate: Float = FLING_RATE_NORMAL): Float {
        if (velocityPxPerSec == 0f || decelerationRate >= 0.9999f || decelerationRate <= 0f) return 0f
        return (velocityPxPerSec / 1000f) * decelerationRate / (1f - decelerationRate)
    }

    /**
     * Exact Apple rubber-band resistance formula (Designing Fluid Interfaces, WWDC 2018):
     * (overshoot * dimension * c) / (dimension + c * abs(overshoot)), c = 0.55f.
     * Resistance builds progressively with pull distance without hitting a hard wall.
     */
    fun rubberBandDistance(offsetPx: Float, dimensionPx: Float): Float {
        if (dimensionPx <= 0f || offsetPx == 0f) return 0f
        val absOffset = abs(offsetPx)
        val damped = (absOffset * dimensionPx * RUBBER_BAND_CONSTANT) /
            (dimensionPx + RUBBER_BAND_CONSTANT * absOffset)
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
        if (!MobileScreenHelper.isTelevisionDevice(rv.context) && rv.height > 0) {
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

    private const val MIN_MOMENTUM_VELOCITY_DP_PER_SEC = 420f
    private const val MAX_MOMENTUM_BOUNCE_DP = 44f
    private const val MAX_MOMENTUM_BOUNCE_HEIGHT_FRACTION = 0.085f
    private const val MOMENTUM_VELOCITY_SCALE_DP_PER_SEC = 1550f
    private const val MOMENTUM_PEAK_FRACTION = 0.24f

    /**
     * Maps scroll impact velocity (px/s) monotonically to a strictly bounded overscroll bounce peak (px).
     * Returns 0f below the gentle-scroll threshold so slow stops rest without unnecessary motion.
     */
    internal fun computeMomentumBouncePx(
        velocityPxPerSec: Float,
        viewportHeightPx: Float,
        density: Float
    ): Float {
        val safeDensity = density.coerceAtLeast(1f)
        val absVel = abs(velocityPxPerSec)
        val minVel = MIN_MOMENTUM_VELOCITY_DP_PER_SEC * safeDensity
        if (absVel <= minVel || !absVel.isFinite()) return 0f

        val maxBouncePx = minOf(
            viewportHeightPx.coerceAtLeast(180f * safeDensity) * MAX_MOMENTUM_BOUNCE_HEIGHT_FRACTION,
            MAX_MOMENTUM_BOUNCE_DP * safeDensity
        )
        val norm = (absVel - minVel) / (MOMENTUM_VELOCITY_SCALE_DP_PER_SEC * safeDensity)
        val curve = (1f - exp(-norm)).coerceIn(0f, 1f)
        return (maxBouncePx * curve).coerceIn(0f, maxBouncePx)
    }

    /**
     * Critically-damped single-impulse curve: starts at 0, peaks cleanly near [peakFraction] with value ~1.0,
     * and settles smoothly back to exact 0.0 with zero opposite overshoot or discontinuity.
     */
    internal fun criticallyDampedImpulse(
        progress: Float,
        peakFraction: Float = MOMENTUM_PEAK_FRACTION
    ): Float {
        val t = progress.coerceIn(0f, 1f)
        if (t <= 0f || t >= 1f) return 0f
        val tp = peakFraction.coerceIn(0.12f, 0.45f)
        val u = t / tp
        val raw = u * exp(1f - u)
        val endTail = (1f / tp) * exp(1f - 1f / tp)
        val denom = (1f - endTail * tp).coerceAtLeast(0.01f)
        return ((raw - endTail * t) / denom).coerceIn(0f, 1f)
    }

    /**
     * Mobile-only refined kinetic scrolling & natural organic elastic bounce (both drag-at-edge
     * and velocity-based momentum overscroll when flinging into top/bottom boundaries).
     * Strictly NO-OPs on Android TV devices so TV D-pad and focus scrolling stay 100% native.
     */
    fun attachSmoothScrollPhysics(rv: RecyclerView) {
        if (MobileScreenHelper.isTelevisionDevice(rv.context)) {
            val prev = rv.onFlingListener
            if (prev is ZenFlingListener) {
                prev.cancelMomentumBounce()
                rv.onFlingListener = null
            }
            rv.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            return
        }

        // Disable platform EdgeEffect on mobile to eliminate double-stretch shader conflict & GPU lag
        rv.overScrollMode = View.OVER_SCROLL_NEVER

        val prevListener = rv.onFlingListener
        if (prevListener is ZenFlingListener) {
            return
        }
        val flingListener = ZenFlingListener(rv)
        rv.onFlingListener = flingListener

        val density = rv.resources.displayMetrics.density.coerceAtLeast(1f)
        val touchSlop = ViewConfiguration.get(rv.context).scaledTouchSlop.toFloat()
        var downX = 0f
        var downY = 0f
        var lastY = 0f
        var accumulatedPull = 0f
        var isOverPulling = false
        var overPullDirection = 0 // 1 = top bounce (pulling down), -1 = bottom bounce (pulling up)
        var wasAtTopOnDown = false
        var wasAtBottomOnDown = false

        // Velocity-based momentum overscroll tracking (zero per-frame allocations)
        var scrollState = RecyclerView.SCROLL_STATE_IDLE
        var lastScrollEventNs = 0L
        var smoothedVelocityPxPerSec = 0f
        var peakRecentVelocityPxPerSec = 0f
        var peakVelocityTimeNs = 0L
        var lastScrollDir = 0 // 1 = scrolling down toward bottom, -1 = scrolling up toward top
        var wasAbleToScrollUp = false
        var wasAbleToScrollDown = false
        var isFlingSettling = false
        var momentumBouncePlayedForFling = false
        var momentumAnimator: ValueAnimator? = null
        var momentumBounceActive = false

        val clipRect = Rect()
        val applyOverPullTranslation = { recyclerView: RecyclerView, ty: Float ->
            recyclerView.translationY = ty
            if (ty == 0f || recyclerView.width <= 0 || recyclerView.height <= 0) {
                if (recyclerView.clipBounds != null) {
                    recyclerView.clipBounds = null
                }
            } else {
                // Keep bouncing items strictly inside the RecyclerView's resting viewport
                // so cards can NEVER bleed behind top headers (e.g., "← Favorites  Alwan Sports").
                val w = recyclerView.width
                val h = recyclerView.height
                if (ty < 0f) {
                    val clipTop = (-ty).toInt().coerceIn(0, h)
                    clipRect.set(0, clipTop, w, h)
                } else {
                    val clipBottom = (h - ty).toInt().coerceIn(0, h)
                    clipRect.set(0, 0, w, clipBottom)
                }
                recyclerView.clipBounds = clipRect
            }
        }

        val cancelMomentumBounce = {
            val anim = momentumAnimator
            momentumAnimator = null
            momentumBounceActive = false
            anim?.cancel()
        }
        flingListener.onCancelBounce = {
            cancelMomentumBounce()
            isFlingSettling = false
            smoothedVelocityPxPerSec = 0f
            peakRecentVelocityPxPerSec = 0f
            lastScrollEventNs = 0L
            peakVelocityTimeNs = 0L
            lastScrollDir = 0
        }

        val resetVelocityTracking = {
            smoothedVelocityPxPerSec = 0f
            peakRecentVelocityPxPerSec = 0f
            lastScrollEventNs = 0L
            peakVelocityTimeNs = 0L
            lastScrollDir = 0
            flingListener.clearFlingVelocity()
        }

        val resetOverPullImmediate = { recyclerView: RecyclerView ->
            isOverPulling = false
            overPullDirection = 0
            accumulatedPull = 0f
            cancelMomentumBounce()
            cancelViewZeroScale(recyclerView)
            if (recyclerView.translationY != 0f || recyclerView.clipBounds != null) {
                recyclerView.animate().cancel()
                recyclerView.translationY = 0f
                recyclerView.clipBounds = null
            }
        }

        val triggerMomentumBounce = { recyclerView: RecyclerView, direction: Float, peakPx: Float ->
            if (!momentumBounceActive &&
                !isOverPulling &&
                peakPx > 1f &&
                recyclerView.height > 0 &&
                recyclerView.isAttachedToWindow &&
                !MobileScreenHelper.isTelevisionDevice(recyclerView.context)
            ) {
                momentumBounceActive = true
                momentumBouncePlayedForFling = true
                isFlingSettling = false
                val maxRef = minOf(
                    recyclerView.height.toFloat() * MAX_MOMENTUM_BOUNCE_HEIGHT_FRACTION,
                    MAX_MOMENTUM_BOUNCE_DP * density
                ).coerceAtLeast(1f)
                val intensity = (peakPx / maxRef).coerceIn(0f, 1f)
                val durationMs = (255f + intensity * 125f).toLong().coerceIn(255L, 380L)
                val signedPeak = peakPx * direction

                recyclerView.animate().cancel()
                cancelViewZeroScale(recyclerView)
                if (ValueAnimator.areAnimatorsEnabled()) {
                    val anim = ValueAnimator.ofFloat(0f, 1f)
                    anim.duration = durationMs
                    anim.addUpdateListener { va ->
                        if (momentumAnimator !== anim) return@addUpdateListener
                        val p = va.animatedValue as Float
                        val factor = criticallyDampedImpulse(p)
                        applyOverPullTranslation(recyclerView, signedPeak * factor)
                    }
                    anim.addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (momentumAnimator === anim) {
                                momentumAnimator = null
                                momentumBounceActive = false
                                applyOverPullTranslation(recyclerView, 0f)
                            }
                        }

                        override fun onAnimationCancel(animation: Animator) {
                            if (momentumAnimator === anim) {
                                momentumAnimator = null
                                momentumBounceActive = false
                            }
                        }
                    })
                    momentumAnimator = anim
                    anim.start()
                } else {
                    var handleRef: ZeroScaleAnimHandle? = null
                    val handle = animateZeroScale(
                        durationMs = durationMs,
                        interpolator = android.view.animation.LinearInterpolator(),
                        onUpdate = { rawProgress, _ ->
                            val factor = criticallyDampedImpulse(rawProgress)
                            applyOverPullTranslation(recyclerView, signedPeak * factor)
                        },
                        onEnd = {
                            momentumBounceActive = false
                            applyOverPullTranslation(recyclerView, 0f)
                            handleRef?.let { clearViewZeroScaleIfSame(recyclerView, it) }
                        }
                    )
                    handleRef = handle
                    trackViewZeroScale(recyclerView, handle)
                }
            }
        }

        val maybeTriggerBoundaryBounce = { recyclerView: RecyclerView, dir: Int ->
            if (!momentumBouncePlayedForFling &&
                !momentumBounceActive &&
                !isOverPulling &&
                dir != 0 &&
                recyclerView.height > 0
            ) {
                val hitTop = dir < 0 && !recyclerView.canScrollVertically(-1)
                val hitBottom = dir > 0 && !recyclerView.canScrollVertically(1)
                if (hitTop || hitBottom) {
                    val nowNs = System.nanoTime()
                    val peakAgeSec = if (peakVelocityTimeNs > 0L) {
                        ((nowNs - peakVelocityTimeNs) / 1_000_000_000f).coerceAtLeast(0f)
                    } else {
                        10f
                    }
                    val decayedPeak = if (peakAgeSec <= 0.45f) {
                        abs(peakRecentVelocityPxPerSec) * exp(-peakAgeSec * 2.2f)
                    } else {
                        0f
                    }
                    val flingAgeSec = if (flingListener.lastFlingTimeNs > 0L) {
                        ((nowNs - flingListener.lastFlingTimeNs) / 1_000_000_000f).coerceAtLeast(0f)
                    } else {
                        10f
                    }
                    val flingDirMatches = (dir > 0 && flingListener.lastFlingVelocityY > 0f) ||
                        (dir < 0 && flingListener.lastFlingVelocityY < 0f)
                    val decayedFling = if (flingDirMatches && flingAgeSec <= 0.35f) {
                        abs(flingListener.lastFlingVelocityY) * exp(-flingAgeSec * 3.0f)
                    } else {
                        0f
                    }
                    val impactVel = maxOf(abs(smoothedVelocityPxPerSec), decayedPeak, decayedFling)
                    val bouncePx = computeMomentumBouncePx(impactVel, recyclerView.height.toFloat(), density)
                    if (bouncePx > 1f) {
                        triggerMomentumBounce(recyclerView, if (hitTop) 1f else -1f, bouncePx)
                    }
                }
            }
        }

        val finishOverPull = { recyclerView: RecyclerView ->
            isOverPulling = false
            overPullDirection = 0
            accumulatedPull = 0f
            if (recyclerView.translationY != 0f) {
                val dist = abs(recyclerView.translationY)
                val h = recyclerView.height.toFloat().coerceAtLeast(300f)
                // Apple critically damped settle (damping 1.0, response ~0.35s scaled to pull distance)
                val snapDurationMs = (160f + (dist / (h * 0.14f).coerceAtLeast(1f)) * 100f)
                    .toLong()
                    .coerceIn(160L, 260L)
                if (ValueAnimator.areAnimatorsEnabled()) {
                    recyclerView.animate().cancel()
                    recyclerView.animate()
                        .translationY(0f)
                        .setDuration(snapDurationMs)
                        .setInterpolator(SPRING_SMOOTH_INTERPOLATOR)
                        .setUpdateListener {
                            applyOverPullTranslation(recyclerView, recyclerView.translationY)
                        }
                        .withEndAction {
                            applyOverPullTranslation(recyclerView, 0f)
                        }
                        .start()
                } else {
                    val startY = recyclerView.translationY
                    var handleRef: ZeroScaleAnimHandle? = null
                    val handle = animateZeroScale(
                        durationMs = snapDurationMs,
                        interpolator = SPRING_SMOOTH_INTERPOLATOR,
                        onUpdate = { _, interp ->
                            applyOverPullTranslation(recyclerView, startY * (1f - interp))
                        },
                        onEnd = {
                            applyOverPullTranslation(recyclerView, 0f)
                            handleRef?.let { clearViewZeroScaleIfSame(recyclerView, it) }
                        }
                    )
                    handleRef = handle
                    trackViewZeroScale(recyclerView, handle)
                }
            } else if (recyclerView.clipBounds != null) {
                recyclerView.clipBounds = null
            }
        }

        // Prevent detached / recycled children from ever retaining partial stagger alpha or translationY
        rv.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {}
            override fun onChildViewDetachedFromWindow(view: View) {
                if (view.alpha != 1f || view.translationY != 0f) {
                    view.animate().cancel()
                    view.alpha = 1f
                    view.translationY = 0f
                }
            }
        })

        // Cancel edge-pull & momentum bounce animations cleanly when RecyclerView detaches
        rv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                resetOverPullImmediate(rv)
                resetVelocityTracking()
                resetRecyclerStagger(rv)
            }
        })

        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                val prevState = scrollState
                scrollState = newState
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        isFlingSettling = false
                        momentumBouncePlayedForFling = false
                        wasAbleToScrollUp = recyclerView.canScrollVertically(-1)
                        wasAbleToScrollDown = recyclerView.canScrollVertically(1)
                    }
                    RecyclerView.SCROLL_STATE_SETTLING -> {
                        if (accumulatedPull != 0f || (recyclerView.translationY != 0f && !momentumBounceActive)) {
                            resetOverPullImmediate(recyclerView)
                        }
                        isFlingSettling = true
                        momentumBouncePlayedForFling = false
                        wasAbleToScrollUp = recyclerView.canScrollVertically(-1)
                        wasAbleToScrollDown = recyclerView.canScrollVertically(1)
                        // Seed initial direction from captured fling velocity for ultra-short flings near edge
                        if (lastScrollDir == 0 && flingListener.lastFlingVelocityY != 0f) {
                            lastScrollDir = if (flingListener.lastFlingVelocityY > 0f) 1 else -1
                        }
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        if (prevState == RecyclerView.SCROLL_STATE_SETTLING &&
                            isFlingSettling &&
                            !momentumBouncePlayedForFling &&
                            !isOverPulling
                        ) {
                            val dir = when {
                                lastScrollDir != 0 -> lastScrollDir
                                flingListener.lastFlingVelocityY > 0f -> 1
                                flingListener.lastFlingVelocityY < 0f -> -1
                                else -> 0
                            }
                            maybeTriggerBoundaryBounce(recyclerView, dir)
                        }
                        isFlingSettling = false
                        resetVelocityTracking()
                    }
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy == 0) return
                val nowNs = System.nanoTime()
                val dir = if (dy > 0) 1 else -1
                if (lastScrollEventNs > 0L) {
                    val rawDtSec = (nowNs - lastScrollEventNs) / 1_000_000_000f
                    if (rawDtSec > 0.14f || (lastScrollDir != 0 && lastScrollDir != dir)) {
                        smoothedVelocityPxPerSec = 0f
                        peakRecentVelocityPxPerSec = 0f
                        peakVelocityTimeNs = 0L
                    } else {
                        val dtSec = rawDtSec.coerceIn(0.004f, 0.12f)
                        val instantVel = abs(dy.toFloat() / dtSec)
                        smoothedVelocityPxPerSec = if (smoothedVelocityPxPerSec == 0f) {
                            instantVel
                        } else {
                            smoothedVelocityPxPerSec * 0.35f + instantVel * 0.65f
                        }
                        if (smoothedVelocityPxPerSec >= peakRecentVelocityPxPerSec * 0.9f ||
                            (peakVelocityTimeNs > 0L && nowNs - peakVelocityTimeNs > 180_000_000L)
                        ) {
                            peakRecentVelocityPxPerSec = smoothedVelocityPxPerSec
                            peakVelocityTimeNs = nowNs
                        }
                    }
                }
                lastScrollEventNs = nowNs
                lastScrollDir = dir

                if (scrollState == RecyclerView.SCROLL_STATE_SETTLING && isFlingSettling && !momentumBouncePlayedForFling) {
                    val canUp = recyclerView.canScrollVertically(-1)
                    val canDown = recyclerView.canScrollVertically(1)
                    val crossedTop = dir < 0 && !canUp && (wasAbleToScrollUp || flingListener.lastFlingVelocityY < 0f)
                    val crossedBottom = dir > 0 && !canDown && (wasAbleToScrollDown || flingListener.lastFlingVelocityY > 0f)
                    if (crossedTop || crossedBottom) {
                        maybeTriggerBoundaryBounce(recyclerView, dir)
                    }
                    wasAbleToScrollUp = canUp
                    wasAbleToScrollDown = canDown
                } else {
                    if (dir > 0) wasAbleToScrollUp = true else wasAbleToScrollDown = true
                }
            }
        })

        // High-performance natural elastic bounce (intercepts when pulling past edge so children don't press/stuck)
        // Works seamlessly on long lists AND short lists (e.g. 2 rows on Matches tab) without zero-out cancel bugs
        rv.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(recyclerView: RecyclerView, e: MotionEvent): Boolean {
                if (MobileScreenHelper.isTelevisionDevice(recyclerView.context)) {
                    resetOverPullImmediate(recyclerView)
                    return false
                }
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.x
                        downY = e.y
                        lastY = e.y
                        isOverPulling = false
                        overPullDirection = 0
                        accumulatedPull = 0f
                        isFlingSettling = false
                        momentumBouncePlayedForFling = false
                        wasAtTopOnDown = !recyclerView.canScrollVertically(-1)
                        wasAtBottomOnDown = !recyclerView.canScrollVertically(1)
                        wasAbleToScrollUp = !wasAtTopOnDown
                        wasAbleToScrollDown = !wasAtBottomOnDown
                        cancelMomentumBounce()
                        cancelViewZeroScale(recyclerView)
                        resetVelocityTracking()
                        if (recyclerView.translationY != 0f || recyclerView.clipBounds != null) {
                            recyclerView.animate().cancel()
                            applyOverPullTranslation(recyclerView, 0f)
                            recyclerView.stopScroll()
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = e.y - downY
                        val dx = e.x - downX
                        val stepY = e.y - lastY
                        lastY = e.y

                        if (!isOverPulling) {
                            if (abs(dy) > abs(dx) && (abs(dy) > touchSlop || abs(stepY) > touchSlop)) {
                                val canScrollUp = recyclerView.canScrollVertically(-1)
                                val canScrollDown = recyclerView.canScrollVertically(1)

                                val pullingDownAtTop = (dy > 0f || stepY > 0f) && !canScrollUp
                                val pullingUpAtBottom = (dy < 0f || stepY < 0f) && !canScrollDown

                                if (pullingDownAtTop) {
                                    isOverPulling = true
                                    overPullDirection = 1
                                    accumulatedPull = if (wasAtTopOnDown) (dy - touchSlop).coerceAtLeast(0f) else stepY
                                    val h = recyclerView.height.toFloat().coerceAtLeast(300f)
                                    applyOverPullTranslation(recyclerView, rubberBandDistance(accumulatedPull, h))
                                    return true
                                } else if (pullingUpAtBottom) {
                                    isOverPulling = true
                                    overPullDirection = -1
                                    accumulatedPull = if (wasAtBottomOnDown) (dy + touchSlop).coerceAtMost(0f) else stepY
                                    val h = recyclerView.height.toFloat().coerceAtLeast(300f)
                                    applyOverPullTranslation(recyclerView, rubberBandDistance(accumulatedPull, h))
                                    return true
                                }
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        finishOverPull(recyclerView)
                    }
                }
                return isOverPulling
            }

            override fun onTouchEvent(recyclerView: RecyclerView, e: MotionEvent) {
                if (MobileScreenHelper.isTelevisionDevice(recyclerView.context)) {
                    resetOverPullImmediate(recyclerView)
                    return
                }
                when (e.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        val stepY = e.y - lastY
                        lastY = e.y

                        if (!isOverPulling) {
                            val dy = e.y - downY
                            val dx = e.x - downX
                            if (abs(dy) > abs(dx) && (abs(dy) > touchSlop || abs(stepY) > touchSlop)) {
                                val canScrollUp = recyclerView.canScrollVertically(-1)
                                val canScrollDown = recyclerView.canScrollVertically(1)
                                if ((dy > 0f || stepY > 0f) && !canScrollUp) {
                                    isOverPulling = true
                                    overPullDirection = 1
                                    accumulatedPull = if (wasAtTopOnDown) (dy - touchSlop).coerceAtLeast(0f) else stepY
                                } else if ((dy < 0f || stepY < 0f) && !canScrollDown) {
                                    isOverPulling = true
                                    overPullDirection = -1
                                    accumulatedPull = if (wasAtBottomOnDown) (dy + touchSlop).coerceAtMost(0f) else stepY
                                }
                            }
                        }

                        if (isOverPulling) {
                            accumulatedPull += stepY
                            val canScrollUp = recyclerView.canScrollVertically(-1)
                            val canScrollDown = recyclerView.canScrollVertically(1)

                            if (overPullDirection == 1) {
                                if (accumulatedPull <= 0f) {
                                    if (!canScrollDown) {
                                        // Content fits within viewport (e.g. 2 rows on Matches):
                                        // Allow seamless zero-crossing into upward pull
                                        if (accumulatedPull < 0f) {
                                            overPullDirection = -1
                                            val h = recyclerView.height.toFloat().coerceAtLeast(300f)
                                            applyOverPullTranslation(recyclerView, rubberBandDistance(accumulatedPull, h))
                                        } else {
                                            accumulatedPull = 0f
                                            applyOverPullTranslation(recyclerView, 0f)
                                        }
                                    } else {
                                        // Normal scrollable content: return to 0 and exit overpull so list can scroll down
                                        accumulatedPull = 0f
                                        applyOverPullTranslation(recyclerView, 0f)
                                        isOverPulling = false
                                        overPullDirection = 0
                                        return
                                    }
                                } else {
                                    val h = recyclerView.height.toFloat().coerceAtLeast(300f)
                                    applyOverPullTranslation(recyclerView, rubberBandDistance(accumulatedPull, h))
                                }
                            } else if (overPullDirection == -1) {
                                if (accumulatedPull >= 0f) {
                                    if (!canScrollUp) {
                                        // Content fits within viewport (e.g. 2 rows on Matches):
                                        // Allow seamless zero-crossing into downward pull
                                        if (accumulatedPull > 0f) {
                                            overPullDirection = 1
                                            val h = recyclerView.height.toFloat().coerceAtLeast(300f)
                                            applyOverPullTranslation(recyclerView, rubberBandDistance(accumulatedPull, h))
                                        } else {
                                            accumulatedPull = 0f
                                            applyOverPullTranslation(recyclerView, 0f)
                                        }
                                    } else {
                                        // Normal scrollable content: return to 0 and exit overpull so list can scroll up
                                        accumulatedPull = 0f
                                        applyOverPullTranslation(recyclerView, 0f)
                                        isOverPulling = false
                                        overPullDirection = 0
                                        return
                                    }
                                } else {
                                    val h = recyclerView.height.toFloat().coerceAtLeast(300f)
                                    applyOverPullTranslation(recyclerView, rubberBandDistance(accumulatedPull, h))
                                }
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        finishOverPull(recyclerView)
                    }
                }
            }

            override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
                if (disallowIntercept && isOverPulling) {
                    finishOverPull(rv)
                }
            }
        })
    }

    /**
     * Attaches organic elastic bounce to non-scrollable containers (e.g. empty tab views).
     * Mobile-only; NO-OP on TV devices.
     */
    fun attachViewElasticBounce(view: View) {
        if (MobileScreenHelper.isTelevisionDevice(view.context)) return

        val touchSlop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
        var downX = 0f
        var downY = 0f
        var lastY = 0f
        var accumulatedPull = 0f
        var isOverPulling = false

        val finishPull = {
            isOverPulling = false
            accumulatedPull = 0f
            if (view.translationY != 0f) {
                val dist = abs(view.translationY)
                val h = view.height.toFloat().coerceAtLeast(300f)
                val snapDurationMs = (160f + (dist / (h * 0.14f).coerceAtLeast(1f)) * 100f)
                    .toLong()
                    .coerceIn(160L, 260L)
                if (ValueAnimator.areAnimatorsEnabled()) {
                    view.animate().cancel()
                    view.animate()
                        .translationY(0f)
                        .setDuration(snapDurationMs)
                        .setInterpolator(SPRING_SMOOTH_INTERPOLATOR)
                        .withEndAction { view.translationY = 0f }
                        .start()
                } else {
                    val startY = view.translationY
                    var handleRef: ZeroScaleAnimHandle? = null
                    val handle = animateZeroScale(
                        durationMs = snapDurationMs,
                        interpolator = SPRING_SMOOTH_INTERPOLATOR,
                        onUpdate = { _, interp ->
                            view.translationY = startY * (1f - interp)
                        },
                        onEnd = {
                            view.translationY = 0f
                            handleRef?.let { clearViewZeroScaleIfSame(view, it) }
                        }
                    )
                    handleRef = handle
                    trackViewZeroScale(view, handle)
                }
            }
        }

        view.setOnTouchListener { v, e ->
            if (MobileScreenHelper.isTelevisionDevice(v.context)) {
                return@setOnTouchListener false
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    lastY = e.y
                    accumulatedPull = 0f
                    isOverPulling = false
                    cancelViewZeroScale(v)
                    if (v.translationY != 0f) {
                        v.animate().cancel()
                        v.translationY = 0f
                    }
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.y - downY
                    val dx = e.x - downX
                    val stepY = e.y - lastY
                    lastY = e.y

                    if (!isOverPulling && abs(dy) > abs(dx) && (abs(dy) > touchSlop || abs(stepY) > touchSlop)) {
                        isOverPulling = true
                        accumulatedPull = if (dy > 0f) (dy - touchSlop).coerceAtLeast(0f) else (dy + touchSlop).coerceAtMost(0f)
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }

                    if (isOverPulling) {
                        accumulatedPull += stepY
                        val h = v.height.toFloat().coerceAtLeast(300f)
                        v.translationY = rubberBandDistance(accumulatedPull, h)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isOverPulling || v.translationY != 0f) {
                        finishPull()
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    private class ZenFlingListener(private val rv: RecyclerView) : RecyclerView.OnFlingListener() {
        @Volatile
        var lastFlingVelocityY: Float = 0f
            private set

        @Volatile
        var lastFlingTimeNs: Long = 0L
            private set

        var onCancelBounce: (() -> Unit)? = null

        override fun onFling(velocityX: Int, velocityY: Int): Boolean {
            lastFlingVelocityY = velocityY.toFloat()
            lastFlingTimeNs = System.nanoTime()
            // Defer to RecyclerView's native OverScroller so rapid/long finger flings travel naturally
            // while boundary-hit momentum bounce carries impact velocity through seamlessly.
            return false
        }

        fun clearFlingVelocity() {
            lastFlingVelocityY = 0f
            lastFlingTimeNs = 0L
        }

        fun cancelMomentumBounce() {
            clearFlingVelocity()
            onCancelBounce?.invoke()
        }
    }

    fun resetRecyclerStagger(rv: RecyclerView?) {
        if (rv == null) return
        (rv.onFlingListener as? ZenFlingListener)?.cancelMomentumBounce()
        cancelViewZeroScale(rv)
        cancelPendingPreDrawAnim(rv)
        if (rv.translationY != 0f || rv.clipBounds != null) {
            rv.animate().cancel()
            rv.translationY = 0f
            rv.clipBounds = null
        }
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            cancelViewZeroScale(child)
            child.animate().cancel()
            if (child.alpha != 1f) child.alpha = 1f
            if (child.translationY != 0f) child.translationY = 0f
        }
    }

    /**
     * Staggers at most the first 3 visible rows of a RecyclerView (Mobile Landscape only) using
     * purely alpha + tiny translationY. Strictly disabled on Android TV to eliminate GPU fill-rate thrashing.
     */
    fun applyLandscapeRowStagger(rv: RecyclerView?, density: Float) {
        if (rv == null || rv.childCount == 0 || MobileScreenHelper.isTelevisionDevice(rv.context)) return
        val maxShiftPx = 10f * density
        val minVisibleTop = rv.paddingTop
        val maxVisibleBottom = rv.height - rv.paddingBottom
        val checkViewportBounds = rv.height > 0
        var lastRowTop = Int.MIN_VALUE
        var rowIdx = -1
        val animatorsEnabled = ValueAnimator.areAnimatorsEnabled()

        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            if (checkViewportBounds && (child.bottom <= minVisibleTop || child.top >= maxVisibleBottom)) {
                cancelViewZeroScale(child)
                if (child.alpha != 1f || child.translationY != 0f) {
                    child.animate().cancel()
                    child.alpha = 1f
                    child.translationY = 0f
                }
                continue
            }
            val top = child.top
            if (lastRowTop == Int.MIN_VALUE || abs(top - lastRowTop) > 12) {
                rowIdx++
                lastRowTop = top
            }
            if (rowIdx >= LANDSCAPE_MAX_STAGGER_ROWS) {
                cancelViewZeroScale(child)
                if (child.alpha != 1f || child.translationY != 0f) {
                    child.animate().cancel()
                    child.alpha = 1f
                    child.translationY = 0f
                }
                continue
            }
            cancelViewZeroScale(child)
            child.animate().cancel()
            val delayMs = rowIdx * LANDSCAPE_ROW_STAGGER_MS
            child.alpha = 0f
            child.translationY = maxShiftPx
            if (animatorsEnabled) {
                child.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay(delayMs)
                    .setDuration(LANDSCAPE_FADE_IN_MS)
                    .setInterpolator(DECELERATE_INTERPOLATOR)
                    .start()
            } else {
                var handleRef: ZeroScaleAnimHandle? = null
                val handle = animateZeroScale(
                    durationMs = LANDSCAPE_FADE_IN_MS,
                    interpolator = DECELERATE_INTERPOLATOR,
                    startDelayMs = delayMs,
                    onUpdate = { _, interp ->
                        child.alpha = interp
                        child.translationY = maxShiftPx * (1f - interp)
                    },
                    onEnd = {
                        child.alpha = 1f
                        child.translationY = 0f
                        handleRef?.let { clearViewZeroScaleIfSame(child, it) }
                    }
                )
                handleRef = handle
                trackViewZeroScale(child, handle)
            }
        }
    }

    /**
     * Smooth lightweight fade+translate entrance for dialog windows.
     * Animates content view alpha + translationY with zero offscreen FBO allocation.
     */
    fun applyDialogEntrance(dialog: Dialog?) {
        if (dialog == null) return
        val decor = dialog.window?.decorView ?: return
        val isTv = MobileScreenHelper.isTelevisionDevice(decor.context)
        val target = dialog.window?.findViewById<View>(android.R.id.content) ?: decor
        cancelViewZeroScale(target)
        target.animate().cancel()
        if (target.layerType != View.LAYER_TYPE_NONE) {
            target.setLayerType(View.LAYER_TYPE_NONE, null)
        }
        val shiftPx = (if (isTv) 10f else 12f) * decor.resources.displayMetrics.density
        val durationMs = if (isTv) 190L else DURATION_TRANSITION_DEFAULT_MS
        val interp = if (isTv) SPRING_APPLE_GLIDE_INTERPOLATOR else DECELERATE_INTERPOLATOR
        target.alpha = 0f
        target.translationY = shiftPx
        target.translationX = 0f
        if (ValueAnimator.areAnimatorsEnabled()) {
            target.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(durationMs)
                .setInterpolator(interp)
                .withEndAction {
                    target.alpha = 1f
                    target.translationY = 0f
                }
                .start()
        } else {
            var handleRef: ZeroScaleAnimHandle? = null
            val handle = animateZeroScale(
                durationMs = durationMs,
                interpolator = interp,
                onUpdate = { _, p ->
                    target.alpha = p.coerceIn(0f, 1f)
                    target.translationY = shiftPx * (1f - p)
                },
                onEnd = {
                    target.alpha = 1f
                    target.translationY = 0f
                    handleRef?.let { clearViewZeroScaleIfSame(target, it) }
                },
                onCancel = {
                    target.alpha = 1f
                    target.translationY = 0f
                }
            )
            handleRef = handle
            trackViewZeroScale(target, handle)
        }
    }

    /**
     * Smoothly swaps the content card inside an ALREADY-OPEN Dialog window so the
     * WindowManager dim backdrop never disappears, flashes, or double-dims during
     * multi-step flows (Add Source -> Add Playlist / Add Stalker / File Picker).
     */
    fun swapDialogContent(
        dialog: Dialog,
        hostContainer: ViewGroup,
        newContent: View,
        targetWidth: Int,
        targetHeight: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        maxHeight: Int = 0,
        focusTarget: View? = null,
        forward: Boolean = true
    ) {
        val window = dialog.window
        val density = hostContainer.resources.displayMetrics.density
        val isTv = MobileScreenHelper.isTelevisionDevice(hostContainer.context)
        val dir = if (forward) 1f else -1f
        val shiftPx = (if (isTv) 10f else 14f) * density
        val outDurMs = if (isTv) 95L else 110L
        val inDurMs = if (isTv) 180L else 200L
        val inInterp = if (isTv) SPRING_APPLE_GLIDE_INTERPOLATOR else DECELERATE_INTERPOLATOR

        val outgoing = if (hostContainer.childCount > 0) hostContainer.getChildAt(0) else null

        val mountAndEnter = {
            if (dialog.isShowing) {
                for (i in 0 until hostContainer.childCount) {
                    val child = hostContainer.getChildAt(i)
                    cancelViewZeroScale(child)
                    child.animate().cancel()
                }
                hostContainer.removeAllViews()
                (newContent.parent as? ViewGroup)?.removeView(newContent)
                val lp = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (targetHeight == ViewGroup.LayoutParams.WRAP_CONTENT) {
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    } else {
                        ViewGroup.LayoutParams.MATCH_PARENT
                    }
                )
                hostContainer.addView(newContent, lp)
                window?.setLayout(targetWidth, targetHeight)
                if (maxHeight > 0 && targetHeight == ViewGroup.LayoutParams.WRAP_CONTENT && window != null) {
                    hostContainer.post {
                        if (dialog.isShowing && hostContainer.height > maxHeight) {
                            window.setLayout(targetWidth, maxHeight)
                        }
                    }
                }
                newContent.alpha = 0f
                newContent.translationX = shiftPx * dir
                newContent.translationY = 0f
                if (ValueAnimator.areAnimatorsEnabled()) {
                    newContent.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(inDurMs)
                        .setInterpolator(inInterp)
                        .withEndAction {
                            newContent.alpha = 1f
                            newContent.translationX = 0f
                        }
                        .start()
                } else {
                    var inHandleRef: ZeroScaleAnimHandle? = null
                    val inHandle = animateZeroScale(
                        durationMs = inDurMs,
                        interpolator = inInterp,
                        onUpdate = { _, p ->
                            newContent.alpha = p.coerceIn(0f, 1f)
                            newContent.translationX = shiftPx * dir * (1f - p)
                        },
                        onEnd = {
                            newContent.alpha = 1f
                            newContent.translationX = 0f
                            inHandleRef?.let { clearViewZeroScaleIfSame(newContent, it) }
                        },
                        onCancel = {
                            newContent.alpha = 1f
                            newContent.translationX = 0f
                        }
                    )
                    inHandleRef = inHandle
                    trackViewZeroScale(newContent, inHandle)
                }
                focusTarget?.post {
                    if (dialog.isShowing) {
                        focusTarget.requestFocus()
                    }
                }
            }
        }

        if (outgoing == null) {
            mountAndEnter()
            return
        }

        cancelViewZeroScale(outgoing)
        outgoing.animate().cancel()
        val endOutX = -shiftPx * 0.6f * dir
        if (ValueAnimator.areAnimatorsEnabled()) {
            outgoing.animate()
                .alpha(0f)
                .translationX(endOutX)
                .setDuration(outDurMs)
                .setInterpolator(EASE_OUT_INTERPOLATOR)
                .withEndAction { mountAndEnter() }
                .start()
        } else {
            val startAlpha = outgoing.alpha
            val startX = outgoing.translationX
            var outHandleRef: ZeroScaleAnimHandle? = null
            val outHandle = animateZeroScale(
                durationMs = outDurMs,
                interpolator = EASE_OUT_INTERPOLATOR,
                onUpdate = { _, p ->
                    outgoing.alpha = (startAlpha * (1f - p)).coerceIn(0f, 1f)
                    outgoing.translationX = startX + (endOutX - startX) * p
                },
                onEnd = {
                    outHandleRef?.let { clearViewZeroScaleIfSame(outgoing, it) }
                    mountAndEnter()
                },
                onCancel = {
                    mountAndEnter()
                }
            )
            outHandleRef = outHandle
            trackViewZeroScale(outgoing, outHandle)
        }
    }

    /**
     * Smooth, zero-FBO fade+subtle-drop dismissal for dialogs so closing feels cohesive.
     */
    fun dismissDialogSmooth(dialog: Dialog?, onDismissed: (() -> Unit)? = null) {
        if (dialog == null || !dialog.isShowing) {
            onDismissed?.invoke()
            return
        }
        val window = dialog.window
        val decor = window?.decorView
        if (window == null || decor == null) {
            try { dialog.dismiss() } catch (_: Exception) {}
            onDismissed?.invoke()
            return
        }
        val isTv = MobileScreenHelper.isTelevisionDevice(decor.context)
        val target = window.findViewById<View>(android.R.id.content) ?: decor
        if (target.getTag(R.id.tag_zero_scale_anim) != null && !ValueAnimator.areAnimatorsEnabled()) {
            cancelViewZeroScale(target)
        }
        target.animate().cancel()
        val shiftPx = (if (isTv) 6f else 8f) * decor.resources.displayMetrics.density
        val durMs = if (isTv) 125L else 145L
        var finished = false
        val complete = {
            if (!finished) {
                finished = true
                if (target.layerType != View.LAYER_TYPE_NONE) {
                    target.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (_: Exception) {
                }
                onDismissed?.invoke()
            }
        }
        if (ValueAnimator.areAnimatorsEnabled()) {
            target.animate()
                .alpha(0f)
                .translationY(shiftPx)
                .setDuration(durMs)
                .setInterpolator(EASE_OUT_INTERPOLATOR)
                .withEndAction { complete() }
                .start()
        } else {
            val startAlpha = target.alpha
            val startY = target.translationY
            var handleRef: ZeroScaleAnimHandle? = null
            val handle = animateZeroScale(
                durationMs = durMs,
                interpolator = EASE_OUT_INTERPOLATOR,
                onUpdate = { _, p ->
                    target.alpha = (startAlpha * (1f - p)).coerceIn(0f, 1f)
                    target.translationY = startY + (shiftPx - startY) * p
                },
                onEnd = {
                    handleRef?.let { clearViewZeroScaleIfSame(target, it) }
                    complete()
                },
                onCancel = {
                    complete()
                }
            )
            handleRef = handle
            trackViewZeroScale(target, handle)
        }
    }

    /**
     * Crossfades navigation chrome alpha on rotation.
     */
    fun crossfadeChrome(view: View?) {
        if (view == null || view.visibility != View.VISIBLE) return
        cancelViewZeroScale(view)
        view.animate().cancel()
        view.alpha = 0f
        if (ValueAnimator.areAnimatorsEnabled()) {
            view.animate()
                .alpha(1f)
                .setDuration(CHROME_ROTATE_CROSSFADE_MS)
                .setInterpolator(EASE_OUT_INTERPOLATOR)
                .start()
        } else {
            var handleRef: ZeroScaleAnimHandle? = null
            val handle = animateZeroScale(
                durationMs = CHROME_ROTATE_CROSSFADE_MS,
                interpolator = EASE_OUT_INTERPOLATOR,
                onUpdate = { _, p ->
                    view.alpha = p
                },
                onEnd = {
                    view.alpha = 1f
                    handleRef?.let { clearViewZeroScaleIfSame(view, it) }
                }
            )
            handleRef = handle
            trackViewZeroScale(view, handle)
        }
    }

    private class PendingPreDrawRef(
        val vto: ViewTreeObserver,
        val listener: ViewTreeObserver.OnPreDrawListener,
        var postAnimRunnable: Runnable? = null,
        var cancelled: Boolean = false
    )

    fun cancelPendingPreDrawAnim(view: View?) {
        val ref = view?.getTag(R.id.tag_pending_predraw_anim) as? PendingPreDrawRef ?: return
        ref.cancelled = true
        view.setTag(R.id.tag_pending_predraw_anim, null)
        ref.postAnimRunnable?.let { view.removeCallbacks(it) }
        ref.postAnimRunnable = null
        if (ref.vto.isAlive) {
            ref.vto.removeOnPreDrawListener(ref.listener)
        } else if (view.viewTreeObserver.isAlive) {
            view.viewTreeObserver.removeOnPreDrawListener(ref.listener)
        }
    }

    /**
     * Prepares a RecyclerView or container immediately at its off-screen start pose and starts
     * the Apple push/pop spring on the VERY NEXT clean frame once inflation, layout, and first
     * DisplayList upload are complete. Eliminates first-open frame drops caused by ViewHolder
     * inflation/binding/GPU upload competing with frames 1..3 while keeping the exact same motion.
     */
    fun animateDrillWhenReady(view: View?, isTv: Boolean, forward: Boolean) {
        if (view == null) return
        cancelPendingPreDrawAnim(view)
        cancelViewZeroScale(view)
        view.animate().cancel()
        val shiftDp = when {
            forward && isTv -> 16f
            forward -> 22f
            isTv -> -14f
            else -> -18f
        }
        val shiftPx = shiftDp * view.resources.displayMetrics.density
        val startScale = if (forward) (if (isTv) 0.985f else 0.975f) else 1f
        val startAlpha = if (forward) (if (isTv) 0.2f else 0.12f) else (if (isTv) 0.35f else 0.22f)
        val deferOneFrameForGpuWarm = view is RecyclerView && ValueAnimator.areAnimatorsEnabled()
        view.translationX = shiftPx
        view.translationY = 0f
        view.scaleX = startScale
        view.scaleY = startScale
        view.alpha = if (deferOneFrameForGpuWarm) 0f else startAlpha

        val startMotion = {
            if (forward) {
                animateDrillOpenFromCurrent(view, isTv, shiftPx, startScale, startAlpha)
            } else {
                animateDrillCloseFromCurrent(view, isTv, shiftPx, startAlpha)
            }
        }

        val vto = view.viewTreeObserver
        val hasItemsNow = view !is RecyclerView || view.childCount > 0
        if (!deferOneFrameForGpuWarm && view.isLaidOut && !view.isLayoutRequested && hasItemsNow) {
            startMotion()
            return
        }
        if (!vto.isAlive) {
            startMotion()
            return
        }
        var fired = false
        lateinit var ref: PendingPreDrawRef
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (fired || ref.cancelled) return true
                fired = true
                if (deferOneFrameForGpuWarm) {
                    if (ref.vto.isAlive) {
                        ref.vto.removeOnPreDrawListener(this)
                    } else if (view.viewTreeObserver.isAlive) {
                        view.viewTreeObserver.removeOnPreDrawListener(this)
                    }
                    // Let this pre-draw paint frame 0 invisibly (inflate/bind/DisplayList upload)
                    // so frame 1 of the spring hits the GPU completely warm at full 60fps.
                    val run = Runnable {
                        if (ref.cancelled) return@Runnable
                        ref.postAnimRunnable = null
                        view.setTag(R.id.tag_pending_predraw_anim, null)
                        startMotion()
                    }
                    ref.postAnimRunnable = run
                    view.postOnAnimation(run)
                } else {
                    cancelPendingPreDrawAnim(view)
                    startMotion()
                }
                return true
            }
        }
        ref = PendingPreDrawRef(vto, listener)
        view.setTag(R.id.tag_pending_predraw_anim, ref)
        vto.addOnPreDrawListener(listener)
        // Safety fallback in case view is detached or never receives a pre-draw (e.g. unit tests)
        val fallback = Runnable {
            if (!fired && !ref.cancelled && view.getTag(R.id.tag_pending_predraw_anim) === ref) {
                fired = true
                cancelPendingPreDrawAnim(view)
                startMotion()
            }
        }
        view.post(fallback)
    }

    private fun acquireTempTvHardwareLayer(view: View, isTv: Boolean): Boolean {
        // Avoid allocating tight [0..w]x[0..h] hardware FBO layers on animating RecyclerViews/containers:
        // they razor-slice card strokes and scaled/translating edges on both left and right sides
        // and add extra VRAM pressure on low-end Android TV GPUs.
        return false
    }

    private fun releaseTempTvHardwareLayer(view: View) {
        if (view.layerType != View.LAYER_TYPE_NONE) {
            view.setLayerType(View.LAYER_TYPE_NONE, null)
        }
    }

    /**
     * Apple hierarchical push-open animation for entering a Playlist, Portal,
     * Live TV/Movies/Series section, Category, Series, or Favorite Category.
     * On TV uses compensated 0.5x duration + temporary hardware layer strictly during motion
     * to avoid per-card software saveLayerAlpha on Mali-450.
     */
    fun animateDrillOpen(view: View?, isTv: Boolean) {
        if (view == null) return
        cancelPendingPreDrawAnim(view)
        cancelViewZeroScale(view)
        view.animate().cancel()
        releaseTempTvHardwareLayer(view)
        val shiftPx = (if (isTv) 16f else 22f) * view.resources.displayMetrics.density
        val startScale = if (isTv) 0.985f else 0.975f
        val startAlpha = if (isTv) 0.25f else 0.15f
        // Interruptible: if already mid-flight at a partial offset, glide smoothly from presentation pose
        val alreadyMoving = abs(view.translationX) > 2f && view.alpha < 0.98f
        val initX = if (alreadyMoving) view.translationX else shiftPx
        val initScale = if (alreadyMoving) view.scaleX.coerceIn(0.95f, 1.0f) else startScale
        val initAlpha = if (alreadyMoving) view.alpha.coerceIn(0.15f, 0.98f) else startAlpha
        animateDrillOpenFromCurrent(view, isTv, initX, initScale, initAlpha)
    }

    private fun animateDrillOpenFromCurrent(
        view: View,
        isTv: Boolean,
        startX: Float,
        startScale: Float,
        startAlpha: Float
    ) {
        val durMs = effectiveDurationMs(view.context, if (isTv) 230L else 270L, isTv)
        view.translationX = startX
        view.translationY = 0f
        view.scaleX = startScale
        view.scaleY = startScale
        view.alpha = startAlpha
        if (ValueAnimator.areAnimatorsEnabled()) {
            val acquiredLayer = acquireTempTvHardwareLayer(view, isTv)
            val anim = view.animate()
                .translationX(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(durMs)
                .setInterpolator(SPRING_SMOOTH_INTERPOLATOR)
            anim.setListener(object : AnimatorListenerAdapter() {
                private fun cleanup(isCancel: Boolean) {
                    anim.setListener(null)
                    if (acquiredLayer) releaseTempTvHardwareLayer(view)
                    if (!isCancel) {
                        view.translationX = 0f
                        view.scaleX = 1f
                        view.scaleY = 1f
                        view.alpha = 1f
                    }
                }
                override fun onAnimationEnd(animation: Animator) = cleanup(isCancel = false)
                override fun onAnimationCancel(animation: Animator) = cleanup(isCancel = true)
            })
            anim.start()
        } else {
            var handleRef: ZeroScaleAnimHandle? = null
            val handle = animateZeroScale(
                durationMs = durMs,
                interpolator = SPRING_SMOOTH_INTERPOLATOR,
                onUpdate = { _, p ->
                    view.translationX = startX * (1f - p)
                    val s = startScale + (1f - startScale) * p
                    view.scaleX = s
                    view.scaleY = s
                    view.alpha = (startAlpha + (1f - startAlpha) * p).coerceIn(0f, 1f)
                },
                onEnd = {
                    view.translationX = 0f
                    view.scaleX = 1f
                    view.scaleY = 1f
                    view.alpha = 1f
                    handleRef?.let { clearViewZeroScaleIfSame(view, it) }
                },
                onCancel = {
                    view.translationX = 0f
                    view.scaleX = 1f
                    view.scaleY = 1f
                    view.alpha = 1f
                }
            )
            handleRef = handle
            trackViewZeroScale(view, handle)
        }
    }

    /**
     * Apple hierarchical pop-back animation (symmetric mirror path: left -> 0).
     */
    fun animateDrillClose(view: View?, isTv: Boolean) {
        if (view == null) return
        cancelPendingPreDrawAnim(view)
        cancelViewZeroScale(view)
        view.animate().cancel()
        releaseTempTvHardwareLayer(view)
        val shiftPx = -(if (isTv) 14f else 18f) * view.resources.displayMetrics.density
        val startAlpha = if (isTv) 0.4f else 0.3f
        val alreadyMoving = abs(view.translationX) > 2f && view.alpha < 0.98f
        val initX = if (alreadyMoving) view.translationX else shiftPx
        val initAlpha = if (alreadyMoving) view.alpha.coerceIn(0.25f, 0.98f) else startAlpha
        animateDrillCloseFromCurrent(view, isTv, initX, initAlpha)
    }

    private fun animateDrillCloseFromCurrent(
        view: View,
        isTv: Boolean,
        startX: Float,
        startAlpha: Float
    ) {
        val durMs = effectiveDurationMs(view.context, if (isTv) 210L else 250L, isTv)
        view.translationX = startX
        view.translationY = 0f
        view.scaleX = 1f
        view.scaleY = 1f
        view.alpha = startAlpha
        if (ValueAnimator.areAnimatorsEnabled()) {
            val acquiredLayer = acquireTempTvHardwareLayer(view, isTv)
            val anim = view.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(durMs)
                .setInterpolator(SPRING_SMOOTH_INTERPOLATOR)
            anim.setListener(object : AnimatorListenerAdapter() {
                private fun cleanup(isCancel: Boolean) {
                    anim.setListener(null)
                    if (acquiredLayer) releaseTempTvHardwareLayer(view)
                    if (!isCancel) {
                        view.translationX = 0f
                        view.alpha = 1f
                    }
                }
                override fun onAnimationEnd(animation: Animator) = cleanup(isCancel = false)
                override fun onAnimationCancel(animation: Animator) = cleanup(isCancel = true)
            })
            anim.start()
        } else {
            var handleRef: ZeroScaleAnimHandle? = null
            val handle = animateZeroScale(
                durationMs = durMs,
                interpolator = SPRING_SMOOTH_INTERPOLATOR,
                onUpdate = { _, p ->
                    view.translationX = startX * (1f - p)
                    view.alpha = (startAlpha + (1f - startAlpha) * p).coerceIn(0f, 1f)
                },
                onEnd = {
                    view.translationX = 0f
                    view.alpha = 1f
                    handleRef?.let { clearViewZeroScaleIfSame(view, it) }
                },
                onCancel = {
                    view.translationX = 0f
                    view.alpha = 1f
                }
            )
            handleRef = handle
            trackViewZeroScale(view, handle)
        }
    }

    /**
     * Subtle directional glide for header titles when pushing/popping hierarchy levels,
     * visually locking the title and list into a single physical space (Apple §8).
     */
    fun animateHeaderTitleShift(view: View?, forward: Boolean, isTv: Boolean) {
        if (view == null || view.visibility != View.VISIBLE) return
        cancelViewZeroScale(view)
        view.animate().cancel()
        val shiftPx = (if (forward) 1f else -1f) * (if (isTv) 8f else 10f) * view.resources.displayMetrics.density
        val durMs = effectiveDurationMs(view.context, if (isTv) 200L else 230L, isTv)
        view.translationX = shiftPx
        view.alpha = 0.25f
        if (ValueAnimator.areAnimatorsEnabled()) {
            view.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(durMs)
                .setInterpolator(SPRING_SMOOTH_INTERPOLATOR)
                .withEndAction {
                    view.translationX = 0f
                    view.alpha = 1f
                }
                .start()
        } else {
            var handleRef: ZeroScaleAnimHandle? = null
            val handle = animateZeroScale(
                durationMs = durMs,
                interpolator = SPRING_SMOOTH_INTERPOLATOR,
                onUpdate = { _, p ->
                    view.translationX = shiftPx * (1f - p)
                    view.alpha = (0.25f + 0.75f * p).coerceIn(0f, 1f)
                },
                onEnd = {
                    view.translationX = 0f
                    view.alpha = 1f
                    handleRef?.let { clearViewZeroScaleIfSame(view, it) }
                },
                onCancel = {
                    view.translationX = 0f
                    view.alpha = 1f
                }
            )
            handleRef = handle
            trackViewZeroScale(view, handle)
        }
    }

    /**
     * Gentle calm fade+rise for empty states so they feel composed instead of snapping in.
     */
    fun animateEmptyStateFadeIn(view: View?) {
        if (view == null || view.visibility != View.VISIBLE) return
        if (view.alpha >= 0.99f && view.translationY == 0f) {
            cancelViewZeroScale(view)
            view.animate().cancel()
            val shiftPx = 8f * view.resources.displayMetrics.density
            view.alpha = 0f
            view.translationY = shiftPx
            val durMs = 220L
            if (ValueAnimator.areAnimatorsEnabled()) {
                view.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(durMs)
                    .setInterpolator(SPRING_SMOOTH_INTERPOLATOR)
                    .withEndAction {
                        view.alpha = 1f
                        view.translationY = 0f
                    }
                    .start()
            } else {
                var handleRef: ZeroScaleAnimHandle? = null
                val handle = animateZeroScale(
                    durationMs = durMs,
                    interpolator = SPRING_SMOOTH_INTERPOLATOR,
                    onUpdate = { _, p ->
                        view.alpha = p.coerceIn(0f, 1f)
                        view.translationY = shiftPx * (1f - p)
                    },
                    onEnd = {
                        view.alpha = 1f
                        view.translationY = 0f
                        handleRef?.let { clearViewZeroScaleIfSame(view, it) }
                    },
                    onCancel = {
                        view.alpha = 1f
                        view.translationY = 0f
                    }
                )
                handleRef = handle
                trackViewZeroScale(view, handle)
            }
        }
    }

    /**
     * Crisp Apple glide-in for the back button when entering a category or favorite folder.
     */
    fun animateButtonPopIn(view: View?) {
        if (view == null || view.visibility != View.VISIBLE) return
        cancelViewZeroScale(view)
        view.animate().cancel()
        val shiftPx = -8f * view.resources.displayMetrics.density
        view.translationX = shiftPx
        view.alpha = 0f
        val durMs = 180L
        if (ValueAnimator.areAnimatorsEnabled()) {
            view.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(durMs)
                .setInterpolator(SPRING_SNAPPY_INTERPOLATOR)
                .withEndAction {
                    view.translationX = 0f
                    view.alpha = 1f
                }
                .start()
        } else {
            var handleRef: ZeroScaleAnimHandle? = null
            val handle = animateZeroScale(
                durationMs = durMs,
                interpolator = SPRING_SNAPPY_INTERPOLATOR,
                onUpdate = { _, p ->
                    view.translationX = shiftPx * (1f - p)
                    view.alpha = p.coerceIn(0f, 1f)
                },
                onEnd = {
                    view.translationX = 0f
                    view.alpha = 1f
                    handleRef?.let { clearViewZeroScaleIfSame(view, it) }
                },
                onCancel = {
                    view.translationX = 0f
                    view.alpha = 1f
                }
            )
            handleRef = handle
            trackViewZeroScale(view, handle)
        }
    }

    /**
     * Tiny Apple spring settle nudge for TV/Landscape sidebar icons on selection change.
     * Animates only scale on a tiny 22dp vector icon (zero layout pass, zero FBO cost).
     */
    fun animateNavIconNudge(icon: View?) {
        if (icon == null) return
        cancelViewZeroScale(icon)
        icon.animate().cancel()
        icon.scaleX = 0.88f
        icon.scaleY = 0.88f
        val durMs = 220L
        if (ValueAnimator.areAnimatorsEnabled()) {
            icon.animate()
                .scaleX(1.0f)
                .scaleY(1.0f)
                .setDuration(durMs)
                .setInterpolator(SPRING_SNAPPY_INTERPOLATOR)
                .withEndAction {
                    icon.scaleX = 1.0f
                    icon.scaleY = 1.0f
                }
                .start()
        } else {
            var handleRef: ZeroScaleAnimHandle? = null
            val handle = animateZeroScale(
                durationMs = durMs,
                interpolator = SPRING_SNAPPY_INTERPOLATOR,
                onUpdate = { _, p ->
                    val s = 0.88f + 0.12f * p
                    icon.scaleX = s
                    icon.scaleY = s
                },
                onEnd = {
                    icon.scaleX = 1.0f
                    icon.scaleY = 1.0f
                    handleRef?.let { clearViewZeroScaleIfSame(icon, it) }
                },
                onCancel = {
                    icon.scaleX = 1.0f
                    icon.scaleY = 1.0f
                }
            )
            handleRef = handle
            trackViewZeroScale(icon, handle)
        }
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
