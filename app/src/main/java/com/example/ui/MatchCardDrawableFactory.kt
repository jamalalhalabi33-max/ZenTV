package com.example.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.util.StateSet
import androidx.annotation.ColorInt

/**
 * Renders lightweight 20%-continuous Apple-corner match cards preserving the exact
 * ZenTV live/upcoming/ended colors, gradients, and strokes across portrait, landscape, and TV.
 *
 * Corner radius math:
 * - Favorite category bars: 20dp continuous (smoothing = 1.0f)
 * - Previous match bars: 14dp circular
 * - New match bars: 14 + 0.50 * (20 - 14) = 17dp (15.5dp in compact mobile portrait so shorter
 *   90dp bars don't look over-rounded), with smoothing = 0.20f.
 */
object MatchCardDrawableFactory {
    const val CORNER_SMOOTHING = 0.20f
    const val RADIUS_PORTRAIT_DP = 15.5f
    const val RADIUS_LANDSCAPE_TV_DP = 17.0f

    enum class Style { LIVE, UPCOMING, ENDED }

    fun radiusDpFor(isPortraitMobile: Boolean): Float =
        if (isPortraitMobile) RADIUS_PORTRAIT_DP else RADIUS_LANDSCAPE_TV_DP

    fun create(style: Style, density: Float, radiusDp: Float): StateListDrawable {
        val rPx = radiusDp * density
        return when (style) {
            Style.LIVE -> StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    MatchContinuousCardDrawable(
                        solidFill = 0xFF661E2B.toInt(),
                        gradStart = 0,
                        gradEnd = 0,
                        strokeColor = 0xFFFF6675.toInt(),
                        strokeWidthPx = 2.5f * density,
                        cornerRadiusPx = rPx
                    )
                )
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    MatchContinuousCardDrawable(
                        solidFill = 0xFF702230.toInt(),
                        gradStart = 0,
                        gradEnd = 0,
                        strokeColor = 0xFFFF6675.toInt(),
                        strokeWidthPx = 2.5f * density,
                        cornerRadiusPx = rPx
                    )
                )
                addState(
                    StateSet.WILD_CARD,
                    MatchContinuousCardDrawable(
                        solidFill = 0,
                        gradStart = 0xFF541923.toInt(),
                        gradEnd = 0xFF300E14.toInt(),
                        strokeColor = 0xB3E54856.toInt(),
                        strokeWidthPx = 2.0f * density,
                        cornerRadiusPx = rPx
                    )
                )
            }
            Style.UPCOMING -> StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    MatchContinuousCardDrawable(
                        solidFill = 0xFF4D3E17.toInt(),
                        gradStart = 0,
                        gradEnd = 0,
                        strokeColor = 0xB3D4AF37.toInt(),
                        strokeWidthPx = 1.5f * density,
                        cornerRadiusPx = rPx
                    )
                )
                addState(
                    StateSet.WILD_CARD,
                    MatchContinuousCardDrawable(
                        solidFill = 0,
                        gradStart = 0xFF423514.toInt(),
                        gradEnd = 0xFF28200C.toInt(),
                        strokeColor = 0x8CD4AF37.toInt(),
                        strokeWidthPx = 1.5f * density,
                        cornerRadiusPx = rPx
                    )
                )
            }
            Style.ENDED -> StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    MatchContinuousCardDrawable(
                        solidFill = 0xFF212126.toInt(),
                        gradStart = 0,
                        gradEnd = 0,
                        strokeColor = 0xFF4A4A52.toInt(),
                        strokeWidthPx = 1.5f * density,
                        cornerRadiusPx = rPx
                    )
                )
                addState(
                    StateSet.WILD_CARD,
                    MatchContinuousCardDrawable(
                        solidFill = 0,
                        gradStart = 0xFF1A1A1E.toInt(),
                        gradEnd = 0xFF121215.toInt(),
                        strokeColor = 0xFF2C2C32.toInt(),
                        strokeWidthPx = 1.0f * density,
                        cornerRadiusPx = rPx
                    )
                )
            }
        }
    }

    internal class MatchContinuousCardDrawable(
        @ColorInt private val solidFill: Int,
        @ColorInt private val gradStart: Int,
        @ColorInt private val gradEnd: Int,
        @ColorInt private val strokeColor: Int,
        private val strokeWidthPx: Float,
        private val cornerRadiusPx: Float
    ) : Drawable() {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            if (solidFill != 0) color = solidFill
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = strokeColor
            strokeWidth = strokeWidthPx
        }
        private val fillPath = Path()
        private val strokePath = Path()
        private val outlinePath = Path()
        private var lastW = -1
        private var lastH = -1

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            rebuildPaths(bounds)
        }

        private fun rebuildPaths(b: Rect) {
            val w = b.width()
            val h = b.height()
            if (w <= 0 || h <= 0) return
            lastW = w
            lastH = h
            val halfStroke = strokeWidthPx * 0.5f
            FavoriteCategoryPalette.buildContinuousRoundedRectPath(
                left = b.left.toFloat(),
                top = b.top.toFloat(),
                right = b.right.toFloat(),
                bottom = b.bottom.toFloat(),
                cornerRadiusPx = cornerRadiusPx,
                smoothing = CORNER_SMOOTHING,
                outPath = outlinePath
            )
            FavoriteCategoryPalette.buildContinuousRoundedRectPath(
                left = b.left + halfStroke,
                top = b.top + halfStroke,
                right = b.right - halfStroke,
                bottom = b.bottom - halfStroke,
                cornerRadiusPx = (cornerRadiusPx - halfStroke).coerceAtLeast(0f),
                smoothing = CORNER_SMOOTHING,
                outPath = strokePath
            )
            FavoriteCategoryPalette.buildContinuousRoundedRectPath(
                left = b.left.toFloat(),
                top = b.top.toFloat(),
                right = b.right.toFloat(),
                bottom = b.bottom.toFloat(),
                cornerRadiusPx = cornerRadiusPx,
                smoothing = CORNER_SMOOTHING,
                outPath = fillPath
            )
            if (solidFill == 0) {
                // 135-degree diagonal gradient matching XML android:angle="135" (bottom-right -> top-left or TL->BR)
                fillPaint.shader = LinearGradient(
                    b.right.toFloat(),
                    b.top.toFloat(),
                    b.left.toFloat(),
                    b.bottom.toFloat(),
                    gradStart,
                    gradEnd,
                    Shader.TileMode.CLAMP
                )
            }
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            if (b.width() != lastW || b.height() != lastH) {
                rebuildPaths(b)
            }
            canvas.drawPath(fillPath, fillPaint)
            if (strokeWidthPx > 0f) {
                canvas.drawPath(strokePath, strokePaint)
            }
        }

        override fun getOutline(outline: Outline) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) {
                outline.setEmpty()
                return
            }
            if (b.width() != lastW || b.height() != lastH) {
                rebuildPaths(b)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                outline.setPath(outlinePath)
            } else {
                outline.setRoundRect(b, cornerRadiusPx)
            }
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            strokePaint.alpha = (android.graphics.Color.alpha(strokeColor) * alpha) / 255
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
}
