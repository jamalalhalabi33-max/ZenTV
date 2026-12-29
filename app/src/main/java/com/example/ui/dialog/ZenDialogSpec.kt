package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import com.example.R
import com.example.ui.util.MobileScreenHelper
import java.lang.ref.WeakReference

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

    private class DialogOrientationEntry(
        dialog: Dialog,
        val ownerKey: Any,
        val onConfigChanged: (Configuration) -> Unit
    ) {
        val dialogRef: WeakReference<Dialog> = WeakReference(dialog)
    }

    private val activeDialogs = ArrayList<DialogOrientationEntry>()

    /**
     * Registers an open dialog to receive live [Configuration] updates on orientation changes
     * without closing/reopening it. Safe against leaks via [WeakReference] and auto-pruning.
     */
    fun registerActiveDialog(
        dialog: Dialog,
        ownerKey: Any = dialog,
        onConfigChanged: (Configuration) -> Unit
    ): () -> Unit {
        synchronized(activeDialogs) {
            activeDialogs.removeAll { entry ->
                val d = entry.dialogRef.get()
                d == null || (d === dialog && entry.ownerKey === ownerKey)
            }
            activeDialogs.add(DialogOrientationEntry(dialog, ownerKey, onConfigChanged))
        }
        return {
            synchronized(activeDialogs) {
                activeDialogs.removeAll { entry ->
                    val d = entry.dialogRef.get()
                    d == null || (d === dialog && entry.ownerKey === ownerKey)
                }
            }
        }
    }

    /**
     * Notifies every currently showing dialog (including nested menus/popups) in open order
     * so each one adapts its layout live when mobile orientation changes.
     */
    fun notifyConfigurationChanged(newConfig: Configuration) {
        val snapshot: List<Pair<Dialog, (Configuration) -> Unit>> = synchronized(activeDialogs) {
            val iter = activeDialogs.iterator()
            val live = ArrayList<Pair<Dialog, (Configuration) -> Unit>>(activeDialogs.size)
            while (iter.hasNext()) {
                val entry = iter.next()
                val d = entry.dialogRef.get()
                if (d == null) {
                    iter.remove()
                } else if (d.isShowing) {
                    live.add(d to entry.onConfigChanged)
                }
            }
            live
        }
        for ((dialog, callback) in snapshot) {
            if (dialog.isShowing) {
                callback(newConfig)
            }
        }
    }

    internal fun activeDialogCountForTest(): Int = synchronized(activeDialogs) {
        activeDialogs.removeAll { entry ->
            val d = entry.dialogRef.get()
            d == null || !d.isShowing
        }
        activeDialogs.size
    }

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

    fun of(context: Context, config: Configuration? = null): Metrics {
        val cfg = config ?: context.resources.configuration
        val isTv = (cfg.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION ||
            MobileScreenHelper.isTelevisionDevice(context)
        val isPortrait = !isTv && MobileScreenHelper.isPortrait(context, cfg)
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
     * Returns `(widthPx, heightPx)` reflecting [config] immediately inside `onConfigurationChanged`,
     * avoiding stale `displayMetrics` values before Android finishes rotating the window.
     */
    fun effectiveDisplaySizePx(context: Context, config: Configuration? = null): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        if (config != null) {
            val density = dm.density.takeIf { it > 0f } ?: 1f
            if (config.screenWidthDp > 0 && config.screenHeightDp > 0) {
                val w = (config.screenWidthDp * density + 0.5f).toInt().coerceAtLeast(1)
                val h = (config.screenHeightDp * density + 0.5f).toInt().coerceAtLeast(1)
                return w to h
            }
            val dmW = dm.widthPixels.coerceAtLeast(1)
            val dmH = dm.heightPixels.coerceAtLeast(1)
            val wantPortrait = config.orientation == Configuration.ORIENTATION_PORTRAIT
            val dmPortrait = dmH >= dmW
            return if (config.orientation != Configuration.ORIENTATION_UNDEFINED && wantPortrait != dmPortrait) {
                dmH to dmW
            } else {
                dmW to dmH
            }
        }
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    /**
     * Optical glyph scale compensation inside uniform icon chips so solid shapes (heart, star)
     * visually match lighter stroke/path silhouettes (pencil, trash, copy, image, palette).
     */
    fun opticalIconScale(iconRes: Int): Float = when (iconRes) {
        R.drawable.ic_nav_favorites -> 0.84f
        R.drawable.ic_star_filled -> 0.90f
        R.drawable.ic_move_out -> 0.88f
        R.drawable.ic_move_category -> 0.94f
        else -> 1.0f
    }

    fun computeDialogWidthPx(
        context: Context,
        maxWidthDp: Float = of(context).maxWidthDp,
        config: Configuration? = null
    ): Int {
        val dm = context.resources.displayMetrics
        val (screenW, _) = effectiveDisplaySizePx(context, config)
        return minOf((maxWidthDp * dm.density + 0.5f).toInt(), (screenW * 0.92f).toInt())
    }

    fun applyWindowBounds(
        context: Context,
        window: Window,
        maxWidthDp: Float = of(context).maxWidthDp,
        forFormInput: Boolean = false,
        contentView: View? = null,
        config: Configuration? = null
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
        val (_, screenH) = effectiveDisplaySizePx(context, config)
        val targetWidth = computeDialogWidthPx(context, maxWidthDp, config)
        val maxHeight = (screenH * 0.90f).toInt().coerceAtLeast(1)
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
