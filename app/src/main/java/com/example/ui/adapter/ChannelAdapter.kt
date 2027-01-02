package com.example.ui.adapter

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.image.TvImageLoader
import com.example.data.model.Channel
import com.example.ui.util.FocusUtils

class ChannelAdapter(
    private val onChannelClick: (Channel) -> Unit,
    private val onChannelToggleFavorite: (Channel, Int) -> Unit,
    private val persistLogosInStorage: Boolean = false,
    private val hideFavoriteStars: Boolean = false
) : ListAdapter<Channel, ChannelAdapter.ChannelViewHolder>(PagedChannelAdapter.CHANNEL_DIFF) {

    companion object {
        const val VIEW_TYPE_FAV_CHANNEL_CARD = 202
    }

    override fun getItemViewType(position: Int): Int = VIEW_TYPE_FAV_CHANNEL_CARD

    fun updateFavorite(position: Int, isFav: Boolean) {
        if (position in 0 until itemCount) {
            getItem(position).isFavorite = isFav
            notifyItemChanged(position, PagedChannelAdapter.PAYLOAD_FAVORITE)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_favorite_channel_card, parent, false)
        return ChannelViewHolder(view)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(
        holder: ChannelViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PagedChannelAdapter.PAYLOAD_FAVORITE)) {
            holder.bindFavoriteState(getItem(position).isFavorite)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: ChannelViewHolder) {
        super.onViewRecycled(holder)
        FocusUtils.clearAnimations(holder.itemView)
        holder.recycle()
    }

    inner class ChannelViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.channel_card_root)
        private val ivLogo: ImageView = itemView.findViewById(R.id.iv_channel_logo)
        private val tvName: TextView = itemView.findViewById(R.id.tv_channel_name)
        private val ivFavStar: ImageView = itemView.findViewById(R.id.iv_fav_star)

        private var boundChannel: Channel? = null
        private var lastBoundFavorite: Boolean? = null
        private var lastBoundName: String? = null
        private var lastBoundLogoUrl: String? = null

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
                boundChannel?.let(onChannelClick)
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
                FocusUtils.handleDpadPress(
                    v, keyCode, event,
                    pressFactor = 0.96f,
                    restingScale = if (isTv) 1.03f else 1.0f
                )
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
            if (lastBoundLogoUrl != channel.logoUrl) {
                lastBoundLogoUrl = channel.logoUrl
                TvImageLoader.get(itemView.context).load(ivLogo, channel.logoUrl, persistInStorage = persistLogosInStorage)
            }
        }

        fun bindFavoriteState(isFavorite: Boolean) {
            if (lastBoundFavorite == isFavorite) return
            lastBoundFavorite = isFavorite
            if (isFavorite) {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel_fav)
                if (hideFavoriteStars) {
                    ivFavStar.visibility = View.GONE
                } else {
                    ivFavStar.setImageResource(R.drawable.ic_star_filled)
                    ivFavStar.visibility = View.VISIBLE
                }
            } else {
                cardRoot.setBackgroundResource(R.drawable.bg_card_channel)
                ivFavStar.setImageResource(R.drawable.ic_star_outline)
                ivFavStar.visibility = View.GONE
            }
        }

        fun recycle() {
            boundChannel = null
            lastBoundLogoUrl = null
            TvImageLoader.get(itemView.context).clear(ivLogo)
        }
    }
}
