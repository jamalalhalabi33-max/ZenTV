package com.example.ui

import android.app.Activity
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.example.R
import com.example.data.image.TvImageLoader
import com.example.ui.util.MobileScreenHelper

/**
 * Obsidian Gold context menus and input dialogs for Favorites (channels & categories).
 */
internal object FavoriteMenuDialogs {

    fun copyLinkToClipboard(context: android.content.Context, rawUrl: String?) {
        val cleaned = com.example.data.stalker.StalkerPortalClient
            .cleanCommandPrefix(rawUrl.orEmpty())
            .trim()
        val isPlayable = cleaned.isNotBlank() && (
            cleaned.startsWith("http://", ignoreCase = true) ||
                cleaned.startsWith("https://", ignoreCase = true) ||
                cleaned.startsWith("rtsp://", ignoreCase = true) ||
                cleaned.startsWith("rtmp://", ignoreCase = true) ||
                cleaned.startsWith("udp://", ignoreCase = true) ||
                cleaned.startsWith("rtp://", ignoreCase = true) ||
                cleaned.startsWith("mms://", ignoreCase = true)
            )
        if (!isPlayable) {
            Toast.makeText(context, R.string.fav_copy_link_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        if (cm == null) {
            Toast.makeText(context, R.string.fav_copy_link_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Channel Link", cleaned))
        Toast.makeText(context, R.string.fav_copy_link_success, Toast.LENGTH_SHORT).show()
    }

    fun showOptionsMenu(
        activity: Activity,
        title: String,
        subtitle: String,
        isCategory: Boolean,
        onChangeImage: (() -> Unit)? = null,
        onRename: () -> Unit,
        onCopyLink: (() -> Unit)? = null,
        onColor: (() -> Unit)? = null,
        onMove: (() -> Unit)? = null,
        onMoveOut: (() -> Unit)? = null,
        onRemove4k8k: (() -> Unit)? = null,
        removeLabelRes: Int? = null,
        onRemove: () -> Unit
    ) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_favorite_options, null)
        val tvTitle = view.findViewById<TextView>(R.id.tv_fav_options_title)
        val tvSubtitle = view.findViewById<TextView>(R.id.tv_fav_options_subtitle)
        val btnImage = view.findViewById<View>(R.id.btn_fav_opt_image)
        val btnRename = view.findViewById<View>(R.id.btn_fav_opt_rename)
        val tvRenameLabel = view.findViewById<TextView>(R.id.tv_fav_opt_rename_label)
        val btnCopyLink = view.findViewById<View>(R.id.btn_fav_opt_copy_link)
        val btnColor = view.findViewById<View>(R.id.btn_fav_opt_color)
        val btnMove = view.findViewById<View>(R.id.btn_fav_opt_move)
        val btnMoveOut = view.findViewById<View>(R.id.btn_fav_opt_move_out)
        val btnRemove4k8k = view.findViewById<View>(R.id.btn_fav_opt_remove_4k_8k)
        val btnRemove = view.findViewById<View>(R.id.btn_fav_opt_remove)
        val tvRemoveLabel = view.findViewById<TextView>(R.id.tv_fav_opt_remove_label)
        val btnCancel = view.findViewById<Button>(R.id.btn_fav_opt_cancel)

        com.example.ui.util.ArabicTypography.setText(tvTitle, title, bold = true)
        com.example.ui.util.ArabicTypography.setText(tvSubtitle, subtitle, bold = false)
        tvSubtitle.visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE

        if (isCategory || onChangeImage == null) {
            btnImage.visibility = View.GONE
            tvRenameLabel.setText(R.string.fav_opt_rename_category)
            tvRemoveLabel.setText(removeLabelRes ?: R.string.fav_opt_remove_category)
        } else {
            btnImage.visibility = View.VISIBLE
            tvRenameLabel.setText(R.string.fav_opt_rename_channel)
            tvRemoveLabel.setText(removeLabelRes ?: R.string.fav_opt_remove_channel)
        }

        btnCopyLink?.visibility = if (!isCategory && onCopyLink != null) View.VISIBLE else View.GONE
        btnColor.visibility = if (isCategory && onColor != null) View.VISIBLE else View.GONE
        btnMove.visibility = if (!isCategory && onMove != null) View.VISIBLE else View.GONE
        btnMoveOut?.visibility = if (!isCategory && onMoveOut != null) View.VISIBLE else View.GONE
        btnRemove4k8k?.visibility = if (isCategory && onRemove4k8k != null) View.VISIBLE else View.GONE

        val spec = com.example.ui.dialog.ZenDialogSpec.of(activity)
        val px: (Float) -> Int = { com.example.ui.dialog.ZenDialogSpec.dp(activity, it) }
        val orderedRows = listOfNotNull(btnImage, btnRename, btnCopyLink, btnColor, btnMove, btnMoveOut, btnRemove4k8k, btnRemove)
        val visibleRows = orderedRows.filter { it.visibility == View.VISIBLE }
        val rowsHost = view.findViewById<android.widget.LinearLayout>(R.id.ll_fav_options_rows)

        val pad = px(spec.paddingDp)
        view.setPadding(pad, pad, pad, pad)
        tvTitle.textSize = spec.formTitleSizeSp
        tvTitle.maxLines = 1
        tvTitle.ellipsize = android.text.TextUtils.TruncateAt.END
        tvTitle.letterSpacing = -0.02f
        tvSubtitle.textSize = spec.subtitleSizeSp
        tvSubtitle.maxLines = 1
        tvSubtitle.ellipsize = android.text.TextUtils.TruncateAt.END
        (tvSubtitle.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(2f)
        (view.findViewById<View>(R.id.sv_fav_options_list)?.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.headerToContentDp)
        // Remove Cancel row cleanly (tap outside or press Back to dismiss)
        (btnCancel.parent as? View)?.visibility = View.GONE

        val iconResByRow = mapOf(
            btnImage to R.drawable.ic_image_edit,
            btnRename to R.drawable.ic_edit,
            btnCopyLink to R.drawable.ic_copy_link,
            btnColor to R.drawable.ic_palette,
            btnMove to R.drawable.ic_nav_playlists,
            btnMoveOut to R.drawable.ic_nav_favorites,
            btnRemove4k8k to R.drawable.ic_delete,
            btnRemove to R.drawable.ic_delete
        )

        val rowHeightPx = px(spec.controlHeightDp)
        val chipSizePx = px(spec.iconChipSizeDp)
        val chipInsetPx = px(spec.iconChipInsetDp)
        val chipPadPx = px(spec.iconChipPadDp)
        val gutterPx = px(spec.gutterDp)
        val halfGutterPx = gutterPx / 2

        val styleOptionRow: (View) -> Unit = { row ->
            row.minimumHeight = rowHeightPx
            row.setPadding(chipInsetPx, chipInsetPx, px(if (spec.useTwoColumnMenu) 10f else 12f), chipInsetPx)
            com.example.ui.util.FocusUtils.applyFocusHighlight(row, scale = 1.0f, elevationDp = 0f)
            com.example.ui.util.FocusUtils.applyPressFeedback(row, pressScale = 0.97f)
            com.example.ui.util.FocusUtils.applyDpadPressFeedback(row, pressFactor = 0.97f)
            val vg = row as? ViewGroup
            if (vg != null && vg.childCount > 0) {
                val iconBox = vg.getChildAt(0) as? ViewGroup
                iconBox?.let { box ->
                    (box.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                        width = chipSizePx
                        height = chipSizePx
                    }
                    box.setPadding(chipPadPx, chipPadPx, chipPadPx, chipPadPx)
                    val iv = box.getChildAt(0) as? ImageView
                    val iconScale = com.example.ui.dialog.ZenDialogSpec.opticalIconScale(iconResByRow[row] ?: 0)
                    iv?.scaleX = iconScale
                    iv?.scaleY = iconScale
                }
                if (vg.childCount > 1) {
                    (vg.getChildAt(1) as? TextView)?.apply {
                        textSize = spec.rowLabelSizeSp
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        (layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                            marginStart = px(if (spec.isMobileLandscape) 9f else 11f)
                            marginEnd = px(if (spec.useTwoColumnMenu) 2f else 8f)
                        }
                    }
                }
                if (vg.childCount > 2) {
                    vg.getChildAt(2).visibility = if (spec.useTwoColumnMenu) View.GONE else View.VISIBLE
                }
            }
        }

        if (rowsHost != null && spec.useTwoColumnMenu && visibleRows.size >= 2) {
            rowsHost.removeAllViews()
            var idx = 0
            while (idx < visibleRows.size) {
                val first = visibleRows[idx]
                val second = if (idx + 1 < visibleRows.size) visibleRows[idx + 1] else null
                (first.parent as? ViewGroup)?.removeView(first)
                (second?.parent as? ViewGroup)?.removeView(second)

                val pairLine = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = if (idx == 0) 0 else gutterPx }
                }

                styleOptionRow(first)
                if (second != null) {
                    styleOptionRow(second)
                    first.layoutParams = android.widget.LinearLayout.LayoutParams(0, rowHeightPx, 1f).apply {
                        marginEnd = halfGutterPx
                    }
                    second.layoutParams = android.widget.LinearLayout.LayoutParams(0, rowHeightPx, 1f).apply {
                        marginStart = halfGutterPx
                    }
                    pairLine.addView(first)
                    pairLine.addView(second)
                } else {
                    first.layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        rowHeightPx
                    )
                    pairLine.addView(first)
                }
                rowsHost.addView(pairLine)
                idx += 2
            }
        } else {
            var seenVisible = false
            for (row in orderedRows) {
                if (row.visibility == View.VISIBLE) {
                    styleOptionRow(row)
                    val lp = row.layoutParams as? ViewGroup.MarginLayoutParams
                    if (lp != null) {
                        lp.height = rowHeightPx
                        lp.topMargin = if (seenVisible) gutterPx else 0
                        row.layoutParams = lp
                    }
                    seenVisible = true
                }
            }
        }

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(view)
            .create()

        btnImage.setOnClickListener {
            dialog.dismiss()
            onChangeImage?.invoke()
        }
        btnRename.setOnClickListener {
            dialog.dismiss()
            onRename()
        }
        btnCopyLink?.setOnClickListener {
            dialog.dismiss()
            onCopyLink?.invoke()
        }
        btnColor.setOnClickListener {
            dialog.dismiss()
            onColor?.invoke()
        }
        btnMove.setOnClickListener {
            dialog.dismiss()
            onMove?.invoke()
        }
        btnMoveOut?.setOnClickListener {
            dialog.dismiss()
            onMoveOut?.invoke()
        }
        btnRemove4k8k?.setOnClickListener {
            dialog.dismiss()
            onRemove4k8k?.invoke()
        }
        btnRemove.setOnClickListener {
            dialog.dismiss()
            onRemove()
        }
        btnCancel.setOnClickListener { dialog.dismiss() }

        dialog.show()
        styleDialogWindow(
            activity = activity,
            dialog = dialog,
            maxWidthDp = spec.maxWidthDp.toInt(),
            contentView = view
        )
        if (visibleRows.isNotEmpty()) {
            visibleRows.first().requestFocus()
        }
    }

    fun showCategoryColorDialog(
        activity: Activity,
        categoryName: String,
        currentColorKey: String?,
        onColorSelected: (String?) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dm = activity.resources.displayMetrics
        val density = dm.density
        val dp = { v: Int -> (v * density).toInt() }
        val currentPreset = FavoriteCategoryPalette.resolve(currentColorKey)

        val root = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }

        val tvTitle = TextView(activity).apply {
            text = activity.getString(R.string.fav_color_dialog_title)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold))
            textSize = 16f
            setTypeface(androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.unbounded), android.graphics.Typeface.BOLD)
        }
        val tvSub = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary))
            setPadding(0, dp(3), 0, dp(12))
            setTypeface(androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk))
            com.example.ui.util.ArabicTypography.setText(this, categoryName, bold = true)
        }
        root.addView(tvTitle)
        root.addView(tvSub)

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        val grotesk = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val primaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary)
        val goldColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold)

        val defaultRow = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            background = FavoriteCategoryPalette.createCardBackground(activity, FavoriteCategoryPalette.DEFAULT)
            isSelected = currentPreset.isDefault
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(50)
            ).apply {
                bottomMargin = dp(10)
            }
        }
        val defaultBadge = TextView(activity).apply {
            text = "Aa"
            textSize = 13f
            gravity = android.view.Gravity.CENTER
            setTextColor(FavoriteCategoryPalette.DEFAULT.titleTextColor)
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            background = FavoriteCategoryPalette.createBadgeBackground(activity, FavoriteCategoryPalette.DEFAULT)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        val defaultLabel = TextView(activity).apply {
            text = activity.getString(R.string.fav_color_default)
            textSize = 13.5f
            setTextColor(primaryColor)
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }
        defaultRow.addView(defaultBadge)
        defaultRow.addView(defaultLabel)
        if (currentPreset.isDefault) {
            val check = TextView(activity).apply {
                text = "✓"
                textSize = 14f
                setTextColor(goldColor)
                setTypeface(grotesk, android.graphics.Typeface.BOLD)
            }
            defaultRow.addView(check)
        }
        defaultRow.setOnClickListener {
            dialog.dismiss()
            onColorSelected(null)
        }

        val customHexPreset = if (currentPreset.isCustomHex) currentPreset else FavoriteCategoryPalette.fromCustomColor(0xFFE91E63.toInt())
        val hexRow = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            background = FavoriteCategoryPalette.createCardBackground(activity, customHexPreset)
            isSelected = currentPreset.isCustomHex
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(50)
            ).apply {
                bottomMargin = dp(10)
            }
        }
        val hexBadge = TextView(activity).apply {
            text = "#"
            textSize = 14f
            gravity = android.view.Gravity.CENTER
            setTextColor(customHexPreset.titleTextColor)
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            background = FavoriteCategoryPalette.createBadgeBackground(activity, customHexPreset)
            setPadding(dp(10), dp(2), dp(10), dp(2))
        }
        val hexLabel = TextView(activity).apply {
            text = if (currentPreset.isCustomHex) {
                "${activity.getString(R.string.fav_color_custom_hex)} (${currentPreset.label})"
            } else {
                activity.getString(R.string.fav_color_custom_hex)
            }
            textSize = 13.5f
            setTextColor(customHexPreset.titleTextColor)
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }
        hexRow.addView(hexBadge)
        hexRow.addView(hexLabel)
        if (currentPreset.isCustomHex) {
            val check = TextView(activity).apply {
                text = "✓"
                textSize = 14f
                setTextColor(customHexPreset.titleTextColor)
                setTypeface(grotesk, android.graphics.Typeface.BOLD)
            }
            hexRow.addView(check)
        }
        hexRow.setOnClickListener {
            dialog.dismiss()
            showCustomHexColorDialog(
                activity = activity,
                categoryName = categoryName,
                currentColorKey = currentColorKey,
                onColorSelected = onColorSelected
            )
        }

        val grid = android.widget.GridLayout(activity).apply {
            columnCount = 4
            rowCount = (FavoriteCategoryPalette.CUSTOM_PRESETS.size + 3) / 4
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        var selectedFocusView: View? = when {
            currentPreset.isDefault -> defaultRow
            currentPreset.isCustomHex -> hexRow
            else -> null
        }
        val customPresets = FavoriteCategoryPalette.CUSTOM_PRESETS
        for (i in customPresets.indices) {
            val preset = customPresets[i]
            val isChosen = preset.key == currentPreset.key
            val swatch = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                isFocusable = true
                isClickable = true
                isSelected = isChosen
                contentDescription = preset.label
                background = FavoriteCategoryPalette.createCardBackground(activity, preset)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = android.widget.GridLayout.LayoutParams().apply {
                    width = 0
                    height = dp(56)
                    columnSpec = android.widget.GridLayout.spec(i % 4, 1f)
                    rowSpec = android.widget.GridLayout.spec(i / 4)
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
            }
            val tvSample = TextView(activity).apply {
                text = if (isChosen) "Aa ✓" else "Aa"
                textSize = 15f
                gravity = android.view.Gravity.CENTER
                setTextColor(preset.titleTextColor)
                setTypeface(grotesk, android.graphics.Typeface.BOLD)
            }
            val tvName = TextView(activity).apply {
                text = preset.label
                textSize = 9.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER
                setTextColor(preset.titleTextColor)
                setTypeface(grotesk, android.graphics.Typeface.BOLD)
            }
            swatch.addView(tvSample)
            swatch.addView(tvName)
            swatch.setOnClickListener {
                dialog.dismiss()
                onColorSelected(preset.key)
            }
            if (isChosen) selectedFocusView = swatch
            grid.addView(swatch)
        }

        val scrollBody = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scrollBody.addView(defaultRow)
        scrollBody.addView(hexRow)
        scrollBody.addView(grid)

        val outerScroll = android.widget.ScrollView(activity).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
            addView(scrollBody)
        }
        root.addView(outerScroll)

        val btnRow = android.widget.LinearLayout(activity).apply {
            gravity = android.view.Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        val btnCancel = Button(activity).apply {
            text = activity.getString(R.string.gemini_btn_cancel)
            setBackgroundResource(R.drawable.bg_button_secondary)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary))
            textSize = 12.5f
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            setPadding(dp(16), 0, dp(16), 0)
            minHeight = dp(44)
            setOnClickListener { dialog.dismiss() }
        }
        btnRow.addView(btnCancel)
        root.addView(btnRow)

        if (activity.isFinishing || activity.isDestroyed) return
        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = 500, contentView = root)
        (selectedFocusView ?: defaultRow).requestFocus()
    }

    fun showCustomHexColorDialog(
        activity: Activity,
        categoryName: String,
        currentColorKey: String?,
        onColorSelected: (String?) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        val grotesk = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val initialPreset = FavoriteCategoryPalette.resolve(currentColorKey)
        val initialHex = FavoriteCategoryPalette.formatShortHex(initialPreset.cardFillColor)

        val root = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }

        val tvTitle = TextView(activity).apply {
            text = activity.getString(R.string.fav_hex_dialog_title)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold))
            textSize = 16f
            setTypeface(androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.unbounded), android.graphics.Typeface.BOLD)
        }
        val tvLabel = TextView(activity).apply {
            text = activity.getString(R.string.fav_hex_dialog_label)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary))
            textSize = 12.5f
            setPadding(0, dp(4), 0, dp(10))
            setTypeface(grotesk)
        }
        root.addView(tvTitle)
        root.addView(tvLabel)

        val previewBar = android.widget.FrameLayout(activity).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(62)
            ).apply {
                bottomMargin = dp(12)
            }
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        val previewText = TextView(activity).apply {
            textSize = 18.5f
            gravity = android.view.Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            com.example.ui.util.ArabicTypography.setText(this, categoryName, bold = true)
            layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER
            )
        }
        previewBar.addView(previewText)
        root.addView(previewBar)

        fun applyPreview(preset: FavoriteCategoryPalette.CategoryColorPreset) {
            previewBar.background = FavoriteCategoryPalette.createCardBackground(activity, preset)
            previewBar.setPadding(dp(18), dp(12), dp(18), dp(12))
            previewText.setTextColor(preset.titleTextColor)
        }
        applyPreview(initialPreset)

        val etHex = EditText(activity).apply {
            setText(initialHex)
            setSelection(initialHex.length)
            hint = activity.getString(R.string.fav_hex_dialog_hint)
            setHintTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_muted))
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary))
            textSize = 15f
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_settings_row)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            filters = arrayOf(android.text.InputFilter.LengthFilter(11))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        etHex.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val parsed = FavoriteCategoryPalette.parseCustomHexColor(s?.toString().orEmpty())
                if (parsed != null) {
                    applyPreview(FavoriteCategoryPalette.fromCustomColor(parsed))
                }
            }
        })
        root.addView(etHex)

        val btnRow = android.widget.LinearLayout(activity).apply {
            gravity = android.view.Gravity.END
            setPadding(0, dp(14), 0, 0)
        }
        val btnCancel = Button(activity).apply {
            text = activity.getString(R.string.gemini_btn_cancel)
            setBackgroundResource(R.drawable.bg_button_secondary)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary))
            textSize = 12.5f
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            setPadding(dp(16), 0, dp(16), 0)
            minHeight = dp(44)
        }
        val btnSave = Button(activity).apply {
            text = activity.getString(R.string.action_save)
            setBackgroundResource(R.drawable.bg_button)
            setTextColor(0xFF121212.toInt())
            textSize = 12.5f
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            setPadding(dp(18), 0, dp(18), 0)
            minHeight = dp(44)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(44)
            ).apply {
                marginStart = dp(10)
            }
        }
        btnRow.addView(btnCancel)
        btnRow.addView(btnSave)
        root.addView(btnRow)

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        val submit = {
            val parsed = FavoriteCategoryPalette.parseCustomHexColor(etHex.text.toString())
            if (parsed == null) {
                Toast.makeText(activity, R.string.fav_hex_invalid, Toast.LENGTH_SHORT).show()
            } else {
                val key = FavoriteCategoryPalette.formatHexKey(parsed)
                dialog.dismiss()
                onColorSelected(key)
            }
        }
        etHex.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        etHex.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                btnSave.requestFocus()
                true
            } else {
                false
            }
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener { submit() }

        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = 460, adjustResize = true)
        etHex.requestFocus()
    }

    fun showAddToFavoriteMenu(
        activity: Activity,
        itemTitle: String,
        itemSubtitle: String,
        isAlreadyFavorite: Boolean,
        onToggleDirectFavorite: () -> Unit,
        onAddToFavoriteCategory: () -> Unit,
        onCopyLink: (() -> Unit)? = null
    ) {
        val spec = com.example.ui.dialog.ZenDialogSpec.of(activity)
        val px: (Float) -> Int = { com.example.ui.dialog.ZenDialogSpec.dp(activity, it) }
        val grotesk = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val primaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary)
        val secondaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary)
        val pad = px(spec.paddingDp)
        val rowH = px(spec.controlHeightDp)
        val chipSize = px(spec.iconChipSizeDp)
        val chipInset = px(spec.iconChipInsetDp)
        val chipPad = px(spec.iconChipPadDp)
        val gutter = px(spec.gutterDp)
        val halfGutter = gutter / 2

        val root = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
            setPadding(pad, pad, pad, pad)
        }

        val tvTitle = TextView(activity).apply {
            textSize = spec.formTitleSizeSp
            letterSpacing = -0.02f
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold))
            setTypeface(androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.unbounded), android.graphics.Typeface.BOLD)
            com.example.ui.util.ArabicTypography.setText(this, itemTitle, bold = true)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        root.addView(tvTitle)

        if (itemSubtitle.isNotBlank()) {
            val tvSub = TextView(activity).apply {
                textSize = spec.subtitleSizeSp
                setTextColor(secondaryColor)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, px(2f), 0, px(spec.headerToContentDp))
                setTypeface(grotesk)
                com.example.ui.util.ArabicTypography.setText(this, itemSubtitle, bold = false)
            }
            root.addView(tvSub)
        } else {
            val spacer = View(activity).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(1, px(spec.headerToContentDp))
            }
            root.addView(spacer)
        }

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        fun buildActionRow(iconRes: Int, labelText: String): View {
            val row = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_settings_row)
                isFocusable = true
                isClickable = true
                minimumHeight = rowH
                setPadding(chipInset, chipInset, px(if (spec.useTwoColumnMenu) 10f else 12f), chipInset)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    rowH
                )
            }
            com.example.ui.util.FocusUtils.applyFocusHighlight(row, scale = 1.0f, elevationDp = 0f)
            com.example.ui.util.FocusUtils.applyPressFeedback(row, pressScale = 0.97f)
            com.example.ui.util.FocusUtils.applyDpadPressFeedback(row, pressFactor = 0.97f)

            val iconBox = android.widget.FrameLayout(activity).apply {
                setBackgroundResource(R.drawable.bg_settings_icon_box)
                setPadding(chipPad, chipPad, chipPad, chipPad)
                layoutParams = android.widget.LinearLayout.LayoutParams(chipSize, chipSize)
            }
            val optScale = com.example.ui.dialog.ZenDialogSpec.opticalIconScale(iconRes)
            val icon = ImageView(activity).apply {
                setImageResource(iconRes)
                contentDescription = null
                scaleX = optScale
                scaleY = optScale
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            iconBox.addView(icon)
            val tvLabel = TextView(activity).apply {
                text = labelText
                setTextColor(primaryColor)
                textSize = spec.rowLabelSizeSp
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTypeface(grotesk, android.graphics.Typeface.BOLD)
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = px(if (spec.isMobileLandscape) 9f else 11f)
                    marginEnd = px(if (spec.useTwoColumnMenu) 2f else 8f)
                }
            }
            val chevron = ImageView(activity).apply {
                setImageResource(R.drawable.ic_chevron_right)
                contentDescription = null
                visibility = if (spec.useTwoColumnMenu) View.GONE else View.VISIBLE
                layoutParams = android.widget.LinearLayout.LayoutParams(px(16f), px(16f))
            }
            row.addView(iconBox)
            row.addView(tvLabel)
            row.addView(chevron)
            return row
        }

        val listContainer = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val favLabel = activity.getString(
            if (isAlreadyFavorite) R.string.fav_opt_remove_from_favorites else R.string.fav_opt_add_to_favorites
        )
        val favIcon = if (isAlreadyFavorite) R.drawable.ic_delete else R.drawable.ic_star_filled
        val btnFav = buildActionRow(favIcon, favLabel).apply {
            setOnClickListener {
                dialog.dismiss()
                onToggleDirectFavorite()
            }
        }
        val btnCat = buildActionRow(
            R.drawable.ic_nav_playlists,
            activity.getString(R.string.fav_opt_add_to_category)
        ).apply {
            setOnClickListener {
                dialog.dismiss()
                onAddToFavoriteCategory()
            }
        }
        val btnCopy = if (onCopyLink != null) {
            buildActionRow(
                R.drawable.ic_copy_link,
                activity.getString(R.string.fav_opt_copy_link)
            ).apply {
                setOnClickListener {
                    dialog.dismiss()
                    onCopyLink()
                }
            }
        } else null

        if (spec.useTwoColumnMenu) {
            val pairRow = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            btnFav.layoutParams = android.widget.LinearLayout.LayoutParams(0, rowH, 1f).apply {
                marginEnd = halfGutter
            }
            btnCat.layoutParams = android.widget.LinearLayout.LayoutParams(0, rowH, 1f).apply {
                marginStart = halfGutter
            }
            pairRow.addView(btnFav)
            pairRow.addView(btnCat)
            listContainer.addView(pairRow)
            if (btnCopy != null) {
                btnCopy.layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    rowH
                ).apply { topMargin = gutter }
                listContainer.addView(btnCopy)
            }
        } else {
            listContainer.addView(btnFav)
            (btnCat.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = gutter
            listContainer.addView(btnCat)
            if (btnCopy != null) {
                (btnCopy.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = gutter
                listContainer.addView(btnCopy)
            }
        }

        val scroll = android.widget.ScrollView(activity).apply {
            isFocusable = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(listContainer)
        }
        root.addView(scroll)

        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = spec.maxWidthDp.toInt(), contentView = root)
        btnFav.requestFocus()
    }

    fun showChooseFavoriteCategoryDialog(
        activity: Activity,
        channelName: String,
        destinations: List<com.example.data.db.FavoriteCategoryDestination>,
        onSelect: (com.example.data.db.FavoriteCategoryDestination) -> Unit
    ) {
        if (destinations.isEmpty()) {
            Toast.makeText(activity, R.string.fav_add_category_empty, Toast.LENGTH_LONG).show()
            return
        }
        showCategoryPickerDialog(
            activity = activity,
            dialogTitle = activity.getString(R.string.fav_add_category_dialog_title),
            channelName = channelName,
            destinations = destinations,
            onSelect = onSelect
        )
    }

    fun showMoveToCategoryDialog(
        activity: Activity,
        channelName: String,
        destinations: List<com.example.data.db.FavoriteCategoryDestination>,
        onSelect: (com.example.data.db.FavoriteCategoryDestination) -> Unit
    ) {
        if (destinations.isEmpty()) {
            Toast.makeText(activity, R.string.fav_move_no_other_categories, Toast.LENGTH_SHORT).show()
            return
        }
        showCategoryPickerDialog(
            activity = activity,
            dialogTitle = activity.getString(R.string.fav_move_dialog_title),
            channelName = channelName,
            destinations = destinations,
            onSelect = onSelect
        )
    }

    private fun showCategoryPickerDialog(
        activity: Activity,
        dialogTitle: String,
        channelName: String,
        destinations: List<com.example.data.db.FavoriteCategoryDestination>,
        onSelect: (com.example.data.db.FavoriteCategoryDestination) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }

        val root = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }

        val tvTitle = TextView(activity).apply {
            text = dialogTitle
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold))
            textSize = 16f
            setTypeface(androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.unbounded), android.graphics.Typeface.BOLD)
        }
        val tvSub = TextView(activity).apply {
            text = channelName
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary))
            textSize = 12f
            setPadding(0, dp(3), 0, dp(12))
            setTypeface(androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk))
        }
        root.addView(tvTitle)
        root.addView(tvSub)

        val scroll = android.widget.ScrollView(activity).apply {
            isFocusable = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        val listContainer = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        var firstRow: View? = null
        val grotesk = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val primaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary)
        val secondaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary)

        for ((idx, dest) in destinations.withIndex()) {
            val row = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_settings_row)
                isFocusable = true
                isClickable = true
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = dp(8)
                }
            }
            val rowTitle = TextView(activity).apply {
                setTextColor(primaryColor)
                textSize = 14.5f
                setTypeface(grotesk, android.graphics.Typeface.BOLD)
                com.example.ui.util.ArabicTypography.setText(this, dest.title, bold = true)
            }
            row.addView(rowTitle)
            if (dest.subtitle.isNotBlank()) {
                val rowSub = TextView(activity).apply {
                    text = "${dest.sourceType} • ${dest.subtitle}"
                    setTextColor(secondaryColor)
                    textSize = 11.5f
                    setTypeface(grotesk)
                }
                row.addView(rowSub)
            }
            row.setOnClickListener {
                dialog.dismiss()
                onSelect(dest)
            }
            if (firstRow == null) firstRow = row
            listContainer.addView(row)
        }

        val btnRow = android.widget.LinearLayout(activity).apply {
            gravity = android.view.Gravity.END
            setPadding(0, dp(14), 0, 0)
        }
        val btnCancel = Button(activity).apply {
            text = activity.getString(R.string.gemini_btn_cancel)
            setBackgroundResource(R.drawable.bg_button_secondary)
            setTextColor(secondaryColor)
            textSize = 12.5f
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            setPadding(dp(16), 0, dp(16), 0)
            minHeight = dp(44)
            setOnClickListener { dialog.dismiss() }
        }
        btnRow.addView(btnCancel)
        root.addView(btnRow)

        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = 460, contentView = root)
        firstRow?.requestFocus()
    }

    fun showRenameDialog(
        activity: Activity,
        dialogTitle: String,
        inputLabel: String,
        currentName: String,
        onSave: (String) -> Unit
    ) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_rename_source, null)
        val tvTitle = view.findViewById<TextView>(R.id.tv_rename_dialog_title)
        val tvLabel = view.findViewById<TextView>(R.id.tv_rename_input_label)
        val etName = view.findViewById<EditText>(R.id.et_rename_value)
        val btnCancel = view.findViewById<Button>(R.id.btn_rename_cancel)
        val btnSave = view.findViewById<Button>(R.id.btn_rename_save)

        tvTitle.text = dialogTitle
        tvLabel.text = inputLabel
        etName.setText(currentName)
        com.example.ui.util.ArabicTypography.syncTypeface(etName, currentName, bold = false)
        etName.setSelection(currentName.length)

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(view)
            .create()

        val submit = {
            val trimmed = etName.text.toString().trim()
            if (trimmed.isNotEmpty() && trimmed != currentName) {
                onSave(trimmed)
            }
            dialog.dismiss()
        }

        etName.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        etName.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                btnSave.requestFocus()
                true
            } else {
                false
            }
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener { submit() }

        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = 460, adjustResize = true)
        etName.requestFocus()
    }

    fun showChangeImageDialog(
        activity: Activity,
        channelName: String,
        currentLogoUrl: String?,
        onSaveImageUrl: (String) -> Unit
    ) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_change_fav_image, null)
        val tvChannelName = view.findViewById<TextView>(R.id.tv_fav_img_channel_name)
        val ivPreview = view.findViewById<ImageView>(R.id.iv_fav_img_preview)
        val etUrl = view.findViewById<EditText>(R.id.et_fav_img_url)
        val btnCancel = view.findViewById<Button>(R.id.btn_fav_img_cancel)
        val btnSave = view.findViewById<Button>(R.id.btn_fav_img_save)

        com.example.ui.util.ArabicTypography.setText(tvChannelName, channelName, bold = true)
        val initial = currentLogoUrl?.trim().orEmpty()
        etUrl.setText(initial)
        etUrl.setSelection(initial.length)

        val loader = TvImageLoader.get(activity)
        loader.load(ivPreview, initial.takeIf { it.isNotEmpty() })

        etUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val candidate = s?.toString()
                if (loader.isSupportedImageUrl(candidate)) {
                    loader.load(ivPreview, candidate)
                }
            }
        })

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(view)
            .create()

        val submit = {
            val raw = etUrl.text.toString()
            val normalized = TvImageLoader.normalizeImageUrl(raw)
            if (normalized == null || !loader.isSupportedImageUrl(normalized)) {
                Toast.makeText(activity, R.string.fav_image_invalid_url, Toast.LENGTH_SHORT).show()
            } else {
                onSaveImageUrl(normalized)
                dialog.dismiss()
            }
        }

        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        etUrl.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                btnSave.requestFocus()
                true
            } else {
                false
            }
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener { submit() }

        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = 480, adjustResize = true)
        etUrl.requestFocus()
    }

    private fun styleDialogWindow(
        activity: Activity,
        dialog: AlertDialog,
        maxWidthDp: Int,
        adjustResize: Boolean = false,
        contentView: View? = null
    ) {
        com.example.ui.util.ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                context = activity,
                window = window,
                maxWidthDp = maxWidthDp.toFloat(),
                forFormInput = adjustResize,
                contentView = contentView
            )
        }
    }
}
