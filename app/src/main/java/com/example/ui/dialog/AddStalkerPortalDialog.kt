package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.example.R
import com.example.data.stalker.StalkerPortalClient
import com.example.ui.util.FocusUtils
import com.example.ui.util.ZenMotion

class AddStalkerPortalDialog(
    private val context: Context,
    private val initialUrl: String = "",
    private val initialMac: String = "",
    private val initialName: String = "",
    private val hostDialog: Dialog? = null,
    private val hostContainer: ViewGroup? = null,
    private val onCancelledOrDismissed: (() -> Unit)? = null,
    private val onAddPortal: (name: String, portalUrl: String, macAddress: String) -> Unit
) {

    private val dialog: Dialog = hostDialog ?: Dialog(context, R.style.Theme_ZenTV_Dialog)
    private val rootView: View
    private var savedSubmitted = false
    private var dismissing = false
    private var unregisterOrientation: (() -> Unit)? = null

    private val etUrl: EditText
    private val etMac: EditText
    private val etName: EditText
    private val btnCancel: Button
    private val btnSave: Button

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_add_stalker_portal, hostContainer, false)
        rootView = view
        if (hostContainer == null) {
            dialog.setContentView(view)
        }

        etUrl = view.findViewById(R.id.et_stalker_portal_url)
        etMac = view.findViewById(R.id.et_stalker_mac)
        etName = view.findViewById(R.id.et_stalker_name)
        btnCancel = view.findViewById(R.id.btn_stalker_cancel)
        btnSave = view.findViewById(R.id.btn_stalker_save)

        if (initialUrl.isNotBlank()) etUrl.setText(initialUrl)
        if (initialMac.isNotBlank()) etMac.setText(initialMac)
        if (initialName.isNotBlank()) etName.setText(initialName)

        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel, pressScale = 0.97f)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.96f)
        FocusUtils.applyFocusHighlight(btnSave, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnSave, pressScale = 0.97f)
        FocusUtils.applyDpadPressFeedback(btnSave, pressFactor = 0.96f)
        FocusUtils.attachVisualHorizontalRow(etMac, etName)
        FocusUtils.attachVisualHorizontalRow(btnCancel, btnSave)

        wireFieldNavigation(
            field = etUrl,
            upTarget = btnSave,
            downTarget = etMac,
            forwardTarget = etMac,
            imeAction = EditorInfo.IME_ACTION_NEXT
        ) {
            focusFieldWithKeyboard(etMac)
        }
        wireFieldNavigation(
            field = etMac,
            upTarget = etUrl,
            downTarget = etName,
            forwardTarget = etName,
            imeAction = EditorInfo.IME_ACTION_NEXT
        ) {
            focusFieldWithKeyboard(etName)
        }
        wireFieldNavigation(
            field = etName,
            upTarget = etMac,
            downTarget = btnSave,
            forwardTarget = btnSave,
            imeAction = EditorInfo.IME_ACTION_DONE
        ) {
            hideKeyboard(etName)
            btnSave.requestFocus()
        }

        btnCancel.setOnClickListener {
            if (dismissing) return@setOnClickListener
            dismissing = true
            hideKeyboard(it)
            ZenMotion.dismissDialogSmooth(dialog)
        }

        btnSave.setOnClickListener {
            if (dismissing) return@setOnClickListener
            submitPortalForm()
        }

        dialog.setOnDismissListener {
            unregisterOrientation?.invoke()
            unregisterOrientation = null
            if (!savedSubmitted) {
                onCancelledOrDismissed?.invoke()
            }
        }
    }

    internal fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        if (!dialog.isShowing || dismissing) return
        if (hostContainer != null && rootView.parent !== hostContainer) return
        applySpec(rootView, newConfig)
        val m = ZenDialogSpec.of(context, newConfig)
        dialog.window?.let { window ->
            ZenDialogSpec.applyWindowBounds(
                context = context,
                window = window,
                maxWidthDp = m.maxWidthDp,
                forFormInput = true,
                contentView = rootView,
                config = newConfig
            )
        }
    }

    private fun applySpec(root: View, config: android.content.res.Configuration? = null) {
        val m = ZenDialogSpec.of(context, config)
        val px: (Float) -> Int = { ZenDialogSpec.dp(context, it) }
        val pad = px(m.paddingDp)
        val ctrlH = px(m.controlHeightDp)
        val gutter = px(m.gutterDp)
        val halfGutter = gutter / 2
        val labelGap = px(m.labelToFieldDp)
        val groupGap = px(m.groupGapDp)
        val btnMinW = px(m.footerBtnMinWidthDp)

        root.findViewById<LinearLayout>(R.id.ll_dialog_add_portal_content)?.setPadding(pad, pad, pad, pad)
        root.findViewById<TextView>(R.id.tv_dialog_portal_title)?.textSize = m.formTitleSizeSp
        root.findViewById<TextView>(R.id.tv_dialog_portal_subtitle)?.visibility = View.GONE

        root.findViewById<TextView>(R.id.tv_dialog_portal_url_label)?.apply {
            textSize = m.labelSizeSp
            (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.headerToContentDp)
        }
        etUrl.layoutParams = (etUrl.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
            topMargin = labelGap
            height = ctrlH
        }

        val pairRow = root.findViewById<LinearLayout>(R.id.ll_dialog_portal_pair_row)
        val macCol = root.findViewById<LinearLayout>(R.id.ll_dialog_portal_mac_col)
        val nameCol = root.findViewById<LinearLayout>(R.id.ll_dialog_portal_name_col)
        pairRow?.apply {
            orientation = if (m.isPortrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = groupGap
        }
        if (m.isPortrait) {
            macCol?.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            nameCol?.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = groupGap
            }
        } else {
            macCol?.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = halfGutter
            }
            nameCol?.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = halfGutter
            }
        }

        root.findViewById<TextView>(R.id.tv_dialog_portal_mac_label)?.textSize = m.labelSizeSp
        root.findViewById<TextView>(R.id.tv_dialog_portal_name_label)?.textSize = m.labelSizeSp
        etMac.layoutParams = (etMac.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
            topMargin = labelGap
            height = ctrlH
        }
        etName.layoutParams = (etName.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
            topMargin = labelGap
            height = ctrlH
        }

        root.findViewById<LinearLayout>(R.id.ll_dialog_portal_footer)?.let { footer ->
            (footer.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.footerTopGapDp)
        }
        btnCancel.apply {
            textSize = m.buttonTextSizeSp
            minWidth = btnMinW
            layoutParams = (layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ctrlH
                marginEnd = px(m.footerBtnGapDp)
            }
        }
        btnSave.apply {
            textSize = m.buttonTextSizeSp
            minWidth = btnMinW
            layoutParams = (layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ctrlH
            }
        }
    }

    private fun focusFieldWithKeyboard(target: EditText) {
        target.requestFocus()
        target.setSelection(target.text?.length ?: 0)
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun wireFieldNavigation(
        field: EditText,
        upTarget: View,
        downTarget: View,
        forwardTarget: View,
        imeAction: Int,
        onImeDoneOrNext: () -> Unit
    ) {
        field.nextFocusUpId = upTarget.id
        field.nextFocusDownId = downTarget.id
        field.nextFocusForwardId = forwardTarget.id
        field.imeOptions = imeAction or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        field.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_NEXT ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEND ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isAction) {
                onImeDoneOrNext()
                true
            } else {
                event != null && event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_ENTER
            }
        }

        field.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    onImeDoneOrNext()
                }
                return@setOnKeyListener true
            }
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    downTarget.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    upTarget.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER -> {
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                    false
                }
                else -> false
            }
        }
    }

    private fun submitPortalForm() {
        val normalizedUrl = StalkerPortalClient.normalizePortalInput(etUrl.text.toString())
        if (normalizedUrl.isBlank() || StalkerPortalClient.extractPortalOrigin(normalizedUrl).isBlank()) {
            etUrl.error = "Please enter a valid Stalker portal URL"
            etUrl.requestFocus()
            return
        }

        val normalizedMac = StalkerPortalClient.normalizeMac(etMac.text.toString())
        if (normalizedMac == null) {
            etMac.error = "Enter a valid 12-hex MAC address (e.g. 00:1A:79:XX:XX:XX)"
            etMac.requestFocus()
            return
        }

        val name = etName.text.toString().trim().ifEmpty {
            StalkerPortalClient.deriveDefaultPortalName(normalizedUrl)
        }

        savedSubmitted = true
        dismissing = true
        hideKeyboard(btnSave)
        ZenMotion.dismissDialogSmooth(dialog) {
            onAddPortal(name, normalizedUrl, normalizedMac)
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun getDialogForTest(): Dialog = dialog

    fun show() {
        applySpec(rootView, null)
        val m = ZenDialogSpec.of(context)
        val targetWidth = ZenDialogSpec.computeDialogWidthPx(context, m.maxWidthDp)
        val maxHeight = (context.resources.displayMetrics.heightPixels * 0.90f).toInt()
        if (hostContainer != null && dialog.isShowing) {
            dialog.window?.let { window ->
                ZenDialogSpec.applyWindowBounds(
                    context = context,
                    window = window,
                    maxWidthDp = m.maxWidthDp,
                    forFormInput = true,
                    contentView = rootView
                )
            }
            ZenMotion.swapDialogContent(
                dialog = dialog,
                hostContainer = hostContainer,
                newContent = rootView,
                targetWidth = targetWidth,
                targetHeight = ViewGroup.LayoutParams.WRAP_CONTENT,
                maxHeight = maxHeight,
                focusTarget = etUrl,
                forward = true
            )
            unregisterOrientation?.invoke()
            unregisterOrientation = ZenDialogSpec.registerActiveDialog(dialog, ownerKey = this) { newConfig ->
                onConfigurationChanged(newConfig)
            }
            return
        }
        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            ZenDialogSpec.applyWindowBounds(
                context = context,
                window = window,
                maxWidthDp = m.maxWidthDp,
                forFormInput = true,
                contentView = rootView
            )
        }
        unregisterOrientation?.invoke()
        unregisterOrientation = ZenDialogSpec.registerActiveDialog(dialog, ownerKey = this) { newConfig ->
            onConfigurationChanged(newConfig)
        }
        etUrl.post { etUrl.requestFocus() }
    }
}
