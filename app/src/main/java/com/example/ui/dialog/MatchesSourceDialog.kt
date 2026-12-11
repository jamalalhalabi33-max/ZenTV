package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.matches.BeinFavoriteCategoryOption
import com.example.data.settings.MatchSourceMode
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion

/**
 * Obsidian Gold Settings dialog for switching Matches Source between Default and
 * Arabic beIN SPORTS (EPG 1–9), plus automatic Favorites category setup.
 */
class MatchesSourceDialog(
    private val context: Context,
    private val currentMode: MatchSourceMode,
    private val currentBeinCategoryId: String,
    private val favoriteCategories: List<BeinFavoriteCategoryOption>,
    private val onSourceSaved: (mode: MatchSourceMode, selectedCategory: BeinFavoriteCategoryOption?) -> Unit,
    private val onCancelled: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)

    private val cardDefault: View
    private val cardBein: View
    private val ivDefaultIcon: ImageView
    private val tvDefaultLabel: TextView
    private val ivBeinIcon: ImageView
    private val tvBeinLabel: TextView
    private val llBeinCategorySection: LinearLayout
    private val rvBeinCategories: RecyclerView
    private val tvEmptyCategories: TextView
    private val btnCancel: Button

    private var activeTabMode: MatchSourceMode = currentMode
    private var saved = false

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_matches_source, null)
        dialog.setContentView(view)

        cardDefault = view.findViewById(R.id.card_source_default)
        cardBein = view.findViewById(R.id.card_source_bein)
        ivDefaultIcon = view.findViewById(R.id.iv_source_default_icon)
        tvDefaultLabel = view.findViewById(R.id.tv_source_default_label)
        ivBeinIcon = view.findViewById(R.id.iv_source_bein_icon)
        tvBeinLabel = view.findViewById(R.id.tv_source_bein_label)
        llBeinCategorySection = view.findViewById(R.id.ll_bein_category_section)
        rvBeinCategories = view.findViewById(R.id.rv_bein_categories)
        tvEmptyCategories = view.findViewById(R.id.tv_bein_categories_empty)
        btnCancel = view.findViewById(R.id.btn_matches_source_cancel)

        FocusUtils.applyFocusHighlight(cardDefault, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(cardDefault)
        FocusUtils.applyFocusHighlight(cardBein, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(cardBein)
        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel)

        rvBeinCategories.layoutManager = LinearLayoutManager(context)
        ZenMotion.attachSmoothScrollPhysics(rvBeinCategories)
        if (favoriteCategories.size > 3) {
            val dm = context.resources.displayMetrics
            rvBeinCategories.layoutParams = rvBeinCategories.layoutParams.apply {
                height = (180 * dm.density).toInt()
            }
        }
        rvBeinCategories.adapter = CategoryOptionAdapter(
            options = favoriteCategories,
            selectedId = currentBeinCategoryId,
            onPick = { option ->
                if (saved) return@CategoryOptionAdapter
                saved = true
                dialog.dismiss()
                onSourceSaved(MatchSourceMode.BEIN_SPORTS_AR, option)
            }
        )

        cardDefault.setOnClickListener {
            if (saved) return@setOnClickListener
            saved = true
            dialog.dismiss()
            onSourceSaved(MatchSourceMode.DEFAULT, null)
        }

        cardBein.setOnClickListener {
            activeTabMode = MatchSourceMode.BEIN_SPORTS_AR
            renderModeSelection()
            if (favoriteCategories.isNotEmpty()) {
                rvBeinCategories.post { rvBeinCategories.getChildAt(0)?.requestFocus() }
            }
        }

        btnCancel.setOnClickListener { dialog.dismiss() }

        cardDefault.nextFocusLeftId = R.id.card_source_default
        cardDefault.nextFocusRightId = R.id.card_source_bein
        cardBein.nextFocusLeftId = R.id.card_source_default
        cardBein.nextFocusRightId = R.id.card_source_bein

        dialog.setOnDismissListener {
            if (!saved) onCancelled()
        }

        renderModeSelection()
    }

    private fun renderModeSelection() {
        val gold = ContextCompat.getColor(context, R.color.zen_gold)
        val primary = ContextCompat.getColor(context, R.color.zen_text_primary)
        val secondary = ContextCompat.getColor(context, R.color.zen_text_secondary)

        val isDefault = activeTabMode == MatchSourceMode.DEFAULT
        cardDefault.isSelected = isDefault
        ivDefaultIcon.setColorFilter(if (isDefault) gold else secondary)
        tvDefaultLabel.setTextColor(if (isDefault) gold else primary)

        val isBein = activeTabMode == MatchSourceMode.BEIN_SPORTS_AR
        cardBein.isSelected = isBein
        ivBeinIcon.setColorFilter(if (isBein) gold else secondary)
        tvBeinLabel.setTextColor(if (isBein) gold else primary)

        if (isBein) {
            llBeinCategorySection.visibility = View.VISIBLE
            if (favoriteCategories.isEmpty()) {
                rvBeinCategories.visibility = View.GONE
                tvEmptyCategories.visibility = View.VISIBLE
                cardDefault.nextFocusDownId = R.id.btn_matches_source_cancel
                cardBein.nextFocusDownId = R.id.btn_matches_source_cancel
            } else {
                rvBeinCategories.visibility = View.VISIBLE
                tvEmptyCategories.visibility = View.GONE
                cardDefault.nextFocusDownId = R.id.rv_bein_categories
                cardBein.nextFocusDownId = R.id.rv_bein_categories
            }
        } else {
            llBeinCategorySection.visibility = View.GONE
            cardDefault.nextFocusDownId = R.id.btn_matches_source_cancel
            cardBein.nextFocusDownId = R.id.btn_matches_source_cancel
        }
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun getDialogForTest(): Dialog = dialog

    fun show(focusCategoriesImmediately: Boolean = false) {
        if (focusCategoriesImmediately) {
            activeTabMode = MatchSourceMode.BEIN_SPORTS_AR
            renderModeSelection()
        }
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
        val initialFocus: View = when {
            focusCategoriesImmediately && favoriteCategories.isNotEmpty() -> rvBeinCategories
            currentMode == MatchSourceMode.BEIN_SPORTS_AR -> cardBein
            else -> cardDefault
        }
        initialFocus.post { initialFocus.requestFocus() }
    }

    private inner class CategoryOptionAdapter(
        private val options: List<BeinFavoriteCategoryOption>,
        private val selectedId: String,
        private val onPick: (BeinFavoriteCategoryOption) -> Unit
    ) : RecyclerView.Adapter<CategoryOptionAdapter.VH>() {

        inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val tvName: TextView = itemView.findViewById(R.id.tv_bein_cat_name)
            val tvSub: TextView = itemView.findViewById(R.id.tv_bein_cat_sub)
            val ivCheck: ImageView = itemView.findViewById(R.id.iv_bein_cat_check)

            init {
                FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
                FocusUtils.applyPressFeedback(itemView)
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_bein_category_option, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val opt = options[position]
            val ctx = holder.itemView.context
            val isSelected = opt.id == selectedId
            holder.itemView.isSelected = isSelected
            com.example.ui.util.ArabicTypography.setText(holder.tvName, opt.displayTitle, bold = true)
            holder.tvName.setTextColor(
                ContextCompat.getColor(ctx, if (isSelected) R.color.zen_gold else R.color.zen_text_primary)
            )
            val subText = if (opt.channelCount > 0) {
                "${opt.subtitle} • ${opt.channelCount} ch"
            } else {
                opt.subtitle
            }
            holder.tvSub.text = subText
            holder.ivCheck.visibility = if (isSelected) View.VISIBLE else View.GONE

            holder.itemView.setOnClickListener { onPick(opt) }
        }

        override fun getItemCount(): Int = options.size
    }
}
