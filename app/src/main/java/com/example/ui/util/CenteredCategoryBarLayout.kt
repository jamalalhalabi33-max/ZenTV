package com.example.ui.util

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import com.example.R

/**
 * Single-pass ViewGroup for Favorite Category bars that keeps the category title centered
 * relative to the full card width across all languages (LTR, RTL, Arabic, English, BiDi)
 * while safely clamping so it never collides with the leading icon or trailing star/badge.
 */
class CenteredCategoryBarLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    private val gapIconPx = (12f * resources.displayMetrics.density).toInt()
    private val gapTitleEndPx = (10f * resources.displayMetrics.density).toInt()
    private val gapStarBadgePx = (8f * resources.displayMetrics.density).toInt()

    init {
        clipChildren = true
        clipToPadding = true
    }

    override fun generateDefaultLayoutParams(): LayoutParams =
        MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun generateLayoutParams(attrs: AttributeSet?): LayoutParams =
        MarginLayoutParams(context, attrs)

    override fun generateLayoutParams(p: LayoutParams?): LayoutParams =
        if (p is MarginLayoutParams) MarginLayoutParams(p) else MarginLayoutParams(p)

    override fun checkLayoutParams(p: LayoutParams?): Boolean = p is MarginLayoutParams

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)

        val ivIcon = findViewById<View?>(R.id.iv_category_icon)
        val tvTitle = findViewById<View?>(R.id.tv_category_name)
        val ivStar = findViewById<View?>(R.id.iv_category_fav_star)
        val tvBadge = findViewById<View?>(R.id.tv_category_count)

        val unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        ivIcon?.takeIf { it.visibility != GONE }?.let { measureChildDirect(it, unspec, unspec) }
        ivStar?.takeIf { it.visibility != GONE }?.let { measureChildDirect(it, unspec, unspec) }
        tvBadge?.takeIf { it.visibility != GONE }?.let { measureChildDirect(it, unspec, unspec) }

        val iconW = ivIcon?.takeIf { it.visibility != GONE }?.measuredWidth ?: 0
        val starW = ivStar?.takeIf { it.visibility != GONE }?.measuredWidth ?: 0
        val badgeW = tvBadge?.takeIf { it.visibility != GONE }?.measuredWidth ?: 0
        val rightW = starW + (if (starW > 0 && badgeW > 0) gapStarBadgePx else 0) + badgeW

        val leadingTaken = if (iconW > 0) iconW + gapIconPx else 0
        val trailingTaken = if (rightW > 0) rightW + gapTitleEndPx else 0

        if (tvTitle != null && tvTitle.visibility != GONE) {
            if (widthMode == MeasureSpec.UNSPECIFIED) {
                measureChildDirect(tvTitle, unspec, unspec)
            } else {
                val maxTitleW = (widthSize - paddingLeft - paddingRight - leadingTaken - trailingTaken)
                    .coerceAtLeast(1)
                val titleWSpec = MeasureSpec.makeMeasureSpec(maxTitleW, MeasureSpec.AT_MOST)
                val titleHSpec = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
                    val maxH = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom)
                        .coerceAtLeast(1)
                    MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                } else {
                    unspec
                }
                measureChildDirect(tvTitle, titleWSpec, titleHSpec)
            }
        }

        val titleW = tvTitle?.takeIf { it.visibility != GONE }?.measuredWidth ?: 0
        val desiredW = maxOf(
            suggestedMinimumWidth,
            paddingLeft + paddingRight + leadingTaken + titleW + trailingTaken
        )

        val contentH = maxOf(
            ivIcon?.takeIf { it.visibility != GONE }?.measuredHeight ?: 0,
            tvTitle?.takeIf { it.visibility != GONE }?.measuredHeight ?: 0,
            ivStar?.takeIf { it.visibility != GONE }?.measuredHeight ?: 0,
            tvBadge?.takeIf { it.visibility != GONE }?.measuredHeight ?: 0
        )
        val desiredH = maxOf(suggestedMinimumHeight, paddingTop + paddingBottom + contentH)

        val measuredW = when {
            widthMode == MeasureSpec.EXACTLY -> widthSize
            layoutParams?.width == LayoutParams.MATCH_PARENT && widthMode != MeasureSpec.UNSPECIFIED -> widthSize
            else -> resolveSize(desiredW, widthMeasureSpec)
        }
        val fixedLpH = layoutParams?.height ?: LayoutParams.WRAP_CONTENT
        val measuredH = when {
            MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            fixedLpH > 0 -> fixedLpH
            else -> resolveSize(desiredH, heightMeasureSpec)
        }
        setMeasuredDimension(measuredW, measuredH)
    }

    private fun measureChildDirect(child: View, widthSpec: Int, heightSpec: Int) {
        val lp = child.layoutParams
        val childWSpec = getChildMeasureSpec(widthSpec, 0, lp.width)
        val childHSpec = getChildMeasureSpec(heightSpec, 0, lp.height)
        child.measure(childWSpec, childHSpec)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val innerTop = paddingTop
        val innerAvailH = (h - paddingTop - paddingBottom).coerceAtLeast(0)

        fun centerY(childH: Int): Int = innerTop + ((innerAvailH - childH) / 2)

        val ivIcon = findViewById<View?>(R.id.iv_category_icon)?.takeIf { it.visibility != GONE }
        val tvTitle = findViewById<View?>(R.id.tv_category_name)?.takeIf { it.visibility != GONE }
        val ivStar = findViewById<View?>(R.id.iv_category_fav_star)?.takeIf { it.visibility != GONE }
        val tvBadge = findViewById<View?>(R.id.tv_category_count)?.takeIf { it.visibility != GONE }

        val iconW = ivIcon?.measuredWidth ?: 0
        val starW = ivStar?.measuredWidth ?: 0
        val badgeW = tvBadge?.measuredWidth ?: 0
        val rightW = starW + (if (starW > 0 && badgeW > 0) gapStarBadgePx else 0) + badgeW

        val slotLeft: Int
        val slotRight: Int

        if (!rtl) {
            if (ivIcon != null) {
                val top = centerY(ivIcon.measuredHeight)
                ivIcon.layout(paddingLeft, top, paddingLeft + iconW, top + ivIcon.measuredHeight)
                slotLeft = paddingLeft + iconW + gapIconPx
            } else {
                slotLeft = paddingLeft
            }

            var endCursor = w - paddingRight
            if (tvBadge != null) {
                val top = centerY(tvBadge.measuredHeight)
                tvBadge.layout(endCursor - badgeW, top, endCursor, top + tvBadge.measuredHeight)
                endCursor -= badgeW
            }
            if (ivStar != null) {
                if (tvBadge != null) endCursor -= gapStarBadgePx
                val top = centerY(ivStar.measuredHeight)
                ivStar.layout(endCursor - starW, top, endCursor, top + ivStar.measuredHeight)
            }
            slotRight = if (rightW > 0) {
                (w - paddingRight - rightW - gapTitleEndPx).coerceAtLeast(slotLeft)
            } else {
                (w - paddingRight).coerceAtLeast(slotLeft)
            }
        } else {
            if (ivIcon != null) {
                val iconRight = w - paddingRight
                val top = centerY(ivIcon.measuredHeight)
                ivIcon.layout(iconRight - iconW, top, iconRight, top + ivIcon.measuredHeight)
                slotRight = (iconRight - iconW - gapIconPx).coerceAtLeast(paddingLeft)
            } else {
                slotRight = (w - paddingRight).coerceAtLeast(paddingLeft)
            }

            var startCursor = paddingLeft
            if (tvBadge != null) {
                val top = centerY(tvBadge.measuredHeight)
                tvBadge.layout(startCursor, top, startCursor + badgeW, top + tvBadge.measuredHeight)
                startCursor += badgeW
            }
            if (ivStar != null) {
                if (tvBadge != null) startCursor += gapStarBadgePx
                val top = centerY(ivStar.measuredHeight)
                ivStar.layout(startCursor, top, startCursor + starW, top + ivStar.measuredHeight)
            }
            slotLeft = if (rightW > 0) {
                (paddingLeft + rightW + gapTitleEndPx).coerceAtMost(slotRight)
            } else {
                paddingLeft.coerceAtMost(slotRight)
            }
        }

        if (tvTitle != null) {
            val titleW = tvTitle.measuredWidth
            val idealLeft = (w - titleW) / 2
            val maxLeft = (slotRight - titleW).coerceAtLeast(slotLeft)
            val titleLeft = idealLeft.coerceIn(slotLeft, maxLeft)
            val titleRight = (titleLeft + titleW).coerceAtMost(slotRight)
            val top = centerY(tvTitle.measuredHeight)
            tvTitle.layout(titleLeft, top, titleRight, top + tvTitle.measuredHeight)
        }
    }
}
