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
        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            MobileScreenHelper.applyImmersiveFullscreen(window, context)
            val dm = context.resources.displayMetrics
            val targetWidth = minOf((480 * dm.density).toInt(), (dm.widthPixels * 0.90f).toInt())
            window.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        btnM3u.post { btnM3u.requestFocus() }
    }
}
