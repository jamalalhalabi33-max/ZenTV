package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.net.Uri
import android.view.LayoutInflater
import android.widget.Button
import android.widget.EditText
import com.example.R
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion
import java.io.File

class AddPlaylistDialog(
    private val context: Context,
    private val onAddUrl: (name: String, url: String) -> Unit,
    private val onAddFile: (name: String, file: File) -> Unit
) {

    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_Dialog)

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_add_playlist, null)
        dialog.setContentView(view)

        val etName: EditText = view.findViewById(R.id.et_dialog_playlist_name)
        val etUrl: EditText = view.findViewById(R.id.et_dialog_playlist_url)
        val btnBrowse: Button = view.findViewById(R.id.btn_dialog_browse_file)
        val btnCancel: Button = view.findViewById(R.id.btn_dialog_cancel)
        val btnAddUrl: Button = view.findViewById(R.id.btn_dialog_add_url)

        FocusUtils.applyFocusHighlight(btnBrowse, scale = 1.0f, elevationDp = 2f)
        FocusUtils.applyPressFeedback(btnBrowse)
        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 2f)
        FocusUtils.applyPressFeedback(btnCancel)
        FocusUtils.applyFocusHighlight(btnAddUrl, scale = 1.0f, elevationDp = 2f)
        FocusUtils.applyPressFeedback(btnAddUrl)

        btnCancel.setOnClickListener { dialog.dismiss() }

        btnAddUrl.setOnClickListener {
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

            dialog.dismiss()
            onAddUrl(name, url)
        }

        btnBrowse.setOnClickListener {
            dialog.dismiss()
            FilePickerDialog(context) { selectedFile ->
                val name = etName.text.toString().trim().ifEmpty {
                    selectedFile.nameWithoutExtension.ifEmpty { "Playlist" }
                }
                onAddFile(name, selectedFile)
            }.show()
        }
    }

    fun show() {
        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            MobileScreenHelper.applyImmersiveFullscreen(window, context)
            val dm = context.resources.displayMetrics
            val targetWidth = minOf((540 * dm.density).toInt(), (dm.widthPixels * 0.92f).toInt())
            val maxHeight = (dm.heightPixels * 0.90f).toInt()
            window.setLayout(targetWidth, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            window.decorView.post {
                if (window.decorView.height > maxHeight) {
                    window.setLayout(targetWidth, maxHeight)
                }
            }
        }
    }
}
