package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.net.Uri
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
import com.example.ui.util.FocusUtils
import com.example.ui.util.ZenMotion
import java.io.File

class AddPlaylistDialog(
    private val context: Context,
    private val initialUrl: String = "",
    private val initialName: String = "",
    private val hostDialog: Dialog? = null,
    private val hostContainer: ViewGroup? = null,
    private val onAddUrl: (name: String, url: String) -> Unit,
    private val onAddFile: (name: String, file: File) -> Unit
) {

    private val dialog: Dialog = hostDialog ?: Dialog(context, R.style.Theme_ZenTV_Dialog)
    private val rootView: View
    private val etName: EditText
    private val etUrl: EditText
    private val btnBrowse: Button
    private var dismissing = false
    private var unregisterOrientation: (() -> Unit)? = null

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_add_playlist, hostContainer, false)
        rootView = view
        if (hostContainer == null) {
            dialog.setContentView(view)
        }

        etName = view.findViewById(R.id.et_dialog_playlist_name)
        etUrl = view.findViewById(R.id.et_dialog_playlist_url)
        btnBrowse = view.findViewById(R.id.btn_dialog_browse_file)
        val btnCancel: Button = view.findViewById(R.id.btn_dialog_cancel)
        val btnAddUrl: Button = view.findViewById(R.id.btn_dialog_add_url)

        if (initialUrl.isNotEmpty()) etUrl.setText(initialUrl)
        if (initialName.isNotEmpty()) etName.setText(initialName)

        FocusUtils.applyFocusHighlight(btnBrowse, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnBrowse, pressScale = 0.97f)
        FocusUtils.applyDpadPressFeedback(btnBrowse, pressFactor = 0.97f)
        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel, pressScale = 0.97f)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.96f)
        FocusUtils.applyFocusHighlight(btnAddUrl, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnAddUrl, pressScale = 0.97f)
        FocusUtils.applyDpadPressFeedback(btnAddUrl, pressFactor = 0.96f)
        FocusUtils.attachVisualHorizontalRow(etName, btnBrowse)
        FocusUtils.attachVisualHorizontalRow(btnCancel, btnAddUrl)

        wireFieldNavigation(
            field = etUrl,
            upTarget = btnAddUrl,
            downTarget = etName,
            forwardTarget = etName,
            imeAction = EditorInfo.IME_ACTION_NEXT
        ) {
            focusFieldWithKeyboard(etName)
        }
        wireFieldNavigation(
            field = etName,
            upTarget = etUrl,
            downTarget = btnAddUrl,
            forwardTarget = btnAddUrl,
            imeAction = EditorInfo.IME_ACTION_DONE
        ) {
            hideKeyboard(etName)
            btnAddUrl.requestFocus()
        }

        btnCancel.setOnClickListener {
            if (dismissing) return@setOnClickListener
            dismissing = true
            unregisterOrientation?.invoke()
            unregisterOrientation = null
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
            unregisterOrientation?.invoke()
            unregisterOrientation = null
            hideKeyboard(btnAddUrl)
            ZenMotion.dismissDialogSmooth(dialog) {
                onAddUrl(name, url)
            }
        }

        btnBrowse.setOnClickListener {
            if (dismissing) return@setOnClickListener
            dismissing = true
            hideKeyboard(btnBrowse)
            val savedUrl = etUrl.text.toString()
            val savedName = etName.text.toString()
            val openPicker: (Dialog?, ViewGroup?) -> Unit = { d, c ->
                FilePickerDialog(
                    context = context,
                    hostDialog = d,
                    hostContainer = c,
                    onCancelled = {
                        if (c != null && d != null && d.isShowing) {
                            returnFromFilePicker()
                        } else {
                            AddPlaylistDialog(
                                context = context,
                                initialUrl = savedUrl,
                                initialName = savedName,
                                onAddUrl = onAddUrl,
                                onAddFile = onAddFile
                            ).show()
                        }
                    }
                ) { selectedFile ->
                    val name = etName.text.toString().trim().ifEmpty {
                        selectedFile.nameWithoutExtension.ifEmpty { "Playlist" }
                    }
                    onAddFile(name, selectedFile)
                }.show()
            }
            if (hostContainer != null) {
                unregisterOrientation?.invoke()
                unregisterOrientation = null
                openPicker(dialog, hostContainer)
            } else {
                ZenMotion.dismissDialogSmooth(dialog) {
                    openPicker(null, null)
                }
            }
        }

        if (hostDialog == null) {
            dialog.setOnDismissListener {
                unregisterOrientation?.invoke()
                unregisterOrientation = null
            }
        }
    }

    private fun registerOrientationListener() {
        unregisterOrientation?.invoke()
        unregisterOrientation = ZenDialogSpec.registerActiveDialog(dialog, ownerKey = this) { newConfig ->
            onConfigurationChanged(newConfig)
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

    private fun returnFromFilePicker() {
        dismissing = false
        applySpec(rootView, null)
        val m = ZenDialogSpec.of(context)
        val targetWidth = ZenDialogSpec.computeDialogWidthPx(context, m.maxWidthDp)
        val maxHeight = (context.resources.displayMetrics.heightPixels * 0.90f).toInt()
        dialog.window?.let { window ->
            ZenDialogSpec.applyWindowBounds(
                context = context,
                window = window,
                maxWidthDp = m.maxWidthDp,
                forFormInput = true,
                contentView = rootView
            )
        }
        if (hostContainer != null && dialog.isShowing) {
            ZenMotion.swapDialogContent(
                dialog = dialog,
                hostContainer = hostContainer,
                newContent = rootView,
                targetWidth = targetWidth,
                targetHeight = ViewGroup.LayoutParams.WRAP_CONTENT,
                maxHeight = maxHeight,
                focusTarget = btnBrowse,
                forward = false
            )
            registerOrientationListener()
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

        root.findViewById<LinearLayout>(R.id.ll_dialog_add_playlist_content)?.setPadding(pad, pad, pad, pad)
        root.findViewById<TextView>(R.id.tv_dialog_playlist_title)?.textSize = m.formTitleSizeSp
        root.findViewById<TextView>(R.id.tv_dialog_playlist_subtitle)?.visibility = View.GONE

        root.findViewById<TextView>(R.id.tv_dialog_playlist_url_label)?.apply {
            textSize = m.labelSizeSp
            (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.headerToContentDp)
        }
        etUrl.layoutParams = (etUrl.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
            topMargin = labelGap
            height = ctrlH
        }

        val pairRow = root.findViewById<LinearLayout>(R.id.ll_dialog_playlist_pair_row)
        val nameCol = root.findViewById<LinearLayout>(R.id.ll_dialog_playlist_name_col)
        val fileCol = root.findViewById<LinearLayout>(R.id.ll_dialog_playlist_file_col)
        pairRow?.apply {
            orientation = if (m.isPortrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = groupGap
        }
        if (m.isPortrait) {
            nameCol?.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            fileCol?.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = groupGap
            }
        } else {
            nameCol?.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = halfGutter
            }
            fileCol?.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = halfGutter
            }
        }

        root.findViewById<TextView>(R.id.tv_dialog_playlist_name_label)?.textSize = m.labelSizeSp
        root.findViewById<TextView>(R.id.tv_dialog_playlist_file_label)?.textSize = m.labelSizeSp
        root.findViewById<EditText>(R.id.et_dialog_playlist_name)?.let { f ->
            f.layoutParams = (f.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                topMargin = labelGap
                height = ctrlH
            }
        }
        root.findViewById<Button>(R.id.btn_dialog_browse_file)?.let { b ->
            b.textSize = m.buttonTextSizeSp
            b.layoutParams = (b.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                topMargin = labelGap
                height = ctrlH
            }
        }

        root.findViewById<LinearLayout>(R.id.ll_dialog_playlist_footer)?.let { footer ->
            (footer.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.footerTopGapDp)
        }
        root.findViewById<Button>(R.id.btn_dialog_cancel)?.apply {
            textSize = m.buttonTextSizeSp
            minWidth = btnMinW
            layoutParams = (layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ctrlH
                marginEnd = px(m.footerBtnGapDp)
            }
        }
        root.findViewById<Button>(R.id.btn_dialog_add_url)?.apply {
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

    private fun hideKeyboard(view: View) {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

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
            registerOrientationListener()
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
        registerOrientationListener()
        etUrl.post { etUrl.requestFocus() }
    }
}
