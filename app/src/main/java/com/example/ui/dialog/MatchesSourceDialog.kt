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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.matches.BeinFavoriteCategoryOption
import com.example.data.settings.MatchSourceMode
import com.example.ui.util.ArabicTypography
import com.example.ui.util.FocusUtils
import com.example.ui.util.ZenMotion

/**
 * Obsidian Gold Settings dialog for selecting one or more Favorite categories used to map
 * direct beIN SPORTS Live EPG matches to all matching channel servers across categories.
 */
class MatchesSourceDialog(
    private val context: Context,
    private val currentBeinCategoryIds: List<String>,
    private val favoriteCategories: List<BeinFavoriteCategoryOption>,
    private val onCategoriesSaved: (selectedCategories: List<BeinFavoriteCategoryOption>) -> Unit,
    private val onCancelled: () -> Unit = {}
) {
    /**
     * Convenience constructor preserving compatibility with callers that pass a single ID
     * and receive `(MatchSourceMode, selectedCategory)`.
     */
    constructor(
        context: Context,
        currentMode: MatchSourceMode,
        currentBeinCategoryId: String,
        favoriteCategories: List<BeinFavoriteCategoryOption>,
        onSourceSaved: (mode: MatchSourceMode, selectedCategory: BeinFavoriteCategoryOption?) -> Unit,
        onCancelled: () -> Unit = {}
    ) : this(
        context = context,
        currentBeinCategoryIds = if (currentBeinCategoryId.isNotBlank()) listOf(currentBeinCategoryId) else emptyList(),
        favoriteCategories = favoriteCategories,
        onCategoriesSaved = { selected ->
            onSourceSaved(MatchSourceMode.BEIN_SPORTS_AR, selected.firstOrNull())
        },
        onCancelled = onCancelled
    )

    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)

    private val rootView: View
    private val tvTitle: TextView
    private val llBeinCategorySection: LinearLayout
    private val tvBeinCategoryHeader: TextView
    private val tvSelectedCount: TextView
    private val rvBeinCategories: RecyclerView
    private val tvEmptyCategories: TextView
    private val footerRow: LinearLayout
    private val btnCancel: Button
    private val btnSave: Button

    private val selectedIds: LinkedHashSet<String> = linkedSetOf<String>().apply {
        val validIds = favoriteCategories.mapTo(hashSetOf()) { it.id }
        for (id in currentBeinCategoryIds) {
            if (id in validIds) add(id)
        }
    }
    private val optionAdapter: CategoryOptionAdapter
    private var saved = false
    private var unregisterOrientation: (() -> Unit)? = null

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_matches_source, null)
        rootView = view
        dialog.setContentView(view)

        tvTitle = view.findViewById(R.id.tv_matches_source_dialog_title)
        llBeinCategorySection = view.findViewById(R.id.ll_bein_category_section)
        tvBeinCategoryHeader = view.findViewById(R.id.tv_bein_category_header)
        tvSelectedCount = view.findViewById(R.id.tv_bein_selected_count)
        rvBeinCategories = view.findViewById(R.id.rv_bein_categories)
        tvEmptyCategories = view.findViewById(R.id.tv_bein_categories_empty)
        footerRow = view.findViewById(R.id.ll_matches_source_footer)
        btnCancel = view.findViewById(R.id.btn_matches_source_cancel)
        btnSave = view.findViewById(R.id.btn_matches_source_save)

        applySpec()

        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel, pressScale = 0.96f)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.96f)
        FocusUtils.applyFocusHighlight(btnSave, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnSave, pressScale = 0.96f)
        FocusUtils.applyDpadPressFeedback(btnSave, pressFactor = 0.96f)

        rvBeinCategories.isFocusable = false
        rvBeinCategories.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        rvBeinCategories.preserveFocusAfterLayout = true
        rvBeinCategories.clipToPadding = false
        rvBeinCategories.layoutManager = LinearLayoutManager(context)
        rvBeinCategories.itemAnimator = null
        if (!ZenDialogSpec.of(context).isTv) {
            ZenMotion.attachSmoothScrollPhysics(rvBeinCategories)
        } else {
            rvBeinCategories.overScrollMode = View.OVER_SCROLL_NEVER
        }

        optionAdapter = CategoryOptionAdapter(
            options = favoriteCategories,
            onToggle = { option, pos ->
                if (selectedIds.contains(option.id)) {
                    selectedIds.remove(option.id)
                } else {
                    selectedIds.add(option.id)
                }
                optionAdapter.notifyItemChanged(pos)
                renderSelectedCount()
            }
        )
        rvBeinCategories.adapter = optionAdapter

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            if (saved) return@setOnClickListener
            saved = true
            val chosen = favoriteCategories.filter { it.id in selectedIds }
            dialog.dismiss()
            onCategoriesSaved(chosen)
        }

        val isRtl = isEffectivelyRtl(view)
        val footerKeyListener = View.OnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (favoriteCategories.isNotEmpty()) {
                        focusCategoryAt(favoriteCategories.lastIndex)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (isRtl) {
                        if (v === btnCancel && btnSave.visibility == View.VISIBLE) btnSave.requestFocus()
                    } else {
                        if (v === btnSave) btnCancel.requestFocus()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (isRtl) {
                        if (v === btnSave) btnCancel.requestFocus()
                    } else {
                        if (v === btnCancel && btnSave.visibility == View.VISIBLE) btnSave.requestFocus()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        }
        btnCancel.setOnKeyListener(footerKeyListener)
        btnSave.setOnKeyListener(footerKeyListener)

        if (isRtl) {
            btnSave.nextFocusRightId = R.id.btn_matches_source_cancel
            btnSave.nextFocusLeftId = R.id.btn_matches_source_save
            btnCancel.nextFocusLeftId = R.id.btn_matches_source_save
            btnCancel.nextFocusRightId = R.id.btn_matches_source_cancel
        } else {
            btnCancel.nextFocusRightId = R.id.btn_matches_source_save
            btnCancel.nextFocusLeftId = R.id.btn_matches_source_cancel
            btnSave.nextFocusLeftId = R.id.btn_matches_source_cancel
            btnSave.nextFocusRightId = R.id.btn_matches_source_save
        }
        btnCancel.nextFocusDownId = R.id.btn_matches_source_cancel
        btnSave.nextFocusDownId = R.id.btn_matches_source_save

        dialog.setOnDismissListener {
            rvBeinCategories.removeCallbacks(pendingFocusRunnable)
            pendingFocusIndex = RecyclerView.NO_POSITION
            unregisterOrientation?.invoke()
            unregisterOrientation = null
            if (!saved) onCancelled()
        }

        renderContentState()
    }

    internal fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        if (!dialog.isShowing) return
        applySpec(newConfig)
        updateDialogWindowBounds(newConfig)
    }

    private fun applySpec(config: android.content.res.Configuration? = null) {
        val m = ZenDialogSpec.of(context, config)
        val px: (Float) -> Int = { ZenDialogSpec.dp(context, it) }
        val padH = px(m.paddingDp + 6f)
        val padV = px(m.paddingDp + 4f)
        val ctrlH = px(m.controlHeightDp).coerceAtLeast(px(44f))
        val btnMinW = px(m.footerBtnMinWidthDp)

        rootView.setPadding(padH, padV, padH, padV)
        tvTitle.textSize = m.formTitleSizeSp

        (llBeinCategorySection.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.headerToContentDp + 4f)
        tvBeinCategoryHeader.textSize = m.labelSizeSp
        (rvBeinCategories.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.labelToFieldDp + 4f)
        (tvEmptyCategories.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.labelToFieldDp + 4f)

        (footerRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(m.footerTopGapDp + 6f)
        listOf(btnCancel, btnSave).forEach { btn ->
            btn.textSize = m.buttonTextSizeSp
            btn.minWidth = btnMinW
            btn.minimumWidth = btnMinW
            btn.layoutParams = (btn.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ctrlH
            }
        }
    }

    private fun renderContentState() {
        if (favoriteCategories.isEmpty()) {
            rvBeinCategories.visibility = View.GONE
            tvEmptyCategories.visibility = View.VISIBLE
            btnSave.visibility = View.GONE
            tvSelectedCount.visibility = View.GONE
            btnCancel.nextFocusUpId = R.id.btn_matches_source_cancel
        } else {
            rvBeinCategories.visibility = View.VISIBLE
            tvEmptyCategories.visibility = View.GONE
            btnSave.visibility = View.VISIBLE
            btnCancel.nextFocusUpId = View.NO_ID
            btnSave.nextFocusUpId = View.NO_ID
            renderSelectedCount()
        }
    }

    private fun renderSelectedCount() {
        val count = selectedIds.size
        if (count > 0) {
            tvSelectedCount.visibility = View.VISIBLE
            tvSelectedCount.text = ArabicTypography.formatLatin(context, R.string.bein_categories_selected_count, count)
        } else {
            tvSelectedCount.visibility = View.GONE
        }
    }

    private fun updateDialogWindowBounds(config: android.content.res.Configuration? = null) {
        val window = dialog.window ?: return
        val m = ZenDialogSpec.of(context, config)
        val (_, screenH) = ZenDialogSpec.effectiveDisplaySizePx(context, config)
        val targetWidth = ZenDialogSpec.computeDialogWidthPx(context, m.maxWidthDp, config)
        val bottomMarginPx = ZenDialogSpec.dp(context, 16f)
        val maxHeight = ((screenH * 0.88f).toInt() - bottomMarginPx).coerceAtLeast(1)

        if (favoriteCategories.isNotEmpty()) {
            rvBeinCategories.visibility = View.GONE
            rootView.measure(
                View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val chromeHeight = rootView.measuredHeight
            rvBeinCategories.visibility = View.VISIBLE

            val rowApproxPx = ZenDialogSpec.dp(context, 64f)
            val naturalListCap = minOf(
                rowApproxPx * favoriteCategories.size.coerceAtLeast(1),
                ZenDialogSpec.dp(context, if (m.isMobileLandscape) 196f else 336f)
            )
            val availForList = (maxHeight - chromeHeight).coerceAtLeast(ZenDialogSpec.dp(context, 52f))
            val desiredListHeight = if (favoriteCategories.size <= 4 && rowApproxPx * favoriteCategories.size <= availForList) {
                ViewGroup.LayoutParams.WRAP_CONTENT
            } else {
                minOf(naturalListCap, availForList)
            }
            val rvLp = rvBeinCategories.layoutParams
            if (rvLp.height != desiredListHeight) {
                rvLp.height = desiredListHeight
                rvBeinCategories.layoutParams = rvLp
            }
        }

        val attrs = window.attributes
        val targetGravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        if (attrs.gravity != targetGravity || attrs.y != bottomMarginPx) {
            window.setGravity(targetGravity)
            window.attributes = attrs.apply {
                y = bottomMarginPx
            }
        }
        ZenDialogSpec.applyWindowBounds(
            context = context,
            window = window,
            maxWidthDp = m.maxWidthDp,
            forFormInput = false,
            contentView = rootView,
            config = config
        )
    }

    private fun isEffectivelyRtl(view: View = rootView): Boolean {
        val configRtl = view.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        return view.layoutDirection == View.LAYOUT_DIRECTION_RTL || configRtl
    }

    private var pendingFocusIndex: Int = RecyclerView.NO_POSITION
    private val pendingFocusRunnable = Runnable {
        val idx = pendingFocusIndex
        pendingFocusIndex = RecyclerView.NO_POSITION
        if (idx in favoriteCategories.indices && dialog.isShowing) {
            val vh = rvBeinCategories.findViewHolderForAdapterPosition(idx)
            if (vh != null && vh.itemView.visibility == View.VISIBLE) {
                ensureRowFullyVisible(vh.itemView)
                vh.itemView.requestFocus()
            }
        }
    }

    private fun ensureRowFullyVisible(itemView: View) {
        val rvH = rvBeinCategories.height
        if (rvH <= 0) return
        val topBound = rvBeinCategories.paddingTop
        val bottomBound = rvH - rvBeinCategories.paddingBottom
        val lp = itemView.layoutParams as? ViewGroup.MarginLayoutParams
        val itemTop = itemView.top - (lp?.topMargin ?: 0)
        val itemBottom = itemView.bottom + (lp?.bottomMargin ?: 0)
        if (itemTop < topBound) {
            rvBeinCategories.scrollBy(0, itemTop - topBound)
        } else if (itemBottom > bottomBound) {
            rvBeinCategories.scrollBy(0, itemBottom - bottomBound)
        }
    }

    private fun resetListToTop() {
        rvBeinCategories.removeCallbacks(pendingFocusRunnable)
        pendingFocusIndex = RecyclerView.NO_POSITION
        (rvBeinCategories.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
            ?: rvBeinCategories.scrollToPosition(0)
    }

    private fun focusCategoryAt(index: Int): Boolean {
        if (favoriteCategories.isEmpty()) return false
        val safeIdx = index.coerceIn(0, favoriteCategories.lastIndex)
        rvBeinCategories.removeCallbacks(pendingFocusRunnable)
        val vh = rvBeinCategories.findViewHolderForAdapterPosition(safeIdx)
        if (vh != null && vh.itemView.visibility == View.VISIBLE) {
            ensureRowFullyVisible(vh.itemView)
            return vh.itemView.requestFocus()
        }
        val lm = rvBeinCategories.layoutManager as? LinearLayoutManager
        val firstVis = lm?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        if (lm != null && firstVis != RecyclerView.NO_POSITION && safeIdx > firstVis) {
            val rowApproxPx = ZenDialogSpec.dp(context, 64f)
            val offset = (rvBeinCategories.height - rvBeinCategories.paddingBottom - rowApproxPx).coerceAtLeast(0)
            lm.scrollToPositionWithOffset(safeIdx, offset)
        } else if (lm != null) {
            lm.scrollToPositionWithOffset(safeIdx, 0)
        } else {
            rvBeinCategories.scrollToPosition(safeIdx)
        }
        pendingFocusIndex = safeIdx
        rvBeinCategories.post(pendingFocusRunnable)
        return true
    }

    fun getSelectedIdsForTest(): Set<String> = selectedIds.toSet()

    fun isShowing(): Boolean = dialog.isShowing

    fun getDialogForTest(): Dialog = dialog

    fun show(focusCategoriesImmediately: Boolean = true) {
        dialog.create()
        updateDialogWindowBounds(null)
        dialog.show()
        dialog.window?.let { com.example.ui.util.MobileScreenHelper.applyImmersiveFullscreen(it, context) }
        unregisterOrientation?.invoke()
        unregisterOrientation = ZenDialogSpec.registerActiveDialog(dialog, ownerKey = this) { newConfig ->
            onConfigurationChanged(newConfig)
        }
        if (favoriteCategories.isNotEmpty()) {
            resetListToTop()
            rvBeinCategories.post {
                resetListToTop()
                if (focusCategoriesImmediately) {
                    focusCategoryAt(0)
                }
            }
        } else if (btnSave.visibility == View.VISIBLE) {
            btnSave.post { btnSave.requestFocus() }
        } else {
            btnCancel.post { btnCancel.requestFocus() }
        }
    }

    private inner class CategoryOptionAdapter(
        private val options: List<BeinFavoriteCategoryOption>,
        private val onToggle: (BeinFavoriteCategoryOption, Int) -> Unit
    ) : RecyclerView.Adapter<CategoryOptionAdapter.VH>() {

        inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val ivLead: ImageView = itemView.findViewById(R.id.iv_bein_cat_star)
            val tvName: TextView = itemView.findViewById(R.id.tv_bein_cat_name)
            val tvSub: TextView = itemView.findViewById(R.id.tv_bein_cat_sub)
            val ivCheck: ImageView = itemView.findViewById(R.id.iv_bein_cat_check)
            private val gold = ContextCompat.getColor(itemView.context, R.color.zen_gold)
            private val primary = ContextCompat.getColor(itemView.context, R.color.zen_text_primary)
            private var boundOpt: BeinFavoriteCategoryOption? = null
            private var lastTitle: String? = null
            private var lastSub: String? = null
            private var lastSelected: Boolean? = null

            init {
                if (itemView.id == View.NO_ID) {
                    itemView.id = View.generateViewId()
                }
                tvName.gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL
                tvName.textAlignment = View.TEXT_ALIGNMENT_GRAVITY
                tvName.textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
                FocusUtils.applyPressFeedback(itemView, pressScale = 0.98f)
                itemView.nextFocusLeftId = itemView.id
                itemView.nextFocusRightId = itemView.id
                itemView.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                    boundOpt?.let { onToggle(it, pos) }
                }
                itemView.setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnKeyListener false
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (pos > 0) focusCategoryAt(pos - 1)
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (pos >= options.lastIndex) {
                                if (btnSave.visibility == View.VISIBLE) btnSave.requestFocus() else btnCancel.requestFocus()
                            } else {
                                focusCategoryAt(pos + 1)
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                        else -> false
                    }
                }
            }

            fun bind(opt: BeinFavoriteCategoryOption, position: Int) {
                boundOpt = opt
                ivLead.visibility = View.GONE
                val isSelected = opt.id in selectedIds
                if (lastSelected != isSelected) {
                    lastSelected = isSelected
                    itemView.isSelected = isSelected
                    tvName.setTextColor(if (isSelected) gold else primary)
                    ivCheck.setImageResource(
                        if (isSelected) R.drawable.ic_check_circle else R.drawable.ic_circle_outline
                    )
                    ivCheck.visibility = View.VISIBLE
                }
                val cleanTitle = com.example.data.matches.BeinChannelResolver.formatDisplayNameForUi(opt.displayTitle)
                if (lastTitle != cleanTitle) {
                    lastTitle = cleanTitle
                    ArabicTypography.setText(tvName, cleanTitle, bold = true)
                }
                if (lastSub != "") {
                    lastSub = ""
                    tvSub.text = ""
                }
                tvSub.visibility = View.GONE
                itemView.nextFocusUpId = if (position == 0) itemView.id else View.NO_ID
                itemView.nextFocusDownId = if (position == options.lastIndex) {
                    if (btnSave.visibility == View.VISIBLE) R.id.btn_matches_source_save else R.id.btn_matches_source_cancel
                } else {
                    View.NO_ID
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_bein_category_option, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(options[position], position)
        }

        override fun getItemCount(): Int = options.size
    }
}
