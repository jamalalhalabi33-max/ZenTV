package com.example.ui.dialog

import android.app.Activity
import android.content.res.Configuration
import android.net.Uri
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.IdRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.data.model.Playlist
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.ui.util.ArabicTypography
import com.example.ui.util.FocusUtils
import com.example.ui.util.ZenMotion

/**
 * Obsidian Gold context menus and edit dialogs for added Stalker portals and M3U playlists,
 * using [ZenDialogSpec] metrics so geometry, typography, 2-column vs 1-column layout, and focus
 * behavior stay uniform across Mobile Portrait, Mobile Landscape, and Android TV — including live
 * layout switching on mobile orientation change without closing/reopening.
 */
internal object SourceMenuDialogs {

    private data class MenuOption(
        @IdRes val viewId: Int,
        val label: String,
        @DrawableRes val iconRes: Int,
        val onClick: () -> Unit
    )

    internal const val TAG_PORTAL_OPTIONS_SUBTITLE = "portal_options_subtitle"

    internal fun formatPortalOptionsSubtitle(portal: StalkerPortal): String {
        val host = runCatching {
            val origin = StalkerPortalClient.extractPortalOrigin(portal.endpointUrl ?: portal.portalUrl)
            Uri.parse(origin).host.orEmpty()
        }.getOrDefault("")
        val expDate = StalkerPortalClient.formatExpirationDate(portal.expirationDate)
            ?: portal.expirationDate?.trim()?.takeIf { it.isNotEmpty() }
        val parts = ArrayList<String>(3)
        if (host.isNotBlank()) parts.add(host)
        if (portal.macAddress.isNotBlank()) parts.add(portal.macAddress)
        if (!expDate.isNullOrBlank()) parts.add(expDate)
        // Non-breaking space before bullet keeps separators attached to the preceding token when wrapping
        return parts.joinToString("\u00A0• ")
    }

    internal fun updatePortalOptionsSubtitle(dialog: AlertDialog, portal: StalkerPortal) {
        val tvSub = dialog.window?.decorView?.findViewWithTag<TextView>(TAG_PORTAL_OPTIONS_SUBTITLE) ?: return
        val subtitle = formatPortalOptionsSubtitle(portal)
        if (subtitle.isBlank()) {
            tvSub.visibility = View.GONE
        } else {
            tvSub.visibility = View.VISIBLE
            ArabicTypography.setText(tvSub, subtitle, bold = false)
        }
    }

    fun showStalkerPortalOptionsMenu(
        activity: Activity,
        portal: StalkerPortal,
        onRename: () -> Unit,
        onChangeUrl: () -> Unit,
        onChangeMac: () -> Unit,
        onDelete: () -> Unit
    ): AlertDialog {
        val subtitle = formatPortalOptionsSubtitle(portal)
        val options = listOf(
            MenuOption(
                viewId = R.id.btn_portal_opt_rename,
                label = activity.getString(R.string.portal_opt_rename),
                iconRes = R.drawable.ic_fav_rename,
                onClick = onRename
            ),
            MenuOption(
                viewId = R.id.btn_portal_opt_change_url,
                label = activity.getString(R.string.portal_opt_change_url),
                iconRes = R.drawable.ic_change_url,
                onClick = onChangeUrl
            ),
            MenuOption(
                viewId = R.id.btn_portal_opt_change_mac,
                label = activity.getString(R.string.portal_opt_change_mac),
                iconRes = R.drawable.ic_lan,
                onClick = onChangeMac
            ),
            MenuOption(
                viewId = R.id.btn_portal_opt_delete,
                label = activity.getString(R.string.portal_opt_delete),
                iconRes = R.drawable.ic_delete,
                onClick = onDelete
            )
        )
        return showOptionsMenu(
            activity = activity,
            title = portal.name,
            subtitle = subtitle,
            options = options,
            allowSubtitleWrap = true,
            subtitleTag = TAG_PORTAL_OPTIONS_SUBTITLE
        )
    }

    fun showM3uPlaylistOptionsMenu(
        activity: Activity,
        playlist: Playlist,
        onRename: () -> Unit,
        onDelete: () -> Unit
    ): AlertDialog {
        val subtitle = if (playlist.sourceType.equals("URL", ignoreCase = true)) {
            runCatching { Uri.parse(playlist.sourcePath).host.orEmpty() }.getOrDefault("")
        } else {
            ""
        }
        val options = listOf(
            MenuOption(
                viewId = R.id.btn_playlist_opt_rename,
                label = activity.getString(R.string.playlist_opt_rename),
                iconRes = R.drawable.ic_fav_rename,
                onClick = onRename
            ),
            MenuOption(
                viewId = R.id.btn_playlist_opt_delete,
                label = activity.getString(R.string.playlist_opt_delete),
                iconRes = R.drawable.ic_delete,
                onClick = onDelete
            )
        )
        return showOptionsMenu(
            activity = activity,
            title = playlist.name,
            subtitle = subtitle,
            options = options
        )
    }

    private fun showOptionsMenu(
        activity: Activity,
        title: String,
        subtitle: String,
        options: List<MenuOption>,
        allowSubtitleWrap: Boolean = false,
        subtitleTag: String? = null
    ): AlertDialog {
        val px: (Float) -> Int = { ZenDialogSpec.dp(activity, it) }
        val unbounded = ResourcesCompat.getFont(activity, R.font.unbounded)
        val grotesk = ResourcesCompat.getFont(activity, R.font.space_grotesk)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
        }

        val tvTitle = TextView(activity).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.zen_gold))
            typeface = unbounded
            letterSpacing = -0.02f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        ArabicTypography.setText(tvTitle, title, bold = false)
        root.addView(tvTitle)

        var tvSub: TextView? = null
        if (subtitle.isNotBlank() || subtitleTag != null) {
            tvSub = TextView(activity).apply {
                if (subtitleTag != null) tag = subtitleTag
                setTextColor(ContextCompat.getColor(activity, R.color.zen_text_secondary))
                typeface = grotesk
                maxLines = if (allowSubtitleWrap) 3 else 1
                ellipsize = TextUtils.TruncateAt.END
                if (allowSubtitleWrap) {
                    setLineSpacing(px(2f).toFloat(), 1f)
                }
                visibility = if (subtitle.isNotBlank()) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(2f) }
            }
            if (subtitle.isNotBlank()) {
                ArabicTypography.setText(tvSub, subtitle, bold = false)
            }
            root.addView(tvSub)
        }

        val rowsHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "source_options_rows_host"
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val scrollView = ScrollView(activity).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(rowsHost)
        }
        root.addView(scrollView)

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        data class OptionViews(
            val row: LinearLayout,
            val iconBox: FrameLayout,
            val label: TextView,
            val chevron: ImageView
        )

        val optionViews = options.map { option ->
            val row = LinearLayout(activity).apply {
                id = option.viewId
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_settings_row)
                isClickable = true
                isFocusable = true
                isFocusableInTouchMode = false
                contentDescription = option.label
            }
            val iconBox = FrameLayout(activity).apply {
                setBackgroundResource(R.drawable.bg_settings_icon_box)
            }
            val ivIcon = ImageView(activity).apply {
                setImageResource(option.iconRes)
                contentDescription = null
                val scale = ZenDialogSpec.opticalIconScale(option.iconRes)
                scaleX = scale
                scaleY = scale
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            iconBox.addView(ivIcon)
            row.addView(iconBox)

            val tvLabel = TextView(activity).apply {
                text = option.label
                setTextColor(ContextCompat.getColor(activity, R.color.zen_text_primary))
                typeface = grotesk
                setTypeface(grotesk, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            row.addView(tvLabel)

            val ivChevron = ImageView(activity).apply {
                setImageResource(R.drawable.ic_chevron_right)
                contentDescription = null
                layoutParams = LinearLayout.LayoutParams(px(18f), px(18f))
            }
            row.addView(ivChevron)

            FocusUtils.applyFocusHighlight(row, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(row, pressScale = 0.97f)
            FocusUtils.applyDpadPressFeedback(row, pressFactor = 0.97f)
            row.setOnClickListener {
                dialog.dismiss()
                option.onClick()
            }
            OptionViews(row, iconBox, tvLabel, ivChevron)
        }

        fun applyLayout(config: Configuration?) {
            val spec = ZenDialogSpec.of(activity, config)
            val focusedRow = optionViews.firstOrNull { it.row.hasFocus() }?.row
            val pad = px(spec.paddingDp)
            val rowHeightPx = px(spec.controlHeightDp)
            val chipSizePx = px(spec.iconChipSizeDp)
            val chipInsetPx = px(spec.iconChipInsetDp)
            val chipPadPx = px(spec.iconChipPadDp)
            val gutterPx = px(spec.gutterDp)
            val halfGutterPx = gutterPx / 2

            root.setPadding(pad, pad, pad, pad)
            tvTitle.textSize = spec.formTitleSizeSp
            tvSub?.textSize = if (allowSubtitleWrap) {
                (spec.subtitleSizeSp - 0.5f).coerceAtLeast(11.5f)
            } else {
                spec.subtitleSizeSp
            }
            (scrollView.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.headerToContentDp)

            for (ov in optionViews) {
                ov.row.minimumHeight = rowHeightPx
                ov.row.setPadding(
                    chipInsetPx,
                    chipInsetPx,
                    px(if (spec.useTwoColumnMenu) 10f else 12f),
                    chipInsetPx
                )
                ov.iconBox.setPadding(chipPadPx, chipPadPx, chipPadPx, chipPadPx)
                ov.iconBox.layoutParams = LinearLayout.LayoutParams(chipSizePx, chipSizePx)
                ov.label.textSize = spec.rowLabelSizeSp
                ov.label.layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginStart = px(if (spec.isMobileLandscape) 9f else 11f)
                    marginEnd = px(if (spec.useTwoColumnMenu) 2f else 8f)
                }
                ov.chevron.visibility = if (spec.useTwoColumnMenu) View.GONE else View.VISIBLE
                ov.row.nextFocusLeftId = View.NO_ID
                ov.row.nextFocusRightId = View.NO_ID
                (ov.row.parent as? ViewGroup)?.removeView(ov.row)
            }
            rowsHost.removeAllViews()

            if (spec.useTwoColumnMenu && optionViews.size >= 2) {
                var idx = 0
                while (idx < optionViews.size) {
                    val first = optionViews[idx].row
                    val second = optionViews.getOrNull(idx + 1)?.row
                    val pairLine = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = if (idx == 0) 0 else gutterPx }
                    }
                    if (second != null) {
                        first.layoutParams = LinearLayout.LayoutParams(0, rowHeightPx, 1f).apply {
                            marginEnd = halfGutterPx
                        }
                        second.layoutParams = LinearLayout.LayoutParams(0, rowHeightPx, 1f).apply {
                            marginStart = halfGutterPx
                        }
                        pairLine.addView(first)
                        pairLine.addView(second)
                        FocusUtils.attachVisualHorizontalRow(first, second)
                    } else {
                        first.layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            rowHeightPx
                        )
                        pairLine.addView(first)
                        FocusUtils.attachVisualHorizontalRow(first)
                    }
                    rowsHost.addView(pairLine)
                    idx += 2
                }
            } else {
                optionViews.forEachIndexed { idx, ov ->
                    ov.row.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        rowHeightPx
                    ).apply { topMargin = if (idx == 0) 0 else gutterPx }
                    rowsHost.addView(ov.row)
                }
            }

            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = spec.maxWidthDp,
                        contentView = root,
                        config = config
                    )
                }
                focusedRow?.post { focusedRow.requestFocus() }
            }
        }

        applyLayout(config = null)
        val unregister = ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            applyLayout(newConfig)
        }
        dialog.setOnDismissListener { unregister() }

        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            ZenDialogSpec.applyWindowBounds(
                context = activity,
                window = window,
                maxWidthDp = ZenDialogSpec.of(activity).maxWidthDp,
                contentView = root
            )
        }
        optionViews.firstOrNull()?.row?.requestFocus()
        return dialog
    }

    fun showChangePortalUrlDialog(
        activity: Activity,
        portal: StalkerPortal,
        onSaveUrl: (String) -> Unit
    ): AlertDialog {
        return showSingleInputDialog(
            activity = activity,
            title = activity.getString(R.string.portal_url_dialog_title),
            subtitle = portal.name,
            inputLabel = activity.getString(R.string.portal_url_dialog_label),
            initialValue = portal.portalUrl.trim(),
            hintRes = R.string.portal_url_dialog_hint,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            invalidToastRes = R.string.portal_url_invalid,
            transformAndValidate = { raw ->
                val normalized = StalkerPortalClient.normalizePortalInput(raw)
                val origin = StalkerPortalClient.extractPortalOrigin(normalized)
                if (normalized.isBlank() || origin.isBlank()) null else normalized
            },
            hasChanged = { normalized ->
                normalized != portal.portalUrl.trim()
            },
            onValidatedSave = onSaveUrl
        )
    }

    fun showChangePortalMacDialog(
        activity: Activity,
        portal: StalkerPortal,
        onSaveMac: (String) -> Unit
    ): AlertDialog {
        return showSingleInputDialog(
            activity = activity,
            title = activity.getString(R.string.portal_mac_dialog_title),
            subtitle = portal.name,
            inputLabel = activity.getString(R.string.portal_mac_dialog_label),
            initialValue = portal.macAddress.trim(),
            hintRes = R.string.portal_mac_dialog_hint,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS,
            invalidToastRes = R.string.portal_mac_invalid,
            transformAndValidate = { raw ->
                StalkerPortalClient.normalizeMac(raw)
            },
            hasChanged = { normalized ->
                !normalized.equals(portal.macAddress.trim(), ignoreCase = true)
            },
            onValidatedSave = onSaveMac
        )
    }

    private fun showSingleInputDialog(
        activity: Activity,
        title: String,
        subtitle: String,
        inputLabel: String,
        initialValue: String,
        @StringRes hintRes: Int,
        inputType: Int,
        @StringRes invalidToastRes: Int,
        transformAndValidate: (String) -> String?,
        hasChanged: (String) -> Boolean,
        onValidatedSave: (String) -> Unit
    ): AlertDialog {
        val px: (Float) -> Int = { ZenDialogSpec.dp(activity, it) }
        val grotesk = ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val unbounded = ResourcesCompat.getFont(activity, R.font.unbounded)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
        }

        val tvTitle = TextView(activity).apply {
            text = title
            setTextColor(ContextCompat.getColor(activity, R.color.zen_gold))
            typeface = unbounded
            letterSpacing = -0.02f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(tvTitle)

        var tvSubtitle: TextView? = null
        if (subtitle.isNotBlank()) {
            tvSubtitle = TextView(activity).apply {
                setTextColor(ContextCompat.getColor(activity, R.color.zen_text_secondary))
                typeface = grotesk
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(2f) }
            }
            ArabicTypography.setText(tvSubtitle, subtitle, bold = false)
            root.addView(tvSubtitle)
        }

        val tvLabel = TextView(activity).apply {
            text = inputLabel
            setTextColor(ContextCompat.getColor(activity, R.color.zen_text_primary))
            typeface = grotesk
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(tvLabel)

        val etInput = EditText(activity).apply {
            id = R.id.et_portal_edit_value
            setText(initialValue)
            setSelection(initialValue.length)
            hint = activity.getString(hintRes)
            setHintTextColor(ContextCompat.getColor(activity, R.color.zen_text_muted))
            setTextColor(ContextCompat.getColor(activity, R.color.zen_text_primary))
            typeface = grotesk
            setBackgroundResource(R.drawable.bg_dialog_field)
            setPadding(px(14f), 0, px(14f), 0)
            gravity = Gravity.CENTER_VERTICAL
            isSingleLine = true
            this.inputType = inputType
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        root.addView(etInput)

        val btnRow = LinearLayout(activity).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val btnCancel = Button(activity).apply {
            id = R.id.btn_portal_edit_cancel
            text = activity.getString(R.string.gemini_btn_cancel)
            setBackgroundResource(R.drawable.bg_button_secondary)
            setTextColor(ContextCompat.getColor(activity, R.color.zen_text_primary))
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            setPadding(px(16f), 0, px(16f), 0)
            FocusUtils.applyFocusHighlight(this, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(this, pressScale = 0.96f)
            FocusUtils.applyDpadPressFeedback(this, pressFactor = 0.96f)
        }
        val btnSave = Button(activity).apply {
            id = R.id.btn_portal_edit_save
            text = activity.getString(R.string.action_save)
            setBackgroundResource(R.drawable.bg_button)
            setTextColor(0xFF121212.toInt())
            isAllCaps = false
            setTypeface(grotesk, android.graphics.Typeface.BOLD)
            isFocusable = true
            setPadding(px(16f), 0, px(16f), 0)
            FocusUtils.applyFocusHighlight(this, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(this, pressScale = 0.96f)
            FocusUtils.applyDpadPressFeedback(this, pressFactor = 0.96f)
        }
        etInput.nextFocusDownId = btnSave.id
        etInput.nextFocusForwardId = btnSave.id
        btnCancel.nextFocusUpId = etInput.id
        btnSave.nextFocusUpId = etInput.id
        btnRow.addView(btnCancel)
        btnRow.addView(btnSave)
        root.addView(btnRow)
        FocusUtils.attachVisualHorizontalRow(btnCancel, btnSave)

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(root)
            .create()

        fun applyLayout(config: Configuration?) {
            val spec = ZenDialogSpec.of(activity, config)
            val pad = px(spec.paddingDp)
            val controlH = px(spec.controlHeightDp)
            val gutterPx = px(spec.gutterDp)
            val btnMinW = px(spec.footerBtnMinWidthDp)

            root.setPadding(pad, pad, pad, pad)
            tvTitle.textSize = spec.formTitleSizeSp
            tvSubtitle?.textSize = spec.subtitleSizeSp
            tvLabel.textSize = spec.labelSizeSp
            (tvLabel.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                topMargin = px(spec.headerToContentDp)
                bottomMargin = px(spec.labelToFieldDp)
            }
            etInput.textSize = spec.rowLabelSizeSp
            etInput.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                controlH
            )
            (btnRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.footerTopGapDp)
            btnCancel.textSize = spec.buttonTextSizeSp
            btnCancel.minimumWidth = btnMinW
            btnCancel.minWidth = btnMinW
            btnCancel.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                controlH
            )
            btnSave.textSize = spec.buttonTextSizeSp
            btnSave.minimumWidth = btnMinW
            btnSave.minWidth = btnMinW
            btnSave.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                controlH
            ).apply {
                marginStart = gutterPx
            }
            if (dialog.isShowing) {
                dialog.window?.let { window ->
                    ZenDialogSpec.applyWindowBounds(
                        context = activity,
                        window = window,
                        maxWidthDp = spec.maxWidthDp,
                        forFormInput = true,
                        contentView = root,
                        config = config
                    )
                }
            }
        }

        val submit = {
            val validated = transformAndValidate(etInput.text.toString())
            if (validated == null) {
                com.example.ui.util.ZenToast.show(activity, invalidToastRes, com.example.ui.util.ZenToast.LENGTH_SHORT)
            } else {
                dialog.dismiss()
                if (hasChanged(validated)) {
                    onValidatedSave(validated)
                }
            }
        }
        etInput.setOnEditorActionListener { _, actionId, event ->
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
        etInput.setOnKeyListener { _, keyCode, event ->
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

        applyLayout(config = null)
        val unregister = ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            applyLayout(newConfig)
        }
        dialog.setOnDismissListener { unregister() }

        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            ZenDialogSpec.applyWindowBounds(
                context = activity,
                window = window,
                maxWidthDp = ZenDialogSpec.of(activity).maxWidthDp,
                forFormInput = true,
                contentView = root
            )
        }
        etInput.requestFocus()
        return dialog
    }
}
