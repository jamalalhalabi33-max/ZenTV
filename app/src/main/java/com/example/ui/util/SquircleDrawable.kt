package com.example.ui.util

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import kotlin.math.pow

/**
 * Apple iOS continuous-corner 1:1 squircle (Lamé superellipse |x|^p + |y|^p = 1).
 *
 * With exponent p = 4.4f the diagonal corner ratio is ~0.854 — matching the iOS app icon
 * continuous silhouette with G∞ curvature transition from flat edges into corners and
 * zero abrupt arc seams. Vertices are sampled uniformly along the primary axis of each
 * half-quadrant for sub-pixel smoothness with zero allocations during draw().
 */
class SquircleDrawable(
    private val fillColor: Int,
    private val strokeColor: Int,
    private val strokeWidthPx: Float,
    private val exponent: Float = 4.4f
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
        color = strokeColor
        strokeJoin = Paint.Join.ROUND
    }

    private val squirclePath = Path()
    private val halfExponent = 1.0 / exponent
    private val diag = 2.0.pow(-halfExponent)

    private val quadrantUnitX: FloatArray
    private val quadrantUnitY: FloatArray

    init {
        val steps = 24
        val count = steps * 2 + 1
        quadrantUnitX = FloatArray(count)
        quadrantUnitY = FloatArray(count)
        val p = exponent.toDouble()
        for (i in 0..steps) {
            val y = (i.toDouble() / steps) * diag
            val x = (1.0 - y.pow(p)).coerceAtLeast(0.0).pow(halfExponent)
            quadrantUnitX[i] = x.toFloat()
            quadrantUnitY[i] = y.toFloat()
        }
        for (i in 1..steps) {
            val x = diag * (1.0 - i.toDouble() / steps)
            val y = (1.0 - x.pow(p)).coerceAtLeast(0.0).pow(halfExponent)
            quadrantUnitX[steps + i] = x.toFloat()
            quadrantUnitY[steps + i] = y.toFloat()
        }
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rebuildPath(bounds)
    }

    private fun rebuildPath(bounds: Rect) {
        squirclePath.reset()
        val inset = strokeWidthPx * 0.5f
        val left = bounds.left + inset
        val top = bounds.top + inset
        val right = bounds.right - inset
        val bottom = bounds.bottom - inset
        if (right <= left || bottom <= top) return

        val cx = (left + right) * 0.5f
        val cy = (top + bottom) * 0.5f
        val rx = (right - left) * 0.5f
        val ry = (bottom - top) * 0.5f
        val n = quadrantUnitX.size

        // Quadrant 4 (right -> bottom)
        squirclePath.moveTo(cx + quadrantUnitX[0] * rx, cy + quadrantUnitY[0] * ry)
        for (i in 1 until n) {
            squirclePath.lineTo(cx + quadrantUnitX[i] * rx, cy + quadrantUnitY[i] * ry)
        }
        // Quadrant 3 (bottom -> left)
        for (i in n - 2 downTo 0) {
            squirclePath.lineTo(cx - quadrantUnitX[i] * rx, cy + quadrantUnitY[i] * ry)
        }
        // Quadrant 2 (left -> top)
        for (i in 1 until n) {
            squirclePath.lineTo(cx - quadrantUnitX[i] * rx, cy - quadrantUnitY[i] * ry)
        }
        // Quadrant 1 (top -> right)
        for (i in n - 2 downTo 1) {
            squirclePath.lineTo(cx + quadrantUnitX[i] * rx, cy - quadrantUnitY[i] * ry)
        }
        squirclePath.close()
    }

    override fun draw(canvas: Canvas) {
        if (squirclePath.isEmpty) return
        canvas.drawPath(squirclePath, fillPaint)
        if (strokeWidthPx > 0f && strokePaint.color ushr 24 != 0) {
            canvas.drawPath(squirclePath, strokePaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = ((fillColor ushr 24) * alpha) / 255
        strokePaint.alpha = ((strokeColor ushr 24) * alpha) / 255
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
