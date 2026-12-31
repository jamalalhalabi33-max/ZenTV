package com.example.ui.view

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.widget.ViewFlipper

/**
 * Lightweight ViewFlipper that clips descendants strictly at the top viewport edge (y >= 0)
 * while leaving horizontal and bottom bounds open.
 *
 * Prevents scrolled cards from ever bleeding over content_top_bar (back pill / title) in
 * portrait, landscape, and TV without allocating offscreen layers or razor-slicing horizontal
 * tab glides, drill animations, focus enlargement, or bottom floating-dock scroll-under.
 */
class ZenTopClipViewFlipper @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ViewFlipper(context, attrs) {

    private val bottomBleedPx: Int = (context.resources.displayMetrics.density * 24f).toInt()
    private val minSideBleedPx: Int = (context.resources.displayMetrics.density * 200f).toInt()

    override fun dispatchDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) {
            super.dispatchDraw(canvas)
            return
        }
        val bleedX = if (w > minSideBleedPx) w else minSideBleedPx
        val saveCount = canvas.save()
        canvas.clipRect(-bleedX, 0, w + bleedX, h + bottomBleedPx)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(saveCount)
    }
}
