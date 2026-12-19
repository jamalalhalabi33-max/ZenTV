package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.net.Uri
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
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion
import java.io.File

class AddPlaylistDialog(
    private val context: Context,
    private val hostDialog: Dialog? = null,
    private val hostContainer: ViewGroup? = null,
    private val onAddUrl: (name: String, url: String) -> Unit,
    private val onAddFile: (name: String, file: File) -> Unit
) {

    private val dialog: Dialog = hostDialog ?: Dialog(context, R.style.Theme_ZenTV_Dialog)
    private val rootView: View
    private val etUrl: EditText
    private var dismissing = false

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_add_playlist, hostContainer, false)
        rootView = view
        if (hostContainer == null) {
            dialog.setContentView(view)
        }

        val etName: EditText = view.findViewById(R.id.et_dialog_playlist_name)
        etUrl = view.findViewById(R.id.et_dialog_playlist_url)
        val btnBrowse: Button = view.findViewById(R.id.btn_dialog_browse_file)
        val btnCancel: Button = view.findViewById(R.id.btn_dialog_cancel)
        val btnAddUrl: Button = view.findViewById(R.id.btn_dialog_add_url)

        FocusUtils.applyFocusHighlight(btnBrowse, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnBrowse)
        FocusUtils.applyDpadPressFeedback(btnBrowse, pressFactor = 0.96f)
        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.95f)
        FocusUtils.applyFocusHighlight(btnAddUrl, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnAddUrl)
        FocusUtils.applyDpadPressFeedback(btnAddUrl, pressFactor = 0.95f)

        wireFieldNavigation(etUrl, upTarget = btnAddUrl, downTarget = etName) {
            etName.requestFocus()
        }
        wireFieldNavigation(etName, upTarget = etUrl, downTarget = btnBrowse) {
            hideKeyboard(etName)
            btnAddUrl.requestFocus()
        }

        btnCancel.setOnClickListener {
            if (dismissing) return@setOnClickListener
            dismissing = true
            hideKeyboard(it)
            ZenMotion.dismissDialogSmooth(dialog)
        }

        btnAddUrl.setOnClickListener {
            if (dismissing) return@setOnClickListener
            val url = etUrl.text.toString().trim()
            if (url.isEmpty()) {
                etUrl.error = "Please enter M3U URL"
                etUrl.requestFocus()
                return@setOnClickListener
            }

            val name = etName.text.toString().trim().ifEmpty {
                try {
                    val uri = Uri.parse(url)
                    uri.lastPathSegment?.removeSuffix(".m3u")?.removeSuffix(".m3u8")?.ifEmpty { "Playlist" } ?: "Playlist"
                } catch (_: Exception) {
                    "Playlist"
                }
            }

            dismissing = true
            hideKeyboard(btnAddUrl)
            ZenMotion.dismissDialogSmooth(dialog) {
                onAddUrl(name, url)
            }
        }

        btnBrowse.setOnClickListener {
            if (dismissing) return@setOnClickListener
            dismissing = true
            hideKeyboard(btnBrowse)
            val openPicker: (Dialog?, ViewGroup?) -> Unit = { d, c ->
                FilePickerDialog(
                    context = context,
                    hostDialog = d,
                    hostContainer = c
                ) { selectedFile ->
                    val name = etName.text.toString().trim().ifEmpty {
                        selectedFile.nameWithoutExtension.ifEmpty { "Playlist" }
                    }
                    onAddFile(name, selectedFile)
                }.show()
            }
            if (hostContainer != null) {
                openPicker(dialog, hostContainer)
            } else {
                ZenMotion.dismissDialogSmooth(dialog) {
                    openPicker(null, null)
                }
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

    private fun hideKeyboard(view: View) {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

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
