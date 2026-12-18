package com.example.ui.util

import android.content.Context
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * TV-hardened GridLayoutManager:
 * - Allows natural vertical/horizontal scrolling inside the RecyclerView (even across 40k items).
 * - Blocks UP / DOWN / RIGHT from ever escaping to the sidebar or search bar.
 * - Pressing LEFT from the leftmost column (spanIndex == 0) always returns focus to the active sidebar tab.
 * - Pads focus scroll rects so adjacent row borders do not peek as hairline slivers at viewport edges.
 */
class TvGridLayoutManager(
    context: Context,
    spanCount: Int,
    private val sidebarTargetProvider: () -> View?,
    private val topBarTargetProvider: (() -> View?)? = null,
    private val isPositionFocusable: ((Int) -> Boolean)? = null,
    edgePaddingDp: Int = 14
) : GridLayoutManager(context, spanCount) {

    private val edgePaddingPx = (edgePaddingDp * context.resources.displayMetrics.density).toInt()
    private var hostRv: RecyclerView? = null

    init {
        isItemPrefetchEnabled = true
        initialPrefetchItemCount = 6
    }

    override fun onAttachedToWindow(view: RecyclerView) {
        super.onAttachedToWindow(view)
        hostRv = view
    }

    override fun onDetachedFromWindow(view: RecyclerView, recycler: RecyclerView.Recycler) {
        if (hostRv === view) hostRv = null
        super.onDetachedFromWindow(view, recycler)
    }

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: View,
        rect: Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean
    ): Boolean {
        return TvFocusScrollHelper.scrollChildIntoViewSync(
            layoutManager = this,
            parent = parent,
            child = child,
            edgePaddingPx = edgePaddingPx
        )
    }

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        val itemView = findContainingItemView(focused) ?: return focused
        val pos = getPosition(itemView)
        if (pos == RecyclerView.NO_POSITION) return focused

        val spanIndex = spanSizeLookup.getSpanIndex(pos, spanCount)
        val currentGroup = spanSizeLookup.getSpanGroupIndex(pos, spanCount)

        return when (direction) {
            View.FOCUS_LEFT -> {
                if (focused !== itemView) {
                    return itemView
                }
                if (spanIndex == 0) {
                    return sidebarTargetProvider() ?: focused
                }
                var scan = pos - 1
                while (scan >= 0) {
                    if (spanSizeLookup.getSpanGroupIndex(scan, spanCount) != currentGroup) break
                    if (isPositionFocusable?.invoke(scan) != false) {
                        val target = findViewByPosition(scan)?.let { findLastFocusableInItem(it) }
                        if (target != null) return target
                    }
                    scan--
                }
                sidebarTargetProvider() ?: focused
            }

            View.FOCUS_RIGHT -> {
                val innerRight = findNextFocusableChildRight(itemView, focused)
                if (innerRight != null) {
                    return innerRight
                }
                var scan = pos + 1
                while (scan < itemCount) {
                    if (spanSizeLookup.getSpanGroupIndex(scan, spanCount) != currentGroup) break
                    if (isPositionFocusable?.invoke(scan) != false) {
                        val target = findViewByPosition(scan)?.let { findFocusableInItem(it) }
                        if (target != null) return target
                    }
                    scan++
                }
                focused
            }

            View.FOCUS_DOWN, View.FOCUS_UP -> {
                resolveVerticalFocus(focused, itemView, pos, currentGroup, spanIndex, direction)
            }

            else -> focused
        }
    }

    private fun resolveVerticalFocus(
        focused: View,
        itemView: View,
        pos: Int,
        currentGroup: Int,
        currentSpanIndex: Int,
        direction: Int
    ): View {
        val step = if (direction == View.FOCUS_DOWN) 1 else -1
        val rv = hostRv ?: (itemView.parent as? RecyclerView)
        var searchFromPos = pos
        var searchFromGroup = currentGroup
        var hops = 0

        while (hops < 8) {
            hops++
            var targetGroup = -1
            var bestPos = RecyclerView.NO_POSITION
            var bestDist = Int.MAX_VALUE
            var scan = searchFromPos + step

            while (scan in 0 until itemCount) {
                val g = spanSizeLookup.getSpanGroupIndex(scan, spanCount)
                if (g == searchFromGroup) {
                    scan += step
                    continue
                }
                if (targetGroup != -1 && g != targetGroup) break

                val attached = findViewByPosition(scan)
                val focusableKnown = isPositionFocusable?.invoke(scan)
                val eligible = when {
                    focusableKnown == false -> false
                    attached != null -> findFocusableInItem(attached) != null
                    else -> true
                }
                if (eligible) {
                    if (targetGroup == -1) targetGroup = g
                    val spanIdx = spanSizeLookup.getSpanIndex(scan, spanCount)
                    val spanSize = spanSizeLookup.getSpanSize(scan)
                    val dist = when {
                        currentSpanIndex in spanIdx until (spanIdx + spanSize) -> 0
                        currentSpanIndex < spanIdx -> spanIdx - currentSpanIndex
                        else -> currentSpanIndex - (spanIdx + spanSize - 1)
                    }
                    if (dist < bestDist) {
                        bestDist = dist
                        bestPos = scan
                    }
                }
                scan += step
            }

            if (bestPos == RecyclerView.NO_POSITION) {
                break
            }

            if (findViewByPosition(bestPos) == null && rv != null && !rv.isComputingLayout && !rv.isInLayout) {
                val approxRowPx = (itemView.height + edgePaddingPx * 2).coerceAtLeast(edgePaddingPx * 4)
                val scrollStep = approxRowPx * step
                var scrollTries = 0
                while (findViewByPosition(bestPos) == null && scrollTries < 4 && !rv.isComputingLayout) {
                    val canScroll = if (step > 0) rv.canScrollVertically(1) else rv.canScrollVertically(-1)
                    if (!canScroll) break
                    rv.stopScroll()
                    rv.scrollBy(0, scrollStep)
                    scrollTries++
                }
            }

            val candidateView = findViewByPosition(bestPos)
            val focusTarget = candidateView?.let { findFocusableInItem(it) }
            if (focusTarget != null) {
                if (rv != null) {
                    TvFocusScrollHelper.scrollChildIntoViewSync(this, rv, candidateView, edgePaddingPx)
                }
                return focusTarget
            }

            // Target row turned out unfocusable after binding/measuring (e.g. a section header); keep advancing
            searchFromPos = bestPos
            searchFromGroup = targetGroup
        }

        if (direction == View.FOCUS_UP) {
            val topTarget = topBarTargetProvider?.invoke()
            if (topTarget != null && topTarget.visibility == View.VISIBLE && topTarget.isFocusable) {
                return topTarget
            }
        }
        return focused
    }

    override fun onFocusSearchFailed(
        focused: View,
        focusDirection: Int,
        recycler: RecyclerView.Recycler,
        state: RecyclerView.State
    ): View? {
        val itemView = findContainingItemView(focused) ?: return focused
        val pos = getPosition(itemView)

        if (focusDirection == View.FOCUS_LEFT) {
            if (pos != RecyclerView.NO_POSITION && spanSizeLookup.getSpanIndex(pos, spanCount) == 0) {
                return sidebarTargetProvider() ?: focused
            }
            return focused
        }

        if (focusDirection == View.FOCUS_UP &&
            (pos == RecyclerView.NO_POSITION || spanSizeLookup.getSpanGroupIndex(pos, spanCount) == 0)
        ) {
            val topTarget = topBarTargetProvider?.invoke()
            if (topTarget != null && topTarget.visibility == View.VISIBLE && topTarget.isFocusable) {
                return topTarget
            }
            return focused
        }

        val next = super.onFocusSearchFailed(focused, focusDirection, recycler, state)
        if (next != null) {
            val nextItem = findContainingItemView(next)
            if (nextItem != null && (next.isFocusable || hasFocusableChild(nextItem))) {
                return next
            }
        }

        if (pos != RecyclerView.NO_POSITION && (focusDirection == View.FOCUS_DOWN || focusDirection == View.FOCUS_UP)) {
            val currentGroup = spanSizeLookup.getSpanGroupIndex(pos, spanCount)
            val currentSpanIndex = spanSizeLookup.getSpanIndex(pos, spanCount)
            return resolveVerticalFocus(focused, itemView, pos, currentGroup, currentSpanIndex, focusDirection)
        }

        return focused
    }

    private fun hasFocusableChild(root: View): Boolean = findFocusableInItem(root) != null

    private fun findFocusableInItem(item: View): View? {
        if (item.visibility != View.VISIBLE) return null
        if (item.isFocusable) return item
        if (item is android.view.ViewGroup) {
            for (i in 0 until item.childCount) {
                val found = findFocusableInItem(item.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun findLastFocusableInItem(item: View): View? {
        if (item.visibility != View.VISIBLE) return null
        if (item is android.view.ViewGroup) {
            for (i in item.childCount - 1 downTo 0) {
                val found = findLastFocusableInItem(item.getChildAt(i))
                if (found != null) return found
            }
        }
        return if (item.isFocusable) item else null
    }

    private fun findNextFocusableChildRight(root: View, current: View): View? {
        if (root !is android.view.ViewGroup) return null
        var seenCurrent = (current === root)
        fun walk(node: View): View? {
            if (node.visibility != View.VISIBLE) return null
            if (node !== root && node.isFocusable) {
                if (seenCurrent) return node
                if (node === current) seenCurrent = true
            }
            if (node is android.view.ViewGroup) {
                for (i in 0 until node.childCount) {
                    val found = walk(node.getChildAt(i))
                    if (found != null) return found
                }
            }
            return null
        }
        return walk(root)
    }
}

/**
 * TV-hardened single-column LinearLayoutManager for player/settings list:
 * Keeps UP/DOWN/RIGHT inside the list, maps LEFT directly to the active sidebar tab,
 * skips unfocusable headers, and scrolls synchronously so fast DPAD presses never stall or escape.
 */
class TvLinearLayoutManager(
    context: Context,
    private val sidebarTargetProvider: () -> View?,
    private val topBarTargetProvider: (() -> View?)? = null,
    private val isPositionFocusable: ((Int) -> Boolean)? = null
) : LinearLayoutManager(context) {

    private val edgePaddingPx = (14 * context.resources.displayMetrics.density).toInt()
    private var hostRv: RecyclerView? = null

    override fun onAttachedToWindow(view: RecyclerView) {
        super.onAttachedToWindow(view)
        hostRv = view
    }

    override fun onDetachedFromWindow(view: RecyclerView, recycler: RecyclerView.Recycler) {
        if (hostRv === view) hostRv = null
        super.onDetachedFromWindow(view, recycler)
    }

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: View,
        rect: Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean
    ): Boolean {
        var scrolled = TvFocusScrollHelper.scrollChildIntoViewSync(
            layoutManager = this,
            parent = parent,
            child = child,
            edgePaddingPx = edgePaddingPx
        )
        val childItem = findContainingItemView(child) ?: child
        val childPos = getPosition(childItem)
        if (childPos != RecyclerView.NO_POSITION) {
            if (isFirstFocusablePosition(childPos)) {
                scrolled = ensureHeaderAtTopVisible(parent, childItem) || scrolled
            } else if (isLastFocusablePosition(childPos)) {
                scrolled = ensureFooterAtBottomVisible(parent, childItem) || scrolled
            }
        }
        return scrolled
    }

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        val itemView = findContainingItemView(focused) ?: return focused
        val pos = getPosition(itemView)
        if (pos == RecyclerView.NO_POSITION) return focused

        return when (direction) {
            View.FOCUS_LEFT -> sidebarTargetProvider() ?: focused
            View.FOCUS_RIGHT -> focused
            View.FOCUS_DOWN, View.FOCUS_UP -> resolveVerticalFocus(focused, itemView, pos, direction)
            else -> focused
        }
    }

    private fun isPositionEligible(pos: Int): Boolean {
        if (pos !in 0 until itemCount) return false
        val focusableKnown = isPositionFocusable?.invoke(pos)
        if (focusableKnown != null) return focusableKnown
        val attached = findViewByPosition(pos)
        return attached == null || findFocusableInItem(attached) != null
    }

    private fun isFirstFocusablePosition(pos: Int): Boolean {
        for (i in 0 until pos) {
            if (isPositionEligible(i)) return false
        }
        return true
    }

    private fun isLastFocusablePosition(pos: Int): Boolean {
        for (i in (pos + 1) until itemCount) {
            if (isPositionEligible(i)) return false
        }
        return true
    }

    private fun ensureHeaderAtTopVisible(rv: RecyclerView, focusRowView: View): Boolean {
        if (itemCount <= 0 || rv.height <= 0 || rv.isComputingLayout || rv.isInLayout) return false
        var didScroll = false
        var header = findViewByPosition(0)
        var tries = 0
        while (header == null && tries < 3 && rv.canScrollVertically(-1) && !rv.isComputingLayout) {
            val stepPx = (focusRowView.height + edgePaddingPx * 2).coerceAtLeast(edgePaddingPx * 4)
            rv.stopScroll()
            rv.scrollBy(0, -stepPx)
            didScroll = true
            header = findViewByPosition(0)
            tries++
        }
        header?.let { h ->
            val dy = getDecoratedTop(h) - rv.paddingTop
            if (dy < 0 && !rv.isComputingLayout) {
                val rvBottom = rv.height - rv.paddingBottom
                val maxSafeShiftDown = (rvBottom - getDecoratedBottom(focusRowView)).coerceAtLeast(0)
                val shiftDown = minOf(-dy, maxSafeShiftDown)
                if (shiftDown > 0) {
                    rv.stopScroll()
                    rv.scrollBy(0, -shiftDown)
                    didScroll = true
                }
            }
        }
        return didScroll
    }

    private fun ensureFooterAtBottomVisible(rv: RecyclerView, focusRowView: View): Boolean {
        if (itemCount <= 0 || rv.height <= 0 || rv.isComputingLayout || rv.isInLayout) return false
        var didScroll = false
        val lastPos = itemCount - 1
        var footer = findViewByPosition(lastPos)
        var tries = 0
        while (footer == null && tries < 3 && rv.canScrollVertically(1) && !rv.isComputingLayout) {
            val stepPx = (focusRowView.height + edgePaddingPx * 2).coerceAtLeast(edgePaddingPx * 4)
            rv.stopScroll()
            rv.scrollBy(0, stepPx)
            didScroll = true
            footer = findViewByPosition(lastPos)
            tries++
        }
        footer?.let { f ->
            val rvBottom = rv.height - rv.paddingBottom
            val dy = getDecoratedBottom(f) - rvBottom
            if (dy > 0 && !rv.isComputingLayout) {
                val maxSafeShiftUp = (getDecoratedTop(focusRowView) - rv.paddingTop).coerceAtLeast(0)
                val applied = minOf(dy, maxSafeShiftUp)
                if (applied > 0) {
                    rv.stopScroll()
                    rv.scrollBy(0, applied)
                    didScroll = true
                }
            }
        }
        return didScroll
    }

    private fun resolveVerticalFocus(
        focused: View,
        itemView: View,
        pos: Int,
        direction: Int
    ): View {
        val step = if (direction == View.FOCUS_DOWN) 1 else -1
        val rv = hostRv ?: (itemView.parent as? RecyclerView)
        var scan = pos + step

        while (scan in 0 until itemCount) {
            val attached = findViewByPosition(scan)
            val focusableKnown = isPositionFocusable?.invoke(scan)
            val eligible = when {
                focusableKnown == false -> false
                attached != null -> findFocusableInItem(attached) != null
                else -> true
            }
            if (eligible) {
                if (findViewByPosition(scan) == null && rv != null && !rv.isComputingLayout && !rv.isInLayout) {
                    val approxRowPx = (itemView.height + edgePaddingPx * 2).coerceAtLeast(edgePaddingPx * 4)
                    val scrollStep = approxRowPx * step
                    var scrollTries = 0
                    while (findViewByPosition(scan) == null && scrollTries < 4 && !rv.isComputingLayout) {
                        val canScroll = if (step > 0) rv.canScrollVertically(1) else rv.canScrollVertically(-1)
                        if (!canScroll) break
                        rv.stopScroll()
                        rv.scrollBy(0, scrollStep)
                        scrollTries++
                    }
                }
                val candidateView = findViewByPosition(scan)
                val target = candidateView?.let { findFocusableInItem(it) }
                if (target != null) {
                    if (rv != null) {
                        TvFocusScrollHelper.scrollChildIntoViewSync(this, rv, candidateView, edgePaddingPx)
                        if (direction == View.FOCUS_UP && isFirstFocusablePosition(scan)) {
                            ensureHeaderAtTopVisible(rv, candidateView)
                        } else if (direction == View.FOCUS_DOWN && isLastFocusablePosition(scan)) {
                            ensureFooterAtBottomVisible(rv, candidateView)
                        }
                    }
                    return target
                }
            }
            scan += step
        }

        if (rv != null) {
            if (direction == View.FOCUS_UP && isFirstFocusablePosition(pos)) {
                ensureHeaderAtTopVisible(rv, itemView)
            } else if (direction == View.FOCUS_DOWN && isLastFocusablePosition(pos)) {
                ensureFooterAtBottomVisible(rv, itemView)
            }
        }

        if (direction == View.FOCUS_UP) {
            val topTarget = topBarTargetProvider?.invoke()
            if (topTarget != null && topTarget.visibility == View.VISIBLE && topTarget.isFocusable) {
                return topTarget
            }
        }
        return focused
    }

    private fun findFocusableInItem(item: View): View? {
        if (item.visibility != View.VISIBLE) return null
        if (item.isFocusable) return item
        if (item is android.view.ViewGroup) {
            for (i in 0 until item.childCount) {
                val found = findFocusableInItem(item.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    override fun onFocusSearchFailed(
        focused: View,
        focusDirection: Int,
        recycler: RecyclerView.Recycler,
        state: RecyclerView.State
    ): View? {
        if (focusDirection == View.FOCUS_LEFT) {
            return sidebarTargetProvider() ?: focused
        }
        val itemView = findContainingItemView(focused) ?: return focused
        val pos = getPosition(itemView)
        if (pos != RecyclerView.NO_POSITION &&
            (focusDirection == View.FOCUS_DOWN || focusDirection == View.FOCUS_UP)
        ) {
            return resolveVerticalFocus(focused, itemView, pos, focusDirection)
        }
        return focused
    }
}

internal object TvFocusScrollHelper {
    fun scrollChildIntoViewSync(
        layoutManager: RecyclerView.LayoutManager,
        parent: RecyclerView,
        child: View,
        edgePaddingPx: Int
    ): Boolean {
        val parentWidth = parent.width
        val parentHeight = parent.height
        if (parentWidth <= 0 || parentHeight <= 0) return false

        val parentTop = parent.paddingTop
        val parentBottom = parentHeight - parent.paddingBottom
        val parentLeft = parent.paddingLeft
        val parentRight = parentWidth - parent.paddingRight
        val availHeight = (parentBottom - parentTop).coerceAtLeast(1)
        val availWidth = (parentRight - parentLeft).coerceAtLeast(1)

        val hasRvLp = child.layoutParams is RecyclerView.LayoutParams
        val childTop = if (hasRvLp) layoutManager.getDecoratedTop(child) else child.top
        val childBottom = if (hasRvLp) layoutManager.getDecoratedBottom(child) else child.bottom
        val childLeft = if (hasRvLp) layoutManager.getDecoratedLeft(child) else child.left
        val childRight = if (hasRvLp) layoutManager.getDecoratedRight(child) else child.right

        val dy = if (layoutManager.canScrollVertically()) {
            val childHeight = (childBottom - childTop).coerceAtLeast(0)
            val safePad = if (childHeight < availHeight) {
                edgePaddingPx.coerceAtMost(((availHeight - childHeight) / 2).coerceAtLeast(0))
            } else {
                0
            }
            val offScreenAbove = childTop - safePad - parentTop
            val offScreenBelow = childBottom + safePad - parentBottom
            when {
                childHeight >= availHeight -> {
                    if (offScreenAbove < 0) offScreenAbove else if (offScreenBelow > 0) offScreenBelow else 0
                }
                offScreenBelow > 0 -> offScreenBelow
                offScreenAbove < 0 -> offScreenAbove
                else -> 0
            }
        } else {
            0
        }

        val dx = if (layoutManager.canScrollHorizontally()) {
            val childWidth = (childRight - childLeft).coerceAtLeast(0)
            val safePad = if (childWidth < availWidth) {
                edgePaddingPx.coerceAtMost(((availWidth - childWidth) / 2).coerceAtLeast(0))
            } else {
                0
            }
            val offScreenLeft = childLeft - safePad - parentLeft
            val offScreenRight = childRight + safePad - parentRight
            when {
                childWidth >= availWidth -> {
                    if (offScreenLeft < 0) offScreenLeft else if (offScreenRight > 0) offScreenRight else 0
                }
                offScreenRight > 0 -> offScreenRight
                offScreenLeft < 0 -> offScreenLeft
                else -> 0
            }
        } else {
            0
        }

        if (dx != 0 || dy != 0) {
            if (!parent.isComputingLayout) {
                parent.stopScroll()
                parent.scrollBy(dx, dy)
            } else {
                parent.post {
                    if (parent.isAttachedToWindow) {
                        parent.stopScroll()
                        parent.scrollBy(dx, dy)
                    }
                }
            }
            return true
        }
        return false
    }
}
