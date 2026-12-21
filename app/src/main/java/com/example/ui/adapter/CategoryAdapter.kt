package com.example.ui.adapter

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.model.CategorySummary
import com.example.ui.util.FocusUtils

class CategoryAdapter(
    private val allChannelsLabel: String,
    private val onCategoryClick: (CategorySummary) -> Unit,
    private val onCategoryLongClick: (CategorySummary, Int) -> Unit
) : ListAdapter<CategorySummary, CategoryAdapter.CategoryViewHolder>(CATEGORY_DIFF) {

    companion object {
        private const val PAYLOAD_FAVORITE = "payload_category_favorite"

        private val CATEGORY_DIFF = object : DiffUtil.ItemCallback<CategorySummary>() {
            override fun areItemsTheSame(oldItem: CategorySummary, newItem: CategorySummary): Boolean =
                oldItem.name == newItem.name

            override fun areContentsTheSame(oldItem: CategorySummary, newItem: CategorySummary): Boolean =
                oldItem == newItem

            override fun getChangePayload(oldItem: CategorySummary, newItem: CategorySummary): Any? {
                if (oldItem.isFavorite != newItem.isFavorite &&
                    oldItem.name == newItem.name &&
                    oldItem.count == newItem.count
                ) {
                    return PAYLOAD_FAVORITE
                }
                return super.getChangePayload(oldItem, newItem)
            }
        }
    }

    private val favoriteOverrides = HashMap<String, Boolean>()
    private var attachedRv: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRv = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (attachedRv === recyclerView) attachedRv = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun submitList(list: List<CategorySummary>?) {
        favoriteOverrides.clear()
        super.submitList(list)
    }

    override fun submitList(list: List<CategorySummary>?, commitCallback: Runnable?) {
        favoriteOverrides.clear()
        super.submitList(list, commitCallback)
    }

    fun findPositionByCategoryName(categoryName: String): Int {
        return currentList.indexOfFirst { it.name == categoryName }
    }

    fun updateFavorite(position: Int, isFav: Boolean) {
        if (position !in 0 until itemCount) return
        val item = getItem(position)
        favoriteOverrides[item.name] = isFav
        val rv = attachedRv
        if (rv != null && rv.isComputingLayout) {
            rv.post {
                if (position in 0 until itemCount) {
                    notifyItemChanged(position, PAYLOAD_FAVORITE)
                }
            }
        } else {
            notifyItemChanged(position, PAYLOAD_FAVORITE)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CategoryViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_category_card, parent, false)
        return CategoryViewHolder(view)
    }

    override fun onBindViewHolder(holder: CategoryViewHolder, position: Int) {
        val raw = getItem(position)
        val effectiveFav = favoriteOverrides[raw.name] ?: raw.isFavorite
        val effective = if (effectiveFav == raw.isFavorite) raw else raw.copy(isFavorite = effectiveFav)
        holder.bind(effective)
    }

    override fun onBindViewHolder(
        holder: CategoryViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_FAVORITE)) {
            val raw = getItem(position)
            val effectiveFav = favoriteOverrides[raw.name] ?: raw.isFavorite
            val effective = if (effectiveFav == raw.isFavorite) raw else raw.copy(isFavorite = effectiveFav)
            holder.bindFavoriteState(effective, animate = effective.isFavorite)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: CategoryViewHolder) {
        super.onViewRecycled(holder)
        FocusUtils.clearAnimations(holder.itemView)
    }

    inner class CategoryViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_category_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_category_name)
        private val ivFavStar: ImageView = itemView.findViewById(R.id.iv_category_fav_star)
        private val tvCount: TextView = itemView.findViewById(R.id.tv_category_count)
        private var boundCategory: CategorySummary? = null
        private var lastBoundName: String? = null
        private var lastBoundAll: Boolean? = null
        private var lastBoundFavorite: Boolean? = null

        init {
            tvCount.visibility = View.GONE
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
            itemView.isLongClickable = true

            itemView.setOnClickListener {
                boundCategory?.let(onCategoryClick)
            }

            itemView.setOnLongClickListener {
                triggerLongClick()
                true
            }

            itemView.setOnKeyListener { v, keyCode, event ->
                FocusUtils.handleDpadPress(v, keyCode, event, pressFactor = 0.96f, restingScale = 1.0f)
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) {
                            event.startTracking()
                        }
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        triggerLongClick()
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        private fun triggerLongClick() {
            val cat = boundCategory ?: return
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onCategoryLongClick(cat, pos)
            }
        }

        fun bind(category: CategorySummary) {
            boundCategory = category
            if (lastBoundName != category.name) {
                lastBoundName = category.name
                com.example.ui.util.ArabicTypography.setText(tvName, category.name, bold = true)
            }
            val isAllChannels = category.name == allChannelsLabel
            if (lastBoundAll != isAllChannels) {
                val textContainerLp = (tvName.parent as? ViewGroup)?.layoutParams as? ViewGroup.MarginLayoutParams
                val density = itemView.resources.displayMetrics.density
                if (isAllChannels) {
                    ivIcon.visibility = View.GONE
                    textContainerLp?.marginStart = 0
                    textContainerLp?.marginEnd = 0
                    tvName.gravity = android.view.Gravity.CENTER
                    tvName.textAlignment = View.TEXT_ALIGNMENT_CENTER
                    tvName.textSize = 17.5f
                    tvName.letterSpacing = 0.02f
                    tvName.setTextColor(0xFFFBF7EB.toInt())
                    tvName.paint.style = android.graphics.Paint.Style.FILL_AND_STROKE
                    tvName.paint.strokeWidth = 0.30f * density
                } else {
                    ivIcon.visibility = View.VISIBLE
                    ivIcon.setImageResource(R.drawable.ic_nav_playlists)
                    textContainerLp?.marginStart = (12f * density + 0.5f).toInt()
                    textContainerLp?.marginEnd = (8f * density + 0.5f).toInt()
                    tvName.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                    tvName.textAlignment = View.TEXT_ALIGNMENT_GRAVITY
                    tvName.textSize = 14f
                    tvName.letterSpacing = 0f
                    tvName.setTextColor(androidx.core.content.ContextCompat.getColor(itemView.context, R.color.zen_text_primary))
                    tvName.paint.style = android.graphics.Paint.Style.FILL
                    tvName.paint.strokeWidth = 0f
                }
                (tvName.parent as? View)?.requestLayout()
            }

            bindFavoriteState(category, animate = false)
        }

        fun bindFavoriteState(category: CategorySummary, animate: Boolean) {
            boundCategory = category
            val isAllChannels = category.name == allChannelsLabel
            if (!animate && lastBoundAll == isAllChannels && lastBoundFavorite == category.isFavorite) {
                return
            }
            lastBoundAll = isAllChannels
            lastBoundFavorite = category.isFavorite
            when {
                isAllChannels -> itemView.setBackgroundResource(R.drawable.bg_card_category_all)
                category.isFavorite -> itemView.setBackgroundResource(R.drawable.bg_card_channel_fav)
                else -> itemView.setBackgroundResource(R.drawable.bg_card_channel)
            }

            if (!isAllChannels && category.isFavorite) {
                ivFavStar.visibility = View.VISIBLE
                if (animate) {
                    FocusUtils.animateFavoriteStar(ivFavStar)
                }
            } else {
                ivFavStar.visibility = View.GONE
            }
        }
    }
}
