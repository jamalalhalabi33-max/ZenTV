package com.example.ui.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.content.ContextCompat
import com.example.R
import com.example.ui.FavoriteCategoryPalette
import kotlin.math.max
import kotlin.math.min

/**
 * Optimized 60fps Apple continuous-corner squircle logo container for Favorite Channel bars
 * and channels inside Favorite Categories:
 * - Fixed outer bounds (`108dp x 108dp`) keep every card row aligned with zero `requestLayout()`
 *   thrashing when Coil loads logos asynchronously during fast TV scrolling.
 * - Adapts the inner Apple squircle shape dynamically to each logo's real visible artwork aspect
 *   ratio (trimming empty transparent margins once per bitmap via a tiny strided alpha scan).
 * - Uses hardware anti-aliased `BitmapShader` (zero `saveLayer`, zero jagged `clipPath`) for
 *   raster logos and anti-aliased `DST_IN` masking for SVGs/vectors.
 * - Draws the outer bezel stroke strictly on top with no `clipToOutline` corner slicing.
 */
class AdaptiveSquircleLogoLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val maxCornerRadiusPx = 24f * density
    private val minCornerRadiusPx = 10f * density
    private val strokeWidthPx = 1.2f * density
    private val transparentPadMinPx = 4f * density
    private val transparentPadMaxPx = 11f * density

    private val squircleRect = RectF()
    private val clipPath = Path()
    private val inverseClipPath = Path()
    private val strokePath = Path()
    private val shaderMatrix = Matrix()
    private val srcRect = RectF()
    private val dstRect = RectF()
    private val tempBounds = android.graphics.Rect()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF24221E.toInt()
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF4A4338.toInt()
        strokeWidth = strokeWidthPx
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val logoShaderPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    }

    private val layerPaint = Paint()

    // Cached drawable & geometry state (zero per-frame allocations)
    private var logoView: ImageView? = null
    private var placeholderConstState: Drawable.ConstantState? = null
    private var cachedDrawableRef: Drawable? = null
    private var cachedBitmapRef: Bitmap? = null
    private var cachedBitmapGenId: Int = -1
    private var cachedViewW: Int = -1
    private var cachedViewH: Int = -1
    private var cachedIntrinsicW: Int = -1
    private var cachedIntrinsicH: Int = -1
    private var cachedIsPlaceholder: Boolean = true
    private var cachedHasTransparency: Boolean = false
    private var cachedUseShader: Boolean = false
    private var cachedShader: BitmapShader? = null

    init {
        setWillNotDraw(false)
        clipToOutline = false
        clipChildren = false
        placeholderConstState = runCatching {
            ContextCompat.getDrawable(context, R.drawable.ic_tv_placeholder)?.constantState
        }.getOrNull()
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        resolveLogoView()
    }

    override fun onViewAdded(child: View?) {
        super.onViewAdded(child)
        if (child is ImageView && (child.id == R.id.iv_channel_logo || logoView == null)) {
            logoView = child
            invalidateCache()
        }
    }

    override fun onViewRemoved(child: View?) {
        super.onViewRemoved(child)
        if (child === logoView) {
            logoView = null
            invalidateCache()
        }
    }

    private fun resolveLogoView(): ImageView? {
        val existing = logoView
        if (existing != null && existing.parent === this) return existing
        val found = findViewById<ImageView?>(R.id.iv_channel_logo)
            ?: (0 until childCount).firstNotNullOfOrNull { getChildAt(it) as? ImageView }
        logoView = found
        return found
    }

    private fun invalidateCache() {
        cachedDrawableRef = null
        cachedBitmapRef = null
        cachedBitmapGenId = -1
        cachedShader = null
        cachedUseShader = false
        logoShaderPaint.shader = null
    }

    /**
     * Exposed for lightweight unit testing of the adaptive squircle bounds calculation.
     */
    internal fun getComputedSquircleBounds(): RectF = RectF(squircleRect)

    internal fun isUsingShaderFastPath(): Boolean = cachedUseShader

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != cachedViewW || h != cachedViewH) {
            invalidateCache()
        }
    }

    private fun hasLogoDrawableChanged(): Boolean {
        val dr = logoView?.drawable
        if (dr !== cachedDrawableRef) return true
        val bmp = (dr as? BitmapDrawable)?.bitmap
        if (bmp !== cachedBitmapRef) return true
        if (bmp != null && !bmp.isRecycled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            if (bmp.generationId != cachedBitmapGenId) return true
        }
        return false
    }

    override fun onDescendantInvalidated(child: View, target: View) {
        super.onDescendantInvalidated(child, target)
        if ((child === logoView || target === logoView) && hasLogoDrawableChanged()) {
            invalidate()
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun invalidateChildInParent(location: IntArray?, dirty: android.graphics.Rect?): android.view.ViewParent? {
        if (hasLogoDrawableChanged()) {
            invalidate()
        }
        return super.invalidateChildInParent(location, dirty)
    }

    private fun ensureGeometryUpToDate(w: Int, h: Int, drawable: Drawable?) {
        val bmp = (drawable as? BitmapDrawable)?.bitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val genId = if (bmp != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            bmp.generationId
        } else {
            -1
        }
        val dW = drawable?.let {
            it.intrinsicWidth.takeIf { iw -> iw > 0 } ?: it.bounds.width().takeIf { bw -> bw > 0 } ?: -1
        } ?: -1
        val dH = drawable?.let {
            it.intrinsicHeight.takeIf { ih -> ih > 0 } ?: it.bounds.height().takeIf { bh -> bh > 0 } ?: -1
        } ?: -1

        if (drawable === cachedDrawableRef &&
            bmp === cachedBitmapRef &&
            genId == cachedBitmapGenId &&
            w == cachedViewW &&
            h == cachedViewH &&
            dW == cachedIntrinsicW &&
            dH == cachedIntrinsicH &&
            !clipPath.isEmpty
        ) {
            return
        }

        cachedDrawableRef = drawable
        cachedBitmapRef = bmp
        cachedBitmapGenId = genId
        cachedViewW = w
        cachedViewH = h
        cachedIntrinsicW = dW
        cachedIntrinsicH = dH
        cachedUseShader = false
        cachedShader = null
        logoShaderPaint.shader = null
        cachedHasTransparency = false

        val isPlaceholder = drawable == null || (
            placeholderConstState != null &&
                drawable.constantState != null &&
                drawable.constantState == placeholderConstState
            )
        cachedIsPlaceholder = isPlaceholder

        val availW = (w - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val availH = (h - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()
        val centerX = paddingLeft + availW * 0.5f
        val centerY = paddingTop + availH * 0.5f

        if (isPlaceholder || dW <= 0 || dH <= 0) {
            val side = min(availW, availH)
            buildSquircle(centerX, centerY, side, side)
            return
        }

        if (bmp != null) {
            val bw = bmp.width
            val bh = bmp.height
            val hasAlphaPadding = checkHasTransparentBackground(bmp)
            var cropL = 0
            var cropT = 0
            var cropR = bw
            var cropB = bh

            if (hasAlphaPadding) {
                val tight = computeTightAlphaBounds(bmp)
                if (tight != null) {
                    cropL = tight[0]
                    cropT = tight[1]
                    cropR = tight[2]
                    cropB = tight[3]
                }
            }
            cachedHasTransparency = hasAlphaPadding

            val artW = (cropR - cropL).coerceAtLeast(1).toFloat()
            val artH = (cropB - cropT).coerceAtLeast(1).toFloat()
            val rawAspect = artW / artH
            val clampedAspect = rawAspect.coerceIn(0.50f, 2.0f)

            val (sqW, sqH) = computeAdaptiveBox(availW, availH, clampedAspect)
            buildSquircle(centerX, centerY, sqW, sqH)

            val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            cachedShader = shader
            logoShaderPaint.shader = shader

            srcRect.set(cropL.toFloat(), cropT.toFloat(), cropR.toFloat(), cropB.toFloat())
            val aspectClamped = rawAspect < 0.48f || rawAspect > 2.08f
            val useFitInside = hasAlphaPadding || aspectClamped

            if (useFitInside) {
                val innerPad = if (hasAlphaPadding) {
                    (min(sqW, sqH) * 0.10f).coerceIn(transparentPadMinPx, transparentPadMaxPx)
                } else {
                    (min(sqW, sqH) * 0.06f).coerceIn(2f * density, 6f * density)
                }
                dstRect.set(
                    squircleRect.left + innerPad,
                    squircleRect.top + innerPad,
                    squircleRect.right - innerPad,
                    squircleRect.bottom - innerPad
                )
                shaderMatrix.setRectToRect(srcRect, dstRect, Matrix.ScaleToFit.CENTER)
            } else {
                // Edge-to-edge CENTER_CROP into the adaptive Apple continuous squircle (zero dead border)
                val scale = max(sqW / artW, sqH / artH)
                val dx = squircleRect.centerX() - srcRect.centerX() * scale
                val dy = squircleRect.centerY() - srcRect.centerY() * scale
                shaderMatrix.reset()
                shaderMatrix.setScale(scale, scale)
                shaderMatrix.postTranslate(dx, dy)
            }
            shader.setLocalMatrix(shaderMatrix)
            cachedUseShader = true
        } else {
            val rawAspect = dW.toFloat() / dH.toFloat()
            val clampedAspect = rawAspect.coerceIn(0.50f, 2.0f)
            val (sqW, sqH) = computeAdaptiveBox(availW, availH, clampedAspect)
            buildSquircle(centerX, centerY, sqW, sqH)
        }
    }

    private fun computeAdaptiveBox(availW: Float, availH: Float, aspect: Float): Pair<Float, Float> {
        val minW = availW * 0.50f
        val minH = availH * 0.50f
        return if (aspect >= 1f) {
            val w = availW
            val h = (availW / aspect).coerceIn(minH, availH)
            w to h
        } else {
            val h = availH
            val w = (availH * aspect).coerceIn(minW, availW)
            w to h
        }
    }

    private fun buildSquircle(centerX: Float, centerY: Float, sqW: Float, sqH: Float) {
        val left = centerX - sqW * 0.5f
        val top = centerY - sqH * 0.5f
        val right = centerX + sqW * 0.5f
        val bottom = centerY + sqH * 0.5f
        squircleRect.set(left, top, right, bottom)

        val shortSide = min(sqW, sqH)
        // True Apple iOS app-icon ratio (22.37%) capped cleanly so rectangular badges look balanced & never boxy/pill-shaped
        val radius = (shortSide * 0.2237f).coerceIn(minCornerRadiusPx, maxCornerRadiusPx)

        FavoriteCategoryPalette.buildIosContinuousRoundedRectPath(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            cornerRadiusPx = radius,
            outPath = clipPath
        )
        inverseClipPath.set(clipPath)
        inverseClipPath.fillType = Path.FillType.INVERSE_WINDING

        val halfStroke = strokeWidthPx * 0.5f
        val strokeRadius = (radius - halfStroke).coerceAtLeast(0f)
        FavoriteCategoryPalette.buildIosContinuousRoundedRectPath(
            left = left + halfStroke,
            top = top + halfStroke,
            right = right - halfStroke,
            bottom = bottom - halfStroke,
            cornerRadiusPx = strokeRadius,
            outPath = strokePath
        )
    }

    /**
     * Distinguishes floating transparent logos (edge midpoints transparent) from full-bleed
     * broadcast cards that only have tiny baked-in rounded corners (edge midpoints opaque).
     */
    private fun checkHasTransparentBackground(bmp: Bitmap): Boolean {
        if (!bmp.hasAlpha()) return false
        return runCatching {
            val w = bmp.width
            val h = bmp.height
            val midX = w / 2
            val midY = h / 2
            var transparentEdges = 0
            if (((bmp.getPixel(midX, 0) ushr 24) and 0xFF) < 220) transparentEdges++
            if (((bmp.getPixel(midX, h - 1) ushr 24) and 0xFF) < 220) transparentEdges++
            if (((bmp.getPixel(0, midY) ushr 24) and 0xFF) < 220) transparentEdges++
            if (((bmp.getPixel(w - 1, midY) ushr 24) and 0xFF) < 220) transparentEdges++
            if (transparentEdges >= 2) {
                true
            } else {
                // Also detect transparent horizontal/vertical cutout inset logos
                val a0 = (bmp.getPixel(0, 0) ushr 24) and 0xFF
                val a1 = (bmp.getPixel(w - 1, 0) ushr 24) and 0xFF
                val a2 = (bmp.getPixel(0, h - 1) ushr 24) and 0xFF
                val a3 = (bmp.getPixel(w - 1, h - 1) ushr 24) and 0xFF
                val allCornersTransparent = a0 < 120 && a1 < 120 && a2 < 120 && a3 < 120
                allCornersTransparent && transparentEdges >= 1
            }
        }.getOrDefault(false)
    }

    /**
     * Ultra-fast bounded strided alpha scan (at most 32x32 = 1024 pixels, ~0.02ms, runs once per bitmap)
     * to find the visible artwork bounds inside transparent PNGs/SVGs with empty margins.
     */
    private fun computeTightAlphaBounds(bmp: Bitmap): IntArray? {
        return runCatching {
            val w = bmp.width
            val h = bmp.height
            if (w < 8 || h < 8) return null
            val stepX = max(1, w / 32)
            val stepY = max(1, h / 32)
            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            var y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    val alpha = (bmp.getPixel(x, y) ushr 24) and 0xFF
                    if (alpha > 18) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                    x += stepX
                }
                y += stepY
            }
            if (maxX < minX || maxY < minY) return null
            val padX = stepX
            val padY = stepY
            val l = (minX - padX).coerceAtLeast(0)
            val t = (minY - padY).coerceAtLeast(0)
            val r = (maxX + padX + 1).coerceAtMost(w)
            val b = (maxY + padY + 1).coerceAtMost(h)
            val tightW = r - l
            val tightH = b - t
            // Only trim when there is meaningful empty transparent padding (>= 10% on either axis)
            if (tightW >= w * 0.90f && tightH >= h * 0.90f) {
                null
            } else {
                intArrayOf(l, t, r, b)
            }
        }.getOrNull()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) {
            super.dispatchDraw(canvas)
            return
        }

        val iv = resolveLogoView()
        val drawable = iv?.drawable
        ensureGeometryUpToDate(w, h, drawable)

        if (clipPath.isEmpty) {
            super.dispatchDraw(canvas)
            return
        }

        // 1. Subtle Obsidian dark Apple squircle backdrop
        canvas.drawPath(clipPath, bgPaint)

        // 2. Render logo with anti-aliased Apple continuous corners
        if (cachedIsPlaceholder && drawable != null) {
            tempBounds.set(drawable.bounds)
            val side = min(squircleRect.width(), squircleRect.height())
            val iconHalf = (side * 0.25f).toInt().coerceAtLeast(1)
            val cx = squircleRect.centerX().toInt()
            val cy = squircleRect.centerY().toInt()
            drawable.setBounds(cx - iconHalf, cy - iconHalf, cx + iconHalf, cy + iconHalf)
            drawable.draw(canvas)
            drawable.bounds = tempBounds
        } else if (cachedUseShader && cachedShader != null) {
            // Zero-saveLayer, zero-jaggy hardware anti-aliased BitmapShader path (60fps!)
            canvas.drawPath(clipPath, logoShaderPaint)
        } else if (drawable != null) {
            // Anti-aliased INVERSE_WINDING + DST_OUT squircle mask erases pixels outside the curve cleanly
            tempBounds.set(drawable.bounds)
            val saveCount = canvas.saveLayer(
                squircleRect.left,
                squircleRect.top,
                squircleRect.right,
                squircleRect.bottom,
                layerPaint
            )
            val dW = cachedIntrinsicW.coerceAtLeast(1).toFloat()
            val dH = cachedIntrinsicH.coerceAtLeast(1).toFloat()
            val scale = min(squircleRect.width() / dW, squircleRect.height() / dH) * 0.88f
            val drawW = (dW * scale).toInt().coerceAtLeast(1)
            val drawH = (dH * scale).toInt().coerceAtLeast(1)
            val cx = squircleRect.centerX().toInt()
            val cy = squircleRect.centerY().toInt()
            drawable.setBounds(cx - drawW / 2, cy - drawH / 2, cx + drawW / 2, cy + drawH / 2)
            drawable.draw(canvas)
            canvas.drawPath(inverseClipPath, maskPaint)
            canvas.restoreToCount(saveCount)
            drawable.bounds = tempBounds
        }

        // 3. Draw any extra non-logo children if present
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child !== iv && child.visibility != GONE) {
                drawChild(canvas, child, drawingTime)
            }
        }

        // 4. Crisp outer Apple squircle bezel stroke strictly on top (never clipped in half)
        if (strokePaint.strokeWidth > 0f) {
            canvas.drawPath(strokePath, strokePaint)
        }
    }
}
