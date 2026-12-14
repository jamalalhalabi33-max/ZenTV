package com.example.ui.adapter

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.model.Playlist
import com.example.data.stalker.StalkerPortal
import com.example.ui.util.FocusUtils

sealed class HomeSourceItem {
    abstract val itemId: String

    data class M3uItem(val playlist: Playlist) : HomeSourceItem() {
        override val itemId: String get() = "m3u:${playlist.id}"
    }

    data class StalkerItem(val portal: StalkerPortal) : HomeSourceItem() {
        override val itemId: String get() = "stalker:${portal.id}"
    }
}

class HomeSourceAdapter(
    private val onM3uClick: (Playlist) -> Unit,
    private val onM3uDelete: (Playlist) -> Unit,
    private val onM3uRename: (Playlist) -> Unit,
    private val onStalkerClick: (StalkerPortal) -> Unit,
    private val onStalkerDelete: (StalkerPortal) -> Unit,
    private val onStalkerRename: (StalkerPortal) -> Unit
) : ListAdapter<HomeSourceItem, RecyclerView.ViewHolder>(SOURCE_DIFF) {

    companion object {
        const val VIEW_TYPE_M3U = 0
        const val VIEW_TYPE_STALKER = 1

        private val SOURCE_DIFF = object : DiffUtil.ItemCallback<HomeSourceItem>() {
            override fun areItemsTheSame(oldItem: HomeSourceItem, newItem: HomeSourceItem): Boolean =
                oldItem.itemId == newItem.itemId

            override fun areContentsTheSame(oldItem: HomeSourceItem, newItem: HomeSourceItem): Boolean =
                oldItem == newItem
        }
    }

    fun findPositionBySourceId(rawId: String): Int {
        return currentList.indexOfFirst { item ->
            when (item) {
                is HomeSourceItem.M3uItem -> item.playlist.id == rawId || item.itemId == rawId
                is HomeSourceItem.StalkerItem -> item.portal.id == rawId || item.itemId == rawId
            }
        }
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is HomeSourceItem.M3uItem -> VIEW_TYPE_M3U
        is HomeSourceItem.StalkerItem -> VIEW_TYPE_STALKER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_STALKER -> StalkerPortalViewHolder(
                inflater.inflate(R.layout.item_stalker_portal_card, parent, false)
            )
            else -> M3uPlaylistViewHolder(
                inflater.inflate(R.layout.item_playlist_card, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is HomeSourceItem.M3uItem -> (holder as M3uPlaylistViewHolder).bind(item.playlist)
            is HomeSourceItem.StalkerItem -> (holder as StalkerPortalViewHolder).bind(item.portal)
        }
    }

    inner class M3uPlaylistViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvName: TextView = itemView.findViewById(R.id.tv_playlist_name)
        private val tvSub: TextView = itemView.findViewById(R.id.tv_playlist_sub)
        private val tvCount: TextView = itemView.findViewById(R.id.tv_playlist_count)
        private val btnDelete: ImageButton = itemView.findViewById(R.id.btn_delete_playlist)
        private var boundPlaylist: Playlist? = null
        private var lastBoundName: String? = null
        private var lastBoundType: String? = null
        private var lastBoundCount: Int = -1

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
            FocusUtils.applyFocusHighlight(btnDelete, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(btnDelete)

            itemView.setOnClickListener { boundPlaylist?.let(onM3uClick) }
            itemView.setOnLongClickListener {
                boundPlaylist?.let(onM3uRename)
                true
            }
            itemView.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) event.startTracking()
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        boundPlaylist?.let(onM3uRename)
                        return@setOnKeyListener true
                    }
                }
                false
            }
            btnDelete.setOnClickListener { boundPlaylist?.let(onM3uDelete) }
        }

        fun bind(playlist: Playlist) {
            boundPlaylist = playlist
            if (lastBoundName != playlist.name) {
                lastBoundName = playlist.name
                com.example.ui.util.ArabicTypography.setText(tvName, playlist.name, bold = true)
            }
            if (lastBoundType != playlist.sourceType) {
                lastBoundType = playlist.sourceType
                tvSub.text = "M3U ${playlist.sourceType} • Hold OK to rename"
            }
            if (lastBoundCount != playlist.channelCount) {
                lastBoundCount = playlist.channelCount
                tvCount.text = "${playlist.channelCount} CH"
            }
        }
    }

    inner class StalkerPortalViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvName: TextView = itemView.findViewById(R.id.tv_portal_name)
        private val btnDelete: ImageButton = itemView.findViewById(R.id.btn_delete_portal)
        private var boundPortal: StalkerPortal? = null
        private var lastBoundName: String? = null

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
            FocusUtils.applyFocusHighlight(btnDelete, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(btnDelete)
            itemView.isLongClickable = true

            itemView.setOnClickListener { boundPortal?.let(onStalkerClick) }
            btnDelete.setOnClickListener { boundPortal?.let(onStalkerDelete) }
            itemView.setOnLongClickListener {
                boundPortal?.let(onStalkerRename)
                true
            }
            itemView.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) event.startTracking()
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        boundPortal?.let(onStalkerRename)
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        fun bind(portal: StalkerPortal) {
            boundPortal = portal
            if (lastBoundName != portal.name) {
                lastBoundName = portal.name
                com.example.ui.util.ArabicTypography.setText(tvName, portal.name, bold = true)
            }
        }
    }
}
