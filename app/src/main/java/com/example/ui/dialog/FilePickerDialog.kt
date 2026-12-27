package com.example.ui.dialog

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.ui.adapter.FilePickerAdapter
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion
import java.io.File
import java.util.Locale

class FilePickerDialog(
    private val context: Context,
    private val hostDialog: Dialog? = null,
    private val hostContainer: ViewGroup? = null,
    private val onCancelled: (() -> Unit)? = null,
    private val onFileSelected: (File) -> Unit
) {

    companion object {
        fun isPlaylistFile(file: File): Boolean {
            if (file.isDirectory) return false
            val nameLower = file.name.lowercase(Locale.ROOT)
            return nameLower.endsWith(".m3u") || nameLower.endsWith(".m3u8")
        }

        fun sortEntries(entries: List<File>): List<File> {
            return entries.sortedWith(
                compareBy<File>(
                    { file ->
                        when {
                            isPlaylistFile(file) -> 0
                            file.isDirectory -> 1
                            else -> 2
                        }
                    },
                    { it.name.lowercase(Locale.ROOT) }
                )
            )
        }
    }

    private val dialog: Dialog = hostDialog ?: Dialog(context, R.style.Theme_ZenTV_Dialog)
    private val rootView: View
    private var dismissing = false
    private var activeInHost = false
    private var currentDir: File
    private val adapter = FilePickerAdapter { file ->
        if (file.isDirectory) {
            navigateTo(file)
        } else {
            if (dismissing) return@FilePickerAdapter
            dismissing = true
            activeInHost = false
            dialog.setOnKeyListener(null)
            ZenMotion.dismissDialogSmooth(dialog) {
                onFileSelected(file)
            }
        }
    }

    private lateinit var tvPath: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var rvFiles: RecyclerView

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_file_picker, hostContainer, false)
        rootView = view
        if (hostContainer == null) {
            dialog.setContentView(view)
        }

        tvPath = view.findViewById(R.id.tv_current_path)
        tvEmpty = view.findViewById(R.id.tv_empty_folder)
        rvFiles = view.findViewById(R.id.rv_file_list)
        rvFiles.layoutManager = LinearLayoutManager(context)
        rvFiles.adapter = adapter
        ZenMotion.attachSmoothScrollPhysics(rvFiles)

        val btnUp: Button = view.findViewById(R.id.btn_folder_up)
        val btnDownloads: Button = view.findViewById(R.id.btn_quick_downloads)
        val btnStorage: Button = view.findViewById(R.id.btn_quick_storage)
        val btnCancel: Button = view.findViewById(R.id.btn_picker_cancel)

        val spec = ZenDialogSpec.of(context)
        val pad = ZenDialogSpec.dp(context, spec.paddingDp)
        view.setPadding(pad, pad, pad, pad)
        view.findViewById<TextView>(R.id.tv_file_picker_title)?.textSize = spec.formTitleSizeSp

        listOf(btnUp, btnDownloads, btnStorage, btnCancel).forEach { btn ->
            FocusUtils.applyFocusHighlight(btn, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(btn, pressScale = 0.96f)
            FocusUtils.applyDpadPressFeedback(btn, pressFactor = 0.96f)
        }
        FocusUtils.attachVisualHorizontalRow(btnUp, btnDownloads, btnStorage)

        btnCancel.setOnClickListener {
            handleCancel()
        }

        btnUp.setOnClickListener {
            val parent = currentDir.parentFile
            if (parent != null && parent.canRead()) {
                navigateTo(parent)
            }
        }

        btnDownloads.setOnClickListener {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (downloads != null && downloads.exists()) {
                navigateTo(downloads)
            } else {
                navigateTo(File("/sdcard/Download"))
            }
        }

        btnStorage.setOnClickListener {
            val storage = Environment.getExternalStorageDirectory()
            if (storage != null && storage.exists()) {
                navigateTo(storage)
            } else {
                navigateTo(File("/sdcard"))
            }
        }

        val initialDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        currentDir = when {
            initialDownloads != null && initialDownloads.exists() && initialDownloads.canRead() -> initialDownloads
            File("/sdcard/Download").exists() -> File("/sdcard/Download")
            File("/sdcard").exists() -> File("/sdcard")
            else -> context.filesDir
        }
    }

    private fun handleCancel() {
        if (dismissing) return
        dismissing = true
        activeInHost = false
        dialog.setOnKeyListener(null)
        val callback = onCancelled
        if (callback != null && hostContainer != null && dialog.isShowing) {
            callback()
        } else if (callback != null) {
            ZenMotion.dismissDialogSmooth(dialog) {
                callback()
            }
        } else {
            ZenMotion.dismissDialogSmooth(dialog)
        }
    }

    fun show() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val readPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE)
            if (readPerm != PackageManager.PERMISSION_GRANTED && context is Activity) {
                ActivityCompat.requestPermissions(
                    context,
                    arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    1001
                )
            }
        }
        val m = ZenDialogSpec.of(context)
        val dm = context.resources.displayMetrics
        val targetWidth = ZenDialogSpec.computeDialogWidthPx(context, m.maxWidthDp)
        val desiredH = ZenDialogSpec.dp(context, if (m.isMobileLandscape) 310f else 420f)
        val targetHeight = minOf(desiredH, (dm.heightPixels * 0.85f).toInt())

        activeInHost = true
        if (onCancelled != null) {
            dialog.setOnKeyListener { _, keyCode, event ->
                if (activeInHost && keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                        handleCancel()
                    }
                    true
                } else {
                    false
                }
            }
        }

        if (hostContainer != null && dialog.isShowing) {
            dialog.window?.let { window ->
                MobileScreenHelper.applyImmersiveFullscreen(window, context)
            }
            navigateTo(currentDir)
            ZenMotion.swapDialogContent(
                dialog = dialog,
                hostContainer = hostContainer,
                newContent = rootView,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                focusTarget = rvFiles,
                forward = true
            )
            return
        }
        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            MobileScreenHelper.applyImmersiveFullscreen(window, context)
            window.setLayout(targetWidth, targetHeight)
        }
        navigateTo(currentDir)
    }

    private fun navigateTo(dir: File) {
        currentDir = dir
        tvPath.text = dir.absolutePath

        val rawFiles = dir.listFiles { f -> !f.isHidden }?.toList().orEmpty()
        val files = sortEntries(rawFiles)

        if (files.isEmpty()) {
            tvEmpty.visibility = View.VISIBLE
            rvFiles.visibility = View.GONE
        } else {
            tvEmpty.visibility = View.GONE
            rvFiles.visibility = View.VISIBLE
            adapter.submitList(files)
        }
    }
}
