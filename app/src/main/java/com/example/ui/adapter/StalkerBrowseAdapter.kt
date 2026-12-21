package com.example.ui.adapter

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.image.TvImageLoader
import com.example.data.stalker.StalkerCategory
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import com.example.data.stalker.StalkerPortal
import com.example.ui.util.ArabicTypography
import com.example.ui.util.FocusUtils

sealed class StalkerListItem {
    abstract val stableId: String

    data class PortalRow(val portal: StalkerPortal) : StalkerListItem() {
        override val stableId: String = "portal_${portal.id}"
    }

    data class SectionRow(
        val mediaType: StalkerMediaType,
        val subtitle: String
    ) : StalkerListItem() {
        override val stableId: String = "section_${mediaType.name}"
    }

    data class CategoryRow(val category: StalkerCategory) : StalkerListItem() {
        override val stableId: String = "cat_${category.mediaType.name}_${category.id}"
    }

    data class MediaRow(val item: StalkerMediaItem) : StalkerListItem() {
        override val stableId: String =
            "media_${item.mediaType.name}_${item.kind.name}_${item.id}_${item.seriesNumber}"
    }
}

/**
 * High-speed, zero-churn adapter for Stalker portals, categories (10k+), live channels, and VOD/Series:
 * - O(1) favorite toggles via override maps + targeted `PAYLOAD_FAV` notification (no full-list copy or DiffUtil crash)
 * - O(Delta) incremental page append via `appendRows()` + `notifyItemRangeInserted`
 * - Lookahead preloading pauses automatically during fast flings (`setScrolling(true)`)
 * - Optional cached channel logo card view (`VIEW_TYPE_FAV_CHANNEL`) when displaying cached favorite Stalker categories
 */
class StalkerBrowseAdapter(
    private val onPortalClick: (StalkerPortal) -> Unit,
    private val onPortalDelete: (StalkerPortal) -> Unit,
    private val onPortalRename: (StalkerPortal) -> Unit,
    private val onSectionClick: (StalkerMediaType) -> Unit,
    private val onCategoryClick: (StalkerCategory) -> Unit,
    private val onCategoryLongClick: (StalkerCategory, Int) -> Unit,
    private val onMediaClick: (StalkerMediaItem, Int) -> Unit,
    private val onMediaLongClick: (StalkerMediaItem, Int) -> Unit,
    private val onNearEndReached: (() -> Unit)? = null,
    private val onMediaFocused: ((Int) -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = ArrayList<StalkerListItem>()
    val currentList: List<StalkerListItem>
        get() = items

    private val categoryFavoriteOverrides = HashMap<String, Boolean>()
    private val mediaFavoriteOverrides = HashMap<String, Boolean>()
    private var attachedRv: RecyclerView? = null
    private var imageHeaders: Map<String, String> = emptyMap()
    private var nearEndPosted: Boolean = false
    private val nearEndRunnable = Runnable {
        nearEndPosted = false
        onNearEndReached?.invoke()
    }

    @Volatile
    private var isFastScrolling: Boolean = false

    @Volatile
    var showCachedChannelLogos: Boolean = false

    @Volatile
    var hideFavoriteStars: Boolean = false

    init {
        setHasStableIds(true)
    }

    companion object {
        const val VIEW_TYPE_PORTAL = 0
        const val VIEW_TYPE_SECTION = 1
        const val VIEW_TYPE_CATEGORY = 2
        const val VIEW_TYPE_CHANNEL = 3
        const val VIEW_TYPE_MEDIA_POSTER = 4
        const val VIEW_TYPE_FAV_CHANNEL = 5

        private const val PAYLOAD_FAV = "payload_stalker_fav"
    }

    private fun catKey(cat: StalkerCategory): String = "${cat.mediaType.name}:${cat.id}"
    private fun mediaKey(item: StalkerMediaItem): String =
        "${item.mediaType.name}:${item.kind.name}:${item.id}:${item.seriesNumber}"

    private fun fnv1a64(key: String): Long {
        var h = -0x340d631b7bdddcdbL
        for (i in 0 until key.length) {
            h = h xor key[i].code.toLong()
            h *= 0x100000001b3L
        }
        return if (h == RecyclerView.NO_ID) 1L else h
    }

    fun getItem(position: Int): StalkerListItem = items[position]

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long {
        if (position !in items.indices) return RecyclerView.NO_ID
        return fnv1a64(items[position].stableId)
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRv = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        recyclerView.removeCallbacks(nearEndRunnable)
        nearEndPosted = false
        if (attachedRv === recyclerView) attachedRv = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    fun setImageHeaders(headers: Map<String, String>) {
        imageHeaders = headers
    }

    fun setScrolling(fastFling: Boolean) {
        isFastScrolling = fastFling
    }

    fun submitList(newList: List<StalkerListItem>, commitCallback: (() -> Unit)? = null) {
        categoryFavoriteOverrides.clear()
        mediaFavoriteOverrides.clear()
        nearEndPosted = false
        attachedRv?.removeCallbacks(nearEndRunnable)

        if (items.isEmpty() && newList.isEmpty()) {
            // Nothing to notify
        } else if (items.isEmpty()) {
            items.addAll(newList)
            notifyItemRangeInserted(0, newList.size)
        } else if (newList.isEmpty()) {
            val oldCount = items.size
            items.clear()
            notifyItemRangeRemoved(0, oldCount)
        } else if (items.size <= 400 && newList.size <= 400) {
            val oldList = ArrayList(items)
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldList.size
                override fun getNewListSize(): Int = newList.size

                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                    return oldList[oldItemPosition].stableId == newList[newItemPosition].stableId
                }

                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                    val o = oldList[oldItemPosition]
                    val n = newList[newItemPosition]
                    if (o != n) return false
                    if (o is StalkerListItem.MediaRow && n is StalkerListItem.MediaRow) {
                        return o.item.isFavorite == n.item.isFavorite
                    }
                    return true
                }

                override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? {
                    val o = oldList[oldItemPosition]
                    val n = newList[newItemPosition]
                    if (o is StalkerListItem.MediaRow && n is StalkerListItem.MediaRow &&
                        o.item.isFavorite != n.item.isFavorite
                    ) {
                        return PAYLOAD_FAV
                    }
                    return null
                }
            }, false)
            items.clear()
            items.addAll(newList)
            diff.dispatchUpdatesTo(this)
        } else {
            items.clear()
            items.addAll(newList)
            notifyDataSetChanged()
        }

        if (commitCallback != null) {
            val rv = attachedRv
            if (rv != null) {
                rv.post { commitCallback() }
            } else {
                commitCallback()
            }
        }
    }

    fun appendRows(newRows: List<StalkerListItem>) {
        if (newRows.isEmpty()) return
        val start = items.size
        items.addAll(newRows)
        val rv = attachedRv
        if (rv != null && rv.isComputingLayout) {
            rv.post {
                if (start < items.size) {
                    notifyItemRangeInserted(start, items.size - start)
                }
            }
        } else {
            notifyItemRangeInserted(start, newRows.size)
        }
    }

    fun findPositionByItemId(id: String): Int {
        for (i in items.indices) {
            when (val row = items[i]) {
                is StalkerListItem.MediaRow -> if (row.item.id == id) return i
                is StalkerListItem.PortalRow -> if (row.portal.id == id) return i
                is StalkerListItem.CategoryRow -> if (row.category.id == id) return i
                else -> {}
            }
        }
        return RecyclerView.NO_POSITION
    }

    fun findPositionByCategoryId(categoryId: String): Int {
        for (i in items.indices) {
            val row = items[i]
            if (row is StalkerListItem.CategoryRow && row.category.id == categoryId) return i
        }
        return RecyclerView.NO_POSITION
    }

    fun findPositionBySection(mediaType: StalkerMediaType): Int {
        for (i in items.indices) {
            val row = items[i]
            if (row is StalkerListItem.SectionRow && row.mediaType == mediaType) return i
        }
        return RecyclerView.NO_POSITION
    }

    fun updateCategoryFavorite(position: Int, isFavorite: Boolean, categoryId: String? = null) {
        var resolvedPos = if (position in items.indices) {
            val atPos = items[position] as? StalkerListItem.CategoryRow
            if (atPos != null && (categoryId == null || atPos.category.id == categoryId)) position else -1
        } else {
            -1
        }
        if (resolvedPos < 0 && categoryId != null) {
            resolvedPos = items.indexOfFirst { it is StalkerListItem.CategoryRow && it.category.id == categoryId }
        }
        if (resolvedPos !in items.indices) return
        val row = items[resolvedPos] as? StalkerListItem.CategoryRow ?: return
        categoryFavoriteOverrides[catKey(row.category)] = isFavorite
        safeNotifyItemChanged(resolvedPos, PAYLOAD_FAV)
    }

    fun updateMediaFavorite(position: Int, itemId: String, isFavorite: Boolean) {
        var resolvedPos = if (position in items.indices) {
            val atPos = items[position] as? StalkerListItem.MediaRow
            if (atPos != null && atPos.item.id == itemId) position else -1
        } else {
            -1
        }
        if (resolvedPos < 0) {
            resolvedPos = items.indexOfFirst { it is StalkerListItem.MediaRow && it.item.id == itemId }
        }
        if (resolvedPos !in items.indices) return
        val row = items[resolvedPos] as? StalkerListItem.MediaRow ?: return
        row.item.isFavorite = isFavorite
        mediaFavoriteOverrides[mediaKey(row.item)] = isFavorite
        safeNotifyItemChanged(resolvedPos, PAYLOAD_FAV)
    }

    private fun safeNotifyItemChanged(position: Int, payload: Any) {
        if (position !in items.indices) return
        val rv = attachedRv
        if (rv != null && rv.isComputingLayout) {
            rv.post {
                if (position in items.indices) {
                    notifyItemChanged(position, payload)
                }
            }
        } else {
            notifyItemChanged(position, payload)
        }
    }

    private fun effectiveCategory(raw: StalkerCategory): StalkerCategory {
        val ov = categoryFavoriteOverrides[catKey(raw)] ?: return raw
        return if (ov == raw.isFavorite) raw else raw.copy(isFavorite = ov)
    }

    private fun effectiveMedia(raw: StalkerMediaItem): StalkerMediaItem {
        val ov = mediaFavoriteOverrides[mediaKey(raw)]
        if (ov != null && ov != raw.isFavorite) {
            raw.isFavorite = ov
        }
        return raw
    }

    override fun getItemViewType(position: Int): Int {
        if (position !in items.indices) return VIEW_TYPE_CHANNEL
        return when (val row = items[position]) {
            is StalkerListItem.PortalRow -> VIEW_TYPE_PORTAL
            is StalkerListItem.SectionRow -> VIEW_TYPE_SECTION
            is StalkerListItem.CategoryRow -> VIEW_TYPE_CATEGORY
            is StalkerListItem.MediaRow -> {
                if (row.item.mediaType == StalkerMediaType.ITV && row.item.kind == StalkerItemKind.CHANNEL) {
                    if (showCachedChannelLogos) VIEW_TYPE_FAV_CHANNEL else VIEW_TYPE_CHANNEL
                } else {
                    VIEW_TYPE_MEDIA_POSTER
                }
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_PORTAL -> PortalViewHolder(
                inflater.inflate(R.layout.item_stalker_portal_card, parent, false)
            )
            VIEW_TYPE_SECTION -> SectionViewHolder(
                inflater.inflate(R.layout.item_stalker_section_card, parent, false)
            )
            VIEW_TYPE_CATEGORY -> CategoryViewHolder(
                inflater.inflate(R.layout.item_category_card, parent, false)
            )
            VIEW_TYPE_FAV_CHANNEL -> FavLogoChannelViewHolder(
                inflater.inflate(R.layout.item_favorite_channel_card, parent, false)
            )
            VIEW_TYPE_CHANNEL -> LiveChannelViewHolder(
                inflater.inflate(R.layout.item_channel_row, parent, false)
            )
            else -> MediaPosterViewHolder(
                inflater.inflate(R.layout.item_stalker_media_card, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (position !in items.indices) return
        when (val row = items[position]) {
            is StalkerListItem.PortalRow -> (holder as PortalViewHolder).bind(row.portal)
            is StalkerListItem.SectionRow -> (holder as SectionViewHolder).bind(row)
            is StalkerListItem.CategoryRow -> (holder as CategoryViewHolder).bind(effectiveCategory(row.category))
            is StalkerListItem.MediaRow -> {
                val eff = effectiveMedia(row.item)
                when (holder) {
                    is FavLogoChannelViewHolder -> holder.bind(eff)
                    is LiveChannelViewHolder -> holder.bind(eff)
                    is MediaPosterViewHolder -> holder.bind(eff)
                }
            }
        }
        val nearEnd = onNearEndReached
        if (nearEnd != null && !nearEndPosted && items.isNotEmpty() && position >= items.size - 8) {
            val rv = attachedRv
            if (rv != null) {
                nearEndPosted = true
                rv.post(nearEndRunnable)
            }
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_FAV) && position in items.indices) {
            when (val row = items[position]) {
                is StalkerListItem.CategoryRow -> {
                    val eff = effectiveCategory(row.category)
                    (holder as? CategoryViewHolder)?.bindFavorite(eff, animate = eff.isFavorite)
                }
                is StalkerListItem.MediaRow -> {
                    val eff = effectiveMedia(row.item)
                    when (holder) {
                        is FavLogoChannelViewHolder -> holder.bindFavorite(eff, animate = eff.isFavorite)
                        is LiveChannelViewHolder -> holder.bindFavorite(eff, animate = eff.isFavorite)
                        is MediaPosterViewHolder -> holder.bindFavorite(eff, animate = eff.isFavorite)
                    }
                }
                else -> super.onBindViewHolder(holder, position, payloads)
            }
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        FocusUtils.clearAnimations(holder.itemView)
        when (holder) {
            is MediaPosterViewHolder -> holder.recycle()
            is FavLogoChannelViewHolder -> holder.recycle()
        }
    }

    inner class PortalViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvName: TextView = itemView.findViewById(R.id.tv_portal_name)
        private val btnDelete: ImageButton = itemView.findViewById(R.id.btn_delete_portal)
        private var boundPortal: StalkerPortal? = null

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView, pressScale = 0.97f)
            FocusUtils.applyFocusHighlight(btnDelete, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(btnDelete, pressScale = 0.90f)
            FocusUtils.applyDpadPressFeedback(btnDelete, pressFactor = 0.90f)
            itemView.isLongClickable = true

            itemView.setOnClickListener { boundPortal?.let(onPortalClick) }
            btnDelete.setOnClickListener { boundPortal?.let(onPortalDelete) }
            itemView.setOnLongClickListener {
                boundPortal?.let(onPortalRename)
                true
            }
            itemView.setOnKeyListener { v, keyCode, event ->
                FocusUtils.handleDpadPress(v, keyCode, event, pressFactor = 0.97f, restingScale = 1.0f)
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) event.startTracking()
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        boundPortal?.let(onPortalRename)
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        fun bind(portal: StalkerPortal) {
            boundPortal = portal
            ArabicTypography.setText(tvName, portal.name, bold = true)
        }
    }

    inner class SectionViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_section_icon)
        private val tvTitle: TextView = itemView.findViewById(R.id.tv_section_title)
        private val tvSub: TextView = itemView.findViewById(R.id.tv_section_sub)
        private var boundType: StalkerMediaType? = null

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView, pressScale = 0.97f)
            FocusUtils.applyDpadPressFeedback(itemView, pressFactor = 0.97f)
            itemView.setOnClickListener { boundType?.let(onSectionClick) }
        }

        fun bind(row: StalkerListItem.SectionRow) {
            boundType = row.mediaType
            tvTitle.text = row.mediaType.label
            tvSub.text = row.subtitle
            ivIcon.setImageResource(
                when (row.mediaType) {
                    StalkerMediaType.ITV -> R.drawable.ic_stalker_live
                    StalkerMediaType.VOD -> R.drawable.ic_stalker_movies
                    StalkerMediaType.SERIES -> R.drawable.ic_stalker_shows
                }
            )
        }
    }

    inner class CategoryViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_category_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_category_name)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tv_category_playlist)
        private val ivFavStar: ImageView = itemView.findViewById(R.id.iv_category_fav_star)
        private val tvCount: TextView = itemView.findViewById(R.id.tv_category_count)
        private var boundCategory: StalkerCategory? = null
        private var lastBoundFav: Boolean? = null
        private var lastBoundAll: Boolean? = null
        private var lastBoundHideStars: Boolean? = null
        private var lastBoundMediaType: StalkerMediaType? = null

        init {
            tvCount.visibility = View.VISIBLE
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView, pressScale = 0.96f)
            itemView.isLongClickable = true

            itemView.setOnClickListener { boundCategory?.let(onCategoryClick) }
            itemView.setOnLongClickListener {
                triggerLongClick()
                true
            }
            itemView.setOnKeyListener { v, keyCode, event ->
                FocusUtils.handleDpadPress(v, keyCode, event, pressFactor = 0.96f, restingScale = 1.0f)
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) event.startTracking()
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

        fun bind(cat: StalkerCategory) {
            boundCategory = cat
            ArabicTypography.setText(tvName, cat.title, bold = true)
            if (tvSubtitle.visibility != View.GONE) {
                tvSubtitle.visibility = View.GONE
            }
            if (lastBoundAll != cat.isAllCategory || lastBoundMediaType != cat.mediaType) {
                lastBoundMediaType = cat.mediaType
                val textContainerLp = (tvName.parent as? ViewGroup)?.layoutParams as? ViewGroup.MarginLayoutParams
                val density = itemView.resources.displayMetrics.density
                if (cat.isAllCategory) {
                    ivIcon.visibility = View.GONE
                    tvCount.visibility = View.GONE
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
                    ivIcon.setImageResource(
                        when (cat.mediaType) {
                            StalkerMediaType.ITV -> R.drawable.ic_stalker_live
                            StalkerMediaType.VOD -> R.drawable.ic_stalker_movies
                            StalkerMediaType.SERIES -> R.drawable.ic_stalker_shows
                        }
                    )
                    tvCount.visibility = View.VISIBLE
                    tvCount.text = cat.mediaType.label.uppercase()
                    tvCount.setBackgroundResource(R.drawable.bg_badge)
                    tvCount.setTextColor(ContextCompat.getColor(itemView.context, R.color.zen_gold))
                    textContainerLp?.marginStart = (12f * density + 0.5f).toInt()
                    textContainerLp?.marginEnd = (8f * density + 0.5f).toInt()
                    tvName.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                    tvName.textAlignment = View.TEXT_ALIGNMENT_GRAVITY
                    tvName.textSize = 14f
                    tvName.letterSpacing = 0f
                    tvName.setTextColor(ContextCompat.getColor(itemView.context, R.color.zen_text_primary))
                    tvName.paint.style = android.graphics.Paint.Style.FILL
                    tvName.paint.strokeWidth = 0f
                }
                (tvName.parent as? View)?.requestLayout()
            }
            bindFavorite(cat, animate = false)
        }

        fun bindFavorite(cat: StalkerCategory, animate: Boolean) {
            boundCategory = cat
            val hideStars = hideFavoriteStars
            if (animate || lastBoundFav != cat.isFavorite || lastBoundAll != cat.isAllCategory || lastBoundHideStars != hideStars) {
                lastBoundFav = cat.isFavorite
                lastBoundAll = cat.isAllCategory
                lastBoundHideStars = hideStars
                itemView.setBackgroundResource(
                    when {
                        cat.isAllCategory -> R.drawable.bg_card_category_all
                        cat.isFavorite -> R.drawable.bg_card_channel_fav
                        else -> R.drawable.bg_card_channel
                    }
                )
                if (!cat.isAllCategory && cat.isFavorite && !hideStars) {
                    ivFavStar.visibility = View.VISIBLE
                    if (animate) FocusUtils.animateFavoriteStar(ivFavStar)
                } else {
                    ivFavStar.visibility = View.GONE
                }
            }
        }
    }

    inner class LiveChannelViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.channel_card_root)
        private val tvName: TextView = itemView.findViewById(R.id.tv_channel_name)
        private val ivFavStar: ImageView = itemView.findViewById(R.id.iv_fav_star)
        private var boundItem: StalkerMediaItem? = null
        private var lastBoundName: String? = null
        private var lastBoundFav: Boolean? = null
        private var lastBoundHideStars: Boolean? = null

        init {
            FocusUtils.applyFocusHighlight(cardRoot, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(cardRoot)
            cardRoot.isFocusable = true
            cardRoot.isClickable = true
            cardRoot.isLongClickable = true

            cardRoot.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onMediaClick(item, pos)
            }
            ivFavStar.setOnClickListener { toggleFav() }
            cardRoot.setOnLongClickListener {
                toggleFav()
                true
            }
            cardRoot.setOnKeyListener { v, keyCode, event ->
                FocusUtils.handleDpadPress(v, keyCode, event, pressFactor = 0.96f, restingScale = 1.0f)
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) event.startTracking()
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        toggleFav()
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        private fun toggleFav() {
            val item = boundItem ?: return
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onMediaLongClick(item, pos)
            }
        }

        fun bind(item: StalkerMediaItem) {
            boundItem = item
            if (lastBoundName != item.name) {
                lastBoundName = item.name
                ArabicTypography.setText(tvName, item.name, bold = true)
            }
            bindFavorite(item, animate = false)
        }

        fun bindFavorite(item: StalkerMediaItem, animate: Boolean) {
            boundItem = item
            val hideStars = hideFavoriteStars
            if (!animate && lastBoundFav == item.isFavorite && lastBoundHideStars == hideStars) return
            lastBoundFav = item.isFavorite
            lastBoundHideStars = hideStars
            if (item.isFavorite) {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel_fav)
                if (!hideStars) {
                    ivFavStar.visibility = View.VISIBLE
                    if (animate) FocusUtils.animateFavoriteStar(ivFavStar)
                } else {
                    ivFavStar.visibility = View.GONE
                }
            } else {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel)
                ivFavStar.visibility = View.GONE
            }
        }
    }

    inner class FavLogoChannelViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.channel_card_root)
        private val ivLogo: ImageView = itemView.findViewById(R.id.iv_channel_logo)
        private val tvName: TextView = itemView.findViewById(R.id.tv_channel_name)
        private val ivFavStar: ImageView = itemView.findViewById(R.id.iv_fav_star)
        private var boundItem: StalkerMediaItem? = null
        private var lastBoundName: String? = null
        private var lastBoundFav: Boolean? = null
        private var lastBoundHideStars: Boolean? = null

        init {
            val isTv = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(cardRoot.context)
            FocusUtils.applyFocusHighlight(
                cardRoot,
                scale = if (isTv) 1.03f else 1.0f,
                elevationDp = if (isTv) 10f else 0f,
                duration = 150L
            )
            FocusUtils.applyPressFeedback(cardRoot)
            cardRoot.isFocusable = true
            cardRoot.isClickable = true
            cardRoot.isLongClickable = true

            cardRoot.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onMediaClick(item, pos)
            }
            ivFavStar.setOnClickListener { toggleFav() }
            cardRoot.setOnLongClickListener {
                toggleFav()
                true
            }
            cardRoot.setOnKeyListener { v, keyCode, event ->
                FocusUtils.handleDpadPress(
                    v, keyCode, event,
                    pressFactor = 0.96f,
                    restingScale = if (isTv) 1.03f else 1.0f
                )
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) event.startTracking()
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        toggleFav()
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        private fun toggleFav() {
            val item = boundItem ?: return
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onMediaLongClick(item, pos)
            }
        }

        fun bind(item: StalkerMediaItem) {
            boundItem = item
            if (lastBoundName != item.name) {
                lastBoundName = item.name
                ArabicTypography.setText(tvName, item.name, bold = true)
            }
            TvImageLoader.get(itemView.context).loadPoster(
                ivLogo,
                item.logoUrl,
                imageHeaders,
                persistInStorage = true
            )
            bindFavorite(item, animate = false)
        }

        fun bindFavorite(item: StalkerMediaItem, animate: Boolean) {
            boundItem = item
            val hideStars = hideFavoriteStars
            if (!animate && lastBoundFav == item.isFavorite && lastBoundHideStars == hideStars) return
            lastBoundFav = item.isFavorite
            lastBoundHideStars = hideStars
            if (item.isFavorite) {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel_fav)
                if (!hideStars) {
                    ivFavStar.setImageResource(R.drawable.ic_star_filled)
                    ivFavStar.visibility = View.VISIBLE
                    if (animate) FocusUtils.animateFavoriteStar(ivFavStar)
                } else {
                    ivFavStar.visibility = View.GONE
                }
            } else {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel)
                ivFavStar.setImageResource(R.drawable.ic_star_outline)
                ivFavStar.visibility = View.GONE
            }
        }

        fun recycle() {
            boundItem = null
            TvImageLoader.get(itemView.context).clear(ivLogo)
        }
    }

    inner class MediaPosterViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.stalker_media_card_root)
        private val ivPoster: ImageView = itemView.findViewById(R.id.iv_media_poster)
        private val tvBadge: TextView = itemView.findViewById(R.id.tv_media_badge)
        private val tvTitle: TextView = itemView.findViewById(R.id.tv_media_title)
        private val ivFavStar: ImageView = itemView.findViewById(R.id.iv_media_fav_star)
        private var boundItem: StalkerMediaItem? = null
        private var lastBoundName: String? = null
        private var lastBoundFav: Boolean? = null
        private var lastBoundHideStars: Boolean? = null
        private var lastBadgeText: String? = null

        init {
            FocusUtils.applyFocusHighlight(cardRoot, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(cardRoot)
            val prevFocusListener = cardRoot.onFocusChangeListener
            cardRoot.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                prevFocusListener?.onFocusChange(v, hasFocus)
                if (hasFocus) {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        onMediaFocused?.invoke(pos)
                    }
                }
            }
            cardRoot.isFocusable = true
            cardRoot.isClickable = true
            cardRoot.isLongClickable = true

            cardRoot.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onMediaClick(item, pos)
            }
            ivFavStar.setOnClickListener { toggleFav() }
            cardRoot.setOnLongClickListener {
                toggleFav()
                true
            }
            cardRoot.setOnKeyListener { v, keyCode, event ->
                FocusUtils.handleDpadPress(v, keyCode, event, pressFactor = 0.96f, restingScale = 1.0f)
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) event.startTracking()
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        toggleFav()
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        private fun toggleFav() {
            val item = boundItem ?: return
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onMediaLongClick(item, pos)
            }
        }

        fun bind(item: StalkerMediaItem) {
            boundItem = item
            if (lastBoundName != item.name) {
                lastBoundName = item.name
                ArabicTypography.setText(tvTitle, item.name, bold = true)
            }

            val badgeText = when (item.kind) {
                StalkerItemKind.FOLDER -> "FOLDER"
                StalkerItemKind.SHOW -> "SHOW"
                StalkerItemKind.EPISODE -> "EP ${item.seriesNumber.coerceAtLeast(1)}"
                else -> {
                    if (item.year.isNotBlank() && item.rating.isNotBlank()) {
                        "${item.year} • ${item.rating}"
                    } else if (item.year.isNotBlank()) {
                        item.year
                    } else {
                        item.rating
                    }
                }
            }
            if (lastBadgeText != badgeText) {
                lastBadgeText = badgeText
                if (badgeText.isNotBlank()) {
                    tvBadge.text = badgeText
                    tvBadge.visibility = View.VISIBLE
                } else {
                    tvBadge.visibility = View.GONE
                }
            }

            TvImageLoader.get(itemView.context).loadPoster(
                ivPoster,
                item.logoUrl,
                imageHeaders,
                persistInStorage = item.isFavorite
            )
            bindFavorite(item, animate = false)
        }

        fun bindFavorite(item: StalkerMediaItem, animate: Boolean) {
            boundItem = item
            val hideStars = hideFavoriteStars
            if (!animate && lastBoundFav == item.isFavorite && lastBoundHideStars == hideStars) return
            lastBoundFav = item.isFavorite
            lastBoundHideStars = hideStars
            if (item.isFavorite) {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel_fav)
                if (!hideStars) {
                    ivFavStar.setImageResource(R.drawable.ic_star_filled)
                    ivFavStar.visibility = View.VISIBLE
                    if (animate) FocusUtils.animateFavoriteStar(ivFavStar)
                } else {
                    ivFavStar.visibility = View.GONE
                }
            } else {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel)
                ivFavStar.setImageResource(R.drawable.ic_star_outline)
                ivFavStar.visibility = View.GONE
            }
        }

        fun recycle() {
            boundItem = null
            TvImageLoader.get(itemView.context).clear(ivPoster)
        }
    }
}
