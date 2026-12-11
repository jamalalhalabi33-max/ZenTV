package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.Gravity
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

class StarterTabPickerDialog(
    private val context: Context,
    private val currentTab: StarterTab,
    private val onTabSelected: (StarterTab) -> Unit,
    private val onCancelled: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)

    private val cardHome: View
    private val cardFavorites: View
    private val cardMatches: View
    private val btnCancel: Button

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_starter_tab_picker, null)
        dialog.setContentView(view)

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
        }

        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel)
        btnCancel.setOnClickListener { dialog.dismiss() }

        cardHome.nextFocusLeftId = R.id.card_starter_home
        cardHome.nextFocusRightId = R.id.card_starter_favorites
        cardHome.nextFocusDownId = R.id.btn_starter_cancel
        cardFavorites.nextFocusLeftId = R.id.card_starter_home
        cardFavorites.nextFocusRightId = R.id.card_starter_matches
        cardFavorites.nextFocusDownId = R.id.btn_starter_cancel
        cardMatches.nextFocusLeftId = R.id.card_starter_favorites
        cardMatches.nextFocusRightId = R.id.card_starter_matches
        cardMatches.nextFocusDownId = R.id.btn_starter_cancel
        btnCancel.nextFocusUpId = when (currentTab) {
            StarterTab.HOME -> R.id.card_starter_home
            StarterTab.MATCHES -> R.id.card_starter_matches
            else -> R.id.card_starter_favorites
        }

        dialog.setOnDismissListener {
            if (!chosen) onCancelled()
        }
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
            window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            window.attributes = window.attributes.apply {
                y = (16 * dm.density).toInt()
            }
            window.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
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
