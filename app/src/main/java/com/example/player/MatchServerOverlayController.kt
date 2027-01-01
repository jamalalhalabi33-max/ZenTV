package com.example.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.ui.util.ArabicTypography
import com.example.ui.util.ZenMotion
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Single-element iOS 26-style liquid-morph server selector anchored at the bottom-left of live
 * match playback.
 *
 * - Collapsed form is strictly a compact 48dp circle with only the server icon inside (no text,
 *   no arrow/chevron on TV or mobile).
 * - Morphs smoothly between the circle and a clean, compact scrollable list of server names with
 *   tiny dot indicators (zero header clutter, zero subtitles, zero blur/glass/shadow overhead).
 * - Forces explicit LTR bottom-left coordinates so Arabic OS locales never mirror or clip the UI.
 * - Auto-hides after 2.5s of inactivity: if currently expanded in the menu, first liquid-morphs
 *   back to the circle, then shrinks the circle away cleanly.
 */
class MatchServerOverlayController(
    private val context: Context,
    private val isTv: Boolean,
    @Suppress("UNUSED_PARAMETER") channelNumber: Int,
    servers: List<MatchServerSpec>,
    initialActiveKey: String?,
    private val onServerSelected: (MatchServerSpec) -> Unit
) {
    private val density = context.resources.displayMetrics.density.coerceAtLeast(1f)

    private fun dp(value: Float): Float = value * density
    private fun dpInt(value: Float): Int = (value * density).roundToInt()

    private var serverList: List<MatchServerSpec> = servers
    private var activeServerKey: String? = initialActiveKey ?: servers.firstOrNull()?.stableKey

    private var isOverlayVisible = false
    private var isMenuExpanded = false
    private var isDestroyed = false
    private var pendingHideAfterCollapse = false

    // Morph spring state (0f = collapsed circle button, 1f = expanded scrollable menu)
    private var morphProgress = 0f
    private var morphVelocity = 0f
    private var morphAnimator: ValueAnimator? = null
    private val springOut = FloatArray(2)
    private var visibilityAnimator: ValueAnimator? = null
    // Drive show/hide fade & scale strictly on the circle/canvas itself — NEVER via morphCard
    // scaleX around pivotX=24dp or rootOverlay alpha offscreen layers (prevents Mali-450/API 28 TV
    // left-half clipping on first show and reappear).
    private var visibilityAlpha = 1f
    private var visibilityScale = 1f

    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { onAutoHideTimeout() }
    private val focusButtonRunnable = Runnable {
        if (!isDestroyed && isOverlayVisible && !isMenuExpanded && morphCard.isFocusable) {
            morphCard.requestFocus()
        }
    }
    private var focusTopRowAttempts = 0
    private val focusTopRowRunnable = object : Runnable {
        override fun run() {
            if (isDestroyed || !isOverlayVisible || !isMenuExpanded) return
            val vh = serverRecyclerView.findViewHolderForAdapterPosition(0)
            val target = vh?.itemView ?: serverRecyclerView.getChildAt(0)
            if (target != null && target.isFocusable) {
                focusTopRowAttempts = 0
                target.requestFocus()
            } else if (focusTopRowAttempts < 3) {
                focusTopRowAttempts++
                serverRecyclerView.post(this)
            }
        }
    }

    // Live pixel dimensions computed dynamically from available space & orientation
    private var circleSizePx = dpInt(48f)
    private var expandedWidthPx = dpInt(228f)
    private var expandedHeightPx = dpInt(180f)
    private val circleCornerPx = dp(24f)
    private val menuCornerPx = dp(18f)
    private var baseMarginLeftPx = dpInt(if (isTv) 32f else 28f)
    private var baseMarginBottomPx = dpInt(if (isTv) 28f else 22f)
    private var insetLeftPx = 0
    private var insetBottomPx = 0

    // Root transparent overlay hosted on top of the live SurfaceView / TextureView.
    // Always forced LTR so Arabic OS locales never place the overlay on the bottom-right.
    val rootOverlay: FrameLayout = FrameLayout(context).apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        isClickable = false
        isFocusable = false
        clipChildren = false
        clipToPadding = false
        visibility = View.GONE
        alpha = 1f
        tag = "match_server_overlay_root"
    }

    private val morphCard = LiquidMorphCard(context).apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        clipChildren = false
        clipToPadding = false
        isFocusable = true
        isFocusableInTouchMode = isTv
        isClickable = true
        outlineProvider = MorphOutlineProvider(this)
        clipToOutline = false
        elevation = 0f // Zero dynamic outline shadow tessellation on low-end TV GPUs
        pivotX = 0f
        pivotY = 0f
        scaleX = 1f
        scaleY = 1f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            defaultFocusHighlightEnabled = false
        }
        tag = "match_server_morph_card"
        contentDescription = context.getString(R.string.player_server_button_label)
    }

    private val circleContent: FrameLayout
    private val circleIconView: ImageView
    private val menuContent: FrameLayout
    private val serverRecyclerView: RecyclerView
    private val serverAdapter: ServerRowAdapter

    init {
        circleIconView = ImageView(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setImageResource(R.drawable.ic_match_server_glyph)
            scaleType = ImageView.ScaleType.FIT_CENTER
            imageTintList = ColorStateList.valueOf(COLOR_GOLD)
            layoutParams = FrameLayout.LayoutParams(
                dpInt(23f),
                dpInt(23f),
                Gravity.CENTER
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            tag = "match_server_circle_icon"
        }
        circleContent = FrameLayout(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            clipChildren = false
            clipToPadding = false
            isClickable = false
            isFocusable = false
            addView(circleIconView)
            layoutParams = FrameLayout.LayoutParams(
                circleSizePx,
                circleSizePx,
                Gravity.BOTTOM or Gravity.LEFT
            ).apply {
                leftMargin = 0
                rightMargin = 0
                topMargin = 0
                bottomMargin = 0
                marginStart = 0
                marginEnd = 0
            }
            tag = "match_server_circle_content"
        }

        serverAdapter = ServerRowAdapter(
            onRowClicked = { spec -> handleServerPicked(spec) },
            onRowKey = { pos, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    noteUserInteraction()
                    when (keyCode) {
                        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                            collapseMenu(requestButtonFocus = true)
                            return@ServerRowAdapter true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (pos <= 0) return@ServerRowAdapter true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (pos >= serverList.lastIndex) return@ServerRowAdapter true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            return@ServerRowAdapter true
                        }
                    }
                }
                false
            }
        )
        serverRecyclerView = RecyclerView(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            layoutManager = LinearLayoutManager(context)
            adapter = serverAdapter
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = !isTv
            clipToPadding = false
            setPadding(dpInt(7f), dpInt(7f), dpInt(7f), dpInt(7f))
            itemAnimator = null
            tag = "match_server_recycler"
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                        noteUserInteraction()
                    }
                }
            })
        }
        if (!isTv) {
            ZenMotion.attachSmoothScrollPhysics(serverRecyclerView)
        }

        menuContent = FrameLayout(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            alpha = 0f
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            addView(serverRecyclerView)
            layoutParams = FrameLayout.LayoutParams(
                expandedWidthPx,
                expandedHeightPx,
                Gravity.BOTTOM or Gravity.LEFT
            ).apply {
                leftMargin = 0
                rightMargin = 0
                topMargin = 0
                bottomMargin = 0
                marginStart = 0
                marginEnd = 0
            }
            tag = "match_server_menu_content"
        }

        morphCard.addView(menuContent)
        morphCard.addView(circleContent)
        morphCard.setOnClickListener {
            noteUserInteraction()
            if (!isMenuExpanded) {
                expandMenu(focusActiveRow = isTv)
            }
        }
        morphCard.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) noteUserInteraction()
            morphCard.updateStrokeState(focused = hasFocus || isMenuExpanded)
            circleIconView.imageTintList = ColorStateList.valueOf(
                if (hasFocus && !isMenuExpanded) COLOR_GOLD_BRIGHT else COLOR_GOLD
            )
        }
        morphCard.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            noteUserInteraction()
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (!isMenuExpanded) {
                        expandMenu(focusActiveRow = true)
                        true
                    } else false
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> isTv && !isMenuExpanded
                else -> false
            }
        }

        rootOverlay.addView(morphCard)

        ViewCompat.setOnApplyWindowInsetsListener(rootOverlay) { _, insets ->
            applyWindowInsets(insets)
            insets
        }

        serverAdapter.submit(serverList, activeServerKey)
        recomputeMetrics()
        applyMorphFrame(0f)
    }

    private fun applyWindowInsets(insets: WindowInsetsCompat?) {
        if (insets == null) return
        val barsAndCutout = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val cutoutLeft = insets.displayCutout?.safeInsetLeft ?: 0
        val newLeft = maxOf(barsAndCutout.left, cutoutLeft)
        val newBottom = barsAndCutout.bottom
        if (newLeft != insetLeftPx || newBottom != insetBottomPx) {
            insetLeftPx = newLeft
            insetBottomPx = newBottom
            recomputeMetrics()
        }
    }

    fun attachTo(container: FrameLayout) {
        if (rootOverlay.parent === container) {
            ViewCompat.getRootWindowInsets(rootOverlay)?.let { applyWindowInsets(it) }
            rootOverlay.bringToFront()
            return
        }
        (rootOverlay.parent as? ViewGroup)?.removeView(rootOverlay)
        container.addView(rootOverlay)
        ViewCompat.getRootWindowInsets(container)?.let { applyWindowInsets(it) }
        ViewCompat.requestApplyInsets(rootOverlay)
    }

    fun bringToFront() {
        rootOverlay.bringToFront()
    }

    fun updateServers(
        @Suppress("UNUSED_PARAMETER") newChannelNumber: Int,
        servers: List<MatchServerSpec>,
        activeKey: String?
    ) {
        serverList = servers
        activeServerKey = activeKey ?: servers.firstOrNull()?.stableKey
        serverAdapter.submit(serverList, activeServerKey)
        if (serverList.size <= 1) {
            hideImmediate()
            return
        }
        recomputeMetrics()
        applyMorphFrame(morphProgress)
    }

    fun updateActiveServer(stableKey: String) {
        activeServerKey = stableKey
        serverAdapter.updateActiveKey(stableKey)
        recomputeMetrics()
        applyMorphFrame(morphProgress)
    }

    fun updateOrientation() {
        ViewCompat.getRootWindowInsets(rootOverlay)?.let { applyWindowInsets(it) }
        recomputeMetrics()
        applyMorphFrame(morphProgress)
    }

    fun isVisible(): Boolean = isOverlayVisible
    fun isExpanded(): Boolean = isMenuExpanded

    /**
     * Resets the 2.5s inactivity auto-hide timer whenever the user interacts with the overlay or
     * navigates inside the server list.
     */
    fun noteUserInteraction() {
        if (isDestroyed) return
        pendingHideAfterCollapse = false
        if (isOverlayVisible) {
            resetAutoHideTimer()
        }
    }

    private fun resetAutoHideTimer() {
        mainHandler.removeCallbacks(autoHideRunnable)
        if (!isDestroyed && isOverlayVisible) {
            mainHandler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
        }
    }

    private fun cancelAutoHideTimer() {
        mainHandler.removeCallbacks(autoHideRunnable)
    }

    private fun onAutoHideTimeout() {
        if (isDestroyed || !isOverlayVisible) return
        if (isMenuExpanded) {
            // Two-stage auto-hide: first liquid-morph menu back to circle, then shrink circle away.
            pendingHideAfterCollapse = true
            isMenuExpanded = false
            serverRecyclerView.removeCallbacks(focusTopRowRunnable)
            morphCard.isFocusable = true
            morphCard.isFocusableInTouchMode = isTv
            morphCard.updateStrokeState(focused = false)
            animateMorphTo(target = 0f) {
                if (pendingHideAfterCollapse && isOverlayVisible && !isMenuExpanded && !isDestroyed) {
                    pendingHideAfterCollapse = false
                    setOverlayVisible(false, focusOnShow = false)
                }
            }
        } else {
            setOverlayVisible(false, focusOnShow = false)
        }
    }

    /**
     * Handles mobile taps anywhere on the player screen.
     * Returns true if the controller consumed the tap (e.g. toggling overlay or collapsing menu).
     */
    fun handleOutsideTap(): Boolean {
        if (isDestroyed) return false
        pendingHideAfterCollapse = false
        return if (isMenuExpanded) {
            collapseMenu(requestButtonFocus = false)
            true
        } else {
            setOverlayVisible(!isOverlayVisible, focusOnShow = false)
            true
        }
    }

    /**
     * Checks whether screen coordinates `(rawX, rawY)` fall inside the CURRENTLY morphed visual
     * rectangle (not the larger invisible container bounds when collapsed).
     */
    fun isPointInsideMorphRect(rawX: Float, rawY: Float): Boolean {
        if (!isOverlayVisible || rootOverlay.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        morphCard.getLocationOnScreen(loc)
        val left = loc[0] + morphCard.morphLeft
        val top = loc[1] + morphCard.morphTop
        val right = loc[0] + morphCard.morphRight
        val bottom = loc[1] + morphCard.morphBottom
        return rawX >= left && rawX <= right && rawY >= top && rawY <= bottom
    }

    /**
     * TV remote handler:
     * - When hidden, ANY D-pad key reveals the circle and places focus directly on it.
     * - When visible and collapsed, center/enter expands the menu; directional keys keep focus on it.
     * - When expanded, back/escape collapses the menu first, and any D-pad key resets the 2.5s timer.
     */
    fun handleKeyDown(keyCode: Int): Boolean {
        if (isDestroyed || serverList.size <= 1) return false
        val isDpadDirectional = keyCode == KeyEvent.KEYCODE_DPAD_UP ||
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        val isConfirm = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER

        if (isMenuExpanded) {
            noteUserInteraction()
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                collapseMenu(requestButtonFocus = true)
                return true
            }
            return false
        }

        if (!isOverlayVisible) {
            if (isDpadDirectional || isConfirm) {
                setOverlayVisible(true, focusOnShow = true)
                return true
            }
            return false
        }

        if (isTv && (isDpadDirectional || isConfirm)) {
            noteUserInteraction()
            if (!morphCard.hasFocus()) {
                morphCard.requestFocus()
            }
            if (isConfirm) {
                expandMenu(focusActiveRow = true)
            }
            return true
        }
        return false
    }

    fun onBackPressed(): Boolean {
        if (isMenuExpanded) {
            pendingHideAfterCollapse = false
            collapseMenu(requestButtonFocus = isTv)
            return true
        }
        return false
    }

    fun setOverlayVisible(visible: Boolean, focusOnShow: Boolean = isTv) {
        if (isDestroyed) return
        if (visible && serverList.size <= 1) {
            hideImmediate()
            return
        }
        pendingHideAfterCollapse = false
        if (visible == isOverlayVisible) {
            if (visible) {
                resetAutoHideTimer()
                if (focusOnShow && !isMenuExpanded && morphCard.isFocusable) morphCard.requestFocus()
            }
            return
        }
        isOverlayVisible = visible
        visibilityAnimator?.cancel()
        visibilityAnimator = null
        morphCard.removeCallbacks(focusButtonRunnable)
        serverRecyclerView.removeCallbacks(focusTopRowRunnable)

        if (!visible && isMenuExpanded) {
            morphAnimator?.cancel()
            morphAnimator = null
            isMenuExpanded = false
            morphCard.isFocusable = true
            morphCard.isFocusableInTouchMode = isTv
            morphProgress = 0f
            morphVelocity = 0f
            applyMorphFrame(0f)
        }

        val startAlpha = if (rootOverlay.visibility == View.VISIBLE) visibilityAlpha else 0f
        val targetAlpha = if (visible) 1f else 0f
        val startScale = if (rootOverlay.visibility == View.VISIBLE) visibilityScale else 0.54f
        val targetScale = if (visible) 1f else 0.54f

        // Always keep morphCard itself unscaled and unpivoted so TV HWUI never clips half the circle.
        rootOverlay.alpha = 1f
        morphCard.pivotX = 0f
        morphCard.pivotY = 0f
        morphCard.scaleX = 1f
        morphCard.scaleY = 1f
        morphCard.clipToOutline = isMenuExpanded

        if (visible) {
            visibilityAlpha = startAlpha
            visibilityScale = startScale
            applyVisibilityFrame(startAlpha, startScale)
            rootOverlay.visibility = View.VISIBLE
            rootOverlay.bringToFront()
            if (!morphCard.isLaidOut) {
                morphCard.requestLayout()
            }
            morphCard.invalidate()
            circleContent.invalidate()
            resetAutoHideTimer()
            if (focusOnShow && !isMenuExpanded) {
                morphCard.post(focusButtonRunnable)
            }
        } else {
            cancelAutoHideTimer()
        }

        if (!ValueAnimator.areAnimatorsEnabled()) {
            applyVisibilityFrame(targetAlpha, targetScale)
            if (!visible) {
                rootOverlay.visibility = View.GONE
                applyVisibilityFrame(0f, 1f)
            }
            return
        }

        val dur = ZenMotion.effectiveDurationMs(context, if (visible) 220L else 185L, isTv)
        visibilityAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = dur
            interpolator = ZenMotion.DECELERATE_INTERPOLATOR
            addUpdateListener { va ->
                val f = (va.animatedValue as Float).coerceIn(0f, 1f)
                val clampedAlpha = (startAlpha + (targetAlpha - startAlpha) * f).coerceIn(0f, 1f)
                val scale = (startScale + (targetScale - startScale) * f).coerceIn(0.54f, 1f)
                applyVisibilityFrame(clampedAlpha, scale)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    visibilityAnimator = null
                    if (!cancelled) {
                        if (isOverlayVisible) {
                            applyVisibilityFrame(1f, 1f)
                            morphCard.invalidate()
                            circleContent.invalidate()
                        } else {
                            rootOverlay.visibility = View.GONE
                            applyVisibilityFrame(0f, 1f)
                        }
                    }
                }
            })
            start()
        }
    }

    private fun applyVisibilityFrame(alpha: Float, scale: Float) {
        val clampedAlpha = alpha.coerceIn(0f, 1f)
        val clampedScale = scale.coerceIn(0.54f, 1f)
        visibilityAlpha = clampedAlpha
        visibilityScale = clampedScale
        rootOverlay.alpha = 1f
        morphCard.scaleX = 1f
        morphCard.scaleY = 1f
        morphCard.pivotX = 0f
        morphCard.pivotY = 0f
        circleContent.pivotX = circleSizePx * 0.5f
        circleContent.pivotY = circleSizePx * 0.5f
        circleContent.scaleX = clampedScale
        circleContent.scaleY = clampedScale
        applyMorphFrame(morphProgress)
    }

    fun expandMenu(focusActiveRow: Boolean = isTv) {
        if (isDestroyed || serverList.size <= 1) return
        pendingHideAfterCollapse = false
        morphCard.removeCallbacks(focusButtonRunnable)
        serverRecyclerView.removeCallbacks(focusTopRowRunnable)
        if (!isOverlayVisible) {
            setOverlayVisible(true, focusOnShow = false)
        } else {
            resetAutoHideTimer()
        }
        visibilityAnimator?.cancel()
        visibilityAnimator = null
        visibilityAlpha = 1f
        visibilityScale = 1f
        circleContent.scaleX = 1f
        circleContent.scaleY = 1f
        rootOverlay.alpha = 1f
        isMenuExpanded = true
        recomputeMetrics()
        morphCard.isFocusable = false
        morphCard.isFocusableInTouchMode = false
        morphCard.updateStrokeState(focused = true)
        (serverRecyclerView.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
            ?: serverRecyclerView.scrollToPosition(0)
        animateMorphTo(target = 1f) {
            if (focusActiveRow && isMenuExpanded && isOverlayVisible && !isDestroyed) {
                focusTopServerRow()
            }
        }
    }

    fun collapseMenu(requestButtonFocus: Boolean = isTv) {
        if (isDestroyed) return
        pendingHideAfterCollapse = false
        serverRecyclerView.removeCallbacks(focusTopRowRunnable)
        isMenuExpanded = false
        morphCard.isFocusable = true
        morphCard.isFocusableInTouchMode = isTv
        morphCard.updateStrokeState(focused = requestButtonFocus || morphCard.hasFocus())
        if (isOverlayVisible) {
            resetAutoHideTimer()
        }
        animateMorphTo(target = 0f) {
            if (requestButtonFocus && isOverlayVisible && !isMenuExpanded) {
                morphCard.requestFocus()
            }
        }
    }

    private fun handleServerPicked(spec: MatchServerSpec) {
        val changed = spec.stableKey != activeServerKey
        activeServerKey = spec.stableKey
        serverAdapter.updateActiveKey(spec.stableKey)
        collapseMenu(requestButtonFocus = isTv)
        if (changed) {
            onServerSelected(spec)
        }
    }

    private fun focusTopServerRow() {
        (serverRecyclerView.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
            ?: serverRecyclerView.scrollToPosition(0)
        focusTopRowAttempts = 0
        serverRecyclerView.removeCallbacks(focusTopRowRunnable)
        serverRecyclerView.post(focusTopRowRunnable)
    }

    /**
     * Drives the iOS 26 liquid morph spring using normalized progress so the full organic curve
     * executes cleanly across every non-zero Android animation duration scale, while handing off
     * live position & velocity seamlessly if interrupted mid-flight.
     */
    private fun animateMorphTo(target: Float, onSettled: (() -> Unit)? = null) {
        morphAnimator?.cancel()
        morphAnimator = null

        if (!ValueAnimator.areAnimatorsEnabled()) {
            morphProgress = target
            morphVelocity = 0f
            applyMorphFrame(target)
            onSettled?.invoke()
            return
        }

        val x0 = morphProgress
        val v0 = morphVelocity.coerceIn(-8f, 8f)
        val opening = target > x0
        val angularFreq = if (opening) 15.8f else 19.5f
        val dampingRatio = if (opening) 0.74f else 0.85f
        val baseDurationMs = if (opening) 400L else 290L
        val settleSpanSec = baseDurationMs / 1000f
        val effectiveDur = ZenMotion.effectiveDurationMs(context, baseDurationMs, isTv)

        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = effectiveDur
            interpolator = null
            addUpdateListener { va ->
                val rawFrac = (va.animatedValue as Float).coerceIn(0f, 1f)
                val elapsedSec = rawFrac * settleSpanSec
                ZenMotion.evalDampedSpring(
                    x0 = x0,
                    v0 = v0,
                    target = target,
                    angularFreq = angularFreq,
                    dampingRatio = dampingRatio,
                    elapsedSec = elapsedSec,
                    out = springOut
                )
                morphProgress = springOut[0].coerceIn(-0.04f, 1.06f)
                morphVelocity = springOut[1]
                applyMorphFrame(morphProgress)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    morphAnimator = null
                    if (!cancelled) {
                        morphProgress = target
                        morphVelocity = 0f
                        applyMorphFrame(target)
                        onSettled?.invoke()
                    }
                }
            })
            start()
        }
    }

    private fun applyMorphFrame(progress: Float) {
        val clampedForAlpha = progress.coerceIn(0f, 1f)
        val shapeT = progress.coerceIn(-0.03f, 1.05f)
        val w = (circleSizePx + (expandedWidthPx - circleSizePx) * shapeT)
            .coerceAtLeast(circleSizePx * 0.94f)
        val h = (circleSizePx + (expandedHeightPx - circleSizePx) * shapeT)
            .coerceAtLeast(circleSizePx * 0.94f)
        val r = (circleCornerPx + (menuCornerPx - circleCornerPx) * clampedForAlpha)
            .coerceAtLeast(dp(14f))

        morphCard.setMorphBounds(w, h, r)
        val shouldClipOutline = clampedForAlpha > 0.005f || isMenuExpanded
        if (morphCard.clipToOutline != shouldClipOutline) {
            morphCard.clipToOutline = shouldClipOutline
            if (shouldClipOutline) morphCard.invalidateOutline()
        }
        if (morphCard.pivotX != 0f) morphCard.pivotX = 0f
        if (morphCard.pivotY != 0f) morphCard.pivotY = 0f
        if (morphCard.scaleX != 1f) morphCard.scaleX = 1f
        if (morphCard.scaleY != 1f) morphCard.scaleY = 1f

        // Smoothstep fade of the broadcast icon when expanding/collapsing, with subtle scale settle
        val rawCircle = (1f - clampedForAlpha / 0.34f).coerceIn(0f, 1f)
        val circleAlpha = rawCircle * rawCircle * (3f - 2f * rawCircle)
        val iconScale = 0.84f + 0.16f * circleAlpha
        val effectiveCircleAlpha = circleAlpha * visibilityAlpha
        circleContent.alpha = effectiveCircleAlpha
        circleIconView.scaleX = iconScale
        circleIconView.scaleY = iconScale
        circleContent.visibility = if (effectiveCircleAlpha > 0.01f) View.VISIBLE else View.GONE

        val rawMenu = ((clampedForAlpha - 0.18f) / 0.54f).coerceIn(0f, 1f)
        val menuAlpha = rawMenu * rawMenu * (3f - 2f * rawMenu)
        val effectiveMenuAlpha = menuAlpha * visibilityAlpha
        menuContent.alpha = effectiveMenuAlpha
        menuContent.visibility = if (effectiveMenuAlpha > 0.01f) View.VISIBLE else View.GONE
    }

    private fun recomputeMetrics() {
        val dm = context.resources.displayMetrics
        val config = context.resources.configuration
        val screenW = dm.widthPixels.coerceAtLeast(dpInt(320f))
        val screenH = dm.heightPixels.coerceAtLeast(dpInt(320f))
        val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE || screenW > screenH

        val horizAvail = (screenW - baseMarginLeftPx - insetLeftPx - dpInt(20f)).coerceAtLeast(dpInt(180f))
        circleSizePx = dpInt(48f)

        val desiredMenuW = dpInt(if (isTv) 248f else if (isLandscape) 236f else 224f)
        expandedWidthPx = desiredMenuW.coerceIn(circleSizePx + dpInt(120f), horizAvail)

        val rowHeightPx = dpInt(if (isTv) 46f else 44f)
        val rvPaddingPx = dpInt(14f) // 7dp top + 7dp bottom
        val contentMenuH = rvPaddingPx + serverList.size.coerceAtLeast(1) * rowHeightPx
        val maxMenuH = if (isLandscape || isTv) {
            minOf(dpInt(220f), (screenH * 0.56f).roundToInt())
        } else {
            minOf(dpInt(272f), (screenH * 0.46f).roundToInt())
        }
        val minMenuH = (circleSizePx + rowHeightPx).coerceAtLeast(dpInt(64f))
        expandedHeightPx = contentMenuH.coerceIn(minMenuH, maxMenuH.coerceAtLeast(minMenuH))

        (circleContent.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = circleSizePx
            lp.height = circleSizePx
            lp.gravity = Gravity.BOTTOM or Gravity.LEFT
            lp.leftMargin = 0
            lp.rightMargin = 0
            lp.topMargin = 0
            lp.bottomMargin = 0
            lp.marginStart = 0
            lp.marginEnd = 0
            circleContent.layoutParams = lp
        }
        circleContent.pivotX = circleSizePx * 0.5f
        circleContent.pivotY = circleSizePx * 0.5f
        (menuContent.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = expandedWidthPx
            lp.height = expandedHeightPx
            lp.gravity = Gravity.BOTTOM or Gravity.LEFT
            lp.leftMargin = 0
            lp.rightMargin = 0
            lp.topMargin = 0
            lp.bottomMargin = 0
            lp.marginStart = 0
            lp.marginEnd = 0
            menuContent.layoutParams = lp
        }
        applyCardLayoutParams()
    }

    private fun applyCardLayoutParams() {
        val lp = (morphCard.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(expandedWidthPx, expandedHeightPx, Gravity.BOTTOM or Gravity.LEFT)
        val leftMarginPx = baseMarginLeftPx + insetLeftPx
        val bottomMarginPx = baseMarginBottomPx + insetBottomPx
        lp.width = expandedWidthPx
        lp.height = expandedHeightPx
        lp.gravity = Gravity.BOTTOM or Gravity.LEFT
        lp.leftMargin = leftMarginPx
        lp.rightMargin = 0
        lp.topMargin = 0
        lp.bottomMargin = bottomMarginPx
        lp.marginStart = leftMarginPx
        lp.marginEnd = 0
        morphCard.layoutParams = lp
    }

    fun hideImmediate() {
        cancelAutoHideTimer()
        morphCard.removeCallbacks(focusButtonRunnable)
        serverRecyclerView.removeCallbacks(focusTopRowRunnable)
        pendingHideAfterCollapse = false
        morphAnimator?.cancel()
        morphAnimator = null
        visibilityAnimator?.cancel()
        visibilityAnimator = null
        isMenuExpanded = false
        isOverlayVisible = false
        morphCard.isFocusable = true
        morphCard.isFocusableInTouchMode = isTv
        morphProgress = 0f
        morphVelocity = 0f
        visibilityAlpha = 0f
        visibilityScale = 1f
        morphCard.scaleX = 1f
        morphCard.scaleY = 1f
        morphCard.pivotX = 0f
        morphCard.pivotY = 0f
        circleContent.scaleX = 1f
        circleContent.scaleY = 1f
        applyMorphFrame(0f)
        rootOverlay.alpha = 1f
        rootOverlay.visibility = View.GONE
    }

    fun cancelAnimations() {
        cancelAutoHideTimer()
        pendingHideAfterCollapse = false
        morphAnimator?.cancel()
        morphAnimator = null
        visibilityAnimator?.cancel()
        visibilityAnimator = null
    }

    fun destroy() {
        isDestroyed = true
        cancelAnimations()
        (rootOverlay.parent as? ViewGroup)?.removeView(rootOverlay)
    }

    @VisibleForTesting
    internal fun getMorphCardForTest(): View = morphCard

    @VisibleForTesting
    internal fun getCircleContentForTest(): View = circleContent

    @VisibleForTesting
    internal fun getCircleIconForTest(): View = circleIconView

    @VisibleForTesting
    internal fun getMenuContentForTest(): View = menuContent

    @VisibleForTesting
    internal fun getRecyclerViewForTest(): RecyclerView = serverRecyclerView

    @VisibleForTesting
    internal fun getMorphWidthPxForTest(): Float = morphCard.morphRight - morphCard.morphLeft

    @VisibleForTesting
    internal fun getMorphHeightPxForTest(): Float = morphCard.morphBottom - morphCard.morphTop

    @VisibleForTesting
    internal fun getMorphCornerRadiusPxForTest(): Float = morphCard.morphRadius

    @VisibleForTesting
    internal fun getExpandedHeightCapPxForTest(): Int = expandedHeightPx

    @VisibleForTesting
    internal fun getAutoHideDelayMsForTest(): Long = AUTO_HIDE_DELAY_MS

    /**
     * Rounded morph container that draws its Obsidian Gold surface directly via [Canvas.drawRoundRect]
     * inside the live bottom-left morphed rectangle — zero per-frame relayout of parent/SurfaceView,
     * zero GradientDrawable clip/bounds cache glitches on low-end Android TV GPUs, and zero scaling
     * around an off-center pivot on the 248dp container.
     */
    private inner class LiquidMorphCard(context: Context) : FrameLayout(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_SURFACE
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = COLOR_STROKE_DEFAULT
            strokeWidth = dpInt(1.1f).coerceAtLeast(1).toFloat()
        }
        private val drawRect = RectF()
        private var currentBgColor = COLOR_SURFACE
        private var currentStrokeColor = COLOR_STROKE_DEFAULT

        var morphLeft = 0f
            private set
        var morphTop = 0f
            private set
        var morphRight = circleSizePx.toFloat()
            private set
        var morphBottom = expandedHeightPx.toFloat()
            private set
        var morphRadius = circleCornerPx
            private set

        private var lastOutlineL = -1
        private var lastOutlineT = -1
        private var lastOutlineR = -1
        private var lastOutlineB = -1
        private var lastOutlineRadius = -1f

        private var currentStrokeW = dpInt(1.1f).coerceAtLeast(1)

        init {
            setWillNotDraw(false)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            pivotX = 0f
            pivotY = 0f
            if (clipToOutline) invalidateOutline()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                pivotX = 0f
                pivotY = 0f
                if (clipToOutline) invalidateOutline()
            }
        }

        fun setMorphBounds(widthPx: Float, heightPx: Float, radiusPx: Float) {
            val hostW = (layoutParams?.width ?: expandedWidthPx).coerceAtLeast(1)
            val hostH = (layoutParams?.height ?: expandedHeightPx).coerceAtLeast(1)
            morphLeft = 0f
            morphRight = widthPx.coerceIn(1f, hostW.toFloat())
            morphBottom = hostH.toFloat()
            morphTop = (hostH - heightPx).coerceIn(0f, (hostH - 1).toFloat())
            morphRadius = radiusPx.coerceAtLeast(0f)

            val l = morphLeft.roundToInt()
            val t = morphTop.roundToInt()
            val r = morphRight.roundToInt().coerceAtLeast(l + 1)
            val b = morphBottom.roundToInt().coerceAtLeast(t + 1)

            if (clipToOutline && (
                    l != lastOutlineL ||
                        t != lastOutlineT ||
                        r != lastOutlineR ||
                        b != lastOutlineB ||
                        abs(morphRadius - lastOutlineRadius) >= 0.5f
                    )
            ) {
                lastOutlineL = l
                lastOutlineT = t
                lastOutlineR = r
                lastOutlineB = b
                lastOutlineRadius = morphRadius
                invalidateOutline()
            }
            invalidate()
        }

        fun updateStrokeState(focused: Boolean) {
            val strokeW = if (focused && !isMenuExpanded) dpInt(1.6f).coerceAtLeast(2) else dpInt(1.1f).coerceAtLeast(1)
            currentStrokeW = strokeW
            currentStrokeColor = when {
                isMenuExpanded -> COLOR_STROKE_MENU
                focused -> COLOR_GOLD_BRIGHT
                else -> COLOR_STROKE_DEFAULT
            }
            currentBgColor = if (focused && !isMenuExpanded) COLOR_SURFACE_FOCUSED else COLOR_SURFACE
            invalidate()
        }

        override fun draw(canvas: Canvas) {
            val a = (visibilityAlpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            if (a > 0) {
                val strokeW = currentStrokeW.toFloat()
                val halfStroke = strokeW * 0.5f
                val drawL: Float
                val drawT: Float
                val drawR: Float
                val drawB: Float
                val drawRadius: Float
                if (morphProgress <= 0.005f && !isMenuExpanded && visibilityScale < 0.999f) {
                    val s = visibilityScale.coerceIn(0.54f, 1f)
                    val cx = (morphLeft + morphRight) * 0.5f
                    val cy = (morphTop + morphBottom) * 0.5f
                    val hw = (morphRight - morphLeft) * 0.5f * s
                    val hh = (morphBottom - morphTop) * 0.5f * s
                    drawL = cx - hw
                    drawT = cy - hh
                    drawR = cx + hw
                    drawB = cy + hh
                    drawRadius = (morphRadius * s).coerceAtLeast(0f)
                } else {
                    drawL = morphLeft
                    drawT = morphTop
                    drawR = morphRight
                    drawB = morphBottom
                    drawRadius = morphRadius
                }
                drawRect.set(
                    (drawL + halfStroke).coerceAtMost(drawR - halfStroke),
                    (drawT + halfStroke).coerceAtMost(drawB - halfStroke),
                    (drawR - halfStroke).coerceAtLeast(drawL + halfStroke),
                    (drawB - halfStroke).coerceAtLeast(drawT + halfStroke)
                )
                fillPaint.color = currentBgColor
                fillPaint.alpha = (Color.alpha(currentBgColor) * a) / 255
                canvas.drawRoundRect(drawRect, drawRadius, drawRadius, fillPaint)

                strokePaint.color = currentStrokeColor
                strokePaint.strokeWidth = strokeW
                strokePaint.alpha = (Color.alpha(currentStrokeColor) * a) / 255
                canvas.drawRoundRect(drawRect, drawRadius, drawRadius, strokePaint)
            }
            super.draw(canvas)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!isInsideLocalMorph(ev.x, ev.y)) return true
            noteUserInteraction()
            return super.onInterceptTouchEvent(ev)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isInsideLocalMorph(event.x, event.y)) return false
            noteUserInteraction()
            return super.onTouchEvent(event)
        }

        private fun isInsideLocalMorph(x: Float, y: Float): Boolean {
            return x >= morphLeft && x <= morphRight && y >= morphTop && y <= morphBottom
        }
    }

    private class MorphOutlineProvider(private val card: LiquidMorphCard) : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val l = card.morphLeft.roundToInt()
            val t = card.morphTop.roundToInt()
            val r = card.morphRight.roundToInt().coerceAtLeast(l + 1)
            val b = card.morphBottom.roundToInt().coerceAtLeast(t + 1)
            outline.setRoundRect(l, t, r, b, card.morphRadius)
        }
    }

    private inner class ServerRowAdapter(
        private val onRowClicked: (MatchServerSpec) -> Unit,
        private val onRowKey: (Int, Int, KeyEvent) -> Boolean
    ) : RecyclerView.Adapter<ServerRowAdapter.RowVH>() {

        private var items: List<MatchServerSpec> = emptyList()
        private var currentActiveKey: String? = null

        @SuppressLint("NotifyDataSetChanged")
        fun submit(newItems: List<MatchServerSpec>, activeKey: String?) {
            items = newItems
            currentActiveKey = activeKey
            notifyDataSetChanged()
        }

        fun updateActiveKey(activeKey: String) {
            if (currentActiveKey == activeKey) return
            val prevIdx = items.indexOfFirst { it.stableKey == currentActiveKey }
            val nextIdx = items.indexOfFirst { it.stableKey == activeKey }
            currentActiveKey = activeKey
            if (prevIdx >= 0) notifyItemChanged(prevIdx)
            if (nextIdx >= 0) notifyItemChanged(nextIdx)
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val rowH = dpInt(if (isTv) 46f else 44f)
            val row = LinearLayout(parent.context).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL
                minimumHeight = rowH
                setPadding(dpInt(12f), 0, dpInt(12f), 0)
                isClickable = true
                isFocusable = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    defaultFocusHighlightEnabled = false
                }
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    rowH
                )
            }
            val dotDrawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_DOT_INACTIVE)
            }
            val dot = View(parent.context).apply {
                background = dotDrawable
                layoutParams = LinearLayout.LayoutParams(dpInt(6f), dpInt(6f)).apply {
                    rightMargin = dpInt(10f)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val title = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL
                textAlignment = View.TEXT_ALIGNMENT_GRAVITY
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(dot)
            row.addView(title)
            return RowVH(row, dotDrawable, title)
        }

        override fun onBindViewHolder(holder: RowVH, position: Int) {
            val spec = items[position]
            val selected = spec.stableKey == currentActiveKey
            holder.bind(spec, selected, onRowClicked, onRowKey)
        }

        inner class RowVH(
            private val row: LinearLayout,
            private val dotDrawable: GradientDrawable,
            private val title: TextView
        ) : RecyclerView.ViewHolder(row) {

            // Immutable per-state drawables so we NEVER call setStroke(0, TRANSPARENT) (prevents
            // Skia/HWUI 1px hairline artifacts on low-end TV GPUs such as MiTV-AESP0).
            private val selectedBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(11f)
                setColor(COLOR_ROW_SELECTED)
            }
            private val focusedBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(11f)
                setColor(COLOR_ROW_FOCUSED)
                setStroke(dpInt(1.2f).coerceAtLeast(1), COLOR_GOLD)
            }

            fun bind(
                spec: MatchServerSpec,
                isSelected: Boolean,
                onClick: (MatchServerSpec) -> Unit,
                onKey: (Int, Int, KeyEvent) -> Boolean
            ) {
                val cleanLabel = com.example.data.matches.BeinChannelResolver.formatDisplayNameForUi(spec.displayName)
                ArabicTypography.setText(title, cleanLabel, bold = isSelected)
                title.setTextColor(if (isSelected) COLOR_GOLD_BRIGHT else COLOR_CREAM)

                updateVisual(isSelected = isSelected, isFocused = row.hasFocus())
                row.setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) noteUserInteraction()
                    updateVisual(isSelected = isSelected, isFocused = hasFocus)
                }
                row.setOnClickListener {
                    noteUserInteraction()
                    onClick(spec)
                }
                row.setOnKeyListener { _, keyCode, event ->
                    val pos = bindingAdapterPosition
                    onKey(if (pos == RecyclerView.NO_POSITION) 0 else pos, keyCode, event)
                }
            }

            private fun updateVisual(isSelected: Boolean, isFocused: Boolean) {
                val targetBg = when {
                    isFocused -> focusedBg
                    isSelected -> selectedBg
                    else -> null
                }
                if (row.background !== targetBg) {
                    row.background = targetBg
                }
                val dotColor = when {
                    isSelected -> COLOR_GOLD
                    isFocused -> COLOR_GOLD_BRIGHT_SOFT
                    else -> COLOR_DOT_INACTIVE
                }
                dotDrawable.setColor(dotColor)
            }
        }
    }

    companion object {
        internal const val AUTO_HIDE_DELAY_MS = 2_500L

        private const val COLOR_SURFACE = 0xFF151411.toInt()
        private const val COLOR_SURFACE_FOCUSED = 0xFF231E12.toInt()
        private const val COLOR_STROKE_DEFAULT = 0xFF44413A.toInt()
        private const val COLOR_STROKE_MENU = 0xFF473E23.toInt()
        private const val COLOR_GOLD = 0xFFD4AF37.toInt()
        private const val COLOR_GOLD_BRIGHT = 0xFFFFE27A.toInt()
        private const val COLOR_GOLD_BRIGHT_SOFT = 0xFFFFE27A.toInt()
        private const val COLOR_CREAM = 0xFFF4F1EA.toInt()
        private const val COLOR_DOT_INACTIVE = 0xFF5A5750.toInt()
        private const val COLOR_ROW_SELECTED = 0xFF242014.toInt()
        private const val COLOR_ROW_FOCUSED = 0xFF2E2412.toInt()

        /**
         * Exercises both opening and closing liquid morph springs, circle show/hide scaling,
         * rounded outline clipping, and server row binding offscreen during splash warmup so
         * first playback interactions run smoothly with zero JIT/class-init stutter.
         */
        fun warmUp(context: Context) {
            runCatching {
                val sampleServers = listOf(
                    MatchServerSpec(
                        stableKey = "warmup_s1",
                        displayName = "AR| BEIN SPORTS 1",
                        categoryTitle = "",
                        isM3u = true,
                        streamUrl = "http://localhost/1.m3u8"
                    ),
                    MatchServerSpec(
                        stableKey = "warmup_s2",
                        displayName = "AR| BEIN SPORTS 1 HD",
                        categoryTitle = "",
                        isM3u = true,
                        streamUrl = "http://localhost/2.m3u8"
                    )
                )
                val host = FrameLayout(context).apply {
                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                }
                val ctrl = MatchServerOverlayController(
                    context = context,
                    isTv = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context),
                    channelNumber = 1,
                    servers = sampleServers,
                    initialActiveKey = "warmup_s1",
                    onServerSelected = {}
                )
                ctrl.attachTo(host)

                val w = context.resources.displayMetrics.widthPixels.coerceAtLeast(720)
                val h = context.resources.displayMetrics.heightPixels.coerceAtLeast(480)
                host.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                )
                host.layout(0, 0, w, h)

                val springProbe = FloatArray(2)
                // Opening morph pass + spring samples
                ZenMotion.evalDampedSpring(0f, 0f, 1f, 15.8f, 0.74f, 0.14f, springProbe)
                val openPhases = floatArrayOf(0f, 0.35f, 0.72f, 1.02f, 1f)
                for (p in openPhases) {
                    ctrl.applyMorphFrame(p)
                }
                val rv = ctrl.getRecyclerViewForTest()
                rv.measure(
                    View.MeasureSpec.makeMeasureSpec(ctrl.expandedWidthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(ctrl.expandedHeightPx, View.MeasureSpec.EXACTLY)
                )
                rv.layout(0, 0, ctrl.expandedWidthPx, ctrl.expandedHeightPx)

                // Closing morph pass + spring samples
                ZenMotion.evalDampedSpring(1f, 0f, 0f, 19.5f, 0.85f, 0.12f, springProbe)
                val closePhases = floatArrayOf(0.68f, 0.32f, 0.08f, -0.02f, 0f)
                for (p in closePhases) {
                    ctrl.applyMorphFrame(p)
                }

                // Circle pop-in & shrink interpolators
                ZenMotion.SPRING_APPLE_PILL_INTERPOLATOR.getInterpolation(0.42f)
                ZenMotion.DECELERATE_INTERPOLATOR.getInterpolation(0.55f)

                ctrl.destroy()
            }
        }
    }
}
