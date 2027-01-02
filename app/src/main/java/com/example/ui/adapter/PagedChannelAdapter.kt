package com.example.ui.adapter

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.model.Channel
import com.example.ui.util.FocusUtils

/**
 * Ultra-lightweight Paging 3 adapter built for 1,000,000+ channels.
 * Renders pure centered text cards with zero logo decoding/network overhead.
 */
class PagedChannelAdapter(
    private val onChannelClick: (Channel, Int) -> Unit,
    private val onChannelToggleFavorite: (Channel, Int) -> Unit
) : PagingDataAdapter<Channel, PagedChannelAdapter.ChannelViewHolder>(CHANNEL_DIFF) {

    companion object {
        const val VIEW_TYPE_PAGED_CHANNEL = 101
        const val PAYLOAD_FAVORITE = "payload_favorite"

        val CHANNEL_DIFF = object : DiffUtil.ItemCallback<Channel>() {
            override fun areItemsTheSame(oldItem: Channel, newItem: Channel): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: Channel, newItem: Channel): Boolean =
                oldItem.id == newItem.id &&
                    oldItem.name == newItem.name &&
                    oldItem.isFavorite == newItem.isFavorite &&
                    oldItem.sortOrder == newItem.sortOrder

            override fun getChangePayload(oldItem: Channel, newItem: Channel): Any? {
                if (oldItem.isFavorite != newItem.isFavorite &&
                    oldItem.name == newItem.name &&
                    oldItem.sortOrder == newItem.sortOrder
                ) {
                    return PAYLOAD_FAVORITE
                }
                return super.getChangePayload(oldItem, newItem)
            }
        }
    }

    private val favoriteOverrides = HashMap<String, Boolean>()

    fun clearOverrides() {
        favoriteOverrides.clear()
    }

    fun findPositionByChannelId(channelId: String): Int {
        for (i in 0 until itemCount) {
            if (peek(i)?.id == channelId) return i
        }
        return RecyclerView.NO_POSITION
    }

    fun updateFavorite(position: Int, channelId: String, isFav: Boolean) {
        favoriteOverrides[channelId] = isFav
        if (position in 0 until itemCount) {
            peek(position)?.isFavorite = isFav
            notifyItemChanged(position, PAYLOAD_FAVORITE)
        }
    }

    override fun getItemViewType(position: Int): Int = VIEW_TYPE_PAGED_CHANNEL

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_channel_row, parent, false)
        return ChannelViewHolder(view)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        val channel = getItem(position) ?: return
        val effectiveFav = favoriteOverrides[channel.id] ?: channel.isFavorite
        channel.isFavorite = effectiveFav
        holder.bind(channel)
    }

    override fun onBindViewHolder(
        holder: ChannelViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_FAVORITE)) {
            val channel = getItem(position) ?: return
            val effectiveFav = favoriteOverrides[channel.id] ?: channel.isFavorite
            channel.isFavorite = effectiveFav
            holder.bindFavoriteState(effectiveFav)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: ChannelViewHolder) {
        super.onViewRecycled(holder)
        holder.recycle()
    }

    inner class ChannelViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.channel_card_root)
        private val tvName: TextView = itemView.findViewById(R.id.tv_channel_name)
        private val ivFavStar: ImageView = itemView.findViewById(R.id.iv_fav_star)

        private var boundChannel: Channel? = null
        private var lastBoundFavorite: Boolean? = null
        private var lastBoundName: String? = null

        init {
            FocusUtils.applyFocusHighlight(cardRoot, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(cardRoot)
            cardRoot.isFocusable = true
            cardRoot.isClickable = true
            cardRoot.isLongClickable = true

            cardRoot.setOnClickListener {
                val ch = boundChannel ?: return@setOnClickListener
                onChannelClick(ch, bindingAdapterPosition)
            }

            ivFavStar.setOnClickListener {
                val ch = boundChannel ?: return@setOnClickListener
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    FocusUtils.animateFavoriteStar(ivFavStar)
                    onChannelToggleFavorite(ch, pos)
                }
            }

            cardRoot.setOnLongClickListener {
                val ch = boundChannel ?: return@setOnLongClickListener true
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    FocusUtils.animateFavoriteStar(ivFavStar)
                    onChannelToggleFavorite(ch, pos)
                }
                true
            }

            cardRoot.setOnKeyListener { v, keyCode, event ->
                FocusUtils.handleDpadPress(v, keyCode, event, pressFactor = 0.96f, restingScale = 1.0f)
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) {
                            event.startTracking()
                        }
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        val ch = boundChannel ?: return@setOnKeyListener true
                        val pos = bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            FocusUtils.animateFavoriteStar(ivFavStar)
                            onChannelToggleFavorite(ch, pos)
                        }
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        fun bind(channel: Channel) {
            boundChannel = channel
            if (lastBoundName != channel.name) {
                lastBoundName = channel.name
                com.example.ui.util.ArabicTypography.setText(tvName, channel.name, bold = true)
            }
            bindFavoriteState(channel.isFavorite)
        }

        fun bindFavoriteState(isFavorite: Boolean) {
            if (lastBoundFavorite == isFavorite) return
            lastBoundFavorite = isFavorite
            if (isFavorite) {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel_fav)
                ivFavStar.setImageResource(R.drawable.ic_star_filled)
                ivFavStar.visibility = View.VISIBLE
            } else {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel)
                ivFavStar.visibility = View.GONE
            }
        }

        fun recycle() {
            boundChannel = null
        }
    }
}
