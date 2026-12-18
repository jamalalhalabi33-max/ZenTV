package com.example.ui.util

import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import com.example.R
import com.example.ui.FavoriteCategoryPalette
import kotlin.math.min

/**
 * Adaptive 1:1 Apple continuous-corner squircle layout for Favorite Channel cards:
 * - Dynamically adapts its width & height to the channel logo's intrinsic aspect ratio up to 108dp x 108dp
 * - Clips the channel logo strictly to the Apple continuous squircle curve (`CALayerCornerCurve.continuous`)
 * - Draws an Apple squircle dark background fill and crisp outer border
 */
class AdaptiveSquircleLogoLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val maxDimensionPx = (108f * density).toInt()
    private val minDimensionPx = (48f * density).toInt()
    private val strokeWidthPx = 1.2f * density

    private val clipPath = Path()
    private val strokePath = Path()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF24221E.toInt()
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF3D3830.toInt()
        strokeWidth = strokeWidthPx
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    init {
        setWillNotDraw(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    if (width <= 0 || height <= 0) return
                    val fallbackRadius = min(width, height) * 0.2237f
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !clipPath.isEmpty) {
                            outline.setPath(clipPath)
                        } else {
                            outline.setRoundRect(0, 0, view.width, view.height, fallbackRadius)
                        }
                    } catch (_: Throwable) {
                        outline.setRoundRect(0, 0, view.width, view.height, fallbackRadius)
                    }
                }
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val heightSize = MeasureSpec.getSize(heightMeasureSpec)

        val maxAllowedW = if (widthMode != MeasureSpec.UNSPECIFIED && widthSize > 0) {
            widthSize
        } else {
            maxDimensionPx
        }
        val maxAllowedH = if (heightMode != MeasureSpec.UNSPECIFIED && heightSize > 0) {
            heightSize
        } else {
            maxDimensionPx
        }

        val iv = findViewById<ImageView?>(R.id.iv_channel_logo)
            ?: (0 until childCount).firstNotNullOfOrNull { getChildAt(it) as? ImageView }
        val d = iv?.drawable
        val intrinsicW = d?.intrinsicWidth ?: -1
        val intrinsicH = d?.intrinsicHeight ?: -1

        var targetW = maxAllowedW
        var targetH = maxAllowedH

        if (intrinsicW > 0 && intrinsicH > 0) {
            val aspect = intrinsicW.toFloat() / intrinsicH.toFloat()
            if (aspect >= 1.0f) {
                targetW = maxAllowedW
                targetH = (maxAllowedW / aspect).toInt().coerceIn(minDimensionPx, maxAllowedH)
            } else {
                targetH = maxAllowedH
                targetW = (maxAllowedH * aspect).toInt().coerceIn(minDimensionPx, maxAllowedW)
            }
        }

        val padH = paddingLeft + paddingRight
        val padV = paddingTop + paddingBottom
        val childW = (targetW - padH).coerceAtLeast(1)
        val childH = (targetH - padV).coerceAtLeast(1)
        val childWSpec = MeasureSpec.makeMeasureSpec(childW, MeasureSpec.EXACTLY)
        val childHSpec = MeasureSpec.makeMeasureSpec(childH, MeasureSpec.EXACTLY)

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility != GONE) {
                child.measure(childWSpec, childHSpec)
            }
        }

        setMeasuredDimension(targetW, targetH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildPaths(w, h)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            invalidateOutline()
        }
    }

    private fun rebuildPaths(w: Int, h: Int) {
        clipPath.reset()
        strokePath.reset()
        if (w <= 0 || h <= 0) return

        val radius = min(w, h) * 0.2237f
        FavoriteCategoryPalette.buildIosContinuousRoundedRectPath(
            left = 0f,
            top = 0f,
            right = w.toFloat(),
            bottom = h.toFloat(),
            cornerRadiusPx = radius,
            outPath = clipPath
        )

        val halfStroke = strokeWidthPx * 0.5f
        val strokeRadius = (radius - halfStroke).coerceAtLeast(0f)
        FavoriteCategoryPalette.buildIosContinuousRoundedRectPath(
            left = halfStroke,
            top = halfStroke,
            right = w.toFloat() - halfStroke,
            bottom = h.toFloat() - halfStroke,
            cornerRadiusPx = strokeRadius,
            outPath = strokePath
        )
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (clipPath.isEmpty) {
            super.dispatchDraw(canvas)
            return
        }
        // Draw squircle background fill
        canvas.drawPath(clipPath, bgPaint)

        // Clip children to Apple squircle continuous path
        val save = canvas.save()
        canvas.clipPath(clipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)

        // Draw outer squircle border on top of child logo edges
        if (strokePaint.strokeWidth > 0f) {
            canvas.drawPath(strokePath, strokePaint)
        }
    }
}
