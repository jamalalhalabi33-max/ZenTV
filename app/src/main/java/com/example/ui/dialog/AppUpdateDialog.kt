package com.example.ui.dialog

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.example.BuildConfig
import com.example.R
import com.example.data.update.AppUpdateInfo
import com.example.data.update.GitHubReleaseUpdater
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenToast

/**
 * Minimal bottom-sheet popup for announcing an available GitHub Release and opening its
 * download link in the user's browser/system handler via [Intent.ACTION_VIEW].
 *
 * Uses exact [StarterTabPickerDialog] positioning, sizing, and GPU-composited slide animations
 * (`Theme_ZenTV_SheetDialog`) across TV, mobile portrait, and mobile landscape.
 */
class AppUpdateDialog(
    private val context: Context,
    private val updateInfo: AppUpdateInfo,
    private val currentVersionName: String = BuildConfig.VERSION_NAME,
    private val onDownloadLaunched: (AppUpdateInfo) -> Unit = {},
    private val onDismissed: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)

    private val rootView: View
    private val tvTitle: TextView
    private val summaryCard: View
    private val iconBox: View
    private val tvVersions: TextView
    private val tvSize: TextView
    private val footerRow: View
    private val btnCancel: Button
    private val btnDownload: Button

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_app_update, null)
        rootView = view
        dialog.setContentView(view)

        tvTitle = view.findViewById(R.id.tv_update_dialog_title)
        summaryCard = view.findViewById(R.id.ll_update_summary_card)
        iconBox = view.findViewById(R.id.fl_update_icon_box)
        tvVersions = view.findViewById(R.id.tv_update_versions)
        tvSize = view.findViewById(R.id.tv_update_size)
        footerRow = view.findViewById(R.id.ll_update_footer)
        btnCancel = view.findViewById(R.id.btn_update_cancel)
        btnDownload = view.findViewById(R.id.btn_update_download)

        val localLabel = "v${GitHubReleaseUpdater.normalizeVersionString(currentVersionName)}"
        val remoteLabel = "v${updateInfo.versionName}"
        tvVersions.text = "$localLabel  \u2192  $remoteLabel"

        val formattedSize = GitHubReleaseUpdater.formatByteSize(updateInfo.assetSizeBytes)
        if (formattedSize.isNotEmpty()) {
            tvSize.text = formattedSize
            tvSize.visibility = View.VISIBLE
        } else {
            tvSize.visibility = View.GONE
        }

        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel, pressScale = 0.96f)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.96f)

        FocusUtils.applyFocusHighlight(btnDownload, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnDownload, pressScale = 0.96f)
        FocusUtils.applyDpadPressFeedback(btnDownload, pressFactor = 0.96f)

        var acted = false
        btnCancel.setOnClickListener {
            if (acted) return@setOnClickListener
            acted = true
            dialog.dismiss()
        }

        btnDownload.setOnClickListener {
            if (acted) return@setOnClickListener
            acted = true
            dialog.dismiss()
            launchExternalDownload()
            onDownloadLaunched(updateInfo)
        }

        applySpec()
        wireButtonFocus()

        dialog.setOnDismissListener {
            onDismissed()
        }
    }

    private fun launchExternalDownload() {
        val targetUrl = updateInfo.assetDownloadUrl.ifBlank { updateInfo.releaseHtmlUrl }
        if (targetUrl.isBlank()) return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            ZenToast.show(
                context,
                R.string.update_dialog_no_browser_toast,
                ZenToast.LENGTH_SHORT
            )
        }
    }

    private fun applySpec() {
        val spec = ZenDialogSpec.of(context)
        val px: (Float) -> Int = { ZenDialogSpec.dp(context, it) }
        val pad = px(spec.paddingDp)
        val ctrlH = px(maxOf(spec.controlHeightDp, 48f))
        val btnMinW = px(spec.footerBtnMinWidthDp)
        val btnGap = px(spec.footerBtnGapDp)
        val iconSize = px(spec.sourceCardIconSizeDp)
        val iconPad = px(spec.sourceCardIconPadDp)

        rootView.setPadding(pad, pad, pad, pad)
        tvTitle.textSize = spec.formTitleSizeSp

        (summaryCard.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin =
            px(spec.headerToContentDp)
        iconBox.layoutParams = iconBox.layoutParams.apply {
            width = iconSize
            height = iconSize
        }
        iconBox.setPadding(iconPad, iconPad, iconPad, iconPad)

        tvVersions.textSize = if (spec.isMobileLandscape) 13.5f else 14.5f
        tvSize.textSize = if (spec.isMobileLandscape) 11.5f else 12.5f

        (footerRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.footerTopGapDp)

        btnCancel.apply {
            minWidth = btnMinW
            minimumWidth = btnMinW
            textSize = spec.buttonTextSizeSp
            (layoutParams as? ViewGroup.MarginLayoutParams)?.height = ctrlH
        }
        btnDownload.apply {
            minWidth = btnMinW
            minimumWidth = btnMinW
            textSize = spec.buttonTextSizeSp
            (layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ctrlH
                marginStart = btnGap
            }
        }
    }

    private fun wireButtonFocus() {
        val isRtl = rootView.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val leftBtn = if (isRtl) btnDownload else btnCancel
        val rightBtn = if (isRtl) btnCancel else btnDownload

        leftBtn.nextFocusLeftId = leftBtn.id
        leftBtn.nextFocusRightId = rightBtn.id
        leftBtn.nextFocusUpId = leftBtn.id
        leftBtn.nextFocusDownId = leftBtn.id

        rightBtn.nextFocusLeftId = leftBtn.id
        rightBtn.nextFocusRightId = rightBtn.id
        rightBtn.nextFocusUpId = rightBtn.id
        rightBtn.nextFocusDownId = rightBtn.id

        val keyGuard = View.OnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> true
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (v === rightBtn) leftBtn.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (v === leftBtn) rightBtn.requestFocus()
                    true
                }
                else -> false
            }
        }
        btnCancel.setOnKeyListener(keyGuard)
        btnDownload.setOnKeyListener(keyGuard)
    }

    private fun prepareWindowBeforeShow() {
        val spec = ZenDialogSpec.of(context)
        val dm = context.resources.displayMetrics
        val bottomMarginPx = ZenDialogSpec.dp(context, 16f)
        val targetWidth = ZenDialogSpec.computeDialogWidthPx(context, spec.maxWidthDp)
        val maxHeight = ((dm.heightPixels * 0.88f).toInt() - bottomMarginPx).coerceAtLeast(1)
        val cfgDir = context.resources.configuration.layoutDirection

        dialog.window?.let { window ->
            window.decorView.layoutDirection = cfgDir
            rootView.layoutDirection = cfgDir
            rootView.measure(
                View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val targetHeight = if (rootView.measuredHeight > maxHeight) {
                maxHeight
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            val attrs = window.attributes
            val targetGravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            if (attrs.gravity != targetGravity || attrs.y != bottomMarginPx) {
                window.setGravity(targetGravity)
                window.attributes = attrs.apply {
                    y = bottomMarginPx
                }
            }
            window.setLayout(targetWidth, targetHeight)
        }
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun getDialogForTest(): Dialog = dialog

    fun show() {
        dialog.create()
        prepareWindowBeforeShow()
        dialog.show()
        dialog.window?.let { MobileScreenHelper.applyImmersiveFullscreen(it, context) }
        btnDownload.post { btnDownload.requestFocus() }
    }
}
