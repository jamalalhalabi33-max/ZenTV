package com.example.ui.adapter

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.model.VideoPlayerApp
import com.example.data.search.SearchMatcher
import com.example.data.settings.LiveFrameMotionMode
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.StarterTab
import com.example.ui.util.FocusUtils

sealed class PlayerListRow {
    data class SectionHeader(@param:StringRes val titleRes: Int) : PlayerListRow()
    data class PlayerOption(val app: VideoPlayerApp) : PlayerListRow()
    data class LiveM3u8Setting(val enabled: Boolean) : PlayerListRow()
    data class FrameBlendingSetting(val enabled: Boolean) : PlayerListRow()
    data class FrameInterpolationSetting(val enabled: Boolean) : PlayerListRow()
    data class StarterTabSetting(val starterTab: StarterTab) : PlayerListRow()
    data class MatchSourceSetting(val mode: MatchSourceMode, val beinCategoryName: String) : PlayerListRow()
    data class GeminiApiKeySetting(val apiKey: String) : PlayerListRow()
}

class PlayerAdapter(
    private val onPlayerSelected: (VideoPlayerApp) -> Unit,
    private val onLiveM3u8Toggled: (Boolean) -> Unit = {},
    private val onLiveFrameMotionChanged: (LiveFrameMotionMode) -> Unit = {},
    private val onStarterTabClick: () -> Unit = {},
    private val onMatchSourceClick: () -> Unit = {},
    private val onGeminiApiKeyClick: () -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<PlayerListRow>()
    private var rawPlayers: List<VideoPlayerApp> = emptyList()
    private var selectedPackage: String? = null
    private var liveM3u8Enabled: Boolean = false
    private var motionMode: LiveFrameMotionMode = LiveFrameMotionMode.OFF
    private var starterTab: StarterTab = StarterTab.FAVORITES
    private var matchSourceMode: MatchSourceMode = MatchSourceMode.DEFAULT
    private var beinCategoryName: String = ""
    private var geminiApiKey: String = ""
    private var searchQuery: String = ""
    private var boundContext: Context? = null

    companion object {
        private const val VIEW_TYPE_PLAYER = 0
        private const val VIEW_TYPE_SETTING_M3U8 = 1
        private const val VIEW_TYPE_SETTING_GEMINI = 2
        private const val VIEW_TYPE_SETTING_FRAME_BLENDING = 3
        private const val VIEW_TYPE_SETTING_FRAME_INTERPOLATION = 4
        private const val VIEW_TYPE_SETTING_STARTER_TAB = 5
        private const val VIEW_TYPE_HEADER = 6
        private const val VIEW_TYPE_SETTING_MATCH_SOURCE = 7
    }

    fun isRowFocusable(position: Int): Boolean {
        return position in items.indices && items[position] !is PlayerListRow.SectionHeader
    }

    fun submitData(
        newList: List<VideoPlayerApp>,
        currentPrefPackage: String?,
        liveM3u8Enabled: Boolean = false,
        liveFrameMotionMode: LiveFrameMotionMode = LiveFrameMotionMode.OFF,
        starterTab: StarterTab = StarterTab.FAVORITES,
        matchSourceMode: MatchSourceMode = MatchSourceMode.DEFAULT,
        beinCategoryName: String = "",
        geminiApiKey: String = "",
        query: String = searchQuery
    ) {
        this.rawPlayers = newList
        this.selectedPackage = currentPrefPackage
        this.liveM3u8Enabled = liveM3u8Enabled
        this.motionMode = liveFrameMotionMode
        this.starterTab = starterTab
        this.matchSourceMode = matchSourceMode
        this.beinCategoryName = beinCategoryName
        this.geminiApiKey = geminiApiKey
        this.searchQuery = query.trim()
        rebuildVisibleItems(boundContext)
        notifyDataSetChanged()
    }

    fun applyFilter(context: Context, query: String): Int {
        boundContext = context.applicationContext
        val clean = query.trim()
        if (clean == searchQuery && items.isNotEmpty()) return items.size
        searchQuery = clean
        rebuildVisibleItems(context)
        notifyDataSetChanged()
        return items.size
    }

    private fun rebuildVisibleItems(context: Context?) {
        items.clear()
        val prepared = if (context != null) SearchMatcher.prepare(searchQuery) else null

        val matchingPlayers = if (prepared == null) {
            rawPlayers
        } else {
            SearchMatcher.filterAndRank(rawPlayers, searchQuery) { it.label }
        }
        if (matchingPlayers.isNotEmpty()) {
            items.add(PlayerListRow.SectionHeader(R.string.settings_section_playback))
            for (app in matchingPlayers) {
                items.add(PlayerListRow.PlayerOption(app))
            }
        }

        val motionRows = ArrayList<PlayerListRow>(3)
        if (prepared == null || context == null ||
            prepared.matches(context.getString(R.string.setting_live_m3u8_title))
        ) {
            motionRows.add(PlayerListRow.LiveM3u8Setting(liveM3u8Enabled))
        }
        if (prepared == null || context == null ||
            prepared.matches(context.getString(R.string.setting_frame_blending_title))
        ) {
            motionRows.add(
                PlayerListRow.FrameBlendingSetting(
                    motionMode == LiveFrameMotionMode.FRAME_BLENDING
                )
            )
        }
        if (prepared == null || context == null ||
            prepared.matches(context.getString(R.string.setting_frame_interpolation_title))
        ) {
            motionRows.add(
                PlayerListRow.FrameInterpolationSetting(
                    motionMode == LiveFrameMotionMode.FRAME_INTERPOLATION_60FPS
                )
            )
        }
        if (motionRows.isNotEmpty()) {
            items.add(PlayerListRow.SectionHeader(R.string.settings_section_motion))
            items.addAll(motionRows)
        }

        val generalRows = ArrayList<PlayerListRow>(3)
        if (prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_starter_tab_title)} ${starterTab.getDisplayName(context)}"
            )
        ) {
            generalRows.add(PlayerListRow.StarterTabSetting(starterTab))
        }
        if (prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_matches_source_title)} ${matchSourceMode.getDisplayName(context)} $beinCategoryName"
            )
        ) {
            generalRows.add(PlayerListRow.MatchSourceSetting(matchSourceMode, beinCategoryName))
        }
        if (prepared == null || context == null ||
            prepared.matches(context.getString(R.string.setting_gemini_title))
        ) {
            generalRows.add(PlayerListRow.GeminiApiKeySetting(geminiApiKey))
        }
        if (generalRows.isNotEmpty()) {
            items.add(PlayerListRow.SectionHeader(R.string.settings_section_general))
            items.addAll(generalRows)
        }
    }

    fun updateStarterTab(newTab: StarterTab) {
        this.starterTab = newTab
        val idx = items.indexOfFirst { it is PlayerListRow.StarterTabSetting }
        if (idx >= 0) {
            items[idx] = PlayerListRow.StarterTabSetting(newTab)
            notifyItemChanged(idx)
        } else {
            notifyDataSetChanged()
        }
    }

    fun updateMatchSource(mode: MatchSourceMode, categoryName: String) {
        this.matchSourceMode = mode
        this.beinCategoryName = categoryName
        val idx = items.indexOfFirst { it is PlayerListRow.MatchSourceSetting }
        if (idx >= 0) {
            items[idx] = PlayerListRow.MatchSourceSetting(mode, categoryName)
            notifyItemChanged(idx)
        } else {
            notifyDataSetChanged()
        }
    }

    fun updateGeminiApiKey(newKey: String) {
        val clean = newKey.trim()
        this.geminiApiKey = clean
        val idx = items.indexOfFirst { it is PlayerListRow.GeminiApiKeySetting }
        if (idx >= 0) {
            items[idx] = PlayerListRow.GeminiApiKeySetting(clean)
            notifyItemChanged(idx)
        } else {
            notifyDataSetChanged()
        }
    }

    private fun applyLiveFrameMotionMode(nextMode: LiveFrameMotionMode) {
        this.motionMode = nextMode
        val blendIdx = items.indexOfFirst { it is PlayerListRow.FrameBlendingSetting }
        if (blendIdx >= 0) {
            items[blendIdx] = PlayerListRow.FrameBlendingSetting(
                nextMode == LiveFrameMotionMode.FRAME_BLENDING
            )
            notifyItemChanged(blendIdx)
        }
        val interpIdx = items.indexOfFirst { it is PlayerListRow.FrameInterpolationSetting }
        if (interpIdx >= 0) {
            items[interpIdx] = PlayerListRow.FrameInterpolationSetting(
                nextMode == LiveFrameMotionMode.FRAME_INTERPOLATION_60FPS
            )
            notifyItemChanged(interpIdx)
        }
        onLiveFrameMotionChanged(nextMode)
    }

    override fun getItemViewType(position: Int): Int {
        return when (items[position]) {
            is PlayerListRow.SectionHeader -> VIEW_TYPE_HEADER
            is PlayerListRow.PlayerOption -> VIEW_TYPE_PLAYER
            is PlayerListRow.LiveM3u8Setting -> VIEW_TYPE_SETTING_M3U8
            is PlayerListRow.FrameBlendingSetting -> VIEW_TYPE_SETTING_FRAME_BLENDING
            is PlayerListRow.FrameInterpolationSetting -> VIEW_TYPE_SETTING_FRAME_INTERPOLATION
            is PlayerListRow.StarterTabSetting -> VIEW_TYPE_SETTING_STARTER_TAB
            is PlayerListRow.MatchSourceSetting -> VIEW_TYPE_SETTING_MATCH_SOURCE
            is PlayerListRow.GeminiApiKeySetting -> VIEW_TYPE_SETTING_GEMINI
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        boundContext = parent.context.applicationContext
        val inflater = LayoutInflater.from(parent.context)
        if (viewType == VIEW_TYPE_HEADER) {
            val headerView = inflater.inflate(R.layout.item_settings_header, parent, false)
            return HeaderViewHolder(headerView)
        }
        val view = inflater.inflate(R.layout.item_player_row, parent, false)
        return when (viewType) {
            VIEW_TYPE_SETTING_M3U8 -> SettingToggleViewHolder(view)
            VIEW_TYPE_SETTING_FRAME_BLENDING -> FrameMotionToggleViewHolder(view, isInterpolation = false)
            VIEW_TYPE_SETTING_FRAME_INTERPOLATION -> FrameMotionToggleViewHolder(view, isInterpolation = true)
            VIEW_TYPE_SETTING_STARTER_TAB -> StarterTabViewHolder(view)
            VIEW_TYPE_SETTING_MATCH_SOURCE -> MatchSourceViewHolder(view)
            VIEW_TYPE_SETTING_GEMINI -> GeminiKeyViewHolder(view)
            else -> PlayerViewHolder(view)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = items[position]) {
            is PlayerListRow.SectionHeader -> (holder as HeaderViewHolder).bind(row.titleRes)
            is PlayerListRow.PlayerOption -> (holder as PlayerViewHolder).bind(row.app)
            is PlayerListRow.LiveM3u8Setting -> (holder as SettingToggleViewHolder).bind(liveM3u8Enabled)
            is PlayerListRow.FrameBlendingSetting -> (holder as FrameMotionToggleViewHolder).bind(
                motionMode == LiveFrameMotionMode.FRAME_BLENDING
            )
            is PlayerListRow.FrameInterpolationSetting -> (holder as FrameMotionToggleViewHolder).bind(
                motionMode == LiveFrameMotionMode.FRAME_INTERPOLATION_60FPS
            )
            is PlayerListRow.StarterTabSetting -> (holder as StarterTabViewHolder).bind(starterTab)
            is PlayerListRow.MatchSourceSetting -> (holder as MatchSourceViewHolder).bind(row.mode, row.beinCategoryName)
            is PlayerListRow.GeminiApiKeySetting -> (holder as GeminiKeyViewHolder).bind(geminiApiKey)
        }
    }

    override fun getItemCount(): Int = items.size

    inner class HeaderViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvHeader: TextView = itemView.findViewById(R.id.tv_settings_section_header)
        fun bind(@StringRes titleRes: Int) {
            tvHeader.setText(titleRes)
        }
    }

    inner class PlayerViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvSelected: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
        }

        fun bind(player: VideoPlayerApp) {
            val ctx = itemView.context
            tvName.text = player.label
            itemView.tag = if (player.isBuiltIn) "setting_player_builtin" else null

            when {
                player.icon != null -> {
                    ivIcon.clearColorFilter()
                    ivIcon.setImageDrawable(player.icon)
                }
                player.isSystemDefault -> {
                    ivIcon.setImageResource(R.drawable.ic_tune)
                    ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
                }
                else -> {
                    ivIcon.setImageResource(R.drawable.ic_play)
                    ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
                }
            }

            val isSelected = if (player.isSystemDefault) {
                selectedPackage.isNullOrEmpty()
            } else {
                player.packageName == selectedPackage
            }

            tvSelected.visibility = View.GONE
            ivChevron.visibility = View.GONE
            ivCheck.visibility = if (isSelected) View.VISIBLE else View.GONE

            itemView.setOnClickListener {
                selectedPackage = if (player.isSystemDefault) null else player.packageName
                notifyDataSetChanged()
                onPlayerSelected(player)
            }
        }
    }

    inner class SettingToggleViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvBadge: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
        }

        fun bind(enabled: Boolean) {
            val ctx = itemView.context
            ivIcon.setImageResource(R.drawable.ic_stalker_live)
            ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
            tvName.text = ctx.getString(R.string.setting_live_m3u8_title)
            itemView.tag = "setting_live_m3u8"

            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.GONE
            tvBadge.visibility = View.VISIBLE
            if (enabled) {
                tvBadge.text = "ON"
                tvBadge.setBackgroundResource(R.drawable.bg_badge_gold)
                tvBadge.setTextColor(0xFF121212.toInt())
            } else {
                tvBadge.text = "OFF"
                tvBadge.setBackgroundResource(R.drawable.bg_badge_neutral)
                tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.zen_text_secondary))
            }

            itemView.setOnClickListener {
                val newState = !liveM3u8Enabled
                liveM3u8Enabled = newState
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    items[pos] = PlayerListRow.LiveM3u8Setting(newState)
                    notifyItemChanged(pos)
                } else {
                    notifyDataSetChanged()
                }
                onLiveM3u8Toggled(newState)
            }
        }
    }

    inner class FrameMotionToggleViewHolder(
        itemView: View,
        private val isInterpolation: Boolean
    ) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvBadge: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
        }

        fun bind(enabled: Boolean) {
            val ctx = itemView.context
            ivIcon.setImageResource(R.drawable.ic_play)
            ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
            if (isInterpolation) {
                tvName.text = ctx.getString(R.string.setting_frame_interpolation_title)
                itemView.tag = "setting_frame_interpolation"
            } else {
                tvName.text = ctx.getString(R.string.setting_frame_blending_title)
                itemView.tag = "setting_frame_blending"
            }

            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.GONE
            tvBadge.visibility = View.VISIBLE
            if (enabled) {
                tvBadge.text = if (isInterpolation) "60FPS ON" else "ON"
                tvBadge.setBackgroundResource(R.drawable.bg_badge_gold)
                tvBadge.setTextColor(0xFF121212.toInt())
            } else {
                tvBadge.text = "OFF"
                tvBadge.setBackgroundResource(R.drawable.bg_badge_neutral)
                tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.zen_text_secondary))
            }

            itemView.setOnClickListener {
                val targetMode = if (isInterpolation) {
                    if (motionMode == LiveFrameMotionMode.FRAME_INTERPOLATION_60FPS) {
                        LiveFrameMotionMode.OFF
                    } else {
                        LiveFrameMotionMode.FRAME_INTERPOLATION_60FPS
                    }
                } else {
                    if (motionMode == LiveFrameMotionMode.FRAME_BLENDING) {
                        LiveFrameMotionMode.OFF
                    } else {
                        LiveFrameMotionMode.FRAME_BLENDING
                    }
                }
                applyLiveFrameMotionMode(targetMode)
            }
        }
    }

    inner class StarterTabViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvBadge: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
        }

        fun bind(tab: StarterTab) {
            val ctx = itemView.context
            val tabIconRes = when (tab) {
                StarterTab.HOME -> R.drawable.ic_nav_home
                StarterTab.FAVORITES -> R.drawable.ic_nav_favorites
                StarterTab.MATCHES -> R.drawable.ic_nav_matches
                StarterTab.SETTINGS -> R.drawable.ic_nav_settings
            }
            val label = tab.getDisplayName(ctx)
            ivIcon.setImageResource(tabIconRes)
            ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
            tvName.text = ctx.getString(R.string.setting_starter_tab_title)
            itemView.tag = "setting_starter_tab"

            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.VISIBLE
            tvBadge.visibility = View.VISIBLE
            tvBadge.text = label.uppercase()
            tvBadge.setBackgroundResource(R.drawable.bg_badge_gold)
            tvBadge.setTextColor(0xFF121212.toInt())

            itemView.setOnClickListener {
                onStarterTabClick()
            }
        }
    }

    inner class GeminiKeyViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvBadge: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
        }

        fun bind(key: String) {
            val ctx = itemView.context
            val hasKey = key.isNotBlank()
            ivIcon.setImageResource(R.drawable.ic_auto_awesome)
            ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
            tvName.text = ctx.getString(R.string.setting_gemini_title)
            itemView.tag = "setting_gemini_key"

            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.VISIBLE
            tvBadge.visibility = View.VISIBLE
            if (hasKey) {
                tvBadge.text = "CONFIGURED"
                tvBadge.setBackgroundResource(R.drawable.bg_badge_gold)
                tvBadge.setTextColor(0xFF121212.toInt())
            } else {
                tvBadge.text = "SET KEY"
                tvBadge.setBackgroundResource(R.drawable.bg_badge_neutral)
                tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.zen_gold))
            }

            itemView.setOnClickListener {
                onGeminiApiKeyClick()
            }
        }
    }

    inner class MatchSourceViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvBadge: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)

        init {
            FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
            FocusUtils.applyPressFeedback(itemView)
        }

        fun bind(mode: MatchSourceMode, categoryName: String) {
            val ctx = itemView.context
            ivIcon.setImageResource(R.drawable.ic_nav_matches)
            ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
            tvName.text = ctx.getString(R.string.setting_matches_source_title)
            itemView.tag = "setting_matches_source"

            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.VISIBLE
            tvBadge.visibility = View.VISIBLE
            if (mode == MatchSourceMode.BEIN_SPORTS_AR) {
                val label = if (categoryName.isNotBlank()) {
                    "${ctx.getString(R.string.match_source_bein_badge)} • $categoryName"
                } else {
                    ctx.getString(R.string.match_source_bein_badge)
                }
                tvBadge.text = label.uppercase()
                tvBadge.setBackgroundResource(R.drawable.bg_badge_gold)
                tvBadge.setTextColor(0xFF121212.toInt())
            } else {
                tvBadge.text = ctx.getString(R.string.match_source_default_name).uppercase()
                tvBadge.setBackgroundResource(R.drawable.bg_badge_neutral)
                tvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.zen_text_secondary))
            }

            itemView.setOnClickListener {
                onMatchSourceClick()
            }
        }
    }
}
