package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import com.example.R
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion

class AddSourceTypeDialog(
    private val context: Context,
    private val onSelectM3u: (hostDialog: Dialog, hostContainer: ViewGroup) -> Unit,
    private val onSelectStalker: (hostDialog: Dialog, hostContainer: ViewGroup) -> Unit,
    private val onCancelled: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_Dialog)
    private val hostContainer: FrameLayout = FrameLayout(context).apply {
        clipChildren = false
        clipToPadding = false
    }
    private val btnM3u: View
    private var transitioning = false

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_add_source_type, hostContainer, false)
        hostContainer.addView(
            view,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        dialog.setContentView(hostContainer)

        btnM3u = view.findViewById(R.id.btn_source_type_m3u)
        val btnStalker: View = view.findViewById(R.id.btn_source_type_stalker)
        val btnCancel: Button = view.findViewById(R.id.btn_source_type_cancel)

        FocusUtils.applyFocusHighlight(btnM3u, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnM3u)
        FocusUtils.applyDpadPressFeedback(btnM3u, pressFactor = 0.96f)
        FocusUtils.applyFocusHighlight(btnStalker, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnStalker)
        FocusUtils.applyDpadPressFeedback(btnStalker, pressFactor = 0.96f)
        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.95f)

        var chosen = false
        btnM3u.setOnClickListener {
            if (transitioning) return@setOnClickListener
            transitioning = true
            chosen = true
            onSelectM3u(dialog, hostContainer)
        }
        btnStalker.setOnClickListener {
            if (transitioning) return@setOnClickListener
            transitioning = true
            chosen = true
            onSelectStalker(dialog, hostContainer)
        }
        btnCancel.setOnClickListener {
            if (transitioning) return@setOnClickListener
            transitioning = true
            ZenMotion.dismissDialogSmooth(dialog)
        }
        dialog.setOnDismissListener {
            if (!chosen) onCancelled()
        }
    }

    fun show() {
        val isMobileLandscape = !MobileScreenHelper.isTelevisionDevice(context) && !MobileScreenHelper.isPortrait(context)
        if (isMobileLandscape) {
            applyMobileLandscapeLayout()
        }
        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            MobileScreenHelper.applyImmersiveFullscreen(window, context)
            val dm = context.resources.displayMetrics
            val maxW = if (isMobileLandscape) 640 else 480
            val targetWidth = minOf((maxW * dm.density).toInt(), (dm.widthPixels * 0.92f).toInt())
            window.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        btnM3u.post { btnM3u.requestFocus() }
    }

    private fun applyMobileLandscapeLayout() {
        val content = hostContainer.getChildAt(0) as? android.widget.LinearLayout ?: return
        val density = context.resources.displayMetrics.density
        val dp: (Float) -> Int = { (it * density + 0.5f).toInt() }
        val btnStalker = content.findViewById<View>(R.id.btn_source_type_stalker) ?: return
        val btnCancel = content.findViewById<Button>(R.id.btn_source_type_cancel) ?: return
        content.setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
        (content.getChildAt(0) as? android.widget.TextView)?.textSize = 15.5f
        (content.getChildAt(1)?.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = dp(2f)

        val insertIdx = content.indexOfChild(btnM3u)
        content.removeView(btnM3u)
        content.removeView(btnStalker)
        val row = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10f) }
        }
        btnM3u.layoutParams = android.widget.LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f
        ).apply { marginEnd = dp(6f) }
        btnStalker.layoutParams = android.widget.LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f
        ).apply { marginStart = dp(6f) }
        btnM3u.minimumHeight = dp(58f)
        btnStalker.minimumHeight = dp(58f)
        btnM3u.setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        btnStalker.setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        row.addView(btnM3u)
        row.addView(btnStalker)
        content.addView(row, insertIdx)

        ((btnCancel.parent as? View)?.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = dp(10f)
        (btnCancel.layoutParams as? ViewGroup.MarginLayoutParams)?.height = dp(42f)
    }
}
