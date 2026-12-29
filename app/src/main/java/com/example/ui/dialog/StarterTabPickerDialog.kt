package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.settings.StarterTab
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper

/**
 * One-handed bottom-sheet picker for choosing the app's Startup Screen,
 * aligned with [ZenDialogSpec] horizontal icon-chip cards and pure GPU sheet slide animations.
 */
class StarterTabPickerDialog(
    private val context: Context,
    private val currentTab: StarterTab,
    private val onTabSelected: (StarterTab) -> Unit,
    private val onCancelled: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)

    private val rootView: View
    private val tvTitle: TextView
    private val grid: LinearLayout
    private val cardHome: View
    private val cardFavorites: View
    private val cardMatches: View
    private val footerRow: View
    private val btnCancel: Button
    private var isPortraitStacked = false
    private var unregisterOrientation: (() -> Unit)? = null

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_starter_tab_picker, null)
        rootView = view
        dialog.setContentView(view)

        tvTitle = view.findViewById(R.id.tv_starter_dialog_title)
        grid = view.findViewById(R.id.ll_starter_tab_grid)
        cardHome = view.findViewById(R.id.card_starter_home)
        cardFavorites = view.findViewById(R.id.card_starter_favorites)
        cardMatches = view.findViewById(R.id.card_starter_matches)
        footerRow = view.findViewById(R.id.ll_starter_footer)
        btnCancel = view.findViewById(R.id.btn_starter_cancel)

        val entries = listOf(
            Entry(
                StarterTab.HOME,
                cardHome,
                view.findViewById(R.id.iv_starter_home_icon),
                R.drawable.ic_nav_home,
                view.findViewById(R.id.tv_starter_home_label)
            ),
            Entry(
                StarterTab.FAVORITES,
                cardFavorites,
                view.findViewById(R.id.iv_starter_favorites_icon),
                R.drawable.ic_nav_favorites,
                view.findViewById(R.id.tv_starter_favorites_label)
            ),
            Entry(
                StarterTab.MATCHES,
                cardMatches,
                view.findViewById(R.id.iv_starter_matches_icon),
                R.drawable.ic_nav_matches,
                view.findViewById(R.id.tv_starter_matches_label)
            )
        )

        val gold = ContextCompat.getColor(context, R.color.zen_gold)
        val primary = ContextCompat.getColor(context, R.color.zen_text_primary)
        val secondary = ContextCompat.getColor(context, R.color.zen_text_secondary)

        var chosen = false
        for (entry in entries) {
            val selected = entry.tab == currentTab
            entry.card.isSelected = selected
            val iconScale = ZenDialogSpec.opticalIconScale(entry.iconRes)
            entry.icon.scaleX = iconScale
            entry.icon.scaleY = iconScale
            entry.icon.setColorFilter(if (selected) gold else secondary)
            entry.label.setTextColor(if (selected) gold else primary)
            FocusUtils.applyFocusHighlight(entry.card, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(entry.card, pressScale = 0.97f)
            FocusUtils.applyDpadPressFeedback(entry.card, pressFactor = 0.97f)
            entry.card.setOnClickListener {
                if (chosen) return@setOnClickListener
                chosen = true
                dialog.dismiss()
                onTabSelected(entry.tab)
            }
            entry.card.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    btnCancel.nextFocusUpId = entry.card.id
                }
            }
        }

        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel, pressScale = 0.96f)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.96f)
        btnCancel.setOnClickListener { dialog.dismiss() }

        applySpec()
        wireFocusOrderForCurrentLayout(view)

        grid.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!isPortraitStacked &&
                cardHome.width > 0 && cardFavorites.width > 0 && cardMatches.width > 0 &&
                cardHome.left != cardMatches.left
            ) {
                val sorted = listOf(cardHome, cardFavorites, cardMatches).sortedBy { it.left }
                wireHorizontalFocusOrder(left = sorted[0], center = sorted[1], right = sorted[2])
            }
        }

        val cardKeyListener = View.OnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            if (isPortraitStacked) {
                val stack = listOf(cardHome, cardFavorites, cardMatches)
                val idx = stack.indexOf(v)
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (idx in 0 until stack.lastIndex) {
                            stack[idx + 1].requestFocus()
                        } else {
                            btnCancel.nextFocusUpId = v.id
                            btnCancel.requestFocus()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (idx > 0) stack[idx - 1].requestFocus()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                    else -> false
                }
            } else {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val ordered = orderedVisualCards()
                        val idx = ordered.indexOf(v)
                        if (idx >= 0) {
                            val target = if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                                ordered.getOrNull(idx + 1)
                            } else {
                                ordered.getOrNull(idx - 1)
                            }
                            target?.requestFocus()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        btnCancel.nextFocusUpId = v.id
                        btnCancel.requestFocus()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> true
                    else -> false
                }
            }
        }
        cardHome.setOnKeyListener(cardKeyListener)
        cardFavorites.setOnKeyListener(cardKeyListener)
        cardMatches.setOnKeyListener(cardKeyListener)

        btnCancel.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    val fallback = if (isPortraitStacked) cardMatches else cardFavorites
                    rootView.findViewById<View>(btnCancel.nextFocusUpId)?.requestFocus()
                        ?: fallback.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        }

        btnCancel.nextFocusLeftId = R.id.btn_starter_cancel
        btnCancel.nextFocusRightId = R.id.btn_starter_cancel
        btnCancel.nextFocusDownId = R.id.btn_starter_cancel
        btnCancel.nextFocusUpId = when {
            isPortraitStacked -> R.id.card_starter_matches
            currentTab == StarterTab.HOME -> R.id.card_starter_home
            currentTab == StarterTab.MATCHES -> R.id.card_starter_matches
            else -> R.id.card_starter_favorites
        }

        dialog.setOnDismissListener {
            unregisterOrientation?.invoke()
            unregisterOrientation = null
            if (!chosen) onCancelled()
        }
    }

    internal fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        if (!dialog.isShowing) return
        val focused = rootView.findFocus()
        applySpec(newConfig)
        wireFocusOrderForCurrentLayout(rootView)
        prepareWindowBeforeShow(newConfig)
        focused?.post { focused.requestFocus() }
    }

    private fun applySpec(config: android.content.res.Configuration? = null) {
        val spec = ZenDialogSpec.of(context, config)
        val px: (Float) -> Int = { ZenDialogSpec.dp(context, it) }
        val pad = px(spec.paddingDp)
        val gutter = px(spec.gutterDp)
        val halfGutter = gutter / 2
        val cardH = px(spec.sourceCardHeightDp)
        val cardPad = px(if (spec.isMobileLandscape) 10f else spec.sourceCardPadDp)
        val iconSize = px(spec.sourceCardIconSizeDp)
        val iconPad = px(spec.sourceCardIconPadDp)
        val ctrlH = px(spec.controlHeightDp)
        val btnMinW = px(spec.footerBtnMinWidthDp)

        isPortraitStacked = spec.isPortrait

        rootView.setPadding(pad, pad, pad, pad)
        tvTitle.textSize = spec.formTitleSizeSp

        grid.apply {
            orientation = if (spec.isPortrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            isBaselineAligned = false
            (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.headerToContentDp)
        }

        val cards = listOf(cardHome, cardFavorites, cardMatches)
        cards.forEach { it.setPadding(cardPad, cardPad, cardPad, cardPad) }

        if (spec.isPortrait) {
            cardHome.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardH)
            cardFavorites.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardH).apply {
                topMargin = gutter
            }
            cardMatches.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardH).apply {
                topMargin = gutter
            }
            cardHome.nextFocusUpId = R.id.card_starter_home
            cardHome.nextFocusDownId = R.id.card_starter_favorites
            cardFavorites.nextFocusUpId = R.id.card_starter_home
            cardFavorites.nextFocusDownId = R.id.card_starter_matches
            cardMatches.nextFocusUpId = R.id.card_starter_favorites
            cardMatches.nextFocusDownId = R.id.btn_starter_cancel
        } else {
            cardHome.layoutParams = LinearLayout.LayoutParams(0, cardH, 1f).apply {
                marginEnd = halfGutter
            }
            cardFavorites.layoutParams = LinearLayout.LayoutParams(0, cardH, 1f).apply {
                marginStart = halfGutter
                marginEnd = halfGutter
            }
            cardMatches.layoutParams = LinearLayout.LayoutParams(0, cardH, 1f).apply {
                marginStart = halfGutter
            }
            cardHome.nextFocusUpId = R.id.card_starter_home
            cardHome.nextFocusDownId = R.id.btn_starter_cancel
            cardFavorites.nextFocusUpId = R.id.card_starter_favorites
            cardFavorites.nextFocusDownId = R.id.btn_starter_cancel
            cardMatches.nextFocusUpId = R.id.card_starter_matches
            cardMatches.nextFocusDownId = R.id.btn_starter_cancel
        }

        listOf(
            R.id.fl_starter_home_icon_box,
            R.id.fl_starter_favorites_icon_box,
            R.id.fl_starter_matches_icon_box
        ).forEach { id ->
            rootView.findViewById<View>(id)?.let { box ->
                box.layoutParams = box.layoutParams.apply {
                    width = iconSize
                    height = iconSize
                }
                box.setPadding(iconPad, iconPad, iconPad, iconPad)
            }
        }

        val labelSp = when {
            spec.isMobileLandscape -> 13f
            spec.isTv -> 14.5f
            else -> 15f
        }
        val labelMarginStart = px(if (spec.isMobileLandscape) 8f else 11f)
        listOf(
            R.id.tv_starter_home_label,
            R.id.tv_starter_favorites_label,
            R.id.tv_starter_matches_label
        ).forEach { id ->
            rootView.findViewById<TextView>(id)?.apply {
                textSize = labelSp
                (layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = labelMarginStart
            }
        }

        (footerRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.footerTopGapDp)
        btnCancel.apply {
            minWidth = btnMinW
            minimumWidth = btnMinW
            textSize = spec.buttonTextSizeSp
            (layoutParams as? ViewGroup.MarginLayoutParams)?.height = ctrlH
        }
    }

    private fun isEffectivelyRtl(view: View = rootView): Boolean {
        val configRtl = view.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        return view.layoutDirection == View.LAYOUT_DIRECTION_RTL ||
            grid.layoutDirection == View.LAYOUT_DIRECTION_RTL ||
            configRtl
    }

    private fun orderedVisualCards(): List<View> {
        val cards = listOf(cardHome, cardFavorites, cardMatches)
        if (cardHome.width > 0 && cardFavorites.width > 0 && cardMatches.width > 0 &&
            cardHome.left != cardMatches.left
        ) {
            return cards.sortedBy { it.left }
        }
        return if (isEffectivelyRtl()) {
            listOf(cardMatches, cardFavorites, cardHome)
        } else {
            cards
        }
    }

    private fun wireFocusOrderForCurrentLayout(view: View = rootView) {
        if (isPortraitStacked) {
            listOf(cardHome, cardFavorites, cardMatches).forEach { c ->
                c.nextFocusLeftId = c.id
                c.nextFocusRightId = c.id
            }
            return
        }
        val ordered = if (cardHome.width > 0 && cardFavorites.width > 0 && cardMatches.width > 0 &&
            cardHome.left != cardMatches.left
        ) {
            listOf(cardHome, cardFavorites, cardMatches).sortedBy { it.left }
        } else if (isEffectivelyRtl(view)) {
            listOf(cardMatches, cardFavorites, cardHome)
        } else {
            listOf(cardHome, cardFavorites, cardMatches)
        }
        wireHorizontalFocusOrder(left = ordered[0], center = ordered[1], right = ordered[2])
    }

    private fun wireHorizontalFocusOrder(left: View, center: View, right: View) {
        left.nextFocusLeftId = left.id
        left.nextFocusRightId = center.id
        center.nextFocusLeftId = left.id
        center.nextFocusRightId = right.id
        right.nextFocusLeftId = center.id
        right.nextFocusRightId = right.id
    }

    private fun prepareWindowBeforeShow(config: android.content.res.Configuration? = null) {
        val spec = ZenDialogSpec.of(context, config)
        val (_, screenH) = ZenDialogSpec.effectiveDisplaySizePx(context, config)
        val bottomMarginPx = ZenDialogSpec.dp(context, 16f)
        val targetWidth = ZenDialogSpec.computeDialogWidthPx(context, spec.maxWidthDp, config)
        val maxHeight = ((screenH * 0.88f).toInt() - bottomMarginPx).coerceAtLeast(1)
        val cfgDir = (config ?: context.resources.configuration).layoutDirection

        dialog.window?.let { window ->
            window.decorView.layoutDirection = cfgDir
            rootView.layoutDirection = cfgDir
            rootView.measure(
                View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val targetHeight = if (rootView.measuredHeight > maxHeight) {
                maxHeight
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            val attrs = window.attributes
            val targetGravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            if (attrs.gravity != targetGravity || attrs.y != bottomMarginPx) {
                window.setGravity(targetGravity)
                window.attributes = attrs.apply {
                    y = bottomMarginPx
                }
            }
            window.setLayout(targetWidth, targetHeight)
        }
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun getDialogForTest(): Dialog = dialog

    fun show() {
        // Configure exact final size and bottom position before show() so frame 0 glides smoothly with zero jump.
        dialog.create()
        prepareWindowBeforeShow(null)
        dialog.show()
        dialog.window?.let { MobileScreenHelper.applyImmersiveFullscreen(it, context) }
        unregisterOrientation?.invoke()
        unregisterOrientation = ZenDialogSpec.registerActiveDialog(dialog, ownerKey = this) { newConfig ->
            onConfigurationChanged(newConfig)
        }
        val initialFocus = when (currentTab) {
            StarterTab.HOME -> cardHome
            StarterTab.MATCHES -> cardMatches
            else -> cardFavorites
        }
        initialFocus.post { initialFocus.requestFocus() }
    }

    private data class Entry(
        val tab: StarterTab,
        val card: View,
        val icon: ImageView,
        val iconRes: Int,
        val label: TextView
    )
}
