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
            com.example.ui.util.ZenToast.show(context, R.string.fav_copy_link_unavailable, com.example.ui.util.ZenToast.LENGTH_SHORT)
            return
        }
        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        if (cm == null) {
            com.example.ui.util.ZenToast.show(context, R.string.fav_copy_link_unavailable, com.example.ui.util.ZenToast.LENGTH_SHORT)
            return
        }
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Channel Link", cleaned))
        com.example.ui.util.ZenToast.show(context, R.string.fav_copy_link_success, com.example.ui.util.ZenToast.LENGTH_SHORT)
    }

    fun showOptionsMenu(
        activity: Activity,
        title: String,
        subtitle: String,
        isCategory: Boolean,
        onChangeImage: (() -> Unit)? = null,
        onRename: () -> Unit,
        onCopyLink: (() -> Unit)? = null,
        onChangeUrl: (() -> Unit)? = null,
        onColor: (() -> Unit)? = null,
        onMove: (() -> Unit)? = null,
        isCategoryLocked: Boolean = false,
        onToggleLock: (() -> Unit)? = null,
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
        val btnChangeUrl = view.findViewById<View>(R.id.btn_fav_opt_change_url)
        val btnColor = view.findViewById<View>(R.id.btn_fav_opt_color)
        val btnMove = view.findViewById<View>(R.id.btn_fav_opt_move)
        val btnLock = view.findViewById<View>(R.id.btn_fav_opt_lock)
        val ivLockIcon = view.findViewById<ImageView>(R.id.iv_fav_opt_lock_icon)
        val tvLockLabel = view.findViewById<TextView>(R.id.tv_fav_opt_lock_label)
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
        btnChangeUrl?.visibility = if (!isCategory && onChangeUrl != null) View.VISIBLE else View.GONE
        btnColor.visibility = if (isCategory && onColor != null) View.VISIBLE else View.GONE
        btnMove.visibility = if (!isCategory && onMove != null) View.VISIBLE else View.GONE
        btnLock?.visibility = if (isCategory && onToggleLock != null) View.VISIBLE else View.GONE
        if (isCategory && onToggleLock != null) {
            ivLockIcon?.setImageResource(if (isCategoryLocked) R.drawable.ic_lock_open else R.drawable.ic_lock)
            tvLockLabel?.setText(if (isCategoryLocked) R.string.fav_opt_unlock_category else R.string.fav_opt_lock_category)
        }

        val px: (Float) -> Int = { com.example.ui.dialog.ZenDialogSpec.dp(activity, it) }
        val rowsHost = view.findViewById<android.widget.LinearLayout>(R.id.ll_fav_options_rows)
        val orderedRows = listOfNotNull(
            btnImage,
            btnRename,
            btnCopyLink,
            btnColor,
            btnMove,
            btnChangeUrl,
            btnLock,
            btnRemove
        )
        val visibleRows = orderedRows.filter { it.visibility == View.VISIBLE }
        val iconResByRow = buildMap<View, Int> {
            put(btnImage, R.drawable.ic_image_edit)
            put(btnRename, R.drawable.ic_fav_rename)
            if (btnCopyLink != null) put(btnCopyLink, R.drawable.ic_copy_link)
            put(btnColor, R.drawable.ic_palette)
            put(btnMove, R.drawable.ic_move_category)
            if (btnChangeUrl != null) put(btnChangeUrl, R.drawable.ic_change_url)
            if (btnLock != null) put(btnLock, if (isCategoryLocked) R.drawable.ic_lock_open else R.drawable.ic_lock)
            put(btnRemove, R.drawable.ic_delete)
        }

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(view)
            .create()

        val svList = view.findViewById<View>(R.id.sv_fav_options_list)
        val applyOptionsLayout: (android.content.res.Configuration?) -> Unit = { config ->
            val spec = com.example.ui.dialog.ZenDialogSpec.of(activity, config)
            val focusedRow = visibleRows.firstOrNull { it.hasFocus() }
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
            (svList?.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.headerToContentDp)
            (btnCancel.parent as? View)?.visibility = View.GONE

            val rowHeightPx = px(spec.controlHeightDp)
            val chipSizePx = px(spec.iconChipSizeDp)
            val chipInsetPx = px(spec.iconChipInsetDp)
            val chipPadPx = px(spec.iconChipPadDp)
            val gutterPx = px(spec.gutterDp)
            val halfGutterPx = gutterPx / 2

            val styleOptionRow: (View) -> Unit = { row ->
                row.minimumHeight = rowHeightPx
                row.setPadding(chipInsetPx, chipInsetPx, px(if (spec.useTwoColumnMenu) 10f else 12f), chipInsetPx)
                row.nextFocusLeftId = View.NO_ID
                row.nextFocusRightId = View.NO_ID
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

            if (rowsHost != null) {
                for (row in orderedRows) {
                    (row.parent as? ViewGroup)?.removeView(row)
                }
                rowsHost.removeAllViews()
                if (spec.useTwoColumnMenu && visibleRows.size >= 2) {
                    var idx = 0
                    while (idx < visibleRows.size) {
                        val first = visibleRows[idx]
                        val second = if (idx + 1 < visibleRows.size) visibleRows[idx + 1] else null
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
                            com.example.ui.util.FocusUtils.attachVisualHorizontalRow(first, second)
                        } else {
                            first.layoutParams = android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                rowHeightPx
                            )
                            pairLine.addView(first)
                            com.example.ui.util.FocusUtils.attachVisualHorizontalRow(first)
                        }
                        rowsHost.addView(pairLine)
                        idx += 2
                    }
                } else {
                    visibleRows.forEachIndexed { idx, row ->
                        styleOptionRow(row)
                        row.layoutParams = android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            rowHeightPx
                        ).apply { topMargin = if (idx == 0) 0 else gutterPx }
                        rowsHost.addView(row)
                    }
                }
            }

            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = spec.maxWidthDp,
                        forFormInput = false,
                        contentView = view,
                        config = config
                    )
                }
                focusedRow?.post { focusedRow.requestFocus() }
            }
        }

        applyOptionsLayout(null)
        val unregister = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            applyOptionsLayout(newConfig)
        }
        dialog.setOnDismissListener { unregister() }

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
        btnChangeUrl?.setOnClickListener {
            dialog.dismiss()
            onChangeUrl?.invoke()
        }
        btnColor.setOnClickListener {
            dialog.dismiss()
            onColor?.invoke()
        }
        btnMove.setOnClickListener {
            dialog.dismiss()
            onMove?.invoke()
        }
        btnLock?.setOnClickListener {
            dialog.dismiss()
            onToggleLock?.invoke()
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
            maxWidthDp = com.example.ui.dialog.ZenDialogSpec.of(activity).maxWidthDp.toInt(),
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
        val px: (Float) -> Int = { com.example.ui.dialog.ZenDialogSpec.dp(activity, it) }
        val currentPreset = FavoriteCategoryPalette.resolve(currentColorKey)

        val grotesk = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val unbounded = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.unbounded)
        val goldColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold)
        val primaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary)
        val secondaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary)

        val root = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
        }

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        var currentFocusKey: String? = when {
            currentPreset.isDefault -> "__default__"
            currentPreset.isCustomHex -> "__hex__"
            else -> currentPreset.key
        }

        val customPresets = FavoriteCategoryPalette.CUSTOM_PRESETS
        var firstFocusView: View? = null

        val rebuildColorDialog: (android.content.res.Configuration?) -> Unit = { config ->
            val spec = com.example.ui.dialog.ZenDialogSpec.of(activity, config)
            val prevFocusTag = root.findFocus()?.tag as? String
            if (prevFocusTag != null) currentFocusKey = prevFocusTag

            val pad = px(spec.paddingDp)
            val gutterPx = px(spec.gutterDp)
            val halfGutterPx = gutterPx / 2
            val rowHeightPx = px(spec.controlHeightDp)

            root.removeAllViews()
            root.setPadding(pad, pad, pad, pad)

            val tvTitle = TextView(activity).apply {
                text = activity.getString(R.string.fav_color_dialog_title)
                setTextColor(goldColor)
                textSize = spec.formTitleSizeSp
                letterSpacing = -0.02f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                typeface = unbounded
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val tvSub = TextView(activity).apply {
                textSize = spec.subtitleSizeSp
                setTextColor(secondaryColor)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTypeface(grotesk)
                com.example.ui.util.ArabicTypography.setText(this, categoryName, bold = false)
                visibility = if (categoryName.isBlank()) View.GONE else View.VISIBLE
            }

            if (spec.useTwoColumnMenu) {
                val headerRow = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                tvTitle.layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
                tvSub.layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = px(12f)
                }
                tvSub.maxWidth = px(180f)
                headerRow.addView(tvTitle)
                headerRow.addView(tvSub)
                root.addView(headerRow)
            } else {
                root.addView(tvTitle)
                if (categoryName.isNotBlank()) {
                    tvSub.setPadding(0, px(2f), 0, 0)
                    root.addView(tvSub)
                }
            }

            fun makeActionPill(
                badgeText: String,
                labelText: String,
                preset: FavoriteCategoryPalette.CategoryColorPreset,
                labelColor: Int,
                isSelectedNow: Boolean,
                focusTag: String,
                onClick: () -> Unit
            ): android.widget.LinearLayout {
                val pill = android.widget.LinearLayout(activity).apply {
                    tag = focusTag
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    isFocusable = true
                    isClickable = true
                    isSelected = isSelectedNow
                    background = FavoriteCategoryPalette.createSwatchBackground(activity, preset)
                    val horizPad = px(if (spec.isMobileLandscape) 10f else 12f)
                    setPadding(horizPad, 0, horizPad, 0)
                    com.example.ui.util.FocusUtils.applyFocusHighlight(this, scale = 1.0f, elevationDp = 0f)
                    com.example.ui.util.FocusUtils.applyPressFeedback(this, pressScale = 0.97f)
                    com.example.ui.util.FocusUtils.applyDpadPressFeedback(this, pressFactor = 0.97f)
                }
                val badgeSizePx = px(spec.iconChipSizeDp)
                val badge = TextView(activity).apply {
                    text = badgeText
                    textSize = if (spec.isMobileLandscape) 11f else 12f
                    gravity = android.view.Gravity.CENTER
                    includeFontPadding = false
                    setTextColor(preset.titleTextColor)
                    setTypeface(grotesk, android.graphics.Typeface.BOLD)
                    background = FavoriteCategoryPalette.createBadgeBackground(activity, preset)
                    layoutParams = android.widget.LinearLayout.LayoutParams(badgeSizePx, badgeSizePx)
                }
                val label = TextView(activity).apply {
                    text = labelText
                    textSize = spec.rowLabelSizeSp
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(labelColor)
                    setTypeface(grotesk, android.graphics.Typeface.BOLD)
                    layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = px(if (spec.isMobileLandscape) 8f else 10f)
                        marginEnd = px(4f)
                    }
                }
                pill.addView(badge)
                pill.addView(label)
                if (isSelectedNow) {
                    val check = TextView(activity).apply {
                        text = "✓"
                        textSize = spec.rowLabelSizeSp
                        setTextColor(if (preset.isDefault) goldColor else preset.titleTextColor)
                        setTypeface(grotesk, android.graphics.Typeface.BOLD)
                    }
                    pill.addView(check)
                }
                pill.setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
                return pill
            }

            val defaultRow = makeActionPill(
                badgeText = "Aa",
                labelText = activity.getString(R.string.fav_color_default),
                preset = FavoriteCategoryPalette.DEFAULT,
                labelColor = primaryColor,
                isSelectedNow = currentPreset.isDefault,
                focusTag = "__default__"
            ) {
                onColorSelected(null)
            }.apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(0, rowHeightPx, 1f).apply {
                    marginEnd = halfGutterPx
                }
            }

            val customHexPreset = if (currentPreset.isCustomHex) {
                currentPreset
            } else {
                FavoriteCategoryPalette.fromCustomColor(0xFFE91E63.toInt())
            }
            val hexLabelText = if (currentPreset.isCustomHex) {
                "${activity.getString(R.string.fav_color_custom_hex)} (${currentPreset.label})"
            } else {
                activity.getString(R.string.fav_color_custom_hex)
            }
            val hexRow = makeActionPill(
                badgeText = "#",
                labelText = hexLabelText,
                preset = customHexPreset,
                labelColor = customHexPreset.titleTextColor,
                isSelectedNow = currentPreset.isCustomHex,
                focusTag = "__hex__"
            ) {
                showCustomHexColorDialog(
                    activity = activity,
                    categoryName = categoryName,
                    currentColorKey = currentColorKey,
                    onColorSelected = onColorSelected
                )
            }.apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(0, rowHeightPx, 1f).apply {
                    marginStart = halfGutterPx
                }
            }

            val topActionsRow = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                addView(defaultRow)
                addView(hexRow)
            }
            com.example.ui.util.FocusUtils.attachVisualHorizontalRow(defaultRow, hexRow)

            val bodyContainer = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                addView(topActionsRow)
            }

            val colCount = if (spec.useTwoColumnMenu) 4 else 2
            var selectedFocusView: View? = when (currentFocusKey) {
                "__default__" -> defaultRow
                "__hex__" -> hexRow
                else -> null
            }

            val swatchTextSp = when {
                spec.isMobileLandscape -> 11.5f
                spec.isTv -> 12f
                else -> 13f
            }
            var index = 0
            while (index < customPresets.size) {
                val rowLine = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = gutterPx
                    }
                }
                for (c in 0 until colCount) {
                    if (index + c < customPresets.size) {
                        val preset = customPresets[index + c]
                        val isChosen = preset.key == currentPreset.key
                        val swatch = android.widget.FrameLayout(activity).apply {
                            tag = preset.key
                            isFocusable = true
                            isClickable = true
                            isSelected = isChosen
                            contentDescription = preset.label
                            background = FavoriteCategoryPalette.createSwatchBackground(activity, preset)
                            val padH = px(if (spec.isMobileLandscape) 6f else 10f)
                            setPadding(padH, 0, padH, 0)
                            layoutParams = android.widget.LinearLayout.LayoutParams(0, rowHeightPx, 1f).apply {
                                marginStart = if (c == 0) 0 else halfGutterPx
                                marginEnd = if (c == colCount - 1) 0 else halfGutterPx
                            }
                            com.example.ui.util.FocusUtils.applyFocusHighlight(this, scale = 1.0f, elevationDp = 0f)
                            com.example.ui.util.FocusUtils.applyPressFeedback(this, pressScale = 0.96f)
                            com.example.ui.util.FocusUtils.applyDpadPressFeedback(this, pressFactor = 0.96f)
                        }
                        val tvLabel = TextView(activity).apply {
                            text = if (isChosen) "✓ ${preset.label}" else preset.label
                            textSize = swatchTextSp
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            gravity = android.view.Gravity.CENTER
                            includeFontPadding = false
                            setTextColor(preset.titleTextColor)
                            setTypeface(grotesk, android.graphics.Typeface.BOLD)
                            layoutParams = android.widget.FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                android.view.Gravity.CENTER
                            )
                        }
                        swatch.addView(tvLabel)
                        swatch.setOnClickListener {
                            dialog.dismiss()
                            onColorSelected(preset.key)
                        }
                        if (currentFocusKey == preset.key) selectedFocusView = swatch
                        rowLine.addView(swatch)
                    } else {
                        val spacer = View(activity).apply {
                            layoutParams = android.widget.LinearLayout.LayoutParams(0, rowHeightPx, 1f).apply {
                                marginStart = if (c == 0) 0 else halfGutterPx
                                marginEnd = if (c == colCount - 1) 0 else halfGutterPx
                            }
                        }
                        rowLine.addView(spacer)
                    }
                }
                val rowFocusViews = (0 until rowLine.childCount)
                    .map { rowLine.getChildAt(it) }
                    .filter { it.isFocusable }
                if (rowFocusViews.isNotEmpty()) {
                    com.example.ui.util.FocusUtils.attachVisualHorizontalRow(*rowFocusViews.toTypedArray())
                }
                bodyContainer.addView(rowLine)
                index += colCount
            }

            val outerScroll = android.widget.ScrollView(activity).apply {
                isFocusable = false
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    topMargin = px(spec.headerToContentDp)
                }
                addView(bodyContainer)
            }
            root.addView(outerScroll)
            firstFocusView = selectedFocusView ?: defaultRow

            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = spec.maxWidthDp,
                        forFormInput = false,
                        contentView = root,
                        config = config
                    )
                }
                firstFocusView?.post { firstFocusView?.requestFocus() }
            }
        }

        rebuildColorDialog(null)
        val unregister = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            rebuildColorDialog(newConfig)
        }
        dialog.setOnDismissListener { unregister() }

        if (activity.isFinishing || activity.isDestroyed) return
        dialog.show()
        styleDialogWindow(
            activity,
            dialog,
            maxWidthDp = com.example.ui.dialog.ZenDialogSpec.of(activity).maxWidthDp.toInt(),
            contentView = root
        )
        firstFocusView?.requestFocus()
    }

    fun showCustomHexColorDialog(
        activity: Activity,
        categoryName: String,
        currentColorKey: String?,
        onColorSelected: (String?) -> Unit
    ) {
        val spec = com.example.ui.dialog.ZenDialogSpec.of(activity)
        val px: (Float) -> Int = { com.example.ui.dialog.ZenDialogSpec.dp(activity, it) }
        val pad = px(spec.paddingDp)
        val controlH = px(spec.controlHeightDp)
        val gutterPx = px(spec.gutterDp)
        val grotesk = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val unbounded = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.unbounded)
        val initialPreset = FavoriteCategoryPalette.resolve(currentColorKey)
        val initialHex = FavoriteCategoryPalette.formatShortHex(initialPreset.cardFillColor)

        val root = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
            setPadding(pad, pad, pad, pad)
        }

        val tvTitle = TextView(activity).apply {
            text = activity.getString(R.string.fav_hex_dialog_title)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold))
            textSize = spec.formTitleSizeSp
            letterSpacing = -0.02f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = unbounded
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(tvTitle)

        val previewBar = android.widget.FrameLayout(activity).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                controlH + px(if (spec.isMobileLandscape) 8f else 12f)
            ).apply {
                topMargin = px(spec.headerToContentDp)
                bottomMargin = px(spec.groupGapDp)
            }
            setPadding(px(16f), 0, px(16f), 0)
        }
        val previewText = TextView(activity).apply {
            textSize = if (spec.isMobileLandscape) 15.5f else 17.5f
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
            previewBar.setPadding(px(16f), 0, px(16f), 0)
            previewText.setTextColor(preset.titleTextColor)
        }
        applyPreview(initialPreset)

        val tvLabel = TextView(activity).apply {
            text = activity.getString(R.string.fav_hex_dialog_label)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary))
            textSize = spec.labelSizeSp
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = px(spec.labelToFieldDp)
            }
        }
        root.addView(tvLabel)

        val etHex = EditText(activity).apply {
            setText(initialHex)
            setSelection(initialHex.length)
            hint = activity.getString(R.string.fav_hex_dialog_hint)
            setHintTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_muted))
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary))
            textSize = spec.rowLabelSizeSp + 1f
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_dialog_field)
            setPadding(px(14f), 0, px(14f), 0)
            gravity = android.view.Gravity.CENTER_VERTICAL
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filters = arrayOf(android.text.InputFilter.LengthFilter(11))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                controlH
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

        val btnMinW = px(spec.footerBtnMinWidthDp)
        val btnRow = android.widget.LinearLayout(activity).apply {
            gravity = android.view.Gravity.END
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(spec.footerTopGapDp)
            }
        }
        etHex.id = View.generateViewId()
        val btnCancel = Button(activity).apply {
            id = View.generateViewId()
            text = activity.getString(R.string.gemini_btn_cancel)
            setBackgroundResource(R.drawable.bg_button_secondary)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary))
            textSize = spec.buttonTextSizeSp
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            minimumWidth = btnMinW
            minWidth = btnMinW
            setPadding(px(16f), 0, px(16f), 0)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                controlH
            )
            com.example.ui.util.FocusUtils.applyFocusHighlight(this, scale = 1.0f, elevationDp = 0f)
            com.example.ui.util.FocusUtils.applyPressFeedback(this, pressScale = 0.96f)
            com.example.ui.util.FocusUtils.applyDpadPressFeedback(this, pressFactor = 0.96f)
        }
        val btnSave = Button(activity).apply {
            id = View.generateViewId()
            text = activity.getString(R.string.action_save)
            setBackgroundResource(R.drawable.bg_button)
            setTextColor(0xFF121212.toInt())
            textSize = spec.buttonTextSizeSp
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            minimumWidth = btnMinW
            minWidth = btnMinW
            setPadding(px(16f), 0, px(16f), 0)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                controlH
            ).apply {
                marginStart = gutterPx
            }
            com.example.ui.util.FocusUtils.applyFocusHighlight(this, scale = 1.0f, elevationDp = 0f)
            com.example.ui.util.FocusUtils.applyPressFeedback(this, pressScale = 0.96f)
            com.example.ui.util.FocusUtils.applyDpadPressFeedback(this, pressFactor = 0.96f)
        }
        etHex.nextFocusDownId = btnSave.id
        etHex.nextFocusForwardId = btnSave.id
        btnCancel.nextFocusUpId = etHex.id
        btnSave.nextFocusUpId = etHex.id
        btnRow.addView(btnCancel)
        btnRow.addView(btnSave)
        root.addView(btnRow)
        com.example.ui.util.FocusUtils.attachVisualHorizontalRow(btnCancel, btnSave)

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        val submit = {
            val parsed = FavoriteCategoryPalette.parseCustomHexColor(etHex.text.toString())
            if (parsed == null) {
                com.example.ui.util.ZenToast.show(activity, R.string.fav_hex_invalid, com.example.ui.util.ZenToast.LENGTH_SHORT)
            } else {
                val key = FavoriteCategoryPalette.formatHexKey(parsed)
                dialog.dismiss()
                onColorSelected(key)
            }
        }
        etHex.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_NEXT ||
                (event != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isAction) {
                submit()
                true
            } else {
                event != null && event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_ENTER
            }
        }
        etHex.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN) submit()
                true
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                btnSave.requestFocus()
                true
            } else {
                false
            }
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener { submit() }

        val applyHexLayout: (android.content.res.Configuration?) -> Unit = { config ->
            val m = com.example.ui.dialog.ZenDialogSpec.of(activity, config)
            val p = px(m.paddingDp)
            val ch = px(m.controlHeightDp)
            val gp = px(m.gutterDp)
            val minW = px(m.footerBtnMinWidthDp)
            root.setPadding(p, p, p, p)
            tvTitle.textSize = m.formTitleSizeSp
            previewBar.layoutParams = (previewBar.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ch + px(if (m.isMobileLandscape) 8f else 12f)
                topMargin = px(m.headerToContentDp)
                bottomMargin = px(m.groupGapDp)
            }
            previewText.textSize = if (m.isMobileLandscape) 15.5f else 17.5f
            tvLabel.textSize = m.labelSizeSp
            (tvLabel.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = px(m.labelToFieldDp)
            etHex.textSize = m.rowLabelSizeSp + 1f
            (etHex.layoutParams as? ViewGroup.MarginLayoutParams)?.height = ch
            (btnRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.footerTopGapDp)
            btnCancel.textSize = m.buttonTextSizeSp
            btnCancel.minimumWidth = minW
            btnCancel.minWidth = minW
            (btnCancel.layoutParams as? ViewGroup.MarginLayoutParams)?.height = ch
            btnSave.textSize = m.buttonTextSizeSp
            btnSave.minimumWidth = minW
            btnSave.minWidth = minW
            (btnSave.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ch
                marginStart = gp
            }
            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = m.maxWidthDp,
                        forFormInput = true,
                        contentView = root,
                        config = config
                    )
                }
            }
        }
        val unregisterHex = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            applyHexLayout(newConfig)
        }
        dialog.setOnDismissListener { unregisterHex() }

        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = spec.maxWidthDp.toInt(), adjustResize = true, contentView = root)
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
            typeface = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.unbounded)
            com.example.ui.util.ArabicTypography.setText(this, itemTitle, bold = false)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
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
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(listContainer)
        }
        root.addView(scroll)

        val applyAddFavLayout: (android.content.res.Configuration?) -> Unit = { config ->
            val m = com.example.ui.dialog.ZenDialogSpec.of(activity, config)
            val allRows = listOfNotNull(btnFav, btnCat, btnCopy)
            val focused = allRows.firstOrNull { it.hasFocus() }
            val p = px(m.paddingDp)
            val rh = px(m.controlHeightDp)
            val cs = px(m.iconChipSizeDp)
            val ci = px(m.iconChipInsetDp)
            val cp = px(m.iconChipPadDp)
            val g = px(m.gutterDp)
            val hg = g / 2

            root.setPadding(p, p, p, p)
            tvTitle.textSize = m.formTitleSizeSp

            for (row in allRows) {
                (row.parent as? ViewGroup)?.removeView(row)
                row.minimumHeight = rh
                row.setPadding(ci, ci, px(if (m.useTwoColumnMenu) 10f else 12f), ci)
                row.nextFocusLeftId = View.NO_ID
                row.nextFocusRightId = View.NO_ID
                val vg = row as? ViewGroup
                if (vg != null && vg.childCount >= 3) {
                    (vg.getChildAt(0) as? ViewGroup)?.apply {
                        setPadding(cp, cp, cp, cp)
                        layoutParams = android.widget.LinearLayout.LayoutParams(cs, cs)
                    }
                    (vg.getChildAt(1) as? TextView)?.apply {
                        textSize = m.rowLabelSizeSp
                        (layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                            marginStart = px(if (m.isMobileLandscape) 9f else 11f)
                            marginEnd = px(if (m.useTwoColumnMenu) 2f else 8f)
                        }
                    }
                    vg.getChildAt(2).visibility = if (m.useTwoColumnMenu) View.GONE else View.VISIBLE
                }
            }
            listContainer.removeAllViews()

            if (m.useTwoColumnMenu) {
                val pairRow = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                btnFav.layoutParams = android.widget.LinearLayout.LayoutParams(0, rh, 1f).apply {
                    marginEnd = hg
                }
                btnCat.layoutParams = android.widget.LinearLayout.LayoutParams(0, rh, 1f).apply {
                    marginStart = hg
                }
                pairRow.addView(btnFav)
                pairRow.addView(btnCat)
                com.example.ui.util.FocusUtils.attachVisualHorizontalRow(btnFav, btnCat)
                listContainer.addView(pairRow)
                if (btnCopy != null) {
                    btnCopy.layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        rh
                    ).apply { topMargin = g }
                    listContainer.addView(btnCopy)
                }
            } else {
                btnFav.layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    rh
                )
                listContainer.addView(btnFav)
                btnCat.layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    rh
                ).apply { topMargin = g }
                listContainer.addView(btnCat)
                if (btnCopy != null) {
                    btnCopy.layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        rh
                    ).apply { topMargin = g }
                    listContainer.addView(btnCopy)
                }
            }

            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = m.maxWidthDp,
                        forFormInput = false,
                        contentView = root,
                        config = config
                    )
                }
                focused?.post { focused.requestFocus() }
            }
        }

        val unregisterAddFav = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            applyAddFavLayout(newConfig)
        }
        dialog.setOnDismissListener { unregisterAddFav() }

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
            com.example.ui.util.ZenToast.show(activity, R.string.fav_add_category_empty, com.example.ui.util.ZenToast.LENGTH_LONG)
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
        onMoveOut: (() -> Unit)? = null,
        onSelect: (com.example.data.db.FavoriteCategoryDestination) -> Unit
    ) {
        if (destinations.isEmpty() && onMoveOut == null) {
            com.example.ui.util.ZenToast.show(activity, R.string.fav_move_no_other_categories, com.example.ui.util.ZenToast.LENGTH_SHORT)
            return
        }
        showCategoryPickerDialog(
            activity = activity,
            dialogTitle = activity.getString(R.string.fav_move_dialog_title),
            channelName = channelName,
            destinations = destinations,
            onMoveOut = onMoveOut,
            onSelect = onSelect
        )
    }

    private fun showCategoryPickerDialog(
        activity: Activity,
        dialogTitle: String,
        channelName: String,
        destinations: List<com.example.data.db.FavoriteCategoryDestination>,
        onMoveOut: (() -> Unit)? = null,
        onSelect: (com.example.data.db.FavoriteCategoryDestination) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val px: (Float) -> Int = { com.example.ui.dialog.ZenDialogSpec.dp(activity, it) }
        val grotesk = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val unbounded = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.unbounded)
        val goldColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold)
        val primaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary)
        val secondaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary)

        val root = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
        }

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        var focusedIndex = 0
        var firstRow: View? = null

        val rebuildPickerLayout: (android.content.res.Configuration?) -> Unit = { config ->
            val spec = com.example.ui.dialog.ZenDialogSpec.of(activity, config)
            val prevTag = root.findFocus()?.tag as? Int
            if (prevTag != null) focusedIndex = prevTag

            val pad = px(spec.paddingDp)
            val rowH = px(spec.controlHeightDp)
            val chipSize = px(spec.iconChipSizeDp)
            val chipInset = px(spec.iconChipInsetDp)
            val chipPad = px(spec.iconChipPadDp)
            val gutter = px(spec.gutterDp)
            val halfGutter = gutter / 2

            root.removeAllViews()
            root.setPadding(pad, pad, pad, pad)

            val tvTitle = TextView(activity).apply {
                text = dialogTitle
                setTextColor(goldColor)
                textSize = spec.formTitleSizeSp
                letterSpacing = -0.02f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                typeface = unbounded
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val tvSub = TextView(activity).apply {
                textSize = spec.subtitleSizeSp
                setTextColor(secondaryColor)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTypeface(grotesk)
                com.example.ui.util.ArabicTypography.setText(this, channelName, bold = false)
                visibility = if (channelName.isBlank()) View.GONE else View.VISIBLE
            }

            if (spec.useTwoColumnMenu) {
                val headerRow = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                tvTitle.layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
                tvSub.layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = px(12f)
                }
                tvSub.maxWidth = px(200f)
                headerRow.addView(tvTitle)
                headerRow.addView(tvSub)
                root.addView(headerRow)
            } else {
                root.addView(tvTitle)
                if (channelName.isNotBlank()) {
                    tvSub.setPadding(0, px(2f), 0, 0)
                    root.addView(tvSub)
                }
            }

            fun buildPickerRow(
                rowTag: Int,
                iconRes: Int,
                titleText: String,
                metaText: String? = null,
                onClick: () -> Unit
            ): View {
                val row = android.widget.LinearLayout(activity).apply {
                    tag = rowTag
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_settings_row)
                    isFocusable = true
                    isClickable = true
                    minimumHeight = rowH
                    setPadding(chipInset, chipInset, px(if (spec.useTwoColumnMenu) 10f else 12f), chipInset)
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
                val ivIcon = ImageView(activity).apply {
                    setImageResource(iconRes)
                    contentDescription = null
                    scaleX = optScale
                    scaleY = optScale
                    layoutParams = android.widget.FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                iconBox.addView(ivIcon)
                row.addView(iconBox)

                val labelWrap = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply {
                        marginStart = px(if (spec.isMobileLandscape) 9f else 11f)
                        marginEnd = px(if (spec.useTwoColumnMenu) 4f else 8f)
                    }
                }
                val rowTitle = TextView(activity).apply {
                    setTextColor(primaryColor)
                    textSize = spec.rowLabelSizeSp
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    includeFontPadding = false
                    setTypeface(grotesk, android.graphics.Typeface.BOLD)
                    com.example.ui.util.ArabicTypography.setText(this, titleText, bold = true)
                }
                labelWrap.addView(rowTitle)

                if (!spec.useTwoColumnMenu && !metaText.isNullOrBlank()) {
                    val rowSub = TextView(activity).apply {
                        text = metaText
                        setTextColor(secondaryColor)
                        textSize = 11f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        includeFontPadding = false
                        setTypeface(grotesk)
                        setPadding(0, px(1f), 0, 0)
                    }
                    labelWrap.addView(rowSub)
                }
                row.addView(labelWrap)

                if (spec.useTwoColumnMenu && !metaText.isNullOrBlank()) {
                    val badge = TextView(activity).apply {
                        text = metaText
                        setTextColor(secondaryColor)
                        textSize = 10.5f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        includeFontPadding = false
                        setTypeface(grotesk)
                        maxWidth = px(72f)
                    }
                    row.addView(badge)
                } else {
                    val chevron = ImageView(activity).apply {
                        setImageResource(R.drawable.ic_chevron_right)
                        contentDescription = null
                        layoutParams = android.widget.LinearLayout.LayoutParams(px(16f), px(16f))
                    }
                    row.addView(chevron)
                }

                row.setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
                return row
            }

            val listContainer = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val actionRows = ArrayList<View>(destinations.size + 1)
            if (onMoveOut != null) {
                actionRows.add(
                    buildPickerRow(
                        rowTag = 0,
                        iconRes = R.drawable.ic_move_out,
                        titleText = activity.getString(R.string.fav_opt_move_out),
                        metaText = null,
                        onClick = onMoveOut
                    )
                )
            }
            for (dest in destinations) {
                val meta = if (spec.useTwoColumnMenu) {
                    dest.sourceType.takeIf { it.isNotBlank() }
                } else {
                    listOf(dest.sourceType, dest.subtitle).filter { it.isNotBlank() }.joinToString(" • ").ifBlank { null }
                }
                actionRows.add(
                    buildPickerRow(
                        rowTag = actionRows.size,
                        iconRes = R.drawable.ic_move_category,
                        titleText = dest.title,
                        metaText = meta,
                        onClick = { onSelect(dest) }
                    )
                )
            }

            firstRow = actionRows.getOrNull(focusedIndex.coerceIn(0, (actionRows.size - 1).coerceAtLeast(0)))

            if (spec.useTwoColumnMenu && actionRows.size >= 2) {
                var idx = 0
                while (idx < actionRows.size) {
                    val first = actionRows[idx]
                    val second = if (idx + 1 < actionRows.size) actionRows[idx + 1] else null
                    val pairLine = android.widget.LinearLayout(activity).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        layoutParams = android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = if (idx == 0) 0 else gutter }
                    }
                    if (second != null) {
                        first.layoutParams = android.widget.LinearLayout.LayoutParams(0, rowH, 1f).apply {
                            marginEnd = halfGutter
                        }
                        second.layoutParams = android.widget.LinearLayout.LayoutParams(0, rowH, 1f).apply {
                            marginStart = halfGutter
                        }
                        pairLine.addView(first)
                        pairLine.addView(second)
                        com.example.ui.util.FocusUtils.attachVisualHorizontalRow(first, second)
                    } else {
                        first.layoutParams = android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            rowH
                        )
                        pairLine.addView(first)
                    }
                    listContainer.addView(pairLine)
                    idx += 2
                }
            } else {
                val singleRowHeight = if (!spec.useTwoColumnMenu && destinations.any { it.subtitle.isNotBlank() }) {
                    maxOf(rowH, px(48f))
                } else {
                    rowH
                }
                for ((idx, row) in actionRows.withIndex()) {
                    val h = if (onMoveOut != null && idx == 0) rowH else singleRowHeight
                    row.layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        h
                    ).apply {
                        if (idx > 0) topMargin = gutter
                    }
                    listContainer.addView(row)
                }
            }

            val scroll = android.widget.ScrollView(activity).apply {
                isFocusable = false
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    topMargin = px(spec.headerToContentDp)
                }
                addView(listContainer)
            }
            root.addView(scroll)

            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = spec.maxWidthDp,
                        forFormInput = false,
                        contentView = root,
                        config = config
                    )
                }
                firstRow?.post { firstRow?.requestFocus() }
            }
        }

        rebuildPickerLayout(null)
        val unregister = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            rebuildPickerLayout(newConfig)
        }
        dialog.setOnDismissListener { unregister() }

        dialog.show()
        styleDialogWindow(
            activity,
            dialog,
            maxWidthDp = com.example.ui.dialog.ZenDialogSpec.of(activity).maxWidthDp.toInt(),
            contentView = root
        )
        firstRow?.requestFocus()
    }

    fun showChangeStreamUrlDialog(
        activity: Activity,
        channelName: String,
        currentStreamUrl: String?,
        onSaveStreamUrl: (String) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val spec = com.example.ui.dialog.ZenDialogSpec.of(activity)
        val px: (Float) -> Int = { com.example.ui.dialog.ZenDialogSpec.dp(activity, it) }
        val pad = px(spec.paddingDp)
        val controlH = px(spec.controlHeightDp)
        val gutterPx = px(spec.gutterDp)
        val grotesk = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val unbounded = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.unbounded)
        val decodedInitial = com.example.data.db.ZenDatabaseHelper.decodeCustomStreamUrl(currentStreamUrl)
            ?: com.example.data.stalker.StalkerPortalClient.cleanCommandPrefix(currentStreamUrl.orEmpty()).trim()
        val initialText = if (com.example.data.db.ZenDatabaseHelper.isPlayableStreamUrl(decodedInitial)) {
            decodedInitial
        } else {
            ""
        }

        val root = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
            setPadding(pad, pad, pad, pad)
        }

        val tvTitle = TextView(activity).apply {
            text = activity.getString(R.string.fav_url_dialog_title)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold))
            textSize = spec.formTitleSizeSp
            letterSpacing = -0.02f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = unbounded
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(tvTitle)

        if (channelName.isNotBlank()) {
            val tvSub = TextView(activity).apply {
                textSize = spec.subtitleSizeSp
                setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTypeface(grotesk)
                setPadding(0, px(2f), 0, 0)
                com.example.ui.util.ArabicTypography.setText(this, channelName, bold = false)
            }
            root.addView(tvSub)
        }

        val tvLabel = TextView(activity).apply {
            text = activity.getString(R.string.fav_url_dialog_label)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary))
            textSize = spec.labelSizeSp
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(spec.headerToContentDp)
                bottomMargin = px(spec.labelToFieldDp)
            }
        }
        root.addView(tvLabel)

        val etUrl = EditText(activity).apply {
            setText(initialText)
            setSelection(initialText.length)
            hint = activity.getString(R.string.fav_url_dialog_hint)
            setHintTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_muted))
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary))
            textSize = spec.rowLabelSizeSp
            setTypeface(grotesk)
            setBackgroundResource(R.drawable.bg_dialog_field)
            setPadding(px(14f), 0, px(14f), 0)
            gravity = android.view.Gravity.CENTER_VERTICAL
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                controlH
            )
        }
        root.addView(etUrl)

        val btnMinW = px(spec.footerBtnMinWidthDp)
        val btnRow = android.widget.LinearLayout(activity).apply {
            gravity = android.view.Gravity.END
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(spec.footerTopGapDp)
            }
        }
        etUrl.id = View.generateViewId()
        val btnCancel = Button(activity).apply {
            id = View.generateViewId()
            text = activity.getString(R.string.gemini_btn_cancel)
            setBackgroundResource(R.drawable.bg_button_secondary)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary))
            textSize = spec.buttonTextSizeSp
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            minimumWidth = btnMinW
            minWidth = btnMinW
            setPadding(px(16f), 0, px(16f), 0)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                controlH
            )
            com.example.ui.util.FocusUtils.applyFocusHighlight(this, scale = 1.0f, elevationDp = 0f)
            com.example.ui.util.FocusUtils.applyPressFeedback(this, pressScale = 0.96f)
            com.example.ui.util.FocusUtils.applyDpadPressFeedback(this, pressFactor = 0.96f)
        }
        val btnSave = Button(activity).apply {
            id = View.generateViewId()
            text = activity.getString(R.string.action_save)
            setBackgroundResource(R.drawable.bg_button)
            setTextColor(0xFF121212.toInt())
            textSize = spec.buttonTextSizeSp
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            minimumWidth = btnMinW
            minWidth = btnMinW
            setPadding(px(16f), 0, px(16f), 0)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                controlH
            ).apply {
                marginStart = gutterPx
            }
            com.example.ui.util.FocusUtils.applyFocusHighlight(this, scale = 1.0f, elevationDp = 0f)
            com.example.ui.util.FocusUtils.applyPressFeedback(this, pressScale = 0.96f)
            com.example.ui.util.FocusUtils.applyDpadPressFeedback(this, pressFactor = 0.96f)
        }
        etUrl.nextFocusDownId = btnSave.id
        etUrl.nextFocusForwardId = btnSave.id
        btnCancel.nextFocusUpId = etUrl.id
        btnSave.nextFocusUpId = etUrl.id
        btnRow.addView(btnCancel)
        btnRow.addView(btnSave)
        root.addView(btnRow)
        com.example.ui.util.FocusUtils.attachVisualHorizontalRow(btnCancel, btnSave)

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        val submit = {
            val cleaned = com.example.data.stalker.StalkerPortalClient
                .cleanCommandPrefix(etUrl.text.toString())
                .trim()
            if (!com.example.data.db.ZenDatabaseHelper.isPlayableStreamUrl(cleaned)) {
                com.example.ui.util.ZenToast.show(activity, R.string.fav_url_invalid, com.example.ui.util.ZenToast.LENGTH_SHORT)
            } else {
                dialog.dismiss()
                onSaveStreamUrl(cleaned)
            }
        }
        etUrl.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_NEXT ||
                (event != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isAction) {
                submit()
                true
            } else {
                event != null && event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_ENTER
            }
        }
        etUrl.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN) submit()
                true
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                btnSave.requestFocus()
                true
            } else {
                false
            }
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener { submit() }

        val applyUrlLayout: (android.content.res.Configuration?) -> Unit = { config ->
            val m = com.example.ui.dialog.ZenDialogSpec.of(activity, config)
            val p = px(m.paddingDp)
            val ch = px(m.controlHeightDp)
            val gp = px(m.gutterDp)
            val minW = px(m.footerBtnMinWidthDp)
            root.setPadding(p, p, p, p)
            tvTitle.textSize = m.formTitleSizeSp
            tvLabel.textSize = m.labelSizeSp
            (tvLabel.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                topMargin = px(m.headerToContentDp)
                bottomMargin = px(m.labelToFieldDp)
            }
            etUrl.textSize = m.rowLabelSizeSp
            (etUrl.layoutParams as? ViewGroup.MarginLayoutParams)?.height = ch
            (btnRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.footerTopGapDp)
            btnCancel.textSize = m.buttonTextSizeSp
            btnCancel.minimumWidth = minW
            btnCancel.minWidth = minW
            (btnCancel.layoutParams as? ViewGroup.MarginLayoutParams)?.height = ch
            btnSave.textSize = m.buttonTextSizeSp
            btnSave.minimumWidth = minW
            btnSave.minWidth = minW
            (btnSave.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ch
                marginStart = gp
            }
            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = m.maxWidthDp,
                        forFormInput = true,
                        contentView = root,
                        config = config
                    )
                }
            }
        }
        val unregisterUrl = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            applyUrlLayout(newConfig)
        }
        dialog.setOnDismissListener { unregisterUrl() }

        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = spec.maxWidthDp.toInt(), adjustResize = true, contentView = root)
        etUrl.requestFocus()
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

        val spec = com.example.ui.dialog.ZenDialogSpec.of(activity)
        val px: (Float) -> Int = { com.example.ui.dialog.ZenDialogSpec.dp(activity, it) }
        val pad = px(spec.paddingDp)
        val controlH = px(spec.controlHeightDp)
        val btnMinW = px(spec.footerBtnMinWidthDp)

        view.setPadding(pad, pad, pad, pad)
        tvTitle.text = dialogTitle
        tvTitle.textSize = spec.formTitleSizeSp
        tvTitle.letterSpacing = -0.02f
        tvLabel.text = inputLabel
        tvLabel.textSize = spec.labelSizeSp
        (tvLabel.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.headerToContentDp)

        etName.setText(currentName)
        etName.textSize = spec.rowLabelSizeSp
        (etName.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
            height = controlH
            topMargin = px(spec.labelToFieldDp)
        }
        com.example.ui.util.ArabicTypography.syncTypeface(etName, currentName, bold = false)
        etName.setSelection(currentName.length)

        (btnSave.parent as? ViewGroup)?.let { btnRow ->
            (btnRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.footerTopGapDp)
        }
        listOf(btnCancel, btnSave).forEach { btn ->
            btn.minWidth = btnMinW
            btn.minimumWidth = btnMinW
            btn.textSize = spec.buttonTextSizeSp
            (btn.layoutParams as? ViewGroup.MarginLayoutParams)?.height = controlH
            com.example.ui.util.FocusUtils.applyFocusHighlight(btn, scale = 1.0f, elevationDp = 0f)
            com.example.ui.util.FocusUtils.applyPressFeedback(btn, pressScale = 0.96f)
            com.example.ui.util.FocusUtils.applyDpadPressFeedback(btn, pressFactor = 0.96f)
        }
        com.example.ui.util.FocusUtils.attachVisualHorizontalRow(btnCancel, btnSave)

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

        etName.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_NEXT ||
                (event != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isAction) {
                submit()
                true
            } else {
                event != null && event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_ENTER
            }
        }
        etName.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN) submit()
                true
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                btnSave.requestFocus()
                true
            } else {
                false
            }
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener { submit() }

        val applyRenameLayout: (android.content.res.Configuration?) -> Unit = { config ->
            val m = com.example.ui.dialog.ZenDialogSpec.of(activity, config)
            val p = px(m.paddingDp)
            val ch = px(m.controlHeightDp)
            val minW = px(m.footerBtnMinWidthDp)
            view.setPadding(p, p, p, p)
            tvTitle.textSize = m.formTitleSizeSp
            tvLabel.textSize = m.labelSizeSp
            (tvLabel.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.headerToContentDp)
            etName.textSize = m.rowLabelSizeSp
            (etName.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ch
                topMargin = px(m.labelToFieldDp)
            }
            (btnSave.parent as? ViewGroup)?.let { btnRow ->
                (btnRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.footerTopGapDp)
            }
            listOf(btnCancel, btnSave).forEach { btn ->
                btn.minWidth = minW
                btn.minimumWidth = minW
                btn.textSize = m.buttonTextSizeSp
                (btn.layoutParams as? ViewGroup.MarginLayoutParams)?.height = ch
            }
            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = m.maxWidthDp,
                        forFormInput = true,
                        contentView = view,
                        config = config
                    )
                }
            }
        }
        val unregisterRename = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            applyRenameLayout(newConfig)
        }
        dialog.setOnDismissListener { unregisterRename() }

        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = spec.maxWidthDp.toInt(), adjustResize = true, contentView = view)
        etName.requestFocus()
    }

    fun showChangeImageDialog(
        activity: Activity,
        channelName: String,
        currentLogoUrl: String?,
        onSaveImageUrl: (String) -> Unit
    ) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_change_fav_image, null)
        val tvTitle = view.findViewById<TextView>(R.id.tv_fav_img_dialog_title)
        val tvChannelName = view.findViewById<TextView>(R.id.tv_fav_img_channel_name)
        val llBody = view.findViewById<View>(R.id.ll_fav_img_body)
        val previewBox = view.findViewById<View>(R.id.fl_fav_img_preview_box)
        val tvLabel = view.findViewById<TextView>(R.id.tv_fav_img_input_label)
        val ivPreview = view.findViewById<ImageView>(R.id.iv_fav_img_preview)
        val etUrl = view.findViewById<EditText>(R.id.et_fav_img_url)
        val btnCancel = view.findViewById<Button>(R.id.btn_fav_img_cancel)
        val btnSave = view.findViewById<Button>(R.id.btn_fav_img_save)

        val spec = com.example.ui.dialog.ZenDialogSpec.of(activity)
        val px: (Float) -> Int = { com.example.ui.dialog.ZenDialogSpec.dp(activity, it) }
        val pad = px(spec.paddingDp)
        val controlH = px(spec.controlHeightDp)
        val btnMinW = px(spec.footerBtnMinWidthDp)

        view.setPadding(pad, pad, pad, pad)
        tvTitle?.textSize = spec.formTitleSizeSp
        tvTitle?.letterSpacing = -0.02f
        tvChannelName.textSize = spec.subtitleSizeSp
        com.example.ui.util.ArabicTypography.setText(tvChannelName, channelName, bold = false)
        (llBody?.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.headerToContentDp)
        val previewSize = px(if (spec.isMobileLandscape) 56f else 64f)
        previewBox.layoutParams = previewBox.layoutParams?.apply {
            width = previewSize
            height = previewSize
        }
        tvLabel?.textSize = spec.labelSizeSp
        etUrl.textSize = spec.rowLabelSizeSp
        (etUrl.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
            height = controlH
            topMargin = px(spec.labelToFieldDp)
        }
        (btnSave.parent as? ViewGroup)?.let { btnRow ->
            (btnRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.footerTopGapDp)
        }
        listOf(btnCancel, btnSave).forEach { btn ->
            btn.minWidth = btnMinW
            btn.minimumWidth = btnMinW
            btn.textSize = spec.buttonTextSizeSp
            (btn.layoutParams as? ViewGroup.MarginLayoutParams)?.height = controlH
            com.example.ui.util.FocusUtils.applyFocusHighlight(btn, scale = 1.0f, elevationDp = 0f)
            com.example.ui.util.FocusUtils.applyPressFeedback(btn, pressScale = 0.96f)
            com.example.ui.util.FocusUtils.applyDpadPressFeedback(btn, pressFactor = 0.96f)
        }
        com.example.ui.util.FocusUtils.attachVisualHorizontalRow(btnCancel, btnSave)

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
                com.example.ui.util.ZenToast.show(activity, R.string.fav_image_invalid_url, com.example.ui.util.ZenToast.LENGTH_SHORT)
            } else {
                onSaveImageUrl(normalized)
                dialog.dismiss()
            }
        }

        etUrl.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_NEXT ||
                (event != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isAction) {
                submit()
                true
            } else {
                event != null && event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_ENTER
            }
        }
        etUrl.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN) submit()
                true
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                btnSave.requestFocus()
                true
            } else {
                false
            }
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener { submit() }

        val applyImgLayout: (android.content.res.Configuration?) -> Unit = { config ->
            val m = com.example.ui.dialog.ZenDialogSpec.of(activity, config)
            val p = px(m.paddingDp)
            val ch = px(m.controlHeightDp)
            val minW = px(m.footerBtnMinWidthDp)
            view.setPadding(p, p, p, p)
            tvTitle?.textSize = m.formTitleSizeSp
            tvChannelName.textSize = m.subtitleSizeSp
            (llBody?.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.headerToContentDp)
            val pSize = px(if (m.isMobileLandscape) 56f else 64f)
            previewBox.layoutParams = previewBox.layoutParams?.apply {
                width = pSize
                height = pSize
            }
            tvLabel?.textSize = m.labelSizeSp
            etUrl.textSize = m.rowLabelSizeSp
            (etUrl.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ch
                topMargin = px(m.labelToFieldDp)
            }
            (btnSave.parent as? ViewGroup)?.let { btnRow ->
                (btnRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.footerTopGapDp)
            }
            listOf(btnCancel, btnSave).forEach { btn ->
                btn.minWidth = minW
                btn.minimumWidth = minW
                btn.textSize = m.buttonTextSizeSp
                (btn.layoutParams as? ViewGroup.MarginLayoutParams)?.height = ch
            }
            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = m.maxWidthDp,
                        forFormInput = true,
                        contentView = view,
                        config = config
                    )
                }
            }
        }
        val unregisterImg = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            applyImgLayout(newConfig)
        }
        dialog.setOnDismissListener { unregisterImg() }

        dialog.show()
        styleDialogWindow(activity, dialog, maxWidthDp = spec.maxWidthDp.toInt(), adjustResize = true, contentView = view)
        etUrl.requestFocus()
    }

    private fun styleDialogWindow(
        activity: Activity,
        dialog: AlertDialog,
        maxWidthDp: Int,
        adjustResize: Boolean = false,
        contentView: View? = null,
        config: android.content.res.Configuration? = null
    ) {
        com.example.ui.util.ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            com.example.ui.dialog.ZenDialogSpec.applyWindowBounds(
                context = activity,
                window = window,
                maxWidthDp = maxWidthDp.toFloat(),
                forFormInput = adjustResize,
                contentView = contentView,
                config = config
            )
        }
    }
}
