package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import com.example.R
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion

class AddSourceTypeDialog(
    private val context: Context,
    private val onSelectM3u: () -> Unit,
    private val onSelectStalker: () -> Unit,
    private val onCancelled: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_Dialog)

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_add_source_type, null)
        dialog.setContentView(view)

        val btnM3u: View = view.findViewById(R.id.btn_source_type_m3u)
        val btnStalker: View = view.findViewById(R.id.btn_source_type_stalker)
        val btnCancel: Button = view.findViewById(R.id.btn_source_type_cancel)

        FocusUtils.applyFocusHighlight(btnM3u, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnM3u)
        FocusUtils.applyFocusHighlight(btnStalker, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnStalker)
        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel)

        var chosen = false
        btnM3u.setOnClickListener {
            chosen = true
            dialog.dismiss()
            onSelectM3u()
        }
        btnStalker.setOnClickListener {
            chosen = true
            dialog.dismiss()
            onSelectStalker()
        }
        btnCancel.setOnClickListener {
            dialog.dismiss()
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
    }
}
