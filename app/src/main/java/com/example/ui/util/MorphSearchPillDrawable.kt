package com.example.ui.util

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * Allocation-free rounded-rectangle background drawable that morphs continuously
 * between the mobile search toggle square and the expanded search pill.
 *
 * Unlike View.scaleX (which distorts corner radii into stretched ovals and smears strokes),
 * drawing directly with crisp bounds keeps the 12dp corner radius and 1dp stroke optically
 * uniform on every single frame — with zero blur, zero glass, and zero requestLayout() churn.
 */
class MorphSearchPillDrawable(
    fillColor: Int,
    strokeColor: Int,
    strokeWidthPx: Float,
    private val cornerRadiusPx: Float
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = strokeColor
        strokeWidth = strokeWidthPx
    }

    private val halfStroke = strokeWidthPx * 0.5f
    private val drawRect = RectF()
    private var morphLeft = 0f
    private var morphTop = 0f
    private var morphRight = 0f
    private var morphBottom = 0f
    private var hasExplicitBounds = false

    fun setMorphBounds(left: Float, top: Float, right: Float, bottom: Float) {
        if (hasExplicitBounds &&
            morphLeft == left &&
            morphTop == top &&
            morphRight == right &&
            morphBottom == bottom
        ) {
            return
        }
        morphLeft = left
        morphTop = top
        morphRight = right
        morphBottom = bottom
        hasExplicitBounds = true
        invalidateSelf()
    }

    fun setStrokeColor(color: Int) {
        if (strokePaint.color != color) {
            strokePaint.color = color
            invalidateSelf()
        }
    }

    fun setFillColor(color: Int) {
        if (fillPaint.color != color) {
            fillPaint.color = color
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        val l: Float
        val t: Float
        val r: Float
        val b: Float
        if (hasExplicitBounds) {
            l = morphLeft
            t = morphTop
            r = morphRight
            b = morphBottom
        } else {
            val vb = bounds
            l = vb.left.toFloat()
            t = vb.top.toFloat()
            r = vb.right.toFloat()
            b = vb.bottom.toFloat()
        }

        val w = r - l
        val h = b - t
        if (w <= 0f || h <= 0f) return

        // Inset by half the stroke width so the border matches XML <shape> alignment subpixel-for-subpixel
        drawRect.set(
            l + halfStroke,
            t + halfStroke,
            r - halfStroke,
            b - halfStroke
        )
        val innerW = drawRect.width()
        val innerH = drawRect.height()
        if (innerW <= 0f || innerH <= 0f) return

        val maxRadius = (if (innerW < innerH) innerW else innerH) * 0.5f
        val radius = if (cornerRadiusPx < maxRadius) cornerRadiusPx else maxRadius

        canvas.drawRoundRect(drawRect, radius, radius, fillPaint)
        if (strokePaint.strokeWidth > 0f) {
            canvas.drawRoundRect(drawRect, radius, radius, strokePaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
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
