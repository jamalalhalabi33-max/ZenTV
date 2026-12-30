package com.example.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.util.StateSet
import androidx.annotation.ColorInt
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Obsidian-Gold-harmonized palette and 1:1 Apple iOS continuous-corner ("squircle") renderer
 * for Favorite Category bars:
 * - Default (`null`) + 16 rich, visibly colored saturation-matched presets (17 preset options)
 * - Unlimited adaptive Custom Hex colors (`hex:#RRGGBB` / `#RRGGBB`), automatically computing
 *   harmonious fill, DPAD focus shift, WCAG-verified readable text ink, and adaptive selection borders.
 */
object FavoriteCategoryPalette {

    private const val SCREEN_BG_DARK = 0xFF121212.toInt()
    private const val SQUIRCLE_RADIUS_DP = 20f
    private const val SQUIRCLE_NORMAL_STROKE_DP = 3.2f
    private const val SQUIRCLE_SELECTED_STROKE_DP = 4.0f
    private const val SQUIRCLE_FOCUSED_STROKE_DP = 5.0f

    data class CategoryColorPreset(
        val key: String?,
        val label: String,
        val isDarkText: Boolean,
        @ColorInt val cardFillColor: Int,
        @ColorInt val cardFocusedFillColor: Int,
        @ColorInt val cardStrokeColor: Int,
        @ColorInt val cardFocusBorderColor: Int,
        @ColorInt val titleTextColor: Int,
        @ColorInt val iconTintColor: Int,
        @ColorInt val badgeBgColor: Int,
        @ColorInt val badgeBorderColor: Int,
        @ColorInt val badgeTextColor: Int
    ) {
        val isDefault: Boolean get() = key == null
        val isCustomHex: Boolean get() = key?.startsWith("hex:") == true
    }

    val DEFAULT = CategoryColorPreset(
        key = null,
        label = "Default",
        isDarkText = false,
        cardFillColor = 0xFF1E1E1E.toInt(),
        cardFocusedFillColor = 0xFF3A3219.toInt(),
        cardStrokeColor = 0xFF9E8136.toInt(),
        cardFocusBorderColor = 0xFFFFE074.toInt(),
        titleTextColor = 0xFFF4F1EA.toInt(),
        iconTintColor = 0xFFD4AF37.toInt(),
        badgeBgColor = 0xFF262215.toInt(),
        badgeBorderColor = 0xFF8C7232.toInt(),
        badgeTextColor = 0xFFD4AF37.toInt()
    )

    /**
     * 16 rich, unmistakably distinct colors matched to the ZenTV palette.
     * Every preset maintains >= 4.5:1 text contrast on BOTH resting and focused fills.
     */
    val CUSTOM_PRESETS: List<CategoryColorPreset> = listOf(
        CategoryColorPreset(
            key = "antique_gold",
            label = "Antique Gold",
            isDarkText = false,
            cardFillColor = 0xFF705310.toInt(),
            cardFocusedFillColor = 0xFF876414.toInt(),
            cardStrokeColor = 0xFFD4AF37.toInt(),
            cardFocusBorderColor = 0xFFFFE57F.toInt(),
            titleTextColor = 0xFFFFFAEB.toInt(),
            iconTintColor = 0xFFFFE074.toInt(),
            badgeBgColor = 0xFF423007.toInt(),
            badgeBorderColor = 0xFFC59B27.toInt(),
            badgeTextColor = 0xFFFFEAA0.toInt()
        ),
        CategoryColorPreset(
            key = "warm_amber",
            label = "Warm Amber",
            isDarkText = false,
            cardFillColor = 0xFF854408.toInt(),
            cardFocusedFillColor = 0xFF9C510B.toInt(),
            cardStrokeColor = 0xFFE68A2E.toInt(),
            cardFocusBorderColor = 0xFFFFBC5C.toInt(),
            titleTextColor = 0xFFFFF8EE.toInt(),
            iconTintColor = 0xFFFFB04D.toInt(),
            badgeBgColor = 0xFF4D2604.toInt(),
            badgeBorderColor = 0xFFD97706.toInt(),
            badgeTextColor = 0xFFFEE4B8.toInt()
        ),
        CategoryColorPreset(
            key = "burnt_copper",
            label = "Burnt Copper",
            isDarkText = false,
            cardFillColor = 0xFF8A3516.toInt(),
            cardFocusedFillColor = 0xFFA13F1B.toInt(),
            cardStrokeColor = 0xFFEB7D52.toInt(),
            cardFocusBorderColor = 0xFFFFA880.toInt(),
            titleTextColor = 0xFFFFF5F0.toInt(),
            iconTintColor = 0xFFFB923C.toInt(),
            badgeBgColor = 0xFF4E1D0B.toInt(),
            badgeBorderColor = 0xFFD96436.toInt(),
            badgeTextColor = 0xFFFFDFD1.toInt()
        ),
        CategoryColorPreset(
            key = "terracotta",
            label = "Terracotta",
            isDarkText = false,
            cardFillColor = 0xFF8A2721.toInt(),
            cardFocusedFillColor = 0xFFA13029.toInt(),
            cardStrokeColor = 0xFFEF6A62.toInt(),
            cardFocusBorderColor = 0xFFFF9690.toInt(),
            titleTextColor = 0xFFFFF5F4.toInt(),
            iconTintColor = 0xFFF87171.toInt(),
            badgeBgColor = 0xFF4F1410.toInt(),
            badgeBorderColor = 0xFFD94C44.toInt(),
            badgeTextColor = 0xFFFFDFDC.toInt()
        ),
        CategoryColorPreset(
            key = "crimson",
            label = "Crimson",
            isDarkText = false,
            cardFillColor = 0xFF881B31.toInt(),
            cardFocusedFillColor = 0xFFA0223C.toInt(),
            cardStrokeColor = 0xFFF05D77.toInt(),
            cardFocusBorderColor = 0xFFFF8AA1.toInt(),
            titleTextColor = 0xFFFFF4F6.toInt(),
            iconTintColor = 0xFFF43F5E.toInt(),
            badgeBgColor = 0xFF4F0E1B.toInt(),
            badgeBorderColor = 0xFFD63B59.toInt(),
            badgeTextColor = 0xFFFFDCE3.toInt()
        ),
        CategoryColorPreset(
            key = "dusty_rose",
            label = "Dusty Rose",
            isDarkText = false,
            cardFillColor = 0xFF7D2849.toInt(),
            cardFocusedFillColor = 0xFF943258.toInt(),
            cardStrokeColor = 0xFFE86A96.toInt(),
            cardFocusBorderColor = 0xFFFF7597.toInt(),
            titleTextColor = 0xFFFFF5F8.toInt(),
            iconTintColor = 0xFFFF7597.toInt(),
            badgeBgColor = 0xFF471528.toInt(),
            badgeBorderColor = 0xFFCC4E7A.toInt(),
            badgeTextColor = 0xFFFFDCE8.toInt()
        ),
        CategoryColorPreset(
            key = "royal_plum",
            label = "Royal Plum",
            isDarkText = false,
            cardFillColor = 0xFF5D2175.toInt(),
            cardFocusedFillColor = 0xFF6F298C.toInt(),
            cardStrokeColor = 0xFFC06CE3.toInt(),
            cardFocusBorderColor = 0xFFDA9EFF.toInt(),
            titleTextColor = 0xFFFCF6FF.toInt(),
            iconTintColor = 0xFFC084FC.toInt(),
            badgeBgColor = 0xFF361145.toInt(),
            badgeBorderColor = 0xFFA24AC7.toInt(),
            badgeTextColor = 0xFFF2DCFF.toInt()
        ),
        CategoryColorPreset(
            key = "soft_orchid",
            label = "Soft Orchid",
            isDarkText = false,
            cardFillColor = 0xFF5A3188.toInt(),
            cardFocusedFillColor = 0xFF6C3DA3.toInt(),
            cardStrokeColor = 0xFFB98CF2.toInt(),
            cardFocusBorderColor = 0xFFE0BFFF.toInt(),
            titleTextColor = 0xFFFAF5FF.toInt(),
            iconTintColor = 0xFFD8B4FE.toInt(),
            badgeBgColor = 0xFF331A50.toInt(),
            badgeBorderColor = 0xFF9D6AD9.toInt(),
            badgeTextColor = 0xFFEFE2FF.toInt()
        ),
        CategoryColorPreset(
            key = "midnight_indigo",
            label = "Indigo",
            isDarkText = false,
            cardFillColor = 0xFF2D3987.toInt(),
            cardFocusedFillColor = 0xFF3947A1.toInt(),
            cardStrokeColor = 0xFF7B8BFF.toInt(),
            cardFocusBorderColor = 0xFFA8B4FF.toInt(),
            titleTextColor = 0xFFF4F6FF.toInt(),
            iconTintColor = 0xFF818CF8.toInt(),
            badgeBgColor = 0xFF19204F.toInt(),
            badgeBorderColor = 0xFF5C6CE0.toInt(),
            badgeTextColor = 0xFFDFE4FF.toInt()
        ),
        CategoryColorPreset(
            key = "steel_cobalt",
            label = "Cobalt Blue",
            isDarkText = false,
            cardFillColor = 0xFF1D4E89.toInt(),
            cardFocusedFillColor = 0xFF245FA6.toInt(),
            cardStrokeColor = 0xFF5CA3F5.toInt(),
            cardFocusBorderColor = 0xFF8CC4FF.toInt(),
            titleTextColor = 0xFFF2F8FF.toInt(),
            iconTintColor = 0xFF60A5FA.toInt(),
            badgeBgColor = 0xFF102D50.toInt(),
            badgeBorderColor = 0xFF3F84D4.toInt(),
            badgeTextColor = 0xFFDBEFFF.toInt()
        ),
        CategoryColorPreset(
            key = "glacier_slate",
            label = "Glacier Blue",
            isDarkText = false,
            cardFillColor = 0xFF13597D.toInt(),
            cardFocusedFillColor = 0xFF186B96.toInt(),
            cardStrokeColor = 0xFF4BB6EB.toInt(),
            cardFocusBorderColor = 0xFF7DD8FF.toInt(),
            titleTextColor = 0xFFF0FAFF.toInt(),
            iconTintColor = 0xFF38BDF8.toInt(),
            badgeBgColor = 0xFF0B354B.toInt(),
            badgeBorderColor = 0xFF2D96CC.toInt(),
            badgeTextColor = 0xFFD9F3FF.toInt()
        ),
        CategoryColorPreset(
            key = "deep_teal",
            label = "Deep Teal",
            isDarkText = false,
            cardFillColor = 0xFF115E59.toInt(),
            cardFocusedFillColor = 0xFF16736D.toInt(),
            cardStrokeColor = 0xFF40BFB6.toInt(),
            cardFocusBorderColor = 0xFF6EECE2.toInt(),
            titleTextColor = 0xFFF0FFFE.toInt(),
            iconTintColor = 0xFF2DD4BF.toInt(),
            badgeBgColor = 0xFF0A3835.toInt(),
            badgeBorderColor = 0xFF299E96.toInt(),
            badgeTextColor = 0xFFD2FAF6.toInt()
        ),
        CategoryColorPreset(
            key = "jade_emerald",
            label = "Jade",
            isDarkText = false,
            cardFillColor = 0xFF15613B.toInt(),
            cardFocusedFillColor = 0xFF1B7548.toInt(),
            cardStrokeColor = 0xFF45C987.toInt(),
            cardFocusBorderColor = 0xFF72F0B0.toInt(),
            titleTextColor = 0xFFF2FFF8.toInt(),
            iconTintColor = 0xFF34D399.toInt(),
            badgeBgColor = 0xFF0B3821.toInt(),
            badgeBorderColor = 0xFF2FA36A.toInt(),
            badgeTextColor = 0xFFD6FCE8.toInt()
        ),
        CategoryColorPreset(
            key = "soft_sage",
            label = "Sage",
            isDarkText = false,
            cardFillColor = 0xFF2A5E32.toInt(),
            cardFocusedFillColor = 0xFF34733E.toInt(),
            cardStrokeColor = 0xFF66C976.toInt(),
            cardFocusBorderColor = 0xFF94F0A3.toInt(),
            titleTextColor = 0xFFF4FFF5.toInt(),
            iconTintColor = 0xFF4ADE80.toInt(),
            badgeBgColor = 0xFF17361B.toInt(),
            badgeBorderColor = 0xFF4BA65A.toInt(),
            badgeTextColor = 0xFFDCFCE2.toInt()
        ),
        CategoryColorPreset(
            key = "olive_gold",
            label = "Olive Gold",
            isDarkText = false,
            cardFillColor = 0xFF4D5E14.toInt(),
            cardFocusedFillColor = 0xFF5D7319.toInt(),
            cardStrokeColor = 0xFFADC944.toInt(),
            cardFocusBorderColor = 0xFFD3F26B.toInt(),
            titleTextColor = 0xFFFBFFF0.toInt(),
            iconTintColor = 0xFFA3E635.toInt(),
            badgeBgColor = 0xFF2C360B.toInt(),
            badgeBorderColor = 0xFF8CA82D.toInt(),
            badgeTextColor = 0xFFEEFACA.toInt()
        ),
        CategoryColorPreset(
            key = "warm_sand",
            label = "Warm Sand",
            isDarkText = true,
            cardFillColor = 0xFFD4C4A8.toInt(),
            cardFocusedFillColor = 0xFFE3D5BC.toInt(),
            cardStrokeColor = 0xFF8C7A5B.toInt(),
            cardFocusBorderColor = 0xFFFFF0D4.toInt(),
            titleTextColor = 0xFF1A150D.toInt(),
            iconTintColor = 0xFF4A3D28.toInt(),
            badgeBgColor = 0xFFBFB093.toInt(),
            badgeBorderColor = 0xFF78674B.toInt(),
            badgeTextColor = 0xFF1A150D.toInt()
        )
    )

    val ALL_OPTIONS: List<CategoryColorPreset> = listOf(DEFAULT) + CUSTOM_PRESETS

    private val byKey: Map<String, CategoryColorPreset> = CUSTOM_PRESETS.associateBy { it.key!! }
    private val badgeStatesCache = ConcurrentHashMap<String, Drawable.ConstantState>()

    fun resolve(colorKey: String?): CategoryColorPreset {
        val clean = colorKey?.trim()
        if (clean.isNullOrEmpty()) return DEFAULT
        val lower = clean.lowercase(Locale.US)
        byKey[lower]?.let { return it }
        val hexPart = when {
            lower.startsWith("hex:") -> clean.substring(4).trim()
            lower.startsWith("#") || lower.startsWith("0x") -> clean
            else -> null
        }
        if (hexPart != null) {
            parseCustomHexColor(hexPart)?.let { parsed ->
                return fromCustomColor(parsed)
            }
        }
        return DEFAULT
    }

    /**
     * Parses user-supplied hex strings (`#RRGGBB`, `RRGGBB`, `#RGB`, `#AARRGGBB`, `#ARGB`, `0x...`).
     * Any translucent alpha is premixed over dark obsidian `#141414` so bars stay opaque and legible.
     */
    fun parseCustomHexColor(raw: String): Int? {
        var clean = raw.trim()
        if (clean.isEmpty()) return null
        if (clean.startsWith("#")) {
            clean = clean.substring(1)
        } else if (clean.startsWith("0x", ignoreCase = true)) {
            clean = clean.substring(2)
        }
        if (clean.isEmpty() || !clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return null
        }
        val argb = when (clean.length) {
            3 -> {
                val r = clean[0]
                val g = clean[1]
                val b = clean[2]
                "FF$r$r$g$g$b$b".toLong(16).toInt()
            }
            4 -> {
                val a = clean[0]
                val r = clean[1]
                val g = clean[2]
                val b = clean[3]
                "$a$a$r$r$g$g$b$b".toLong(16).toInt()
            }
            6 -> "FF$clean".toLong(16).toInt()
            8 -> clean.toLong(16).toInt()
            else -> return null
        }
        val a = Color.alpha(argb)
        if (a >= 255) return argb
        val alphaRatio = a / 255f
        val inv = 1f - alphaRatio
        val bgR = 0x14
        val bgG = 0x14
        val bgB = 0x14
        val r = (Color.red(argb) * alphaRatio + bgR * inv).toInt().coerceIn(0, 255)
        val g = (Color.green(argb) * alphaRatio + bgG * inv).toInt().coerceIn(0, 255)
        val b = (Color.blue(argb) * alphaRatio + bgB * inv).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    fun formatHexKey(@ColorInt color: Int): String {
        val opaque = color or (0xFF shl 24)
        return String.format(Locale.US, "hex:#%06X", opaque and 0xFFFFFF)
    }

    fun formatShortHex(@ColorInt color: Int): String {
        return String.format(Locale.US, "#%06X", color and 0xFFFFFF)
    }

    /**
     * Generates an adaptive [CategoryColorPreset] from any arbitrary hex color, ensuring:
     * - Unmistakably visible fill matching the chosen hex
     * - Distinct focus fill feedback (lighter on dark colors, darker/deeper on bright colors)
     * - High-contrast (>= 4.5:1) eye-pleasing text ink tuned to the color's hue & brightness
     * - Clear, bold resting border & adaptive high-contrast DPAD focus outline
     */
    fun fromCustomColor(@ColorInt rawColor: Int): CategoryColorPreset {
        val fill = rawColor or (0xFF shl 24)
        val lum = relativeLuminance(fill)
        val hsv = FloatArray(3)
        Color.colorToHSV(fill, hsv)
        val hue = hsv[0]
        val sat = hsv[1]
        val valB = hsv[2]

        val focusedFill = if (lum < 0.34) {
            if (sat < 0.12f) {
                blendColors(fill, 0xFFFFFFFF.toInt(), 0.18f)
            } else {
                blendColors(fill, hsvToColor(hue, min(1f, sat * 0.9f), 1f), 0.18f)
            }
        } else {
            blendColors(fill, 0xFF0A0C0F.toInt(), 0.16f)
        }

        // Choose harmonious ink tinted subtly toward fill hue, verifying WCAG >= 4.5 on BOTH rest & focused fill.
        val lightTinted = if (sat > 0.12f) {
            blendColors(0xFFFFFFFF.toInt(), hsvToColor(hue, min(0.55f, sat), 1f), 0.12f)
        } else {
            0xFFF8F9FA.toInt()
        }
        val darkTinted = if (sat > 0.12f) {
            blendColors(0xFF0B0D11.toInt(), hsvToColor(hue, min(0.85f, sat), 0.35f), 0.14f)
        } else {
            0xFF0B0D11.toInt()
        }
        val lightBestWorst = min(contrastRatio(lightTinted, fill), contrastRatio(lightTinted, focusedFill))
        val darkBestWorst = min(contrastRatio(darkTinted, fill), contrastRatio(darkTinted, focusedFill))

        var useDarkText = darkBestWorst > lightBestWorst
        var titleInk = if (useDarkText) darkTinted else lightTinted
        val currentContrast = max(lightBestWorst, darkBestWorst)
        if (currentContrast < 4.5) {
            val pureWhiteMin = min(contrastRatio(0xFFFFFFFF.toInt(), fill), contrastRatio(0xFFFFFFFF.toInt(), focusedFill))
            val pureBlackMin = min(contrastRatio(0xFF050608.toInt(), fill), contrastRatio(0xFF050608.toInt(), focusedFill))
            if (pureBlackMin >= pureWhiteMin) {
                titleInk = 0xFF050608.toInt()
                useDarkText = true
            } else {
                titleInk = 0xFFFFFFFF.toInt()
                useDarkText = false
            }
        }

        // Adaptive resting stroke: clear against #121212 background AND distinct from fill
        val restStroke = when {
            lum < 0.06 -> {
                if (sat > 0.14f) hsvToColor(hue, min(0.9f, sat), max(0.62f, valB + 0.36f))
                else 0xFF8C96A6.toInt()
            }
            lum < 0.35 -> {
                if (sat > 0.14f) blendColors(hsvToColor(hue, sat, min(1f, valB + 0.30f)), 0xFFFFFFFF.toInt(), 0.25f)
                else blendColors(fill, 0xFFFFFFFF.toInt(), 0.38f)
            }
            else -> {
                if (sat > 0.14f) hsvToColor(hue, min(1f, sat * 1.15f), max(0.32f, valB * 0.58f))
                else 0xFF6B7280.toInt()
            }
        }

        // Adaptive DPAD focus outline: color-tinted and crisp against both focusedFill and #121212
        val brightAccent = if (sat > 0.14f) {
            blendColors(hsvToColor(hue, min(0.65f, sat * 0.55f), 1f), 0xFFFFFFFF.toInt(), 0.52f)
        } else {
            0xFFF1F5F9.toInt()
        }
        val darkAccent = if (sat > 0.14f) {
            hsvToColor(hue, min(1f, sat), 0.42f)
        } else {
            0xFFB8860B.toInt()
        }
        val focusBorder = when {
            contrastRatio(brightAccent, focusedFill) >= 2.2 && contrastRatio(brightAccent, SCREEN_BG_DARK) >= 4.0 -> brightAccent
            lum >= 0.48 && contrastRatio(darkAccent, focusedFill) >= 2.2 -> darkAccent
            contrastRatio(0xFFFFFFFF.toInt(), focusedFill) >= 2.2 -> 0xFFFFFFFF.toInt()
            else -> 0xFF1F2937.toInt()
        }

        val badgeBg = blendColors(fill, 0xFF000000.toInt(), 0.38f)
        val badgeText = if (contrastRatio(titleInk, badgeBg) >= 4.5) titleInk else 0xFFFFFFFF.toInt()
        val hexKey = formatHexKey(fill)

        return CategoryColorPreset(
            key = hexKey,
            label = formatShortHex(fill),
            isDarkText = useDarkText,
            cardFillColor = fill,
            cardFocusedFillColor = focusedFill,
            cardStrokeColor = restStroke,
            cardFocusBorderColor = focusBorder,
            titleTextColor = titleInk,
            iconTintColor = focusBorder,
            badgeBgColor = badgeBg,
            badgeBorderColor = restStroke,
            badgeTextColor = badgeText
        )
    }

    private fun hsvToColor(h: Float, s: Float, v: Float): Int =
        Color.HSVToColor(floatArrayOf(h.coerceIn(0f, 360f), s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)))

    private fun blendColors(@ColorInt from: Int, @ColorInt to: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        val r = (Color.red(from) * inv + Color.red(to) * t).toInt().coerceIn(0, 255)
        val g = (Color.green(from) * inv + Color.green(to) * t).toInt().coerceIn(0, 255)
        val b = (Color.blue(from) * inv + Color.blue(to) * t).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    fun createCardBackground(context: Context, preset: CategoryColorPreset): Drawable {
        val density = context.resources.displayMetrics.density
        val radiusPx = SQUIRCLE_RADIUS_DP * density
        val focusStrokePx = SQUIRCLE_FOCUSED_STROKE_DP * density
        val selStrokePx = SQUIRCLE_SELECTED_STROKE_DP * density
        val normStrokePx = SQUIRCLE_NORMAL_STROKE_DP * density

        val focused = IosSquircleDrawable(
            fillColor = preset.cardFocusedFillColor,
            strokeColor = preset.cardFocusBorderColor,
            strokeWidthPx = focusStrokePx,
            cornerRadiusPx = radiusPx
        )
        val pressed = IosSquircleDrawable(
            fillColor = preset.cardFocusedFillColor,
            strokeColor = preset.cardFocusBorderColor,
            strokeWidthPx = focusStrokePx,
            cornerRadiusPx = radiusPx
        )
        val selected = IosSquircleDrawable(
            fillColor = preset.cardFocusedFillColor,
            strokeColor = preset.cardFocusBorderColor,
            strokeWidthPx = selStrokePx,
            cornerRadiusPx = radiusPx
        )
        val normal = IosSquircleDrawable(
            fillColor = preset.cardFillColor,
            strokeColor = preset.cardStrokeColor,
            strokeWidthPx = normStrokePx,
            cornerRadiusPx = radiusPx
        )

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_selected), selected)
            addState(StateSet.WILD_CARD, normal)
        }
    }

    /**
     * Compact pill background for color picker swatches matching the Obsidian Gold dialog system
     * (crisp 1.5dp resting border, 2.5dp focused/selected border, 10dp corners).
     */
    fun createSwatchBackground(context: Context, preset: CategoryColorPreset): Drawable {
        val density = context.resources.displayMetrics.density
        val radiusPx = 10f * density
        val focusStrokePx = (2.5f * density).toInt().coerceAtLeast(2)
        val selStrokePx = (2.2f * density).toInt().coerceAtLeast(2)
        val normStrokePx = (1.5f * density).toInt().coerceAtLeast(1)

        fun pill(@ColorInt fill: Int, @ColorInt stroke: Int, strokeW: Int): GradientDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(fill)
                setStroke(strokeW, stroke)
            }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), pill(preset.cardFocusedFillColor, preset.cardFocusBorderColor, focusStrokePx))
            addState(intArrayOf(android.R.attr.state_pressed), pill(preset.cardFocusedFillColor, preset.cardFocusBorderColor, focusStrokePx))
            addState(intArrayOf(android.R.attr.state_selected), pill(preset.cardFocusedFillColor, preset.cardFocusBorderColor, selStrokePx))
            addState(StateSet.WILD_CARD, pill(preset.cardFillColor, preset.cardStrokeColor, normStrokePx))
        }
    }

    fun createBadgeBackground(context: Context, preset: CategoryColorPreset): Drawable {
        val density = context.resources.displayMetrics.density
        val cacheKey = "${preset.key ?: "default"}:${(density * 100).toInt()}"
        val cachedState = badgeStatesCache[cacheKey]
        if (cachedState != null) {
            return cachedState.newDrawable(context.resources)
        }
        val radiusPx = 12f * density
        val strokePx = (1.2f * density).toInt().coerceAtLeast(1)
        val gd = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(preset.badgeBgColor)
            setStroke(strokePx, preset.badgeBorderColor)
        }
        gd.constantState?.let { badgeStatesCache.putIfAbsent(cacheKey, it) }
        return gd
    }

    /**
     * Builds a true 1:1 Apple iOS continuous rounded rectangle (`CALayerCornerCurve.continuous` /
     * 60% corner smoothing triple cubic Bézier contour) with C1-continuous tangent joins.
     */
    fun buildIosContinuousRoundedRectPath(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        cornerRadiusPx: Float,
        outPath: Path
    ) {
        buildContinuousRoundedRectPath(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            cornerRadiusPx = cornerRadiusPx,
            smoothing = 1.0f,
            outPath = outPath
        )
    }

    /**
     * Builds a C1-continuous rounded rectangle interpolating smoothly from a standard circular
     * rounded corner (`smoothing = 0f`) to Apple's iOS continuous squircle (`smoothing = 1f`).
     */
    fun buildContinuousRoundedRectPath(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        cornerRadiusPx: Float,
        smoothing: Float,
        outPath: Path
    ) {
        outPath.reset()
        val w = (right - left).coerceAtLeast(0f)
        val h = (bottom - top).coerceAtLeast(0f)
        if (w <= 0.5f || h <= 0.5f) return

        val s = smoothing.coerceIn(0f, 1f)
        // Exact collinear 20-degree shoulder join ratios:
        // s = 0f is a 3-segment circular arc (20° / 50° / 20°); s = 1f is Apple's 60% continuous curve.
        val pRatio = 1.0f + (1.528665f - 1.0f) * s
        val c1Ratio = 0.883349f + (1.088493f - 0.883349f) * s
        val c2xRatio = 0.767596f + (0.868407f - 0.767596f) * s
        val c2yRatio = 0.020410f * (1.0f - s)
        val jxRatio = 0.657980f + (0.631494f - 0.657980f) * s
        val jyRatio = 0.060307f + (0.086229f - 0.060307f) * s
        val m1xRatio = 0.380213f + (0.372824f - 0.380213f) * s
        val m1yRatio = 0.161406f + (0.180378f - 0.161406f) * s

        // Leave >0.5px margin below min(w, h) * 0.5f so outlines stay strictly convex under float32.
        val maxSpan = ((min(w, h) * 0.495f) - 0.5f).coerceAtLeast(0f)
        val desiredSpan = (cornerRadiusPx.coerceAtLeast(0f)) * pRatio
        val p = min(desiredSpan, maxSpan)
        if (p <= 0.5f) {
            outPath.addRect(left, top, right, bottom, Path.Direction.CW)
            return
        }
        val u = p / pRatio

        val c1 = c1Ratio * u
        val c2x = c2xRatio * u
        val c2y = c2yRatio * u
        val jx = jxRatio * u
        val jy = jyRatio * u
        val m1x = m1xRatio * u
        val m1y = m1yRatio * u

        // Top edge -> Top-Right corner
        outPath.moveTo(left + p, top)
        outPath.lineTo(right - p, top)
        outPath.cubicTo(right - c1, top, right - c2x, top + c2y, right - jx, top + jy)
        outPath.cubicTo(right - m1x, top + m1y, right - m1y, top + m1x, right - jy, top + jx)
        outPath.cubicTo(right - c2y, top + c2x, right, top + c1, right, top + p)

        // Right edge -> Bottom-Right corner
        outPath.lineTo(right, bottom - p)
        outPath.cubicTo(right, bottom - c1, right - c2y, bottom - c2x, right - jy, bottom - jx)
        outPath.cubicTo(right - m1y, bottom - m1x, right - m1x, bottom - m1y, right - jx, bottom - jy)
        outPath.cubicTo(right - c2x, bottom - c2y, right - c1, bottom, right - p, bottom)

        // Bottom edge -> Bottom-Left corner
        outPath.lineTo(left + p, bottom)
        outPath.cubicTo(left + c1, bottom, left + c2x, bottom - c2y, left + jx, bottom - jy)
        outPath.cubicTo(left + m1x, bottom - m1y, left + m1y, bottom - m1x, left + jy, bottom - jx)
        outPath.cubicTo(left + c2y, bottom - c2x, left, bottom - c1, left, bottom - p)

        // Left edge -> Top-Left corner
        outPath.lineTo(left, top + p)
        outPath.cubicTo(left, top + c1, left + c2y, top + c2x, left + jy, top + jx)
        outPath.cubicTo(left + m1y, top + m1x, left + m1x, top + m1y, left + jx, top + jy)
        outPath.cubicTo(left + c2x, top + c2y, left + c1, top, left + p, top)

        outPath.close()
    }

    /**
     * Zero-allocation-per-frame Drawable rendering an Apple iOS continuous rounded-corner bar
     * with a crisp filled interior and bold outer border.
     */
    class IosSquircleDrawable(
        @ColorInt val fillColor: Int,
        @ColorInt val strokeColor: Int,
        val strokeWidthPx: Float,
        val cornerRadiusPx: Float
    ) : Drawable() {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = strokeColor
            strokeWidth = strokeWidthPx
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val fillPath = Path()
        private val strokePath = Path()

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            rebuildPaths(bounds)
        }

        private fun rebuildPaths(bounds: Rect) {
            val l = bounds.left.toFloat()
            val t = bounds.top.toFloat()
            val r = bounds.right.toFloat()
            val b = bounds.bottom.toFloat()
            if (r - l <= 0f || b - t <= 0f) {
                fillPath.reset()
                strokePath.reset()
                return
            }
            val halfStroke = strokeWidthPx * 0.5f
            val innerRadius = (cornerRadiusPx - halfStroke).coerceAtLeast(0f)
            buildIosContinuousRoundedRectPath(
                left = l + halfStroke,
                top = t + halfStroke,
                right = r - halfStroke,
                bottom = b - halfStroke,
                cornerRadiusPx = innerRadius,
                outPath = strokePath
            )
            // Keep fill strictly within inner stroke centerline to avoid hairline halo artifacts
            buildIosContinuousRoundedRectPath(
                left = l + halfStroke,
                top = t + halfStroke,
                right = r - halfStroke,
                bottom = b - halfStroke,
                cornerRadiusPx = innerRadius,
                outPath = fillPath
            )
        }

        override fun draw(canvas: Canvas) {
            if (fillPath.isEmpty) {
                val b = bounds
                if (!b.isEmpty) rebuildPaths(b) else return
            }
            canvas.drawPath(fillPath, fillPaint)
            if (strokeWidthPx > 0f) {
                canvas.drawPath(strokePath, strokePaint)
            }
        }

        override fun getOutline(outline: Outline) {
            val b = bounds
            if (b.isEmpty) return
            if (fillPath.isEmpty) rebuildPaths(b)
            val fallbackRadius = min(cornerRadiusPx, min(b.width(), b.height()) * 0.5f).coerceAtLeast(0f)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    outline.setPath(fillPath)
                } else {
                    @Suppress("DEPRECATION")
                    if (fillPath.isConvex) {
                        outline.setConvexPath(fillPath)
                    } else {
                        outline.setRoundRect(b, fallbackRadius)
                    }
                }
            } catch (_: Throwable) {
                outline.setRoundRect(b, fallbackRadius)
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

    fun relativeLuminance(@ColorInt color: Int): Double {
        fun linearize(channel: Int): Double {
            val v = channel / 255.0
            return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linearize(Color.red(color)) +
            0.7152 * linearize(Color.green(color)) +
            0.0722 * linearize(Color.blue(color))
    }

    fun contrastRatio(@ColorInt fg: Int, @ColorInt bg: Int): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }
}
