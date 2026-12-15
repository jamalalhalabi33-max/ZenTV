package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.settings.StarterTab
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion
import java.util.Locale

class StarterTabPickerDialog(
    private val context: Context,
    private val currentTab: StarterTab,
    private val onTabSelected: (StarterTab) -> Unit,
    private val onCancelled: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)

    private val rootView: View
    private val grid: View
    private val cardHome: View
    private val cardFavorites: View
    private val cardMatches: View
    private val btnCancel: Button

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_starter_tab_picker, null)
        rootView = view
        dialog.setContentView(view)

        grid = view.findViewById(R.id.ll_starter_tab_grid)
        cardHome = view.findViewById(R.id.card_starter_home)
        cardFavorites = view.findViewById(R.id.card_starter_favorites)
        cardMatches = view.findViewById(R.id.card_starter_matches)
        btnCancel = view.findViewById(R.id.btn_starter_cancel)

        val entries = listOf(
            Quad(
                StarterTab.HOME,
                cardHome,
                view.findViewById<ImageView>(R.id.iv_starter_home_icon),
                view.findViewById<TextView>(R.id.tv_starter_home_label)
            ),
            Quad(
                StarterTab.FAVORITES,
                cardFavorites,
                view.findViewById<ImageView>(R.id.iv_starter_favorites_icon),
                view.findViewById<TextView>(R.id.tv_starter_favorites_label)
            ),
            Quad(
                StarterTab.MATCHES,
                cardMatches,
                view.findViewById<ImageView>(R.id.iv_starter_matches_icon),
                view.findViewById<TextView>(R.id.tv_starter_matches_label)
            )
        )

        val gold = ContextCompat.getColor(context, R.color.zen_gold)
        val primary = ContextCompat.getColor(context, R.color.zen_text_primary)
        val secondary = ContextCompat.getColor(context, R.color.zen_text_secondary)

        var chosen = false
        for ((tab, card, icon, label) in entries) {
            val selected = tab == currentTab
            card.isSelected = selected
            icon.setColorFilter(if (selected) gold else secondary)
            label.setTextColor(if (selected) gold else primary)
            FocusUtils.applyFocusHighlight(card, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(card)
            card.setOnClickListener {
                if (chosen) return@setOnClickListener
                chosen = true
                dialog.dismiss()
                onTabSelected(tab)
            }
            card.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    btnCancel.nextFocusUpId = card.id
                }
            }
        }

        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel)
        btnCancel.setOnClickListener { dialog.dismiss() }

        wireFocusOrderForCurrentLayout(view)

        // Re-sync focus links to actual measured visual X coordinates so pressing Right always moves visually Right
        grid.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (cardHome.width > 0 && cardFavorites.width > 0 && cardMatches.width > 0 &&
                cardHome.left != cardMatches.left
            ) {
                val sorted = listOf(cardHome, cardFavorites, cardMatches).sortedBy { it.left }
                wireHorizontalFocusOrder(left = sorted[0], center = sorted[1], right = sorted[2])
            }
        }

        val cardKeyListener = View.OnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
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
        cardHome.setOnKeyListener(cardKeyListener)
        cardFavorites.setOnKeyListener(cardKeyListener)
        cardMatches.setOnKeyListener(cardKeyListener)

        btnCancel.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    rootView.findViewById<View>(btnCancel.nextFocusUpId)?.requestFocus()
                        ?: cardFavorites.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        }

        cardHome.nextFocusUpId = R.id.card_starter_home
        cardHome.nextFocusDownId = R.id.btn_starter_cancel
        cardFavorites.nextFocusUpId = R.id.card_starter_favorites
        cardFavorites.nextFocusDownId = R.id.btn_starter_cancel
        cardMatches.nextFocusUpId = R.id.card_starter_matches
        cardMatches.nextFocusDownId = R.id.btn_starter_cancel

        btnCancel.nextFocusLeftId = R.id.btn_starter_cancel
        btnCancel.nextFocusRightId = R.id.btn_starter_cancel
        btnCancel.nextFocusDownId = R.id.btn_starter_cancel
        btnCancel.nextFocusUpId = when (currentTab) {
            StarterTab.HOME -> R.id.card_starter_home
            StarterTab.MATCHES -> R.id.card_starter_matches
            else -> R.id.card_starter_favorites
        }

        dialog.setOnDismissListener {
            if (!chosen) onCancelled()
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

    fun isShowing(): Boolean = dialog.isShowing

    fun getDialogForTest(): Dialog = dialog

    fun show() {
        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { window ->
            MobileScreenHelper.applyImmersiveFullscreen(window, context)
            val dm = context.resources.displayMetrics
            val targetWidth = minOf((480 * dm.density).toInt(), (dm.widthPixels * 0.94f).toInt())
            val maxHeight = (dm.heightPixels * 0.90f).toInt().coerceAtLeast(1)
            rootView.measure(
                View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val targetHeight = if (rootView.measuredHeight > maxHeight) {
                maxHeight
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            window.attributes = window.attributes.apply {
                y = (16 * dm.density).toInt()
            }
            window.setLayout(targetWidth, targetHeight)
        }
        val initialFocus = when (currentTab) {
            StarterTab.HOME -> cardHome
            StarterTab.MATCHES -> cardMatches
            else -> cardFavorites
        }
        initialFocus.post { initialFocus.requestFocus() }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
