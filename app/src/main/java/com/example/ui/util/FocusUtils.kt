package com.example.ui.util

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView

object FocusUtils {

    /**
     * Applies zero-allocation TV focus handling when scale == 1.0f (selector drawables handle the crisp gold highlight
     * with zero GPU elevation/shadow churn), and optional scaling when requested.
     */
    fun applyFocusHighlight(
        view: View,
        scale: Float = 1.0f,
        elevationDp: Float = 0f,
        duration: Long = 140L
    ) {
        if (scale == 1.0f && elevationDp == 0f) {
            view.onFocusChangeListener = null
            return
        }

        val density = view.resources.displayMetrics.density
        val elevationPx = elevationDp * density

        view.setOnFocusChangeListener { v, hasFocus ->
            val targetDur = if (ZenMotion.isSmoothEnabled) {
                if (hasFocus) 220L else 160L
            } else {
                if (hasFocus) duration else 100L
            }
            if (hasFocus) {
                val anim = v.animate().translationZ(elevationPx).setDuration(targetDur)
                if (scale != 1.0f) {
                    anim.scaleX(scale).scaleY(scale).setInterpolator(ZenMotion.snappyInterpolator())
                } else {
                    anim.setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = true))
                }
                anim.start()
            } else {
                v.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .translationZ(0f)
                    .setDuration(targetDur)
                    .setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = false))
                    .start()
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
     * Tactile touch/click squish effect that cancels cleanly during fast touch scrolling/flings.
     */
    fun applyPressFeedback(view: View) {
        if (MobileScreenHelper.isTelevisionDevice(view.context)) return
        val touchSlop = getTouchSlop(view)
        var downX = 0f
        var downY = 0f
        var pressedScaled = false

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
                    v.animate()
                        .scaleX(0.98f)
                        .scaleY(0.98f)
                        .setDuration(if (ZenMotion.isSmoothEnabled) 80L else 60L)
                        .setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = false))
                        .start()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pressedScaled) {
                        val dx = kotlin.math.abs(event.x - downX)
                        val dy = kotlin.math.abs(event.y - downY)
                        if (dx > touchSlop || dy > touchSlop) {
                            pressedScaled = false
                            v.animate().cancel()
                            v.scaleX = 1.0f
                            v.scaleY = 1.0f
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (pressedScaled) {
                        pressedScaled = false
                        v.animate()
                            .scaleX(1.0f)
                            .scaleY(1.0f)
                            .setDuration(if (ZenMotion.isSmoothEnabled) 180L else 90L)
                            .setInterpolator(ZenMotion.snappyInterpolator())
                            .start()
                    } else if (v.scaleX != 1.0f || v.scaleY != 1.0f) {
                        v.animate().cancel()
                        v.scaleX = 1.0f
                        v.scaleY = 1.0f
                    }
                }
            }
            false
        }
    }

    fun applyDpadPressFeedback(view: View) {
        view.setOnKeyListener { v, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0 && v.isClickable) {
                        v.animate()
                            .scaleX(0.98f)
                            .scaleY(0.98f)
                            .setDuration(if (ZenMotion.isSmoothEnabled) 80L else 60L)
                            .setInterpolator(ZenMotion.uiInterpolator(preferDecelerate = false))
                            .start()
                    }
                    KeyEvent.ACTION_UP -> {
                        v.animate()
                            .scaleX(1.0f)
                            .scaleY(1.0f)
                            .setDuration(if (ZenMotion.isSmoothEnabled) 180L else 90L)
                            .setInterpolator(ZenMotion.snappyInterpolator())
                            .start()
                    }
                }
            }
            false
        }
    }

    fun clearAnimations(view: View?) {
        if (view == null) return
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
        view.animate().cancel()
        view.scaleX = 0.4f
        view.scaleY = 0.4f
        view.rotation = -30f
        val riseMs = if (ZenMotion.isSmoothEnabled) 160L else 150L
        val settleMs = if (ZenMotion.isSmoothEnabled) 260L else 160L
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
    }
}
