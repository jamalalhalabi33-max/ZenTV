package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.example.R
import com.example.ui.util.FocusUtils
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
    private val rootView: View
    private val btnM3u: View
    private val btnStalker: View
    private var transitioning = false
    private var unregisterOrientation: (() -> Unit)? = null

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_add_source_type, hostContainer, false)
        rootView = view
        hostContainer.addView(
            view,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        dialog.setContentView(hostContainer)

        btnM3u = view.findViewById(R.id.btn_source_type_m3u)
        btnStalker = view.findViewById(R.id.btn_source_type_stalker)

        FocusUtils.applyFocusHighlight(btnM3u, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnM3u, pressScale = 0.97f)
        FocusUtils.applyDpadPressFeedback(btnM3u, pressFactor = 0.97f)
        FocusUtils.applyFocusHighlight(btnStalker, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnStalker, pressScale = 0.97f)
        FocusUtils.applyDpadPressFeedback(btnStalker, pressFactor = 0.97f)
        FocusUtils.attachVisualHorizontalRow(btnM3u, btnStalker)

        var chosen = false
        btnM3u.setOnClickListener {
            if (transitioning) return@setOnClickListener
            transitioning = true
            chosen = true
            unregisterOrientation?.invoke()
            unregisterOrientation = null
            onSelectM3u(dialog, hostContainer)
        }
        btnStalker.setOnClickListener {
            if (transitioning) return@setOnClickListener
            transitioning = true
            chosen = true
            unregisterOrientation?.invoke()
            unregisterOrientation = null
            onSelectStalker(dialog, hostContainer)
        }
        dialog.setOnDismissListener {
            unregisterOrientation?.invoke()
            unregisterOrientation = null
            if (!chosen) onCancelled()
        }
    }

    private fun applySpec(config: android.content.res.Configuration? = null) {
        val m = ZenDialogSpec.of(context, config)
        val px: (Float) -> Int = { ZenDialogSpec.dp(context, it) }
        val pad = px(m.paddingDp)
        val gutter = px(m.gutterDp)
        val halfGutter = gutter / 2
        val cardH = px(m.sourceCardHeightDp)
        val cardPad = px(m.sourceCardPadDp)
        val iconSize = px(m.sourceCardIconSizeDp)
        val iconPad = px(m.sourceCardIconPadDp)

        rootView.findViewById<LinearLayout>(R.id.ll_dialog_source_type_content)?.setPadding(pad, pad, pad, pad)
        rootView.findViewById<TextView>(R.id.tv_source_type_title)?.textSize = m.formTitleSizeSp
        rootView.findViewById<TextView>(R.id.tv_source_type_subtitle)?.visibility = View.GONE

        val optionsRow = rootView.findViewById<LinearLayout>(R.id.ll_source_type_options)
        optionsRow?.apply {
            orientation = if (m.isPortrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            isBaselineAligned = false
            (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.headerToContentDp)
        }

        btnM3u.setPadding(cardPad, cardPad, cardPad, cardPad)
        btnStalker.setPadding(cardPad, cardPad, cardPad, cardPad)

        listOf(
            R.id.fl_source_m3u_icon_box,
            R.id.fl_source_stalker_icon_box
        ).forEach { id ->
            rootView.findViewById<View>(id)?.let { box ->
                box.layoutParams = box.layoutParams.apply {
                    width = iconSize
                    height = iconSize
                }
                box.setPadding(iconPad, iconPad, iconPad, iconPad)
            }
        }
        listOf(
            R.id.tv_source_m3u_title,
            R.id.tv_source_stalker_title
        ).forEach { id ->
            rootView.findViewById<TextView>(id)?.apply {
                textSize = m.sourceCardTitleSizeSp
                (layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = px(if (m.isMobileLandscape) 11f else 12f)
            }
        }

        if (m.isPortrait) {
            btnM3u.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardH)
            btnStalker.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardH).apply {
                topMargin = gutter
            }
        } else {
            btnM3u.layoutParams = LinearLayout.LayoutParams(0, cardH, 1f).apply {
                marginEnd = halfGutter
            }
            btnStalker.layoutParams = LinearLayout.LayoutParams(0, cardH, 1f).apply {
                marginStart = halfGutter
            }
        }
    }

    internal fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        if (!dialog.isShowing || transitioning || rootView.parent !== hostContainer) return
        val focused = hostContainer.findFocus()
        applySpec(newConfig)
        val m = ZenDialogSpec.of(context, newConfig)
        dialog.window?.let { window ->
            ZenDialogSpec.applyWindowBounds(
                context = context,
                window = window,
                maxWidthDp = m.maxWidthDp,
                forFormInput = false,
                contentView = hostContainer,
                config = newConfig
            )
        }
        focused?.post { focused.requestFocus() }
    }

    fun show() {
        applySpec(null)
        val m = ZenDialogSpec.of(context)
        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            ZenDialogSpec.applyWindowBounds(
                context = context,
                window = window,
                maxWidthDp = m.maxWidthDp,
                forFormInput = false,
                contentView = hostContainer
            )
        }
        unregisterOrientation = ZenDialogSpec.registerActiveDialog(dialog, ownerKey = this) { newConfig ->
            onConfigurationChanged(newConfig)
        }
        btnM3u.post { btnM3u.requestFocus() }
    }
}
