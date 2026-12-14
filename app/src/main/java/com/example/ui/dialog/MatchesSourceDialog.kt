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
import java.util.Locale

/**
 * Obsidian Gold Settings dialog for switching Matches Source between Default and
 * Arabic beIN SPORTS (EPG 1–9), plus automatic Favorites category setup.
 */
class MatchesSourceDialog(
    private val context: Context,
    private val currentMode: MatchSourceMode,
    private val currentBeinCategoryId: String,
    private val favoriteCategories: List<BeinFavoriteCategoryOption>,
    private val currentUseKoora: Boolean = false,
    private val currentBaseSource: com.example.data.settings.BaseMatchSource =
        if (currentUseKoora) com.example.data.settings.BaseMatchSource.KOORA else com.example.data.settings.BaseMatchSource.DEFAULT,
    private val onKooraToggled: (Boolean) -> Unit = {},
    private val onBaseSourceChanged: (com.example.data.settings.BaseMatchSource) -> Unit = {},
    private val onSourceSaved: (mode: MatchSourceMode, selectedCategory: BeinFavoriteCategoryOption?) -> Unit,
    private val onCancelled: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)

    private val rootView: View
    private val grid: View
    private val cardDefault: View
    private val cardBein: View
    private val ivDefaultIcon: ImageView
    private val tvDefaultLabel: TextView
    private val tvDefaultSubtitle: TextView
    private val ivBeinIcon: ImageView
    private val tvBeinLabel: TextView
    private val btnReplaceDefaultKoora: View
    private val ivReplaceDefaultKooraIcon: ImageView
    private val tvReplaceDefaultKooraTitle: TextView
    private val swReplaceDefaultKoora: com.example.ui.view.ZenSpringSwitch
    private val btnReplaceDefaultKooratv: View
    private val ivReplaceDefaultKooratvIcon: ImageView
    private val tvReplaceDefaultKooratvTitle: TextView
    private val swReplaceDefaultKooratv: com.example.ui.view.ZenSpringSwitch
    private val llBeinCategorySection: LinearLayout
    private val rvBeinCategories: RecyclerView
    private val tvEmptyCategories: TextView
    private val btnCancel: Button

    private var activeTabMode: MatchSourceMode = currentMode
    private var activeBaseSource: com.example.data.settings.BaseMatchSource = currentBaseSource
    private var lastTopCardId: Int =
        if (currentMode == MatchSourceMode.BEIN_SPORTS_AR) R.id.card_source_bein else R.id.card_source_default
    private var saved = false

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_matches_source, null)
        rootView = view
        dialog.setContentView(view)

        grid = view.findViewById(R.id.ll_matches_source_grid)
        cardDefault = view.findViewById(R.id.card_source_default)
        cardBein = view.findViewById(R.id.card_source_bein)
        ivDefaultIcon = view.findViewById(R.id.iv_source_default_icon)
        tvDefaultLabel = view.findViewById(R.id.tv_source_default_label)
        tvDefaultSubtitle = view.findViewById(R.id.tv_source_default_subtitle)
        ivBeinIcon = view.findViewById(R.id.iv_source_bein_icon)
        tvBeinLabel = view.findViewById(R.id.tv_source_bein_label)
        btnReplaceDefaultKoora = view.findViewById(R.id.btn_replace_default_koora)
        ivReplaceDefaultKooraIcon = view.findViewById(R.id.iv_replace_default_koora_icon)
        tvReplaceDefaultKooraTitle = view.findViewById(R.id.tv_replace_default_koora_title)
        swReplaceDefaultKoora = view.findViewById(R.id.sw_replace_default_koora)
        btnReplaceDefaultKooratv = view.findViewById(R.id.btn_replace_default_kooratv)
        ivReplaceDefaultKooratvIcon = view.findViewById(R.id.iv_replace_default_kooratv_icon)
        tvReplaceDefaultKooratvTitle = view.findViewById(R.id.tv_replace_default_kooratv_title)
        swReplaceDefaultKooratv = view.findViewById(R.id.sw_replace_default_kooratv)
        llBeinCategorySection = view.findViewById(R.id.ll_bein_category_section)
        rvBeinCategories = view.findViewById(R.id.rv_bein_categories)
        tvEmptyCategories = view.findViewById(R.id.tv_bein_categories_empty)
        btnCancel = view.findViewById(R.id.btn_matches_source_cancel)

        FocusUtils.applyFocusHighlight(cardDefault, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(cardDefault)
        FocusUtils.applyFocusHighlight(cardBein, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(cardBein)
        FocusUtils.applyFocusHighlight(btnReplaceDefaultKoora, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnReplaceDefaultKoora)
        FocusUtils.applyFocusHighlight(btnReplaceDefaultKooratv, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnReplaceDefaultKooratv)
        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel)

        swReplaceDefaultKoora.setChecked(activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA, animate = false)
        swReplaceDefaultKooratv.setChecked(activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA_TV, animate = false)

        // Prevent D-pad focus from ever landing on the RecyclerView container itself
        rvBeinCategories.isFocusable = false
        rvBeinCategories.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        rvBeinCategories.layoutManager = LinearLayoutManager(context)
        ZenMotion.attachSmoothScrollPhysics(rvBeinCategories)
        if (favoriteCategories.size > 2) {
            val dm = context.resources.displayMetrics
            val maxListH = minOf((180 * dm.density).toInt(), (dm.heightPixels * 0.34f).toInt())
                .coerceAtLeast((88 * dm.density).toInt())
            rvBeinCategories.layoutParams = rvBeinCategories.layoutParams.apply {
                height = maxListH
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
            lastTopCardId = R.id.card_source_bein
            renderModeSelection()
            if (favoriteCategories.isNotEmpty()) {
                rvBeinCategories.post { focusSelectedOrFirstCategory() }
            }
        }

        btnReplaceDefaultKoora.setOnClickListener {
            activeBaseSource = if (activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA) {
                com.example.data.settings.BaseMatchSource.DEFAULT
            } else {
                com.example.data.settings.BaseMatchSource.KOORA
            }
            swReplaceDefaultKoora.setChecked(activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA, animate = true)
            swReplaceDefaultKooratv.setChecked(activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA_TV, animate = true)
            renderModeSelection()
            onKooraToggled(activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA)
            onBaseSourceChanged(activeBaseSource)
        }

        btnReplaceDefaultKooratv.setOnClickListener {
            activeBaseSource = if (activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA_TV) {
                com.example.data.settings.BaseMatchSource.DEFAULT
            } else {
                com.example.data.settings.BaseMatchSource.KOORA_TV
            }
            swReplaceDefaultKoora.setChecked(activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA, animate = true)
            swReplaceDefaultKooratv.setChecked(activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA_TV, animate = true)
            renderModeSelection()
            onKooraToggled(activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA)
            onBaseSourceChanged(activeBaseSource)
        }

        btnCancel.setOnClickListener { dialog.dismiss() }

        cardDefault.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                lastTopCardId = R.id.card_source_default
            }
        }
        cardBein.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                lastTopCardId = R.id.card_source_bein
            }
        }

        val topCardDownListener = View.OnKeyListener { v, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                lastTopCardId = v.id
                btnReplaceDefaultKoora.requestFocus()
                true
            } else {
                false
            }
        }
        cardDefault.setOnKeyListener(topCardDownListener)
        cardBein.setOnKeyListener(topCardDownListener)

        btnReplaceDefaultKoora.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    rootView.findViewById<View>(lastTopCardId)?.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    btnReplaceDefaultKooratv.requestFocus()
                    true
                }
                else -> false
            }
        }

        btnReplaceDefaultKooratv.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    btnReplaceDefaultKoora.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (activeTabMode == MatchSourceMode.BEIN_SPORTS_AR && favoriteCategories.isNotEmpty()) {
                        focusSelectedOrFirstCategory()
                    } else {
                        btnCancel.requestFocus()
                    }
                    true
                }
                else -> false
            }
        }

        btnCancel.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (activeTabMode == MatchSourceMode.BEIN_SPORTS_AR && favoriteCategories.isNotEmpty()) {
                    focusCategoryAt(favoriteCategories.lastIndex)
                    true
                } else {
                    btnReplaceDefaultKooratv.requestFocus()
                    true
                }
            } else {
                false
            }
        }

        val isRtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL ||
            grid.layoutDirection == View.LAYOUT_DIRECTION_RTL ||
            TextUtils.getLayoutDirectionFromLocale(Locale.getDefault()) == View.LAYOUT_DIRECTION_RTL
        if (isRtl) {
            wireHorizontalCards(left = cardBein, right = cardDefault)
        } else {
            wireHorizontalCards(left = cardDefault, right = cardBein)
        }
        grid.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (cardDefault.width > 0 && cardBein.width > 0 && cardDefault.left != cardBein.left) {
                if (cardBein.left < cardDefault.left) {
                    wireHorizontalCards(left = cardBein, right = cardDefault)
                } else {
                    wireHorizontalCards(left = cardDefault, right = cardBein)
                }
            }
        }

        cardDefault.nextFocusUpId = R.id.card_source_default
        cardBein.nextFocusUpId = R.id.card_source_bein
        cardDefault.nextFocusDownId = R.id.btn_replace_default_koora
        cardBein.nextFocusDownId = R.id.btn_replace_default_koora
        btnReplaceDefaultKoora.nextFocusLeftId = R.id.btn_replace_default_koora
        btnReplaceDefaultKoora.nextFocusRightId = R.id.btn_replace_default_koora
        btnReplaceDefaultKoora.nextFocusUpId = lastTopCardId
        btnReplaceDefaultKoora.nextFocusDownId = R.id.btn_replace_default_kooratv
        btnReplaceDefaultKooratv.nextFocusLeftId = R.id.btn_replace_default_kooratv
        btnReplaceDefaultKooratv.nextFocusRightId = R.id.btn_replace_default_kooratv
        btnReplaceDefaultKooratv.nextFocusUpId = R.id.btn_replace_default_koora
        btnCancel.nextFocusLeftId = R.id.btn_matches_source_cancel
        btnCancel.nextFocusRightId = R.id.btn_matches_source_cancel
        btnCancel.nextFocusDownId = R.id.btn_matches_source_cancel

        dialog.setOnDismissListener {
            if (!saved) onCancelled()
        }

        renderModeSelection()
    }

    private fun wireHorizontalCards(left: View, right: View) {
        left.nextFocusLeftId = left.id
        left.nextFocusRightId = right.id
        right.nextFocusLeftId = left.id
        right.nextFocusRightId = right.id
    }

    private fun selectedCategoryIndex(): Int {
        if (favoriteCategories.isEmpty()) return -1
        val idx = favoriteCategories.indexOfFirst { it.id == currentBeinCategoryId }
        return if (idx >= 0) idx else 0
    }

    private fun focusSelectedOrFirstCategory(): Boolean {
        val idx = selectedCategoryIndex()
        return if (idx >= 0) focusCategoryAt(idx) else false
    }

    private fun focusCategoryAt(index: Int): Boolean {
        if (favoriteCategories.isEmpty()) return false
        val safeIdx = index.coerceIn(0, favoriteCategories.lastIndex)
        val vh = rvBeinCategories.findViewHolderForAdapterPosition(safeIdx)
        if (vh != null && vh.itemView.visibility == View.VISIBLE) {
            return vh.itemView.requestFocus()
        }
        rvBeinCategories.scrollToPosition(safeIdx)
        rvBeinCategories.post {
            rvBeinCategories.findViewHolderForAdapterPosition(safeIdx)?.itemView?.requestFocus()
        }
        return true
    }

    private fun renderModeSelection() {
        val gold = ContextCompat.getColor(context, R.color.zen_gold)
        val primary = ContextCompat.getColor(context, R.color.zen_text_primary)
        val secondary = ContextCompat.getColor(context, R.color.zen_text_secondary)

        val isDefault = activeTabMode == MatchSourceMode.DEFAULT
        cardDefault.isSelected = isDefault
        ivDefaultIcon.setColorFilter(if (isDefault) gold else secondary)
        val (defLabel, defSub) = when (activeBaseSource) {
            com.example.data.settings.BaseMatchSource.KOORA -> Pair(R.string.match_source_koora_name, R.string.match_source_koora_subtitle)
            com.example.data.settings.BaseMatchSource.KOORA_TV -> Pair(R.string.match_source_kooratv_name, R.string.match_source_kooratv_subtitle)
            com.example.data.settings.BaseMatchSource.DEFAULT -> Pair(R.string.match_source_default_name, R.string.match_source_default_subtitle)
        }
        tvDefaultLabel.text = context.getString(defLabel)
        tvDefaultLabel.setTextColor(if (isDefault) gold else primary)
        tvDefaultSubtitle.text = context.getString(defSub)

        val isBein = activeTabMode == MatchSourceMode.BEIN_SPORTS_AR
        cardBein.isSelected = isBein
        ivBeinIcon.setColorFilter(if (isBein) gold else secondary)
        tvBeinLabel.setTextColor(if (isBein) gold else primary)

        val isKoora = activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA
        btnReplaceDefaultKoora.isSelected = isKoora
        ivReplaceDefaultKooraIcon.setColorFilter(if (isKoora) gold else secondary)
        tvReplaceDefaultKooraTitle.setTextColor(if (isKoora) gold else primary)

        val isKooraTv = activeBaseSource == com.example.data.settings.BaseMatchSource.KOORA_TV
        btnReplaceDefaultKooratv.isSelected = isKooraTv
        ivReplaceDefaultKooratvIcon.setColorFilter(if (isKooraTv) gold else secondary)
        tvReplaceDefaultKooratvTitle.setTextColor(if (isKooraTv) gold else primary)

        if (isBein) {
            llBeinCategorySection.visibility = View.VISIBLE
            if (favoriteCategories.isEmpty()) {
                rvBeinCategories.visibility = View.GONE
                tvEmptyCategories.visibility = View.VISIBLE
                btnReplaceDefaultKooratv.nextFocusDownId = R.id.btn_matches_source_cancel
                btnCancel.nextFocusUpId = R.id.btn_replace_default_kooratv
            } else {
                rvBeinCategories.visibility = View.VISIBLE
                tvEmptyCategories.visibility = View.GONE
                btnReplaceDefaultKooratv.nextFocusDownId = View.NO_ID
                btnCancel.nextFocusUpId = View.NO_ID
            }
        } else {
            llBeinCategorySection.visibility = View.GONE
            btnReplaceDefaultKooratv.nextFocusDownId = R.id.btn_matches_source_cancel
            btnCancel.nextFocusUpId = R.id.btn_replace_default_kooratv
        }
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun getDialogForTest(): Dialog = dialog

    fun show(focusCategoriesImmediately: Boolean = false) {
        if (focusCategoriesImmediately) {
            activeTabMode = MatchSourceMode.BEIN_SPORTS_AR
            lastTopCardId = R.id.card_source_bein
            renderModeSelection()
        }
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
        if (focusCategoriesImmediately && favoriteCategories.isNotEmpty()) {
            rvBeinCategories.post { focusSelectedOrFirstCategory() }
        } else {
            val initialFocus: View = if (currentMode == MatchSourceMode.BEIN_SPORTS_AR) cardBein else cardDefault
            initialFocus.post { initialFocus.requestFocus() }
        }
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
                if (itemView.id == View.NO_ID) {
                    itemView.id = View.generateViewId()
                }
                FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
                FocusUtils.applyPressFeedback(itemView)
                itemView.setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnKeyListener false
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (pos == 0) {
                                btnReplaceDefaultKooratv.requestFocus()
                                true
                            } else {
                                false
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (pos == options.lastIndex) {
                                btnCancel.requestFocus()
                                true
                            } else {
                                false
                            }
                        }
                        else -> false
                    }
                }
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

            holder.itemView.nextFocusLeftId = holder.itemView.id
            holder.itemView.nextFocusRightId = holder.itemView.id
            holder.itemView.nextFocusUpId = if (position == 0) R.id.btn_replace_default_koora else View.NO_ID
            holder.itemView.nextFocusDownId = if (position == options.lastIndex) R.id.btn_matches_source_cancel else View.NO_ID

            holder.itemView.setOnClickListener { onPick(opt) }
        }

        override fun getItemCount(): Int = options.size
    }
}
