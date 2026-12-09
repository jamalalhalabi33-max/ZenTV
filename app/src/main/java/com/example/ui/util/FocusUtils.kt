package com.example.ui.util

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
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
            if (hasFocus) {
                val anim = v.animate().translationZ(elevationPx).setDuration(duration)
                if (scale != 1.0f) {
                    anim.scaleX(scale).scaleY(scale).setInterpolator(OvershootInterpolator(1.1f))
                } else {
                    anim.setInterpolator(DecelerateInterpolator())
                }
                anim.start()
            } else {
                v.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .translationZ(0f)
                    .setDuration(100L)
                    .setInterpolator(DecelerateInterpolator())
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
                        .setDuration(60L)
                        .setInterpolator(DecelerateInterpolator())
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
                            .setDuration(90L)
                            .setInterpolator(DecelerateInterpolator())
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
                            .setDuration(60L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    KeyEvent.ACTION_UP -> {
                        v.animate()
                            .scaleX(1.0f)
                            .scaleY(1.0f)
                            .setDuration(90L)
                            .setInterpolator(DecelerateInterpolator())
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
        view.animate()
            .scaleX(1.4f)
            .scaleY(1.4f)
            .rotation(12f)
            .setDuration(150L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                view.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .rotation(0f)
                    .setDuration(160L)
                    .setInterpolator(OvershootInterpolator(2.2f))
                    .start()
            }
            .start()
    }
}
