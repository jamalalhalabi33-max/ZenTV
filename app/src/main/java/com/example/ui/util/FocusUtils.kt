package com.example.ui.util

import android.animation.ValueAnimator
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView

object FocusUtils {

    private fun animateScaleAndZZeroScale(
        view: View,
        targetScale: Float,
        targetZ: Float,
        durationMs: Long,
        interpolator: android.view.animation.Interpolator
    ) {
        val startScaleX = view.scaleX
        val startScaleY = view.scaleY
        val startZ = view.translationZ
        var handleRef: ZenMotion.ZeroScaleAnimHandle? = null
        val handle = ZenMotion.animateZeroScale(
            durationMs = durationMs,
            interpolator = interpolator,
            onUpdate = { _, p ->
                view.scaleX = startScaleX + (targetScale - startScaleX) * p
                view.scaleY = startScaleY + (targetScale - startScaleY) * p
                view.translationZ = startZ + (targetZ - startZ) * p
            },
            onEnd = {
                view.scaleX = targetScale
                view.scaleY = targetScale
                view.translationZ = targetZ
                handleRef?.let { ZenMotion.clearViewZeroScaleIfSame(view, it) }
            }
        )
        handleRef = handle
        ZenMotion.trackViewZeroScale(view, handle)
    }

    /**
     * Applies zero-allocation TV focus handling when scale == 1.0f (selector drawables handle the crisp gold highlight
     * with zero GPU elevation/shadow churn), and optional scaling when requested.
     */
    fun applyFocusHighlight(
        view: View,
        scale: Float = 1.0f,
        elevationDp: Float = 0f,
        duration: Long = 140L,
        childView: View? = null,
        childScale: Float = 1.0f
    ) {
        if (scale == 1.0f && elevationDp == 0f && (childView == null || childScale == 1.0f)) {
            view.onFocusChangeListener = null
            return
        }

        val density = view.resources.displayMetrics.density
        // Cap dynamic focus shadow blur at 2dp on TV to preserve Z-sorting above neighbors with minimal Mali-450 fill-rate cost
        val effectiveElevationDp = if (elevationDp > 0f && MobileScreenHelper.isTelevisionDevice(view.context)) {
            elevationDp.coerceAtMost(2f)
        } else {
            elevationDp
        }
        val elevationPx = effectiveElevationDp * density

        view.setOnFocusChangeListener { v, hasFocus ->
            val targetDur = duration
            if (ValueAnimator.areAnimatorsEnabled()) {
                if (hasFocus) {
                    val anim = v.animate().translationZ(elevationPx).setDuration(targetDur)
                    if (scale != 1.0f) {
                        anim.scaleX(scale).scaleY(scale)
                            .setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = true))
                    } else {
                        anim.setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = true))
                    }
                    anim.start()
                    if (childView != null && childScale != 1.0f) {
                        childView.animate()
                            .scaleX(childScale)
                            .scaleY(childScale)
                            .setDuration(targetDur)
                            .setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = true))
                            .start()
                    }
                } else {
                    ZenMotion.cancelViewZeroScale(v)
                    v.animate()
                        .scaleX(1.0f)
                        .scaleY(1.0f)
                        .translationZ(0f)
                        .setDuration(targetDur)
                        .setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = false))
                        .start()
                    if (childView != null && childScale != 1.0f) {
                        ZenMotion.cancelViewZeroScale(childView)
                        childView.animate()
                            .scaleX(1.0f)
                            .scaleY(1.0f)
                            .setDuration(targetDur)
                            .setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = false))
                            .start()
                    }
                }
            } else {
                v.animate().cancel()
                val targetScale = if (hasFocus) scale else 1.0f
                val targetZ = if (hasFocus) elevationPx else 0f
                val interp = ZenMotion.uiInterpolator(preferDecelerate = hasFocus)
                animateScaleAndZZeroScale(v, targetScale, targetZ, targetDur, interp)
                if (childView != null && childScale != 1.0f) {
                    childView.animate().cancel()
                    val targetChildScale = if (hasFocus) childScale else 1.0f
                    animateScaleAndZZeroScale(childView, targetChildScale, 0f, targetDur, interp)
                }
            }
        }
    }

    @Volatile
    private var cachedTouchSlop: Float = -1f

    private fun getTouchSlop(view: View): Float {
        val existing = cachedTouchSlop
        if (existing >= 0f) return existing
        val resolved = ViewConfiguration.get(view.context.applicationContext).scaledTouchSlop.toFloat()
        cachedTouchSlop = resolved
        return resolved
    }

    /**
     * Tactile Apple spring touch/click squish that cancels cleanly during fast scrolling/flings.
     */
    fun applyPressFeedback(view: View, pressScale: Float = 0.96f) {
        if (MobileScreenHelper.isTelevisionDevice(view.context)) return
        val touchSlop = getTouchSlop(view)
        var downX = 0f
        var downY = 0f
        var pressedScaled = false

        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                pressedScaled = false
                ZenMotion.cancelViewZeroScale(v)
                v.animate().cancel()
                if (v.scaleX != 1.0f) v.scaleX = 1.0f
                if (v.scaleY != 1.0f) v.scaleY = 1.0f
            }
        })

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!v.isClickable) {
                        pressedScaled = false
                        return@setOnTouchListener false
                    }
                    val parentRv = v.parent as? RecyclerView
                    if (parentRv != null && parentRv.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
                        pressedScaled = false
                        return@setOnTouchListener false
                    }
                    downX = event.x
                    downY = event.y
                    pressedScaled = true
                    val downInterp = ZenMotion.uiInterpolator(preferDecelerate = false)
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        v.animate()
                            .scaleX(pressScale)
                            .scaleY(pressScale)
                            .setDuration(75L)
                            .setInterpolator(downInterp)
                            .start()
                    } else {
                        v.animate().cancel()
                        animateScaleAndZZeroScale(v, pressScale, v.translationZ, 75L, downInterp)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pressedScaled) {
                        val dx = kotlin.math.abs(event.x - downX)
                        val dy = kotlin.math.abs(event.y - downY)
                        if (dx > touchSlop || dy > touchSlop) {
                            pressedScaled = false
                            ZenMotion.cancelViewZeroScale(v)
                            v.animate().cancel()
                            v.scaleX = 1.0f
                            v.scaleY = 1.0f
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (pressedScaled) {
                        pressedScaled = false
                        val upInterp = ZenMotion.snappyInterpolator()
                        if (ValueAnimator.areAnimatorsEnabled()) {
                            v.animate()
                                .scaleX(1.0f)
                                .scaleY(1.0f)
                                .setDuration(200L)
                                .setInterpolator(upInterp)
                                .start()
                        } else {
                            v.animate().cancel()
                            animateScaleAndZZeroScale(v, 1.0f, v.translationZ, 200L, upInterp)
                        }
                    } else if (v.scaleX != 1.0f || v.scaleY != 1.0f) {
                        ZenMotion.cancelViewZeroScale(v)
                        v.animate().cancel()
                        v.scaleX = 1.0f
                        v.scaleY = 1.0f
                    }
                }
            }
            false
        }
    }

    /**
     * Composable TV D-pad press squish helper for views that already define an OnKeyListener
     * (e.g. cards with long-press tracking). Always preserves the view's focused restingScale.
     */
    fun handleDpadPress(
        view: View,
        keyCode: Int,
        event: KeyEvent,
        pressFactor: Float = 0.96f,
        restingScale: Float = 1.0f
    ) {
        if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER && keyCode != KeyEvent.KEYCODE_ENTER) return
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0 && view.isClickable) {
                val targetDown = restingScale * pressFactor
                val downInterp = ZenMotion.uiInterpolator(preferDecelerate = false)
                if (ValueAnimator.areAnimatorsEnabled()) {
                    view.animate()
                        .scaleX(targetDown)
                        .scaleY(targetDown)
                        .setDuration(75L)
                        .setInterpolator(downInterp)
                        .start()
                } else {
                    view.animate().cancel()
                    animateScaleAndZZeroScale(view, targetDown, view.translationZ, 75L, downInterp)
                }
            }
            KeyEvent.ACTION_UP -> {
                val targetUp = if (view.hasFocus()) restingScale else 1.0f
                val canceled = (event.flags and KeyEvent.FLAG_CANCELED) != 0
                if (canceled) {
                    ZenMotion.cancelViewZeroScale(view)
                    view.animate().cancel()
                    view.scaleX = targetUp
                    view.scaleY = targetUp
                } else {
                    val upInterp = ZenMotion.snappyInterpolator()
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        view.animate()
                            .scaleX(targetUp)
                            .scaleY(targetUp)
                            .setDuration(200L)
                            .setInterpolator(upInterp)
                            .start()
                    } else {
                        view.animate().cancel()
                        animateScaleAndZZeroScale(view, targetUp, view.translationZ, 200L, upInterp)
                    }
                }
            }
        }
    }

    fun applyDpadPressFeedback(
        view: View,
        pressFactor: Float = 0.95f,
        restingScaleProvider: () -> Float = { 1.0f }
    ) {
        view.setOnKeyListener { v, keyCode, event ->
            handleDpadPress(v, keyCode, event, pressFactor, restingScaleProvider())
            false
        }
    }

    fun clearAnimations(view: View?) {
        if (view == null) return
        ZenMotion.cancelViewZeroScale(view)
        view.animate().cancel()
        if (view.alpha != 1.0f) view.alpha = 1.0f
        if (view.translationY != 0f) view.translationY = 0f
        if (view.translationZ != 0f) view.translationZ = 0f
        if (view.scaleX != 1.0f) view.scaleX = 1.0f
        if (view.scaleY != 1.0f) view.scaleY = 1.0f
        if (view.rotation != 0f) view.rotation = 0f
    }

    /**
     * Joyful spring burst animation when a channel or category is starred/favorited.
     */
    fun animateFavoriteStar(view: View) {
        ZenMotion.cancelViewZeroScale(view)
        view.animate().cancel()
        view.scaleX = 0.4f
        view.scaleY = 0.4f
        view.rotation = -30f
        val riseMs = 160L
        val settleMs = 260L
        if (ValueAnimator.areAnimatorsEnabled()) {
            view.animate()
                .scaleX(1.4f)
                .scaleY(1.4f)
                .rotation(12f)
                .setDuration(riseMs)
                .setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = true))
                .withEndAction {
                    view.animate()
                        .scaleX(1.0f)
                        .scaleY(1.0f)
                        .rotation(0f)
                        .setDuration(settleMs)
                        .setInterpolator(ZenMotion.bouncyInterpolator())
                        .start()
                }
                .start()
        } else {
            var riseHandleRef: ZenMotion.ZeroScaleAnimHandle? = null
            val riseHandle = ZenMotion.animateZeroScale(
                durationMs = riseMs,
                interpolator = ZenMotion.uiInterpolator(preferDecelerate = true),
                onUpdate = { _, p ->
                    val s = 0.4f + (1.4f - 0.4f) * p
                    view.scaleX = s
                    view.scaleY = s
                    view.rotation = -30f + (12f - (-30f)) * p
                },
                onEnd = {
                    riseHandleRef?.let { ZenMotion.clearViewZeroScaleIfSame(view, it) }
                    var settleRef: ZenMotion.ZeroScaleAnimHandle? = null
                    val settleHandle = ZenMotion.animateZeroScale(
                        durationMs = settleMs,
                        interpolator = ZenMotion.bouncyInterpolator(),
                        onUpdate = { _, p ->
                            val s = 1.4f + (1.0f - 1.4f) * p
                            view.scaleX = s
                            view.scaleY = s
                            view.rotation = 12f * (1f - p)
                        },
                        onEnd = {
                            view.scaleX = 1.0f
                            view.scaleY = 1.0f
                            view.rotation = 0f
                            settleRef?.let { ZenMotion.clearViewZeroScaleIfSame(view, it) }
                        }
                    )
                    settleRef = settleHandle
                    ZenMotion.trackViewZeroScale(view, settleHandle)
                }
            )
            riseHandleRef = riseHandle
            ZenMotion.trackViewZeroScale(view, riseHandle)
        }
    }

    /**
     * Returns [views] ordered strictly by visual screen position from left to right.
     * Uses real on-screen X coordinates (or parent-relative left) when laid out and falls back
     * to layout direction so pressing DPAD_LEFT always moves visually left and DPAD_RIGHT visually
     * right in both LTR and RTL.
     */
    fun resolveVisualLeftToRight(views: List<View>): List<View> {
        if (views.size <= 1) return views
        val allLaidOut = views.all { it.width > 0 }
        if (allLaidOut) {
            val screenXs = views.map { v ->
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                loc[0]
            }
            if (screenXs.distinct().size > 1) {
                return views.zip(screenXs).sortedBy { it.second }.map { it.first }
            }
            if (views.map { it.left }.distinct().size > 1) {
                return views.sortedBy { it.left }
            }
        }
        val sample = views.first()
        val isRtl = if (sample.isAttachedToWindow) {
            sample.layoutDirection == View.LAYOUT_DIRECTION_RTL
        } else {
            sample.layoutDirection == View.LAYOUT_DIRECTION_RTL ||
                sample.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        }
        return if (isRtl) views.reversed() else views
    }

    /**
     * Wires explicit nextFocusLeftId / nextFocusRightId according to visual screen order
     * with optional edge clamping so focus never escapes a dialog row or flips in RTL.
     */
    fun wireVisualHorizontalRow(views: List<View>, clampEdges: Boolean = true) {
        val active = views.filter { it.visibility == View.VISIBLE && it.isFocusable }
        if (active.isEmpty()) return
        active.forEach { if (it.id == View.NO_ID) it.id = View.generateViewId() }
        val ordered = resolveVisualLeftToRight(active)
        for (i in ordered.indices) {
            val v = ordered[i]
            val targetLeft = if (i > 0) ordered[i - 1].id else if (clampEdges) v.id else View.NO_ID
            val targetRight = if (i < ordered.lastIndex) ordered[i + 1].id else if (clampEdges) v.id else View.NO_ID
            if (v.nextFocusLeftId != targetLeft) v.nextFocusLeftId = targetLeft
            if (v.nextFocusRightId != targetRight) v.nextFocusRightId = targetRight
        }
    }

    /**
     * Applies visual horizontal focus wiring immediately, after post, and on every layout change
     * so real on-screen coordinates guarantee zero D-pad inversion after dialog measure/IME resize.
     */
    fun attachVisualHorizontalRow(vararg views: View, clampEdges: Boolean = true) {
        val list = views.toList()
        wireVisualHorizontalRow(list, clampEdges)
        val first = list.firstOrNull() ?: return
        first.post { wireVisualHorizontalRow(list, clampEdges) }
        val host = (first.parent as? View) ?: first
        val prev = host.getTag(com.example.R.id.tag_focus_row_listener) as? View.OnLayoutChangeListener
        if (prev != null) {
            host.removeOnLayoutChangeListener(prev)
        }
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            wireVisualHorizontalRow(list, clampEdges)
        }
        host.setTag(com.example.R.id.tag_focus_row_listener, listener)
        host.addOnLayoutChangeListener(listener)
    }
}
