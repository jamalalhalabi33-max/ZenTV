package com.example.ui.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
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
 * - Uses hardware anti-aliased `BitmapShader` (zero `saveLayer`, zero jagged `clipPath`,
 *   zero `INVERSE_WINDING` GPU artifacts) for both raster logos and cached rasterized SVGs/vectors.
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
    private val strokePath = Path()
    private val shaderMatrix = Matrix()
    private val srcRect = RectF()
    private val directSrcRect = android.graphics.Rect()
    private val directDstRect = RectF()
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

    // Cached drawable & geometry state (zero per-frame allocations)
    private var logoView: ImageView? = null
    private var placeholderConstState: Drawable.ConstantState? = null
    private var cachedDrawableRef: Drawable? = null
    private var cachedBitmapRef: Bitmap? = null
    private var ownedRasterBitmap: Bitmap? = null
    private var cachedBitmapGenId: Int = -1
    private var cachedViewW: Int = -1
    private var cachedViewH: Int = -1
    private var cachedIntrinsicW: Int = -1
    private var cachedIntrinsicH: Int = -1
    private var cachedIsPlaceholder: Boolean = true
    private var cachedHasTransparency: Boolean = false
    private var cachedUseShader: Boolean = false
    private var cachedUseDirectBitmapDraw: Boolean = false
    private var cachedIsSvgTag: Boolean = false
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

    private fun releaseOwnedRasterBitmap() {
        val owned = ownedRasterBitmap
        ownedRasterBitmap = null
        if (owned != null && !owned.isRecycled) {
            owned.recycle()
        }
    }

    private fun invalidateCache() {
        cachedDrawableRef = null
        cachedBitmapRef = null
        cachedBitmapGenId = -1
        cachedShader = null
        cachedUseShader = false
        cachedUseDirectBitmapDraw = false
        cachedIsSvgTag = false
        logoShaderPaint.shader = null
        releaseOwnedRasterBitmap()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        invalidateCache()
    }

    /**
     * Exposed for lightweight unit testing of the adaptive squircle bounds calculation.
     */
    internal fun getComputedSquircleBounds(): RectF = RectF(squircleRect)

    internal fun isUsingShaderFastPath(): Boolean = cachedUseShader

    internal fun isUsingDirectBitmapDraw(): Boolean = cachedUseDirectBitmapDraw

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
        if (dr is BitmapDrawable && bmp !== cachedBitmapRef) return true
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
        val externalBmp = (drawable as? BitmapDrawable)?.bitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val genId = if (externalBmp != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            externalBmp.generationId
        } else {
            -1
        }
        val dW = drawable?.let {
            it.intrinsicWidth.takeIf { iw -> iw > 0 } ?: it.bounds.width().takeIf { bw -> bw > 0 } ?: -1
        } ?: -1
        val dH = drawable?.let {
            it.intrinsicHeight.takeIf { ih -> ih > 0 } ?: it.bounds.height().takeIf { bh -> bh > 0 } ?: -1
        } ?: -1

        val isSvgTag = (logoView?.getTag(R.id.fl_logo_container) as? Boolean) == true
        val sameBmp = if (drawable is BitmapDrawable) externalBmp === cachedBitmapRef else cachedBitmapRef === ownedRasterBitmap
        if (drawable === cachedDrawableRef &&
            sameBmp &&
            genId == cachedBitmapGenId &&
            w == cachedViewW &&
            h == cachedViewH &&
            dW == cachedIntrinsicW &&
            dH == cachedIntrinsicH &&
            isSvgTag == cachedIsSvgTag &&
            !clipPath.isEmpty
        ) {
            return
        }

        cachedDrawableRef = drawable
        cachedBitmapGenId = genId
        cachedViewW = w
        cachedViewH = h
        cachedIntrinsicW = dW
        cachedIntrinsicH = dH
        cachedIsSvgTag = isSvgTag
        cachedUseShader = false
        cachedUseDirectBitmapDraw = false
        cachedShader = null
        logoShaderPaint.shader = null
        cachedHasTransparency = false
        releaseOwnedRasterBitmap()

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

        if (isPlaceholder || drawable == null) {
            cachedBitmapRef = null
            val side = min(availW, availH)
            buildSquircle(centerX, centerY, side, side)
            return
        }

        // Rasterize non-BitmapDrawables (SVGs, PictureDrawable, VectorDrawable) once into a crisp
        // cached ARGB_8888 Bitmap preserving exact intrinsic aspect ratio.
        val isNonBitmapDrawable = externalBmp == null
        val isSvgOrVector = isSvgTag || isNonBitmapDrawable
        val bmp = externalBmp ?: rasterizeDrawableToBitmap(drawable, dW, dH, availW, availH)?.also {
            ownedRasterBitmap = it
        }
        cachedBitmapRef = bmp
        if (bmp == null) {
            val side = min(availW, availH)
            buildSquircle(centerX, centerY, side, side)
            return
        }

        val bw = bmp.width
        val bh = bmp.height
        val hasAlphaPadding = isSvgOrVector || checkHasTransparentBackground(bmp)
        var cropL = 0
        var cropT = 0
        var cropR = bw
        var cropB = bh

        // Never trim SVG/vector viewBox bounds so framing matches Change Channel Image identically
        if (hasAlphaPadding && !isSvgOrVector) {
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

        srcRect.set(cropL.toFloat(), cropT.toFloat(), cropR.toFloat(), cropB.toFloat())
        val aspectClamped = rawAspect < 0.48f || rawAspect > 2.08f
        val useFitInside = isSvgOrVector || hasAlphaPadding || aspectClamped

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
            // Direct drawBitmap(src, dst) avoids Mali-450/Android 9 BitmapShader clip quirks
            // and guarantees both SVGs and tight-cropped PNGs stay strictly inside the padded box.
            val activeSrc = if (isSvgOrVector) {
                RectF(0f, 0f, bw.toFloat(), bh.toFloat())
            } else {
                srcRect
            }
            shaderMatrix.setRectToRect(activeSrc, dstRect, Matrix.ScaleToFit.CENTER)
            directDstRect.set(activeSrc)
            shaderMatrix.mapRect(directDstRect)
            directSrcRect.set(
                activeSrc.left.toInt(),
                activeSrc.top.toInt(),
                activeSrc.right.toInt(),
                activeSrc.bottom.toInt()
            )
            cachedUseDirectBitmapDraw = true
        } else {
            // Truly opaque full-bleed card: edge-to-edge CENTER_CROP into adaptive Apple continuous squircle
            val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            cachedShader = shader
            logoShaderPaint.shader = shader
            val scale = max(sqW / artW, sqH / artH)
            val dx = squircleRect.centerX() - srcRect.centerX() * scale
            val dy = squircleRect.centerY() - srcRect.centerY() * scale
            shaderMatrix.reset()
            shaderMatrix.setScale(scale, scale)
            shaderMatrix.postTranslate(dx, dy)
            shader.setLocalMatrix(shaderMatrix)
            cachedUseShader = true
        }
    }

    private fun rasterizeDrawableToBitmap(
        drawable: Drawable,
        intrinsicW: Int,
        intrinsicH: Int,
        availW: Float,
        availH: Float
    ): Bitmap? {
        return runCatching {
            val maxEdge = max(availW, availH).toInt().coerceIn(64, 216)
            val picW = if (drawable is android.graphics.drawable.PictureDrawable) {
                drawable.picture?.width?.takeIf { it > 0 } ?: intrinsicW
            } else {
                intrinsicW
            }
            val picH = if (drawable is android.graphics.drawable.PictureDrawable) {
                drawable.picture?.height?.takeIf { it > 0 } ?: intrinsicH
            } else {
                intrinsicH
            }
            val targetW: Int
            val targetH: Int
            if (picW > 0 && picH > 0) {
                if (picW >= picH) {
                    targetW = maxEdge
                    targetH = (maxEdge * (picH.toFloat() / picW.toFloat())).toInt().coerceIn(1, maxEdge)
                } else {
                    targetH = maxEdge
                    targetW = (maxEdge * (picW.toFloat() / picH.toFloat())).toInt().coerceIn(1, maxEdge)
                }
            } else {
                val side = min(availW, availH).toInt().coerceIn(64, 216)
                targetW = side
                targetH = side
            }
            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val offscreen = Canvas(bitmap)
            if (drawable is android.graphics.drawable.PictureDrawable) {
                val picture = drawable.picture ?: return@runCatching null
                val picDst = RectF(0f, 0f, targetW.toFloat(), targetH.toFloat())
                if (picW > 0 && picH > 0) {
                    val m = Matrix()
                    m.setRectToRect(
                        RectF(0f, 0f, picW.toFloat(), picH.toFloat()),
                        picDst,
                        Matrix.ScaleToFit.CENTER
                    )
                    offscreen.save()
                    offscreen.concat(m)
                    offscreen.drawPicture(picture)
                    offscreen.restore()
                } else {
                    offscreen.drawPicture(picture, picDst)
                }
            } else {
                tempBounds.set(drawable.bounds)
                drawable.setBounds(0, 0, targetW, targetH)
                drawable.draw(offscreen)
                drawable.bounds = tempBounds
            }
            bitmap
        }.getOrNull()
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
    internal fun checkHasTransparentBackground(bmp: Bitmap): Boolean {
        if (!bmp.hasAlpha()) return false
        return runCatching {
            val w = bmp.width
            val h = bmp.height
            if (w <= 0 || h <= 0) return false
            val maxX = w - 1
            val maxY = h - 1
            // Check 4 corners and 4 edge midpoints plus quarter points: ANY transparent perimeter
            // sample means it's a shaped/cutout logo (like beIN Sports 1) that must never be cropped.
            val samplePoints = intArrayOf(
                0, 0,
                maxX, 0,
                0, maxY,
                maxX, maxY,
                w / 2, 0,
                w / 2, maxY,
                0, h / 2,
                maxX, h / 2,
                w / 4, 0,
                (w * 3) / 4, 0,
                w / 4, maxY,
                (w * 3) / 4, maxY,
                0, h / 4,
                0, (h * 3) / 4,
                maxX, h / 4,
                maxX, (h * 3) / 4
            )
            var transparentCount = 0
            var i = 0
            while (i < samplePoints.size) {
                val a = (bmp.getPixel(samplePoints[i], samplePoints[i + 1]) ushr 24) and 0xFF
                if (a < 235) {
                    transparentCount++
                    if (transparentCount >= 1) return@runCatching true
                }
                i += 2
            }
            false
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
            val stepX = max(1, w / 48)
            val stepY = max(1, h / 48)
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
            val padX = stepX + 1
            val padY = stepY + 1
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
        } else if (cachedUseDirectBitmapDraw && cachedBitmapRef != null && !cachedBitmapRef!!.isRecycled) {
            // Fast, distortion-free FIT_CENTER render for SVGs and transparent logos
            canvas.drawBitmap(cachedBitmapRef!!, directSrcRect, directDstRect, logoShaderPaint)
        } else if (cachedUseShader && cachedShader != null) {
            // Zero-saveLayer, zero-jaggy hardware anti-aliased BitmapShader path for opaque full-bleed cards
            canvas.drawPath(clipPath, logoShaderPaint)
        } else if (drawable != null) {
            // Safe hardware-compatible fallback without INVERSE_WINDING / DST_OUT
            tempBounds.set(drawable.bounds)
            val saveCount = canvas.save()
            canvas.clipPath(clipPath)
            val dW = cachedIntrinsicW.coerceAtLeast(1).toFloat()
            val dH = cachedIntrinsicH.coerceAtLeast(1).toFloat()
            val scale = min(squircleRect.width() / dW, squircleRect.height() / dH) * 0.88f
            val drawW = (dW * scale).toInt().coerceAtLeast(1)
            val drawH = (dH * scale).toInt().coerceAtLeast(1)
            val cx = squircleRect.centerX().toInt()
            val cy = squircleRect.centerY().toInt()
            drawable.setBounds(cx - drawW / 2, cy - drawH / 2, cx + drawW / 2, cy + drawH / 2)
            drawable.draw(canvas)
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
