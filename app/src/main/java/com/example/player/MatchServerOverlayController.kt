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
import android.graphics.drawable.GradientDrawable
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
import com.example.ui.util.ZenMotion
import kotlin.math.roundToInt

/**
 * Single-element iOS 26-style liquid-morph server selector anchored at the bottom-left of live
 * match playback. Zero blur, zero glass shader, zero saveLayer: uses a single mutable
 * [GradientDrawable] plus hardware-accelerated [ViewOutlineProvider] rounded-rect clipping and
 * velocity-preserving damped spring math ([ZenMotion.evalDampedSpring]) so the button itself
 * smoothly morphs into a compact scrollable server list and reverses symmetrically on close.
 */
class MatchServerOverlayController(
    private val context: Context,
    private val isTv: Boolean,
    private val channelNumber: Int,
    servers: List<MatchServerSpec>,
    initialActiveKey: String?,
    private val onServerSelected: (MatchServerSpec) -> Unit
) {
    private val density = context.resources.displayMetrics.density

    private fun dp(value: Float): Float = value * density
    private fun dpInt(value: Float): Int = (value * density).roundToInt()

    private var serverList: List<MatchServerSpec> = servers
    private var activeServerKey: String? = initialActiveKey ?: servers.firstOrNull()?.stableKey

    private var isOverlayVisible = false
    private var isMenuExpanded = false
    private var isDestroyed = false

    // Morph spring state (0f = collapsed pill button, 1f = expanded scrollable menu)
    private var morphProgress = 0f
    private var morphVelocity = 0f
    private var morphAnimator: ValueAnimator? = null
    private val springOut = FloatArray(2)
    private var visibilityAnimator: ValueAnimator? = null

    // Live pixel dimensions computed dynamically from available space & orientation
    private var pillWidthPx = dpInt(136f)
    private var pillHeightPx = dpInt(if (isTv) 48f else 44f)
    private var expandedWidthPx = dpInt(268f)
    private var expandedHeightPx = dpInt(220f)
    private val pillCornerPx = dp(24f)
    private val menuCornerPx = dp(20f)
    private var baseMarginStartPx = dpInt(if (isTv) 28f else 20f)
    private var baseMarginBottomPx = dpInt(if (isTv) 26f else 20f)
    private var insetStartPx = 0
    private var insetBottomPx = 0

    // Root transparent overlay hosted on top of the live SurfaceView / TextureView
    val rootOverlay: FrameLayout = FrameLayout(context).apply {
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        isClickable = false
        isFocusable = false
        clipChildren = false
        clipToPadding = false
        visibility = View.GONE
        alpha = 0f
        tag = "match_server_overlay_root"
    }

    private val morphCard = LiquidMorphCard(context).apply {
        clipChildren = true
        clipToPadding = false
        isFocusable = true
        isFocusableInTouchMode = isTv
        isClickable = true
        outlineProvider = MorphOutlineProvider(this)
        clipToOutline = true
        elevation = dp(10f)
        tag = "match_server_morph_card"
        contentDescription = context.getString(R.string.player_server_button_label)
    }

    private val pillContent: LinearLayout
    private val pillLabelView: TextView
    private val pillChevronView: ImageView
    private val menuContent: LinearLayout
    private val menuHeaderTitle: TextView
    private val menuHeaderCount: TextView
    private val menuHeaderChevron: ImageView
    private val serverRecyclerView: RecyclerView
    private val serverAdapter: ServerRowAdapter

    init {
        val pillIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_lan)
            imageTintList = ColorStateList.valueOf(COLOR_GOLD)
            layoutParams = LinearLayout.LayoutParams(dpInt(16f), dpInt(16f)).apply {
                marginEnd = dpInt(8f)
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        pillLabelView = TextView(context).apply {
            setTextColor(COLOR_CREAM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            paint.isFakeBoldText = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            tag = "match_server_pill_label"
        }
        pillChevronView = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_right)
            rotation = -90f
            imageTintList = ColorStateList.valueOf(COLOR_CREAM_SOFT)
            layoutParams = LinearLayout.LayoutParams(dpInt(14f), dpInt(14f)).apply {
                marginStart = dpInt(6f)
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        pillContent = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(14f), 0, dpInt(12f), 0)
            isClickable = false
            isFocusable = false
            addView(pillIcon)
            addView(pillLabelView)
            addView(pillChevronView)
            layoutParams = FrameLayout.LayoutParams(
                pillWidthPx,
                pillHeightPx,
                Gravity.BOTTOM or Gravity.START
            )
        }

        // Expanded menu header (tap to collapse)
        menuHeaderTitle = TextView(context).apply {
            text = context.getString(R.string.player_server_menu_title, channelNumber)
            setTextColor(COLOR_CREAM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            paint.isFakeBoldText = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        menuHeaderCount = TextView(context).apply {
            setTextColor(COLOR_GOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10f)
                setColor(COLOR_GOLD_BADGE_BG)
                setStroke(dpInt(1f).coerceAtLeast(1), COLOR_GOLD_BADGE_STROKE)
            }
            setPadding(dpInt(8f), dpInt(2f), dpInt(8f), dpInt(2f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpInt(8f)
            }
        }
        menuHeaderChevron = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_right)
            rotation = 90f
            imageTintList = ColorStateList.valueOf(COLOR_GOLD)
            layoutParams = LinearLayout.LayoutParams(dpInt(16f), dpInt(16f))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dpInt(42f)
            setPadding(dpInt(14f), dpInt(6f), dpInt(12f), dpInt(6f))
            isClickable = true
            isFocusable = false
            setOnClickListener { collapseMenu(requestButtonFocus = isTv) }
            addView(menuHeaderTitle)
            addView(menuHeaderCount)
            addView(menuHeaderChevron)
        }

        val divider = View(context).apply {
            setBackgroundColor(COLOR_HAIRLINE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpInt(1f).coerceAtLeast(1)
            ).apply {
                marginStart = dpInt(12f)
                marginEnd = dpInt(12f)
            }
        }

        serverAdapter = ServerRowAdapter(
            onRowClicked = { spec -> handleServerPicked(spec) },
            onRowKey = { keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE)
                ) {
                    collapseMenu(requestButtonFocus = true)
                    true
                } else {
                    false
                }
            }
        )
        serverRecyclerView = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = serverAdapter
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
            clipToPadding = false
            setPadding(dpInt(6f), dpInt(4f), dpInt(6f), dpInt(6f))
            itemAnimator = null
            tag = "match_server_recycler"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        ZenMotion.attachSmoothScrollPhysics(serverRecyclerView)

        menuContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            alpha = 0f
            visibility = View.INVISIBLE
            isClickable = false
            isFocusable = false
            addView(headerRow)
            addView(divider)
            addView(serverRecyclerView)
            layoutParams = FrameLayout.LayoutParams(
                expandedWidthPx,
                expandedHeightPx,
                Gravity.BOTTOM or Gravity.START
            )
        }

        morphCard.addView(menuContent)
        morphCard.addView(pillContent)
        morphCard.setOnClickListener {
            if (!isMenuExpanded) {
                expandMenu(focusActiveRow = isTv)
            }
        }
        morphCard.setOnFocusChangeListener { _, hasFocus ->
            morphCard.updateStrokeState(focused = hasFocus || isMenuExpanded)
        }
        morphCard.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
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
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            insetStartPx = safe.left
            insetBottomPx = safe.bottom
            applyCardLayoutParams()
            insets
        }

        updateActiveServerLabel()
        serverAdapter.submit(serverList, activeServerKey)
        menuHeaderCount.text = serverList.size.toString()
        recomputeMetrics()
        applyMorphFrame(0f)
    }

    fun attachTo(container: FrameLayout) {
        if (rootOverlay.parent === container) {
            rootOverlay.bringToFront()
            return
        }
        (rootOverlay.parent as? ViewGroup)?.removeView(rootOverlay)
        container.addView(rootOverlay)
        ViewCompat.requestApplyInsets(rootOverlay)
    }

    fun bringToFront() {
        rootOverlay.bringToFront()
    }

    fun updateServers(newChannelNumber: Int, servers: List<MatchServerSpec>, activeKey: String?) {
        serverList = servers
        activeServerKey = activeKey ?: servers.firstOrNull()?.stableKey
        menuHeaderTitle.text = context.getString(R.string.player_server_menu_title, newChannelNumber)
        menuHeaderCount.text = servers.size.toString()
        updateActiveServerLabel()
        serverAdapter.submit(serverList, activeServerKey)
        recomputeMetrics()
        applyMorphFrame(morphProgress)
    }

    fun updateActiveServer(stableKey: String) {
        activeServerKey = stableKey
        updateActiveServerLabel()
        serverAdapter.updateActiveKey(stableKey)
        recomputeMetrics()
        applyMorphFrame(morphProgress)
    }

    fun updateOrientation() {
        recomputeMetrics()
        applyMorphFrame(morphProgress)
    }

    fun isVisible(): Boolean = isOverlayVisible
    fun isExpanded(): Boolean = isMenuExpanded

    /**
     * Handles mobile taps anywhere on the player screen.
     * Returns true if the controller consumed the tap (e.g. toggling overlay or collapsing menu).
     */
    fun handleOutsideTap(): Boolean {
        if (isDestroyed) return false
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
     * - When hidden, ANY D-pad key reveals the overlay and places focus directly on the server button.
     * - When visible and collapsed, center/enter expands the menu; directional keys keep focus on it.
     * - When expanded, back/escape collapses the menu first.
     */
    fun handleKeyDown(keyCode: Int): Boolean {
        if (isDestroyed) return false
        val isDpadDirectional = keyCode == KeyEvent.KEYCODE_DPAD_UP ||
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        val isConfirm = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER

        if (isMenuExpanded) {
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
            collapseMenu(requestButtonFocus = isTv)
            return true
        }
        return false
    }

    fun setOverlayVisible(visible: Boolean, focusOnShow: Boolean = isTv) {
        if (isDestroyed) return
        if (visible == isOverlayVisible) {
            if (visible && focusOnShow) morphCard.requestFocus()
            return
        }
        isOverlayVisible = visible
        visibilityAnimator?.cancel()
        visibilityAnimator = null

        if (!visible && isMenuExpanded) {
            morphAnimator?.cancel()
            morphAnimator = null
            isMenuExpanded = false
            morphProgress = 0f
            morphVelocity = 0f
            applyMorphFrame(0f)
        }

        val startAlpha = rootOverlay.alpha
        val targetAlpha = if (visible) 1f else 0f
        val startTransY = if (rootOverlay.visibility == View.VISIBLE) rootOverlay.translationY else dp(12f)
        val targetTransY = if (visible) 0f else dp(10f)
        if (visible) {
            rootOverlay.visibility = View.VISIBLE
            rootOverlay.bringToFront()
            if (focusOnShow) {
                morphCard.post { if (isOverlayVisible) morphCard.requestFocus() }
            }
        }

        if (!ValueAnimator.areAnimatorsEnabled()) {
            rootOverlay.alpha = targetAlpha
            rootOverlay.translationY = targetTransY
            if (!visible) rootOverlay.visibility = View.GONE
            return
        }

        val dur = ZenMotion.effectiveDurationMs(context, if (visible) 210L else 170L, isTv)
        visibilityAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = dur
            interpolator = if (visible) ZenMotion.EASE_OUT_INTERPOLATOR else ZenMotion.DECELERATE_INTERPOLATOR
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                rootOverlay.alpha = startAlpha + (targetAlpha - startAlpha) * f
                rootOverlay.translationY = startTransY + (targetTransY - startTransY) * f
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    visibilityAnimator = null
                    if (!cancelled && !isOverlayVisible) {
                        rootOverlay.visibility = View.GONE
                    }
                }
            })
            start()
        }
    }

    fun expandMenu(focusActiveRow: Boolean = isTv) {
        if (isDestroyed || serverList.isEmpty()) return
        if (!isOverlayVisible) {
            setOverlayVisible(true, focusOnShow = false)
        }
        isMenuExpanded = true
        recomputeMetrics()
        morphCard.isFocusable = false
        morphCard.updateStrokeState(focused = true)
        animateMorphTo(target = 1f) {
            if (focusActiveRow && isMenuExpanded) {
                focusActiveServerRow()
            }
        }
    }

    fun collapseMenu(requestButtonFocus: Boolean = isTv) {
        if (isDestroyed) return
        isMenuExpanded = false
        morphCard.isFocusable = true
        morphCard.updateStrokeState(focused = requestButtonFocus || morphCard.hasFocus())
        animateMorphTo(target = 0f) {
            if (requestButtonFocus && isOverlayVisible) {
                morphCard.requestFocus()
            }
        }
    }

    private fun handleServerPicked(spec: MatchServerSpec) {
        val changed = spec.stableKey != activeServerKey
        activeServerKey = spec.stableKey
        updateActiveServerLabel()
        serverAdapter.updateActiveKey(spec.stableKey)
        collapseMenu(requestButtonFocus = isTv)
        if (changed) {
            onServerSelected(spec)
        }
    }

    private fun focusActiveServerRow() {
        val activeIdx = serverList.indexOfFirst { it.stableKey == activeServerKey }.coerceAtLeast(0)
        serverRecyclerView.scrollToPosition(activeIdx)
        serverRecyclerView.post {
            val vh = serverRecyclerView.findViewHolderForAdapterPosition(activeIdx)
            (vh?.itemView ?: serverRecyclerView.getChildAt(0))?.requestFocus()
        }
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
        // Apple iOS 26 fluid menu spring: responsive ~0.39s with subtle organic bounce on open,
        // firmer & snappier cohesive retract on close.
        val angularFreq = if (opening) 15.8f else 19.5f
        val dampingRatio = if (opening) 0.74f else 0.85f
        val baseDurationMs = if (opening) 420L else 300L
        val settleSpanSec = baseDurationMs / 1000f
        val effectiveDur = ZenMotion.effectiveDurationMs(context, baseDurationMs, isTv)

        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = effectiveDur
            interpolator = null // linear normalized progress fed directly into exact damped spring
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
        // Slight overshoot allowed for shape morph (liquid spring feel) while clamping floor >= 80% of pill.
        val shapeT = progress.coerceIn(-0.03f, 1.05f)
        val w = (pillWidthPx + (expandedWidthPx - pillWidthPx) * shapeT)
            .coerceAtLeast(pillWidthPx * 0.94f)
        val h = (pillHeightPx + (expandedHeightPx - pillHeightPx) * shapeT)
            .coerceAtLeast(pillHeightPx * 0.94f)
        val r = (pillCornerPx + (menuCornerPx - pillCornerPx) * clampedForAlpha)
            .coerceAtLeast(dp(14f))

        morphCard.setMorphBounds(w, h, r)

        // Subtle anchor-pinned volume squash/stretch impulse right at the morph transition midpoint.
        val midPulse = 4f * clampedForAlpha * (1f - clampedForAlpha)
        morphCard.pivotX = 0f
        morphCard.pivotY = expandedHeightPx.toFloat()
        morphCard.scaleX = 1f + 0.012f * midPulse
        morphCard.scaleY = 1f - 0.008f * midPulse

        // Crossfade pill ↔ menu cleanly inside the single clipping container
        val pillAlpha = (1f - clampedForAlpha / 0.28f).coerceIn(0f, 1f)
        pillContent.alpha = pillAlpha
        pillContent.visibility = if (pillAlpha > 0.01f) View.VISIBLE else View.INVISIBLE
        pillContent.translationY = -dp(6f) * clampedForAlpha
        pillChevronView.rotation = -90f + 180f * clampedForAlpha

        val menuAlpha = ((clampedForAlpha - 0.16f) / 0.56f).coerceIn(0f, 1f)
        menuContent.alpha = menuAlpha
        menuContent.visibility = if (menuAlpha > 0.01f) View.VISIBLE else View.INVISIBLE
        val menuScale = 0.94f + 0.06f * menuAlpha
        menuContent.pivotX = 0f
        menuContent.pivotY = expandedHeightPx.toFloat()
        menuContent.scaleX = menuScale
        menuContent.scaleY = menuScale
        menuHeaderChevron.rotation = -90f + 180f * clampedForAlpha
    }

    private fun updateActiveServerLabel() {
        val idx = serverList.indexOfFirst { it.stableKey == activeServerKey }.takeIf { it >= 0 } ?: 0
        val active = serverList.getOrNull(idx)
        pillLabelView.text = active?.compactLabel(idx + 1)
            ?: context.getString(R.string.player_server_button_label)
    }

    private fun recomputeMetrics() {
        val dm = context.resources.displayMetrics
        val config = context.resources.configuration
        val screenW = dm.widthPixels.coerceAtLeast(dpInt(320f))
        val screenH = dm.heightPixels.coerceAtLeast(dpInt(320f))
        val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE || screenW > screenH

        val horizAvail = (screenW - baseMarginStartPx * 2 - insetStartPx).coerceAtLeast(dpInt(180f))
        pillHeightPx = dpInt(if (isTv) 48f else 44f)

        // Measure collapsed pill cleanly to fit icon + compact server label + chevron
        pillContent.measure(
            View.MeasureSpec.makeMeasureSpec(horizAvail, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(pillHeightPx, View.MeasureSpec.EXACTLY)
        )
        pillWidthPx = pillContent.measuredWidth.coerceIn(dpInt(108f), minOf(dpInt(220f), horizAvail))

        val desiredMenuW = dpInt(if (isTv) 304f else if (isLandscape) 288f else 272f)
        expandedWidthPx = desiredMenuW.coerceIn(pillWidthPx, horizAvail)

        val rowHeightPx = dpInt(48f)
        val headerAndChromePx = dpInt(42f + 1f + 10f) // header + divider + RV vertical padding
        val contentMenuH = headerAndChromePx + serverList.size * rowHeightPx
        val maxMenuH = if (isLandscape || isTv) {
            minOf(dpInt(236f), (screenH * 0.60f).roundToInt())
        } else {
            minOf(dpInt(304f), (screenH * 0.50f).roundToInt())
        }
        expandedHeightPx = contentMenuH.coerceIn(pillHeightPx + rowHeightPx, maxMenuH.coerceAtLeast(pillHeightPx + rowHeightPx))

        (pillContent.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = pillWidthPx
            lp.height = pillHeightPx
            lp.gravity = Gravity.BOTTOM or Gravity.START
            pillContent.layoutParams = lp
        }
        (menuContent.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = expandedWidthPx
            lp.height = expandedHeightPx
            lp.gravity = Gravity.BOTTOM or Gravity.START
            menuContent.layoutParams = lp
        }
        applyCardLayoutParams()
    }

    private fun applyCardLayoutParams() {
        val lp = (morphCard.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(expandedWidthPx, expandedHeightPx, Gravity.BOTTOM or Gravity.START)
        lp.width = expandedWidthPx
        lp.height = expandedHeightPx
        lp.gravity = Gravity.BOTTOM or Gravity.START
        lp.marginStart = baseMarginStartPx + insetStartPx
        lp.bottomMargin = baseMarginBottomPx + insetBottomPx
        morphCard.layoutParams = lp
    }

    fun hideImmediate() {
        morphAnimator?.cancel()
        morphAnimator = null
        visibilityAnimator?.cancel()
        visibilityAnimator = null
        isMenuExpanded = false
        isOverlayVisible = false
        morphProgress = 0f
        morphVelocity = 0f
        applyMorphFrame(0f)
        rootOverlay.alpha = 0f
        rootOverlay.visibility = View.GONE
    }

    fun cancelAnimations() {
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
    internal fun getRecyclerViewForTest(): RecyclerView = serverRecyclerView

    @VisibleForTesting
    internal fun getMorphWidthPxForTest(): Float = morphCard.morphRight - morphCard.morphLeft

    @VisibleForTesting
    internal fun getMorphHeightPxForTest(): Float = morphCard.morphBottom - morphCard.morphTop

    @VisibleForTesting
    internal fun getMorphCornerRadiusPxForTest(): Float = morphCard.morphRadius

    @VisibleForTesting
    internal fun getExpandedHeightCapPxForTest(): Int = expandedHeightPx

    /**
     * Hardware-clipped rounded container that draws its single [GradientDrawable] strictly inside
     * the live bottom-left morphed rectangle — zero per-frame relayout of parent/SurfaceView.
     */
    private inner class LiquidMorphCard(context: Context) : FrameLayout(context) {
        private val surfaceDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(COLOR_SURFACE)
            setStroke(dpInt(1.2f).coerceAtLeast(1), COLOR_STROKE_DEFAULT)
            cornerRadius = pillCornerPx
        }
        var morphLeft = 0f
            private set
        var morphTop = 0f
            private set
        var morphRight = pillWidthPx.toFloat()
            private set
        var morphBottom = expandedHeightPx.toFloat()
            private set
        var morphRadius = pillCornerPx
            private set

        init {
            setWillNotDraw(false)
        }

        fun setMorphBounds(widthPx: Float, heightPx: Float, radiusPx: Float) {
            val hostW = (layoutParams?.width ?: expandedWidthPx).coerceAtLeast(1)
            val hostH = (layoutParams?.height ?: expandedHeightPx).coerceAtLeast(1)
            morphLeft = 0f
            morphRight = widthPx.coerceIn(1f, hostW.toFloat())
            morphBottom = hostH.toFloat()
            morphTop = (hostH - heightPx).coerceIn(0f, (hostH - 1).toFloat())
            morphRadius = radiusPx.coerceAtLeast(0f)
            surfaceDrawable.cornerRadius = morphRadius
            surfaceDrawable.setBounds(
                morphLeft.roundToInt(),
                morphTop.roundToInt(),
                morphRight.roundToInt(),
                morphBottom.roundToInt()
            )
            invalidateOutline()
            invalidate()
        }

        fun updateStrokeState(focused: Boolean) {
            val strokeW = if (focused && !isMenuExpanded) dpInt(1.8f).coerceAtLeast(2) else dpInt(1.1f).coerceAtLeast(1)
            val strokeColor = when {
                isMenuExpanded -> COLOR_STROKE_MENU
                focused -> COLOR_GOLD_BRIGHT
                else -> COLOR_STROKE_DEFAULT
            }
            val bgColor = if (focused && !isMenuExpanded) COLOR_SURFACE_FOCUSED else COLOR_SURFACE
            surfaceDrawable.setColor(bgColor)
            surfaceDrawable.setStroke(strokeW, strokeColor)
            invalidate()
        }

        override fun draw(canvas: Canvas) {
            surfaceDrawable.setBounds(
                morphLeft.roundToInt(),
                morphTop.roundToInt(),
                morphRight.roundToInt(),
                morphBottom.roundToInt()
            )
            surfaceDrawable.draw(canvas)
            super.draw(canvas)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!isInsideLocalMorph(ev.x, ev.y)) return true
            return super.onInterceptTouchEvent(ev)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isInsideLocalMorph(event.x, event.y)) return false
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
        private val onRowKey: (Int, KeyEvent) -> Boolean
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
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpInt(48f)
                setPadding(dpInt(10f), dpInt(6f), dpInt(10f), dpInt(6f))
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    dpInt(48f)
                )
            }
            val icon = ImageView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(dpInt(18f), dpInt(18f)).apply {
                    marginEnd = dpInt(10f)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val textCol = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            val subtitle = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(COLOR_MUTED)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            textCol.addView(title)
            textCol.addView(subtitle)
            row.addView(icon)
            row.addView(textCol)
            return RowVH(row, icon, title, subtitle)
        }

        override fun onBindViewHolder(holder: RowVH, position: Int) {
            val spec = items[position]
            val selected = spec.stableKey == currentActiveKey
            holder.bind(spec, selected, onRowClicked, onRowKey)
        }

        inner class RowVH(
            private val row: LinearLayout,
            private val icon: ImageView,
            private val title: TextView,
            private val subtitle: TextView
        ) : RecyclerView.ViewHolder(row) {
            private val rowBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12f)
            }

            init {
                row.background = rowBg
            }

            fun bind(
                spec: MatchServerSpec,
                isSelected: Boolean,
                onClick: (MatchServerSpec) -> Unit,
                onKey: (Int, KeyEvent) -> Boolean
            ) {
                title.text = spec.displayName
                title.paint.isFakeBoldText = isSelected
                title.setTextColor(if (isSelected) COLOR_GOLD_BRIGHT else COLOR_CREAM)

                if (spec.categoryTitle.isNotBlank()) {
                    subtitle.text = spec.categoryTitle
                    subtitle.visibility = View.VISIBLE
                } else {
                    subtitle.visibility = View.GONE
                }

                icon.setImageResource(if (isSelected) R.drawable.ic_check_circle else R.drawable.ic_circle_outline)
                icon.imageTintList = ColorStateList.valueOf(if (isSelected) COLOR_GOLD else COLOR_MUTED)

                updateVisual(isSelected = isSelected, isFocused = row.hasFocus())
                row.setOnFocusChangeListener { _, hasFocus ->
                    updateVisual(isSelected = isSelected, isFocused = hasFocus)
                }
                row.setOnClickListener { onClick(spec) }
                row.setOnKeyListener { _, keyCode, event -> onKey(keyCode, event) }
            }

            private fun updateVisual(isSelected: Boolean, isFocused: Boolean) {
                when {
                    isFocused -> {
                        rowBg.setColor(COLOR_ROW_FOCUSED)
                        rowBg.setStroke(dpInt(1.2f).coerceAtLeast(1), COLOR_GOLD_BRIGHT)
                    }
                    isSelected -> {
                        rowBg.setColor(COLOR_ROW_SELECTED)
                        rowBg.setStroke(dpInt(1f).coerceAtLeast(1), COLOR_GOLD_BADGE_STROKE)
                    }
                    else -> {
                        rowBg.setColor(Color.TRANSPARENT)
                        rowBg.setStroke(0, Color.TRANSPARENT)
                    }
                }
            }
        }
    }

    companion object {
        private const val COLOR_SURFACE = 0xE6151411.toInt()
        private const val COLOR_SURFACE_FOCUSED = 0xF0231E12.toInt()
        private const val COLOR_STROKE_DEFAULT = 0x33F4F1EA
        private const val COLOR_STROKE_MENU = 0x42D4AF37
        private const val COLOR_GOLD = 0xFFD4AF37.toInt()
        private const val COLOR_GOLD_BRIGHT = 0xFFFFE27A.toInt()
        private const val COLOR_GOLD_BADGE_BG = 0x26D4AF37
        private const val COLOR_GOLD_BADGE_STROKE = 0x55D4AF37
        private const val COLOR_CREAM = 0xFFF4F1EA.toInt()
        private const val COLOR_CREAM_SOFT = 0xB8F4F1EA.toInt()
        private const val COLOR_MUTED = 0xFF9E9A8F.toInt()
        private const val COLOR_HAIRLINE = 0x1FF4F1EA
        private const val COLOR_ROW_SELECTED = 0x29D4AF37
        private const val COLOR_ROW_FOCUSED = 0xEB332915.toInt()
    }
}
