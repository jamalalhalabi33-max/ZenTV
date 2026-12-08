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
import com.example.ui.util.FocusUtils

class PlaylistAdapter(
    private val onPlaylistClick: (Playlist) -> Unit,
    private val onPlaylistDelete: (Playlist) -> Unit,
    private val onPlaylistRename: (Playlist) -> Unit
) : ListAdapter<Playlist, PlaylistAdapter.PlaylistViewHolder>(PLAYLIST_DIFF) {

    companion object {
        private val PLAYLIST_DIFF = object : DiffUtil.ItemCallback<Playlist>() {
            override fun areItemsTheSame(oldItem: Playlist, newItem: Playlist): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: Playlist, newItem: Playlist): Boolean =
                oldItem == newItem
        }
    }

    fun findPositionByPlaylistId(playlistId: String): Int {
        return currentList.indexOfFirst { it.id == playlistId }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PlaylistViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_playlist_card, parent, false)
        return PlaylistViewHolder(view)
    }

    override fun onBindViewHolder(holder: PlaylistViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class PlaylistViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvName: TextView = itemView.findViewById(R.id.tv_playlist_name)
        private val tvSub: TextView = itemView.findViewById(R.id.tv_playlist_sub)
        private val tvCount: TextView = itemView.findViewById(R.id.tv_playlist_count)
        private val btnDelete: ImageButton = itemView.findViewById(R.id.btn_delete_playlist)

        private var boundPlaylist: Playlist? = null

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
            FocusUtils.applyFocusHighlight(btnDelete, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(btnDelete)

            itemView.setOnClickListener {
                boundPlaylist?.let(onPlaylistClick)
            }

            itemView.setOnLongClickListener {
                boundPlaylist?.let(onPlaylistRename)
                true
            }

            itemView.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0) event.startTracking()
                    } else if (event.action == KeyEvent.ACTION_UP && event.isLongPress) {
                        boundPlaylist?.let(onPlaylistRename)
                        return@setOnKeyListener true
                    }
                }
                false
            }

            btnDelete.setOnClickListener {
                boundPlaylist?.let(onPlaylistDelete)
            }
        }

        fun bind(playlist: Playlist) {
            boundPlaylist = playlist
            com.example.ui.util.ArabicTypography.setText(tvName, playlist.name, bold = true)
            tvSub.text = "${playlist.sourceType} • Hold OK to rename"
            tvCount.text = "${playlist.channelCount} CH"
        }
    }
}
