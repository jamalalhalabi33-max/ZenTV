package com.example.ui.adapter

import android.graphics.PorterDuff
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.image.TvImageLoader
import com.example.data.model.Channel
import com.example.data.model.FavoriteCategory
import com.example.data.stalker.StalkerFavorite
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaType
import com.example.ui.FavoriteCategoryPalette
import com.example.ui.util.ArabicTypography
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion

sealed class FavoriteListItem {
    abstract val stableId: String

    data class Header(val title: String, val count: Int) : FavoriteListItem() {
        override val stableId: String = "header_$title"
    }

    data class CategoryItem(
        val category: FavoriteCategory,
        val displayTitle: String
    ) : FavoriteListItem() {
        override val stableId: String = "cat_${category.id}"
    }

    data class ChannelItem(val channel: Channel) : FavoriteListItem() {
        override val stableId: String = "ch_${channel.id}"
    }

    data class StalkerCategoryOrFolder(val favorite: StalkerFavorite) : FavoriteListItem() {
        override val stableId: String = "stk_cat_${favorite.id}"
    }

    data class StalkerChannelItem(
        val favorite: StalkerFavorite,
        val headers: Map<String, String>
    ) : FavoriteListItem() {
        override val stableId: String = "stk_ch_${favorite.id}"
    }

    data class StalkerMediaPosterItem(
        val favorite: StalkerFavorite,
        val headers: Map<String, String>
    ) : FavoriteListItem() {
        override val stableId: String = "stk_media_${favorite.id}"
    }

    data class SectionGap(val key: String) : FavoriteListItem() {
        override val stableId: String = "gap_$key"
    }
}

class FavoritesAdapter(
    private val onCategoryClick: (FavoriteCategory) -> Unit,
    private val onCategoryLongClick: (FavoriteCategory) -> Unit,
    private val onChannelClick: (Channel, Int) -> Unit,
    private val onChannelToggleFavorite: (Channel, Int) -> Unit,
    private val onStalkerFavoriteClick: (StalkerFavorite, Int) -> Unit = { _, _ -> },
    private val onStalkerFavoriteRemove: (StalkerFavorite, Int) -> Unit = { _, _ -> },
    private val onChannelLongClick: (Channel, Int) -> Unit = { ch, pos -> onChannelToggleFavorite(ch, pos) },
    private val onStalkerFavoriteLongClick: (StalkerFavorite, Int) -> Unit = { fav, pos -> onStalkerFavoriteRemove(fav, pos) }
) : ListAdapter<FavoriteListItem, RecyclerView.ViewHolder>(DIFF) {

    @Volatile
    private var isFastScrolling: Boolean = false

    fun setScrolling(fastFling: Boolean) {
        isFastScrolling = fastFling
    }

    companion object {
        const val VIEW_TYPE_HEADER = 0
        const val VIEW_TYPE_CATEGORY = 1
        const val VIEW_TYPE_CHANNEL = 2
        const val VIEW_TYPE_STALKER_POSTER = 3
        const val VIEW_TYPE_SECTION_GAP = 4

        private val DIFF = object : DiffUtil.ItemCallback<FavoriteListItem>() {
            override fun areItemsTheSame(oldItem: FavoriteListItem, newItem: FavoriteListItem): Boolean =
                oldItem.stableId == newItem.stableId

            override fun areContentsTheSame(oldItem: FavoriteListItem, newItem: FavoriteListItem): Boolean =
                oldItem == newItem
        }
    }

    fun findPositionByChannelId(channelId: String): Int {
        for (i in 0 until itemCount) {
            val item = getItem(i)
            if (item is FavoriteListItem.ChannelItem && item.channel.id == channelId) {
                return i
            }
        }
        return RecyclerView.NO_POSITION
    }

    fun findPositionByFavoriteCategoryId(categoryId: String): Int {
        for (i in 0 until itemCount) {
            val item = getItem(i)
            if (item is FavoriteListItem.CategoryItem && item.category.id == categoryId) {
                return i
            }
        }
        return RecyclerView.NO_POSITION
    }

    fun findPositionByStalkerFavoriteId(favId: String): Int {
        for (i in 0 until itemCount) {
            when (val item = getItem(i)) {
                is FavoriteListItem.StalkerChannelItem -> if (item.favorite.id == favId) return i
                is FavoriteListItem.StalkerMediaPosterItem -> if (item.favorite.id == favId) return i
                is FavoriteListItem.StalkerCategoryOrFolder -> if (item.favorite.id == favId) return i
                else -> {}
            }
        }
        return RecyclerView.NO_POSITION
    }

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is FavoriteListItem.Header -> VIEW_TYPE_HEADER
            is FavoriteListItem.CategoryItem -> VIEW_TYPE_CATEGORY
            is FavoriteListItem.StalkerCategoryOrFolder -> VIEW_TYPE_CATEGORY
            is FavoriteListItem.ChannelItem -> VIEW_TYPE_CHANNEL
            is FavoriteListItem.StalkerChannelItem -> VIEW_TYPE_CHANNEL
            is FavoriteListItem.StalkerMediaPosterItem -> VIEW_TYPE_STALKER_POSTER
            is FavoriteListItem.SectionGap -> VIEW_TYPE_SECTION_GAP
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_HEADER -> HeaderViewHolder(
                inflater.inflate(R.layout.item_favorites_header, parent, false)
            )
            VIEW_TYPE_SECTION_GAP -> SectionGapViewHolder(
                View(parent.context).apply {
                    val gapPx = (10f * parent.resources.displayMetrics.density).toInt().coerceAtLeast(1)
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        gapPx
                    )
                    isFocusable = false
                    isFocusableInTouchMode = false
                    isClickable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            )
            VIEW_TYPE_CATEGORY -> FavCategoryViewHolder(
                inflater.inflate(R.layout.item_favorite_category_card, parent, false)
            )
            VIEW_TYPE_STALKER_POSTER -> FavStalkerPosterViewHolder(
                inflater.inflate(R.layout.item_stalker_media_card, parent, false)
            )
            else -> FavChannelViewHolder(
                inflater.inflate(R.layout.item_favorite_channel_card, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is FavoriteListItem.Header -> (holder as HeaderViewHolder).bind(item)
            is FavoriteListItem.SectionGap -> Unit
            is FavoriteListItem.CategoryItem -> (holder as FavCategoryViewHolder).bind(item)
            is FavoriteListItem.StalkerCategoryOrFolder -> (holder as FavCategoryViewHolder).bindStalker(item.favorite)
            is FavoriteListItem.ChannelItem -> {
                (holder as FavChannelViewHolder).bind(item.channel)
                if (!isFastScrolling) {
                    val maxLookahead = minOf(itemCount - 1, position + 3)
                    if (position + 1 <= maxLookahead) {
                        val loader = TvImageLoader.get(holder.itemView.context)
                        for (idx in (position + 1)..maxLookahead) {
                            val next = getItem(idx)
                            if (next is FavoriteListItem.ChannelItem) {
                                loader.cacheFavoriteLogo(holder.itemView.context, next.channel.logoUrl)
                            }
                        }
                    }
                }
            }
            is FavoriteListItem.StalkerChannelItem -> (holder as FavChannelViewHolder).bindStalker(item)
            is FavoriteListItem.StalkerMediaPosterItem -> (holder as FavStalkerPosterViewHolder).bind(item)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        FocusUtils.clearAnimations(holder.itemView)
        when (holder) {
            is FavCategoryViewHolder -> holder.recycle()
            is FavChannelViewHolder -> holder.recycle()
            is FavStalkerPosterViewHolder -> holder.recycle()
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is FavCategoryViewHolder) {
            holder.ensureConsistentBarSize()
            holder.syncScaleToFocus()
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        super.onViewDetachedFromWindow(holder)
        FocusUtils.clearAnimations(holder.itemView)
        if (holder is FavCategoryViewHolder) {
            holder.resetScaleImmediate()
        }
    }

    /**
     * Immediately clears any interrupted press-squish animation on visible favorite category bars
     * and snaps each bar to its exact resting scale (1.0f on mobile / unfocused TV, 1.015f on focused TV).
     */
    fun resetVisibleCategoryBarScales(recyclerView: RecyclerView?) {
        if (recyclerView == null) return
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val vh = recyclerView.getChildViewHolder(child)
            if (vh is FavCategoryViewHolder) {
                vh.itemView.isPressed = false
                vh.syncScaleToFocus(forceSnap = true)
            }
        }
    }

    class SectionGapViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView)

    class HeaderViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvTitle: TextView = itemView.findViewById(R.id.tv_favorites_section_title)
        private val tvCount: TextView = itemView.findViewById(R.id.tv_favorites_section_count)
        private var lastBoundTitle: String? = null

        init {
            tvCount.visibility = View.GONE
        }

        fun bind(item: FavoriteListItem.Header) {
            if (lastBoundTitle != item.title) {
                lastBoundTitle = item.title
                ArabicTypography.setText(tvTitle, item.title, bold = true)
            }
        }
    }

    inner class FavCategoryViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvName: TextView = itemView.findViewById(R.id.tv_category_name)
        private val ivIcon: ImageView? = itemView.findViewById(R.id.iv_category_icon)
        private val ivFavStar: ImageView? = itemView.findViewById(R.id.iv_category_fav_star)
        private val tvCount: TextView? = itemView.findViewById(R.id.tv_category_count)
        private val defaultTitleColor = ContextCompat.getColor(itemView.context, R.color.zen_text_primary)

        private val cardPadStart = itemView.paddingStart
        private val cardPadTop = itemView.paddingTop
        private val cardPadEnd = itemView.paddingEnd
        private val cardPadBottom = itemView.paddingBottom

        private var boundCategory: FavoriteCategory? = null
        private var boundStalkerFav: StalkerFavorite? = null
        private var lastBoundName: String? = null
        private var lastVisualSignature: String? = null

        init {
            val isTv = MobileScreenHelper.isTelevisionDevice(itemView.context)
            FocusUtils.applyFocusHighlight(
                itemView,
                scale = if (isTv) 1.015f else 1.0f,
                elevationDp = if (isTv) 10f else 0f,
                duration = 150L
            )
            FocusUtils.applyPressFeedback(itemView)
            itemView.isLongClickable = true

            ivIcon?.visibility = View.GONE
            ivFavStar?.visibility = View.GONE
            tvCount?.visibility = View.GONE

            itemView.setOnClickListener {
                // Immediately recover from press squish before opening a category or PIN dialog
                // can hide the RecyclerView (View.GONE) or steal the remaining key/touch animation.
                itemView.isPressed = false
                syncScaleToFocus(forceSnap = true)
                val pos = bindingAdapterPosition
                boundCategory?.let(onCategoryClick)
                boundStalkerFav?.let { fav ->
                    if (pos != RecyclerView.NO_POSITION) onStalkerFavoriteClick(fav, pos)
                }
            }

            itemView.setOnLongClickListener {
                triggerLongClickMenu()
                true
            }

            itemView.setOnKeyListener { v, keyCode, event ->
                FocusUtils.handleDpadPress(
                    v, keyCode, event,
                    pressFactor = 0.96f,
                    restingScale = if (isTv) 1.015f else 1.0f
                )
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) event.startTracking()
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        triggerLongClickMenu()
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        private fun triggerLongClickMenu() {
            boundCategory?.let(onCategoryLongClick)
            val pos = bindingAdapterPosition
            boundStalkerFav?.let { fav ->
                if (pos != RecyclerView.NO_POSITION) onStalkerFavoriteLongClick(fav, pos)
            }
        }

        private fun applyPalette(
            colorKey: String?,
            isAllChannels: Boolean
        ) {
            val preset = FavoriteCategoryPalette.resolve(colorKey)
            val sig = "${preset.key ?: "_def_"}:$isAllChannels"
            if (lastVisualSignature == sig) return
            lastVisualSignature = sig

            itemView.background = FavoriteCategoryPalette.createCardBackground(itemView.context, preset)
            itemView.setPaddingRelative(cardPadStart, cardPadTop, cardPadEnd, cardPadBottom)
            itemView.invalidateOutline()
            tvName.setTextColor(if (preset.isDefault) defaultTitleColor else preset.titleTextColor)
        }

        private val fixedBarHeightPx = (76f * itemView.resources.displayMetrics.density).toInt().coerceAtLeast(1)

        fun ensureConsistentBarSize() {
            val lp = itemView.layoutParams ?: return
            var changed = false
            if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                changed = true
            }
            if (lp.height != fixedBarHeightPx) {
                lp.height = fixedBarHeightPx
                changed = true
            }
            if (changed) {
                itemView.layoutParams = lp
            }
        }

        fun syncScaleToFocus(forceSnap: Boolean = false) {
            val isTv = MobileScreenHelper.isTelevisionDevice(itemView.context)
            val focused = itemView.hasFocus()
            val targetCard = if (isTv && focused) 1.015f else 1.0f
            val isShrunk = itemView.scaleX < 0.999f || itemView.scaleY < 0.999f
            val needsSnap = forceSnap || isShrunk ||
                (!focused && (itemView.scaleX != targetCard || itemView.scaleY != targetCard))
            if (needsSnap) {
                ZenMotion.cancelViewZeroScale(itemView)
                itemView.animate().cancel()
                itemView.scaleX = targetCard
                itemView.scaleY = targetCard
                if (!focused && itemView.translationZ != 0f) {
                    itemView.translationZ = 0f
                }
            }
            if (tvName.scaleX != 1.0f || tvName.scaleY != 1.0f) {
                tvName.animate().cancel()
                tvName.scaleX = 1.0f
                tvName.scaleY = 1.0f
            }
        }

        fun resetScaleImmediate() {
            itemView.isPressed = false
            ZenMotion.cancelViewZeroScale(itemView)
            itemView.animate().cancel()
            itemView.scaleX = 1.0f
            itemView.scaleY = 1.0f
            itemView.translationZ = 0f
            tvName.animate().cancel()
            tvName.scaleX = 1.0f
            tvName.scaleY = 1.0f
        }

        fun bind(item: FavoriteListItem.CategoryItem) {
            ensureConsistentBarSize()
            boundStalkerFav = null
            val cat = item.category
            boundCategory = cat
            if (lastBoundName != item.displayTitle) {
                lastBoundName = item.displayTitle
                ArabicTypography.setText(tvName, item.displayTitle, bold = true)
            }
            applyPalette(cat.colorKey, cat.isAllChannels)
            syncScaleToFocus()
        }

        fun bindStalker(fav: StalkerFavorite) {
            ensureConsistentBarSize()
            boundCategory = null
            boundStalkerFav = fav
            if (lastBoundName != fav.name) {
                lastBoundName = fav.name
                ArabicTypography.setText(tvName, fav.name, bold = true)
            }
            applyPalette(fav.colorKey, isAllChannels = false)
            syncScaleToFocus()
        }

        fun recycle() {
            boundCategory = null
            boundStalkerFav = null
            lastBoundName = null
            lastVisualSignature = null
            resetScaleImmediate()
        }
    }

    inner class FavChannelViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.channel_card_root)
        private val ivLogo: ImageView = itemView.findViewById(R.id.iv_channel_logo)
        private val tvName: TextView = itemView.findViewById(R.id.tv_channel_name)
        private val ivFavStar: ImageView = itemView.findViewById(R.id.iv_fav_star)

        private var boundChannel: Channel? = null
        private var boundStalkerFav: StalkerFavorite? = null
        private var lastBoundFavorite: Boolean? = null
        private var lastBoundName: String? = null
        private var lastBoundLogoUrl: String? = null
        private var lastBoundHeaders: Map<String, String>? = null

        init {
            val isTv = MobileScreenHelper.isTelevisionDevice(cardRoot.context)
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
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                boundChannel?.let { onChannelClick(it, pos) }
                boundStalkerFav?.let { onStalkerFavoriteClick(it, pos) }
            }

            ivFavStar.setOnClickListener { triggerRemove() }

            cardRoot.setOnLongClickListener {
                triggerLongClickMenu()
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
                        triggerLongClickMenu()
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        private fun triggerLongClickMenu() {
            val pos = bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) return
            boundChannel?.let { ch -> onChannelLongClick(ch, pos) }
            boundStalkerFav?.let { fav -> onStalkerFavoriteLongClick(fav, pos) }
        }

        private fun triggerRemove() {
            val pos = bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) return
            boundChannel?.let { ch ->
                FocusUtils.animateFavoriteStar(ivFavStar)
                onChannelToggleFavorite(ch, pos)
            }
            boundStalkerFav?.let { fav ->
                FocusUtils.animateFavoriteStar(ivFavStar)
                onStalkerFavoriteRemove(fav, pos)
            }
        }

        fun bind(channel: Channel) {
            boundStalkerFav = null
            boundChannel = channel
            if (lastBoundName != channel.name) {
                lastBoundName = channel.name
                ArabicTypography.setText(tvName, channel.name, bold = true)
            }
            applyFavoriteChrome(channel.isFavorite)
            if (lastBoundLogoUrl != channel.logoUrl || lastBoundHeaders != null) {
                lastBoundLogoUrl = channel.logoUrl
                lastBoundHeaders = null
                TvImageLoader.get(itemView.context).load(ivLogo, channel.logoUrl, persistInStorage = true)
            }
        }

        fun bindStalker(item: FavoriteListItem.StalkerChannelItem) {
            boundChannel = null
            boundStalkerFav = item.favorite
            if (lastBoundName != item.favorite.name) {
                lastBoundName = item.favorite.name
                ArabicTypography.setText(tvName, item.favorite.name, bold = true)
            }
            applyFavoriteChrome(true)
            if (lastBoundLogoUrl != item.favorite.logoUrl || lastBoundHeaders != item.headers) {
                lastBoundLogoUrl = item.favorite.logoUrl
                lastBoundHeaders = item.headers
                TvImageLoader.get(itemView.context).loadPoster(ivLogo, item.favorite.logoUrl, item.headers, persistInStorage = true)
            }
        }

        private fun applyFavoriteChrome(isFav: Boolean) {
            if (lastBoundFavorite == isFav) return
            lastBoundFavorite = isFav
            if (isFav) {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel_fav)
            } else {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel)
            }
            ivFavStar.visibility = View.GONE
        }

        fun recycle() {
            boundChannel = null
            boundStalkerFav = null
            lastBoundLogoUrl = null
            lastBoundHeaders = null
            TvImageLoader.get(itemView.context).clear(ivLogo)
        }
    }

    inner class FavStalkerPosterViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.stalker_media_card_root)
        private val ivPoster: ImageView = itemView.findViewById(R.id.iv_media_poster)
        private val tvBadge: TextView = itemView.findViewById(R.id.tv_media_badge)
        private val tvTitle: TextView = itemView.findViewById(R.id.tv_media_title)
        private val ivFavStar: ImageView = itemView.findViewById(R.id.iv_media_fav_star)
        private var boundStalkerFav: StalkerFavorite? = null
        private var lastBadgeText: String? = null
        private var lastBoundName: String? = null
        private var lastBoundLogoUrl: String? = null
        private var lastBoundHeaders: Map<String, String>? = null
        private var chromeInitialized = false

        init {
            val isTv = MobileScreenHelper.isTelevisionDevice(cardRoot.context)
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
                val fav = boundStalkerFav ?: return@setOnClickListener
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onStalkerFavoriteClick(fav, pos)
            }
            ivFavStar.setOnClickListener { triggerRemove() }
            cardRoot.setOnLongClickListener {
                triggerRemove()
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
                        triggerRemove()
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        private fun triggerRemove() {
            val fav = boundStalkerFav ?: return
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                FocusUtils.animateFavoriteStar(ivFavStar)
                onStalkerFavoriteRemove(fav, pos)
            }
        }

        fun bind(item: FavoriteListItem.StalkerMediaPosterItem) {
            val fav = item.favorite
            boundStalkerFav = fav
            if (lastBoundName != fav.name) {
                lastBoundName = fav.name
                ArabicTypography.setText(tvTitle, fav.name, bold = true)
            }
            val badgeText = when (fav.itemKind) {
                StalkerItemKind.SHOW -> "SHOW"
                StalkerItemKind.MOVIE -> "MOVIE"
                StalkerItemKind.EPISODE -> "EP ${fav.seriesNumber.coerceAtLeast(1)}"
                else -> fav.mediaType.label.uppercase()
            }
            if (lastBadgeText != badgeText) {
                lastBadgeText = badgeText
                tvBadge.text = badgeText
            }
            if (!chromeInitialized) {
                chromeInitialized = true
                tvBadge.visibility = View.VISIBLE
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel_fav)
                ivFavStar.visibility = View.GONE
            }
            if (lastBoundLogoUrl != fav.logoUrl || lastBoundHeaders != item.headers) {
                lastBoundLogoUrl = fav.logoUrl
                lastBoundHeaders = item.headers
                TvImageLoader.get(itemView.context).loadPoster(ivPoster, fav.logoUrl, item.headers, persistInStorage = true)
            }
        }

        fun recycle() {
            boundStalkerFav = null
            lastBoundLogoUrl = null
            lastBoundHeaders = null
            TvImageLoader.get(itemView.context).clear(ivPoster)
        }
    }
}
