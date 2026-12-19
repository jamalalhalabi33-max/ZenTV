package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import com.example.R
import com.example.data.stalker.StalkerPortalClient
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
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
        FocusUtils.applyPressFeedback(btnCancel)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.95f)
        FocusUtils.applyFocusHighlight(btnSave, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnSave)
        FocusUtils.applyDpadPressFeedback(btnSave, pressFactor = 0.95f)

        wireFieldNavigation(etUrl, upTarget = btnSave, downTarget = etMac) {
            etMac.requestFocus()
        }
        wireFieldNavigation(etMac, upTarget = etUrl, downTarget = etName) {
            etName.requestFocus()
        }
        wireFieldNavigation(etName, upTarget = etMac, downTarget = btnSave) {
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
            if (!savedSubmitted) {
                onCancelledOrDismissed?.invoke()
            }
        }
    }

    private fun wireFieldNavigation(
        field: EditText,
        upTarget: View,
        downTarget: View,
        onImeDoneOrNext: () -> Unit
    ) {
        field.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_NEXT ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                (event != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isAction) {
                onImeDoneOrNext()
                true
            } else {
                false
            }
        }

        field.setOnKeyListener { _, keyCode, event ->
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
        val dm = context.resources.displayMetrics
        val targetWidth = minOf((540 * dm.density).toInt(), (dm.widthPixels * 0.92f).toInt())
        val maxHeight = (dm.heightPixels * 0.90f).toInt()
        if (hostContainer != null && dialog.isShowing) {
            dialog.window?.let { window ->
                window.setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                )
                MobileScreenHelper.applyImmersiveFullscreen(window, context)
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
            return
        }
        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            window.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            )
            MobileScreenHelper.applyImmersiveFullscreen(window, context)
            window.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            window.decorView.post {
                if (dialog.isShowing && window.decorView.height > maxHeight) {
                    window.setLayout(targetWidth, maxHeight)
                }
            }
        }
        etUrl.post { etUrl.requestFocus() }
    }
}
