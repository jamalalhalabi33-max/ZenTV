package com.example.ui.dialog

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import com.example.R
import com.example.ui.util.MobileScreenHelper

/**
 * Single source of truth for dialog & menu geometry across Mobile Landscape,
 * Mobile Portrait, and Android TV — matching a unified Obsidian Gold grid.
 *
 * Mobile Landscape tokens (at 3x density ≈ 2408×1080):
 * - Width: 500dp (≈1500px), uniform padding: 14dp (≈42px) on all 4 sides
 * - Controls (fields, menu rows, footer buttons): 36dp (≈108px)
 * - Gutters (columns & rows): 8dp (≈24px)
 * - Label-to-field: 4dp (≈12px), form group gap: 12dp (≈36px)
 * - Header-to-content: 12dp (≈36px)
 * - Footer buttons: minWidth 100dp (≈300px), identical height, 8dp gap, right-aligned
 * - Menu icon chip: 24dp (≈72px) with 6dp inset on left/top/bottom inside 36dp row
 */
internal object ZenDialogSpec {

    data class Metrics(
        val isTv: Boolean,
        val isMobileLandscape: Boolean,
        val isPortrait: Boolean,
        val maxWidthDp: Float,
        val paddingDp: Float,
        val headerToContentDp: Float,
        val controlHeightDp: Float,
        val gutterDp: Float,
        val labelToFieldDp: Float,
        val groupGapDp: Float,
        val footerTopGapDp: Float,
        val footerBtnMinWidthDp: Float,
        val footerBtnGapDp: Float,
        val iconChipSizeDp: Float,
        val iconChipInsetDp: Float,
        val iconChipPadDp: Float,
        val titleSizeSp: Float,
        val formTitleSizeSp: Float,
        val subtitleSizeSp: Float,
        val labelSizeSp: Float,
        val rowLabelSizeSp: Float,
        val sourceCardTitleSizeSp: Float,
        val sourceCardHeightDp: Float,
        val sourceCardPadDp: Float,
        val sourceCardIconSizeDp: Float,
        val sourceCardIconPadDp: Float,
        val buttonTextSizeSp: Float,
        val useTwoColumnMenu: Boolean
    )

    fun of(context: Context): Metrics {
        val isTv = MobileScreenHelper.isTelevisionDevice(context)
        val isPortrait = !isTv && MobileScreenHelper.isPortrait(context)
        val isMobileLandscape = !isTv && !isPortrait
        return when {
            isMobileLandscape -> Metrics(
                isTv = false,
                isMobileLandscape = true,
                isPortrait = false,
                maxWidthDp = 500f,
                paddingDp = 14f,
                headerToContentDp = 12f,
                controlHeightDp = 36f,
                gutterDp = 8f,
                labelToFieldDp = 4f,
                groupGapDp = 12f,
                footerTopGapDp = 12f,
                footerBtnMinWidthDp = 100f,
                footerBtnGapDp = 8f,
                iconChipSizeDp = 24f,
                iconChipInsetDp = 6f,
                iconChipPadDp = 5f,
                titleSizeSp = 15f,
                formTitleSizeSp = 19f,
                subtitleSizeSp = 11.5f,
                labelSizeSp = 11f,
                rowLabelSizeSp = 12.5f,
                sourceCardTitleSizeSp = 14.5f,
                sourceCardHeightDp = 56f,
                sourceCardPadDp = 12f,
                sourceCardIconSizeDp = 32f,
                sourceCardIconPadDp = 7f,
                buttonTextSizeSp = 12.5f,
                useTwoColumnMenu = true
            )
            isTv -> Metrics(
                isTv = true,
                isMobileLandscape = false,
                isPortrait = false,
                maxWidthDp = 540f,
                paddingDp = 18f,
                headerToContentDp = 16f,
                controlHeightDp = 44f,
                gutterDp = 10f,
                labelToFieldDp = 5f,
                groupGapDp = 14f,
                footerTopGapDp = 16f,
                footerBtnMinWidthDp = 116f,
                footerBtnGapDp = 10f,
                iconChipSizeDp = 30f,
                iconChipInsetDp = 7f,
                iconChipPadDp = 6f,
                titleSizeSp = 16.5f,
                formTitleSizeSp = 21.5f,
                subtitleSizeSp = 12f,
                labelSizeSp = 11.5f,
                rowLabelSizeSp = 13.5f,
                sourceCardTitleSizeSp = 16.5f,
                sourceCardHeightDp = 64f,
                sourceCardPadDp = 14f,
                sourceCardIconSizeDp = 36f,
                sourceCardIconPadDp = 8f,
                buttonTextSizeSp = 13f,
                useTwoColumnMenu = true
            )
            else -> Metrics(
                isTv = false,
                isMobileLandscape = false,
                isPortrait = true,
                maxWidthDp = 460f,
                paddingDp = 18f,
                headerToContentDp = 14f,
                controlHeightDp = 44f,
                gutterDp = 10f,
                labelToFieldDp = 5f,
                groupGapDp = 12f,
                footerTopGapDp = 14f,
                footerBtnMinWidthDp = 108f,
                footerBtnGapDp = 10f,
                iconChipSizeDp = 28f,
                iconChipInsetDp = 8f,
                iconChipPadDp = 6f,
                titleSizeSp = 16f,
                formTitleSizeSp = 20f,
                subtitleSizeSp = 12f,
                labelSizeSp = 11.5f,
                rowLabelSizeSp = 13.5f,
                sourceCardTitleSizeSp = 15.5f,
                sourceCardHeightDp = 60f,
                sourceCardPadDp = 13f,
                sourceCardIconSizeDp = 34f,
                sourceCardIconPadDp = 7f,
                buttonTextSizeSp = 13f,
                useTwoColumnMenu = false
            )
        }
    }

    fun dp(context: Context, valueDp: Float): Int =
        (valueDp * context.resources.displayMetrics.density + 0.5f).toInt()

    /**
     * Optical glyph scale compensation inside uniform icon chips so solid shapes (heart, star)
     * visually match lighter stroke/path silhouettes (pencil, trash, copy, image, palette).
     */
    fun opticalIconScale(iconRes: Int): Float = when (iconRes) {
        R.drawable.ic_nav_favorites -> 0.84f
        R.drawable.ic_star_filled -> 0.90f
        R.drawable.ic_image_edit,
        R.drawable.ic_palette,
        R.drawable.ic_copy_link -> 0.94f
        else -> 1.0f
    }

    fun computeDialogWidthPx(context: Context, maxWidthDp: Float = of(context).maxWidthDp): Int {
        val dm = context.resources.displayMetrics
        return minOf((maxWidthDp * dm.density + 0.5f).toInt(), (dm.widthPixels * 0.92f).toInt())
    }

    fun applyWindowBounds(
        context: Context,
        window: Window,
        maxWidthDp: Float = of(context).maxWidthDp,
        forFormInput: Boolean = false,
        contentView: View? = null
    ) {
        window.setBackgroundDrawableResource(android.R.color.transparent)
        if (forFormInput) {
            @Suppress("DEPRECATION")
            val mode = WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                if (MobileScreenHelper.isTelevisionDevice(context)) {
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                } else {
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                }
            window.setSoftInputMode(mode)
        }
        MobileScreenHelper.applyImmersiveFullscreen(window, context)
        val dm = context.resources.displayMetrics
        val targetWidth = computeDialogWidthPx(context, maxWidthDp)
        val maxHeight = (dm.heightPixels * 0.90f).toInt().coerceAtLeast(1)
        var targetHeight = ViewGroup.LayoutParams.WRAP_CONTENT
        val viewToMeasure = contentView ?: window.findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)
        if (viewToMeasure != null) {
            viewToMeasure.measure(
                View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            if (viewToMeasure.measuredHeight > maxHeight) {
                targetHeight = maxHeight
            }
        }
        window.setLayout(targetWidth, targetHeight)
    }
}
