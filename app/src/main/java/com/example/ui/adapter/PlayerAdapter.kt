package com.example.ui.adapter

import android.content.Context
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.content.res.ColorStateList
import android.graphics.Color
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.example.BuildConfig
import com.example.R
import com.example.data.model.VideoPlayerApp
import com.example.data.search.SearchMatcher
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.StarterTab
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.view.ZenRiveSwitchView

enum class SettingsGroupPosition {
    SINGLE,
    TOP,
    MIDDLE,
    BOTTOM
}

sealed class PlayerListRow {
    data class SectionHeader(@param:StringRes val titleRes: Int) : PlayerListRow()
    data class SectionFooter(@param:StringRes val textRes: Int) : PlayerListRow()
    data class PlayerOption(
        val app: VideoPlayerApp,
        val isSelected: Boolean = false,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.SINGLE
    ) : PlayerListRow()

    data class StarterTabSetting(
        val starterTab: StarterTab,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.TOP
    ) : PlayerListRow()

    data class MatchSourceSetting(
        val mode: MatchSourceMode,
        val beinCategoryName: String,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.MIDDLE
    ) : PlayerListRow()

    data class HideUnmatchedBeinSetting(
        val enabled: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.MIDDLE
    ) : PlayerListRow()

    data class ExperimentalBeinEpgSetting(
        val enabled: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.MIDDLE
    ) : PlayerListRow()

    data class FullHlsModeSetting(
        val enabled: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.MIDDLE
    ) : PlayerListRow()

    data class StalkerhekSetting(
        val enabled: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.MIDDLE
    ) : PlayerListRow()

    data class TokenlessPlaybackSetting(
        val enabled: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.BOTTOM
    ) : PlayerListRow()

    data class LoggingSetting(
        val isLogging: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.BOTTOM
    ) : PlayerListRow()
}

class PlayerAdapter(
    private val onPlayerSelected: (VideoPlayerApp) -> Unit,
    private val onStarterTabClick: () -> Unit = {},
    private val onMatchSourceClick: () -> Unit = {},
    private val onHideUnmatchedBeinToggle: (Boolean) -> Unit = {},
    private val onExperimentalBeinEpgToggle: (Boolean) -> Unit = {},
    private val onFullHlsModeToggle: (Boolean) -> Unit = {},
    private val onStalkerhekToggle: (Boolean) -> Unit = {},
    private val onTokenlessPlaybackToggle: (Boolean) -> Unit = {},
    private val onLoggingClick: () -> Unit = {},
    private val showLoggingRow: Boolean = BuildConfig.LOG_EDITION
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<PlayerListRow>()
    private var rawPlayers: List<VideoPlayerApp> = emptyList()
    private var selectedPackage: String? = null
    private var starterTab: StarterTab = StarterTab.FAVORITES
    private var matchSourceMode: MatchSourceMode = MatchSourceMode.DEFAULT
    private var beinCategoryName: String = ""
    private var hideUnmatchedBeinEnabled: Boolean = false
    private var experimentalBeinEpgEnabled: Boolean = false
    private var fullHlsModeEnabled: Boolean = false
    private var stalkerhekEnabled: Boolean = true
    private var tokenlessPlaybackEnabled: Boolean = false
    private var isLoggingActive: Boolean = false
    private var searchQuery: String = ""
    private var boundContext: Context? = null
    private var lastRowClickAtMs: Long = Long.MIN_VALUE

    init {
        setHasStableIds(true)
    }

    companion object {
        internal const val VIEW_TYPE_PLAYER = 0
        internal const val VIEW_TYPE_SETTING_STARTER_TAB = 4
        internal const val VIEW_TYPE_SETTING_MATCH_SOURCE = 5
        internal const val VIEW_TYPE_HEADER = 6
        internal const val VIEW_TYPE_FOOTER = 7
        internal const val VIEW_TYPE_SETTING_FULL_HLS = 8
        internal const val VIEW_TYPE_SETTING_STALKERHEK = 9
        internal const val VIEW_TYPE_SETTING_LOGGING = 10
        internal const val VIEW_TYPE_SETTING_TOKENLESS = 11
        internal const val VIEW_TYPE_SETTING_HIDE_UNMATCHED = 12
        internal const val VIEW_TYPE_SETTING_EXPERIMENTAL_BEIN_EPG = 13
        private const val ROW_CLICK_DEBOUNCE_MS = 220L
        private const val PAYLOAD_TOGGLE_STATE = "toggle_state"

        const val TAG_PLAYER_BUILTIN = "setting_player_builtin"
        const val TAG_PLAYER_DEFAULT = "setting_player_default"
        const val TAG_STARTER_TAB = "setting_starter_tab"
        const val TAG_MATCH_SOURCE = "setting_matches_source"
        const val TAG_HIDE_UNMATCHED_BEIN = "setting_bein_hide_unmatched"
        const val TAG_EXPERIMENTAL_BEIN_EPG = "setting_experimental_bein_epg"
        const val TAG_FULL_HLS_MODE = "setting_full_hls_mode"
        const val TAG_STALKERHEK = "setting_stalkerhek"
        const val TAG_TOKENLESS_PLAYBACK = "setting_tokenless_playback"
        const val TAG_LOGGING = "setting_logging"

        private fun stableIdForRow(row: PlayerListRow): Long = when (row) {
            is PlayerListRow.SectionHeader -> (1L shl 32) or (row.titleRes.toLong() and 0xFFFFFFFFL)
            is PlayerListRow.SectionFooter -> (2L shl 32) or (row.textRes.toLong() and 0xFFFFFFFFL)
            is PlayerListRow.PlayerOption -> {
                val key = when {
                    row.app.isBuiltIn -> "__builtin__"
                    row.app.isSystemDefault -> "__system_default__"
                    else -> row.app.packageName
                }
                (3L shl 32) or (key.hashCode().toLong() and 0xFFFFFFFFL)
            }
            is PlayerListRow.StarterTabSetting -> 7L shl 32
            is PlayerListRow.MatchSourceSetting -> 8L shl 32
            is PlayerListRow.FullHlsModeSetting -> 9L shl 32
            is PlayerListRow.StalkerhekSetting -> 10L shl 32
            is PlayerListRow.LoggingSetting -> 11L shl 32
            is PlayerListRow.TokenlessPlaybackSetting -> 12L shl 32
            is PlayerListRow.HideUnmatchedBeinSetting -> 13L shl 32
            is PlayerListRow.ExperimentalBeinEpgSetting -> 14L shl 32
        }
    }

    private fun consumeRowClick(): Boolean {
        val now = SystemClock.uptimeMillis()
        val prev = lastRowClickAtMs
        if (prev != Long.MIN_VALUE && (now - prev) in 0L until ROW_CLICK_DEBOUNCE_MS) {
            return false
        }
        lastRowClickAtMs = now
        return true
    }

    fun isRowFocusable(position: Int): Boolean {
        if (position !in items.indices) return false
        val row = items[position]
        return row !is PlayerListRow.SectionHeader && row !is PlayerListRow.SectionFooter
    }

    fun getRowTag(position: Int): String? {
        if (position !in items.indices) return null
        return when (val row = items[position]) {
            is PlayerListRow.PlayerOption -> when {
                row.app.isBuiltIn -> TAG_PLAYER_BUILTIN
                row.app.isSystemDefault -> TAG_PLAYER_DEFAULT
                else -> "setting_player_${row.app.packageName}"
            }
            is PlayerListRow.StarterTabSetting -> TAG_STARTER_TAB
            is PlayerListRow.MatchSourceSetting -> TAG_MATCH_SOURCE
            is PlayerListRow.HideUnmatchedBeinSetting -> TAG_HIDE_UNMATCHED_BEIN
            is PlayerListRow.ExperimentalBeinEpgSetting -> TAG_EXPERIMENTAL_BEIN_EPG
            is PlayerListRow.FullHlsModeSetting -> TAG_FULL_HLS_MODE
            is PlayerListRow.StalkerhekSetting -> TAG_STALKERHEK
            is PlayerListRow.TokenlessPlaybackSetting -> TAG_TOKENLESS_PLAYBACK
            is PlayerListRow.LoggingSetting -> TAG_LOGGING
            is PlayerListRow.SectionHeader, is PlayerListRow.SectionFooter -> null
        }
    }

    fun findPositionByRowTag(tag: String): Int {
        for (i in items.indices) {
            if (getRowTag(i) == tag) return i
        }
        return RecyclerView.NO_POSITION
    }

    override fun getItemId(position: Int): Long {
        if (position !in items.indices) return RecyclerView.NO_ID
        return stableIdForRow(items[position])
    }

    fun submitData(
        newList: List<VideoPlayerApp>,
        currentPrefPackage: String?,
        starterTab: StarterTab = StarterTab.FAVORITES,
        matchSourceMode: MatchSourceMode = MatchSourceMode.DEFAULT,
        beinCategoryName: String = "",
        hideUnmatchedBeinEnabled: Boolean = false,
        experimentalBeinEpgEnabled: Boolean = false,
        fullHlsModeEnabled: Boolean = false,
        stalkerhekEnabled: Boolean = true,
        tokenlessPlaybackEnabled: Boolean = false,
        isLogging: Boolean = isLoggingActive,
        query: String = searchQuery
    ) {
        this.rawPlayers = newList
        this.selectedPackage = currentPrefPackage
        this.starterTab = starterTab
        this.matchSourceMode = matchSourceMode
        this.beinCategoryName = beinCategoryName
        this.hideUnmatchedBeinEnabled = hideUnmatchedBeinEnabled
        this.experimentalBeinEpgEnabled = experimentalBeinEpgEnabled
        this.fullHlsModeEnabled = fullHlsModeEnabled
        this.stalkerhekEnabled = stalkerhekEnabled
        this.tokenlessPlaybackEnabled = tokenlessPlaybackEnabled
        this.isLoggingActive = isLogging
        this.searchQuery = query.trim()
        dispatchDiffRebuild(boundContext)
    }

    fun applyFilter(context: Context, query: String): Int {
        boundContext = context.applicationContext
        val clean = query.trim()
        if (clean == searchQuery && items.isNotEmpty()) return items.size
        searchQuery = clean
        dispatchDiffRebuild(context)
        return items.size
    }

    private fun dispatchDiffRebuild(context: Context?) {
        val nextItems = buildVisibleItems(context)
        if (nextItems == items) return
        if (items.isEmpty() || nextItems.isEmpty()) {
            items.clear()
            items.addAll(nextItems)
            notifyDataSetChanged()
            return
        }
        val oldSnapshot = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldSnapshot.size
            override fun getNewListSize(): Int = nextItems.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                stableIdForRow(oldSnapshot[oldItemPosition]) == stableIdForRow(nextItems[newItemPosition])

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldSnapshot[oldItemPosition] == nextItems[newItemPosition]
        }, false)
        items.clear()
        items.addAll(nextItems)
        diff.dispatchUpdatesTo(this)
    }

    private fun groupPositionFor(index: Int, count: Int): SettingsGroupPosition = when {
        count <= 1 -> SettingsGroupPosition.SINGLE
        index == 0 -> SettingsGroupPosition.TOP
        index == count - 1 -> SettingsGroupPosition.BOTTOM
        else -> SettingsGroupPosition.MIDDLE
    }

    private fun isAppSelected(app: VideoPlayerApp): Boolean = if (app.isSystemDefault) {
        selectedPackage.isNullOrEmpty()
    } else {
        app.packageName == selectedPackage
    }

    private fun buildVisibleItems(context: Context?): List<PlayerListRow> {
        val out = ArrayList<PlayerListRow>(16)
        val prepared = if (context != null) SearchMatcher.prepare(searchQuery) else null

        val matchingPlayers = if (prepared == null) {
            rawPlayers
        } else {
            SearchMatcher.filterAndRank(rawPlayers, searchQuery) { it.label }
        }
        if (matchingPlayers.isNotEmpty()) {
            out.add(PlayerListRow.SectionHeader(R.string.settings_section_playback))
            matchingPlayers.forEachIndexed { idx, app ->
                out.add(
                    PlayerListRow.PlayerOption(
                        app = app,
                        isSelected = isAppSelected(app),
                        groupPos = groupPositionFor(idx, matchingPlayers.size)
                    )
                )
            }
            out.add(PlayerListRow.SectionFooter(R.string.settings_footer_playback))
        }

        val showStarter = prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_starter_tab_title)} ${starterTab.getDisplayName(context)}"
            )
        val showMatchSource = prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_matches_source_title)} ${matchSourceMode.getDisplayName(context)} $beinCategoryName"
            )
        val showHideUnmatchedBein = !experimentalBeinEpgEnabled && matchSourceMode == MatchSourceMode.BEIN_SPORTS_AR && (
            prepared == null || context == null ||
                prepared.matches(
                    "${context.getString(R.string.setting_bein_hide_unmatched_title)} bein hide unmatched channel"
                )
            )
        val showExperimentalBeinEpg = prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_experimental_bein_epg_title)} bein epg experimental direct logos"
            )
        val showFullHls = prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_full_hls_mode_title)} m3u8 m3u hls"
            )
        val showStalkerhek = prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_stalkerhek_title)} stalkerhek hls proxy"
            )
        val showTokenless = prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_tokenless_playback_title)} tokenless token play_token"
            )
        val showLogging = showLoggingRow && (
            prepared == null || context == null ||
                prepared.matches(
                    "${context.getString(R.string.setting_logging_start)} ${context.getString(R.string.setting_logging_stop)} log error debug"
                )
            )
        val generalCount = (if (showStarter) 1 else 0) +
            (if (showMatchSource) 1 else 0) +
            (if (showHideUnmatchedBein) 1 else 0) +
            (if (showExperimentalBeinEpg) 1 else 0) +
            (if (showFullHls) 1 else 0) +
            (if (showStalkerhek) 1 else 0) +
            (if (showTokenless) 1 else 0) +
            (if (showLogging) 1 else 0)
        if (generalCount > 0) {
            out.add(PlayerListRow.SectionHeader(R.string.settings_section_general))
            var idx = 0
            if (showStarter) {
                out.add(
                    PlayerListRow.StarterTabSetting(
                        starterTab = starterTab,
                        groupPos = groupPositionFor(idx++, generalCount)
                    )
                )
            }
            if (showMatchSource) {
                out.add(
                    PlayerListRow.MatchSourceSetting(
                        mode = matchSourceMode,
                        beinCategoryName = beinCategoryName,
                        groupPos = groupPositionFor(idx++, generalCount)
                    )
                )
            }
            if (showHideUnmatchedBein) {
                out.add(
                    PlayerListRow.HideUnmatchedBeinSetting(
                        enabled = hideUnmatchedBeinEnabled,
                        groupPos = groupPositionFor(idx++, generalCount)
                    )
                )
            }
            if (showExperimentalBeinEpg) {
                out.add(
                    PlayerListRow.ExperimentalBeinEpgSetting(
                        enabled = experimentalBeinEpgEnabled,
                        groupPos = groupPositionFor(idx++, generalCount)
                    )
                )
            }
            if (showFullHls) {
                out.add(
                    PlayerListRow.FullHlsModeSetting(
                        enabled = fullHlsModeEnabled,
                        groupPos = groupPositionFor(idx++, generalCount)
                    )
                )
            }
            if (showStalkerhek) {
                out.add(
                    PlayerListRow.StalkerhekSetting(
                        enabled = stalkerhekEnabled,
                        groupPos = groupPositionFor(idx++, generalCount)
                    )
                )
            }
            if (showTokenless) {
                out.add(
                    PlayerListRow.TokenlessPlaybackSetting(
                        enabled = tokenlessPlaybackEnabled,
                        groupPos = groupPositionFor(idx++, generalCount)
                    )
                )
            }
            if (showLogging) {
                out.add(
                    PlayerListRow.LoggingSetting(
                        isLogging = isLoggingActive,
                        groupPos = groupPositionFor(idx, generalCount)
                    )
                )
            }
            out.add(PlayerListRow.SectionFooter(R.string.settings_footer_general))
        }
        return out
    }

    fun updateStarterTab(newTab: StarterTab) {
        this.starterTab = newTab
        val idx = items.indexOfFirst { it is PlayerListRow.StarterTabSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.StarterTabSetting
            items[idx] = prev.copy(starterTab = newTab)
            notifyItemChanged(idx)
        } else {
            dispatchDiffRebuild(boundContext)
        }
    }

    fun updateMatchSource(
        mode: MatchSourceMode,
        categoryName: String
    ) {
        val prevMode = this.matchSourceMode
        this.matchSourceMode = mode
        this.beinCategoryName = categoryName
        if (prevMode != mode) {
            dispatchDiffRebuild(boundContext)
            return
        }
        val idx = items.indexOfFirst { it is PlayerListRow.MatchSourceSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.MatchSourceSetting
            items[idx] = prev.copy(
                mode = mode,
                beinCategoryName = categoryName
            )
            notifyItemChanged(idx)
        } else {
            dispatchDiffRebuild(boundContext)
        }
    }

    fun updateHideUnmatchedBein(enabled: Boolean) {
        this.hideUnmatchedBeinEnabled = enabled
        val idx = items.indexOfFirst { it is PlayerListRow.HideUnmatchedBeinSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.HideUnmatchedBeinSetting
            items[idx] = prev.copy(enabled = enabled)
            notifyItemChanged(idx, PAYLOAD_TOGGLE_STATE)
        } else {
            dispatchDiffRebuild(boundContext)
        }
    }

    fun updateExperimentalBeinEpg(enabled: Boolean) {
        val changed = this.experimentalBeinEpgEnabled != enabled
        this.experimentalBeinEpgEnabled = enabled
        if (changed) {
            dispatchDiffRebuild(boundContext)
            return
        }
        val idx = items.indexOfFirst { it is PlayerListRow.ExperimentalBeinEpgSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.ExperimentalBeinEpgSetting
            items[idx] = prev.copy(enabled = enabled)
            notifyItemChanged(idx, PAYLOAD_TOGGLE_STATE)
        } else {
            dispatchDiffRebuild(boundContext)
        }
    }

    fun updateFullHlsMode(enabled: Boolean) {
        this.fullHlsModeEnabled = enabled
        val idx = items.indexOfFirst { it is PlayerListRow.FullHlsModeSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.FullHlsModeSetting
            items[idx] = prev.copy(enabled = enabled)
            notifyItemChanged(idx, PAYLOAD_TOGGLE_STATE)
        } else {
            dispatchDiffRebuild(boundContext)
        }
    }

    fun updateStalkerhek(enabled: Boolean) {
        this.stalkerhekEnabled = enabled
        val idx = items.indexOfFirst { it is PlayerListRow.StalkerhekSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.StalkerhekSetting
            items[idx] = prev.copy(enabled = enabled)
            notifyItemChanged(idx, PAYLOAD_TOGGLE_STATE)
        } else {
            dispatchDiffRebuild(boundContext)
        }
    }

    fun updateTokenlessPlayback(enabled: Boolean) {
        this.tokenlessPlaybackEnabled = enabled
        val idx = items.indexOfFirst { it is PlayerListRow.TokenlessPlaybackSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.TokenlessPlaybackSetting
            items[idx] = prev.copy(enabled = enabled)
            notifyItemChanged(idx, PAYLOAD_TOGGLE_STATE)
        } else {
            dispatchDiffRebuild(boundContext)
        }
    }

    fun updateLoggingState(isLogging: Boolean) {
        this.isLoggingActive = isLogging
        val idx = items.indexOfFirst { it is PlayerListRow.LoggingSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.LoggingSetting
            items[idx] = prev.copy(isLogging = isLogging)
            notifyItemChanged(idx)
        } else if (showLoggingRow) {
            dispatchDiffRebuild(boundContext)
        }
    }

    override fun getItemViewType(position: Int): Int {
        return when (items[position]) {
            is PlayerListRow.SectionHeader -> VIEW_TYPE_HEADER
            is PlayerListRow.SectionFooter -> VIEW_TYPE_FOOTER
            is PlayerListRow.PlayerOption -> VIEW_TYPE_PLAYER
            is PlayerListRow.StarterTabSetting -> VIEW_TYPE_SETTING_STARTER_TAB
            is PlayerListRow.MatchSourceSetting -> VIEW_TYPE_SETTING_MATCH_SOURCE
            is PlayerListRow.HideUnmatchedBeinSetting -> VIEW_TYPE_SETTING_HIDE_UNMATCHED
            is PlayerListRow.ExperimentalBeinEpgSetting -> VIEW_TYPE_SETTING_EXPERIMENTAL_BEIN_EPG
            is PlayerListRow.FullHlsModeSetting -> VIEW_TYPE_SETTING_FULL_HLS
            is PlayerListRow.StalkerhekSetting -> VIEW_TYPE_SETTING_STALKERHEK
            is PlayerListRow.TokenlessPlaybackSetting -> VIEW_TYPE_SETTING_TOKENLESS
            is PlayerListRow.LoggingSetting -> VIEW_TYPE_SETTING_LOGGING
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        boundContext = parent.context.applicationContext
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_HEADER -> HeaderViewHolder(
                inflater.inflate(R.layout.item_settings_header, parent, false)
            )
            VIEW_TYPE_FOOTER -> FooterViewHolder(
                inflater.inflate(R.layout.item_settings_footer, parent, false)
            )
            VIEW_TYPE_SETTING_STARTER_TAB -> StarterTabViewHolder(
                inflater.inflate(R.layout.item_player_row, parent, false)
            )
            VIEW_TYPE_SETTING_MATCH_SOURCE -> MatchSourceViewHolder(
                inflater.inflate(R.layout.item_player_row, parent, false)
            )
            VIEW_TYPE_SETTING_HIDE_UNMATCHED -> HideUnmatchedBeinViewHolder(
                inflater.inflate(R.layout.item_player_toggle_row, parent, false)
            )
            VIEW_TYPE_SETTING_EXPERIMENTAL_BEIN_EPG -> ExperimentalBeinEpgViewHolder(
                inflater.inflate(R.layout.item_player_toggle_row, parent, false)
            )
            VIEW_TYPE_SETTING_FULL_HLS -> FullHlsModeViewHolder(
                inflater.inflate(R.layout.item_player_toggle_row, parent, false)
            )
            VIEW_TYPE_SETTING_STALKERHEK -> StalkerhekViewHolder(
                inflater.inflate(R.layout.item_player_toggle_row, parent, false)
            )
            VIEW_TYPE_SETTING_TOKENLESS -> TokenlessPlaybackViewHolder(
                inflater.inflate(R.layout.item_player_toggle_row, parent, false)
            )
            VIEW_TYPE_SETTING_LOGGING -> LoggingViewHolder(
                inflater.inflate(R.layout.item_player_row, parent, false)
            )
            else -> PlayerViewHolder(
                inflater.inflate(R.layout.item_player_row, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = items[position]) {
            is PlayerListRow.SectionHeader -> (holder as HeaderViewHolder).bind(row.titleRes)
            is PlayerListRow.SectionFooter -> (holder as FooterViewHolder).bind(row.textRes)
            is PlayerListRow.PlayerOption -> (holder as PlayerViewHolder).bind(row)
            is PlayerListRow.StarterTabSetting -> (holder as StarterTabViewHolder).bind(row)
            is PlayerListRow.MatchSourceSetting -> (holder as MatchSourceViewHolder).bind(row)
            is PlayerListRow.HideUnmatchedBeinSetting -> (holder as HideUnmatchedBeinViewHolder).bind(row)
            is PlayerListRow.ExperimentalBeinEpgSetting -> (holder as ExperimentalBeinEpgViewHolder).bind(row)
            is PlayerListRow.FullHlsModeSetting -> (holder as FullHlsModeViewHolder).bind(row)
            is PlayerListRow.StalkerhekSetting -> (holder as StalkerhekViewHolder).bind(row)
            is PlayerListRow.TokenlessPlaybackSetting -> (holder as TokenlessPlaybackViewHolder).bind(row)
            is PlayerListRow.LoggingSetting -> (holder as LoggingViewHolder).bind(row)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_TOGGLE_STATE)) {
            when (val row = items[position]) {
                is PlayerListRow.HideUnmatchedBeinSetting -> {
                    (holder as HideUnmatchedBeinViewHolder).bind(row, animateToggle = true)
                    return
                }
                is PlayerListRow.ExperimentalBeinEpgSetting -> {
                    (holder as ExperimentalBeinEpgViewHolder).bind(row, animateToggle = true)
                    return
                }
                is PlayerListRow.FullHlsModeSetting -> {
                    (holder as FullHlsModeViewHolder).bind(row, animateToggle = true)
                    return
                }
                is PlayerListRow.StalkerhekSetting -> {
                    (holder as StalkerhekViewHolder).bind(row, animateToggle = true)
                    return
                }
                is PlayerListRow.TokenlessPlaybackSetting -> {
                    (holder as TokenlessPlaybackViewHolder).bind(row, animateToggle = true)
                    return
                }
                else -> Unit
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is HideUnmatchedBeinViewHolder -> holder.pauseSwitch()
            is ExperimentalBeinEpgViewHolder -> holder.pauseSwitch()
            is FullHlsModeViewHolder -> holder.pauseSwitch()
            is StalkerhekViewHolder -> holder.pauseSwitch()
            is TokenlessPlaybackViewHolder -> holder.pauseSwitch()
        }
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = items.size

    private fun applyGroupChrome(
        itemView: View,
        divider: View,
        groupPos: SettingsGroupPosition,
        lastGroupPos: SettingsGroupPosition?
    ): SettingsGroupPosition {
        if (lastGroupPos == groupPos) return groupPos
        val bgRes = when (groupPos) {
            SettingsGroupPosition.SINGLE -> R.drawable.bg_settings_group_single
            SettingsGroupPosition.TOP -> R.drawable.bg_settings_group_top
            SettingsGroupPosition.MIDDLE -> R.drawable.bg_settings_group_mid
            SettingsGroupPosition.BOTTOM -> R.drawable.bg_settings_group_bottom
        }
        itemView.setBackgroundResource(bgRes)
        divider.visibility = if (
            groupPos == SettingsGroupPosition.TOP || groupPos == SettingsGroupPosition.MIDDLE
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
        return groupPos
    }

    private fun installRowFeedback(itemView: View) {
        FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
        if (MobileScreenHelper.isTelevisionDevice(itemView.context)) {
            FocusUtils.applyDpadPressFeedback(itemView, pressFactor = 0.992f)
        } else {
            itemView.setOnKeyListener(null)
            FocusUtils.applyPressFeedback(itemView, pressScale = 0.993f)
        }
    }

    private fun installSwitchTouchDelegate(switchView: View) {
        val parent = switchView.parent as? View ?: return
        parent.addOnLayoutChangeListener { container, _, _, _, _, _, _, _, _ ->
            if (switchView.visibility != View.VISIBLE || !switchView.isClickable) {
                container.touchDelegate = null
                return@addOnLayoutChangeListener
            }
            val hit = android.graphics.Rect()
            switchView.getHitRect(hit)
            if (hit.isEmpty) return@addOnLayoutChangeListener
            val density = container.resources.displayMetrics.density
            val minTargetPx = (48f * density + 0.5f).toInt()
            val extraY = ((minTargetPx - hit.height()).coerceAtLeast(0)) / 2
            val extraX = (6f * density + 0.5f).toInt()
            hit.top = (hit.top - extraY).coerceAtLeast(0)
            hit.bottom = (hit.bottom + extraY).coerceAtMost(container.height)
            hit.left = (hit.left - extraX).coerceAtLeast(0)
            hit.right = (hit.right + extraX).coerceAtMost(container.width)
            container.touchDelegate = android.view.TouchDelegate(hit, switchView)
        }
    }

    inner class HeaderViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvHeader: TextView = itemView.findViewById(R.id.tv_settings_section_header)
        private var lastTitleRes: Int = 0
        fun bind(@StringRes titleRes: Int) {
            if (lastTitleRes != titleRes) {
                lastTitleRes = titleRes
                tvHeader.setText(titleRes)
            }
        }
    }

    inner class FooterViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvFooter: TextView = itemView.findViewById(R.id.tv_settings_section_footer)
        private var lastTextRes: Int = 0
        fun bind(@StringRes textRes: Int) {
            if (lastTextRes != textRes) {
                lastTextRes = textRes
                tvFooter.setText(textRes)
            }
        }
    }

    inner class PlayerViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvSelected: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)
        private val goldColor = ContextCompat.getColor(itemView.context, R.color.zen_gold)

        private var boundPlayer: VideoPlayerApp? = null
        private var lastGroupPos: SettingsGroupPosition? = null
        private var lastSelectedState: Boolean? = null

        init {
            installRowFeedback(itemView)
            tvSelected.visibility = View.GONE
            ivChevron.visibility = View.GONE
            itemView.setOnClickListener {
                val player = boundPlayer ?: return@setOnClickListener
                if (!consumeRowClick()) return@setOnClickListener
                val clickedPos = bindingAdapterPosition
                val oldPkg = selectedPackage
                val oldPos = items.indexOfFirst { r ->
                    r is PlayerListRow.PlayerOption && if (r.app.isSystemDefault) {
                        oldPkg.isNullOrEmpty()
                    } else {
                        r.app.packageName == oldPkg
                    }
                }
                selectedPackage = if (player.isSystemDefault) null else player.packageName
                if (oldPos >= 0 && oldPos != clickedPos) {
                    val prevRow = items[oldPos] as? PlayerListRow.PlayerOption
                    if (prevRow != null) {
                        items[oldPos] = prevRow.copy(isSelected = false)
                    }
                    notifyItemChanged(oldPos)
                }
                if (clickedPos != RecyclerView.NO_POSITION) {
                    val curRow = items[clickedPos] as? PlayerListRow.PlayerOption
                    if (curRow != null) {
                        items[clickedPos] = curRow.copy(isSelected = true)
                    }
                    notifyItemChanged(clickedPos)
                } else {
                    notifyDataSetChanged()
                }
                if (!itemView.isInTouchMode) {
                    itemView.requestFocus()
                    itemView.post {
                        if (itemView.isAttachedToWindow && !itemView.isFocused) {
                            itemView.requestFocus()
                        }
                    }
                }
                onPlayerSelected(player)
            }
        }

        fun bind(row: PlayerListRow.PlayerOption) {
            val player = row.app
            boundPlayer = player
            if (tvName.text != player.label) {
                tvName.text = player.label
            }
            itemView.tag = when {
                player.isBuiltIn -> TAG_PLAYER_BUILTIN
                player.isSystemDefault -> TAG_PLAYER_DEFAULT
                else -> "setting_player_${player.packageName}"
            }
            lastGroupPos = applyGroupChrome(itemView, vDivider, row.groupPos, lastGroupPos)

            when {
                player.icon != null -> {
                    ivIcon.clearColorFilter()
                    ivIcon.setImageDrawable(player.icon)
                }
                player.isSystemDefault -> {
                    ivIcon.setImageResource(R.drawable.ic_settings_video_camera)
                    ivIcon.setColorFilter(goldColor)
                }
                else -> {
                    ivIcon.setImageResource(R.drawable.ic_play)
                    ivIcon.setColorFilter(goldColor)
                }
            }

            if (lastSelectedState != row.isSelected) {
                lastSelectedState = row.isSelected
                ivCheck.visibility = if (row.isSelected) View.VISIBLE else View.GONE
            }
        }
    }

    inner class StarterTabViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)
        private val goldColor = ContextCompat.getColor(itemView.context, R.color.zen_gold)
        private val secondaryColor = ContextCompat.getColor(itemView.context, R.color.zen_text_secondary)

        private var lastGroupPos: SettingsGroupPosition? = null
        private var lastTab: StarterTab? = null

        init {
            installRowFeedback(itemView)
            ivIcon.setImageResource(R.drawable.ic_fit_screen)
            ivIcon.setColorFilter(goldColor)
            tvName.setText(R.string.setting_starter_tab_title)
            applyTitleValueRowLayout(tvName, tvValue)
            itemView.tag = TAG_STARTER_TAB
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.VISIBLE
            tvValue.visibility = View.VISIBLE
            tvValue.setTextColor(secondaryColor)
            itemView.setOnClickListener {
                if (!consumeRowClick()) return@setOnClickListener
                onStarterTabClick()
            }
        }

        fun bind(row: PlayerListRow.StarterTabSetting) {
            val ctx = itemView.context
            val tab = row.starterTab
            if (lastTab != tab) {
                lastTab = tab
                tvValue.text = tab.getDisplayName(ctx)
            }
            lastGroupPos = applyGroupChrome(itemView, vDivider, row.groupPos, lastGroupPos)
        }
    }

    inner class MatchSourceViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)
        private val goldColor = ContextCompat.getColor(itemView.context, R.color.zen_gold)
        private val secondaryColor = ContextCompat.getColor(itemView.context, R.color.zen_text_secondary)

        private var lastGroupPos: SettingsGroupPosition? = null
        private var lastMode: MatchSourceMode? = null
        private var lastCategoryName: String? = null

        init {
            installRowFeedback(itemView)
            ivIcon.setImageResource(R.drawable.ic_nav_matches)
            ivIcon.setColorFilter(goldColor)
            tvName.setText(R.string.setting_matches_source_title)
            applyTitleValueRowLayout(tvName, tvValue)
            itemView.tag = TAG_MATCH_SOURCE
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.VISIBLE
            tvValue.visibility = View.VISIBLE
            itemView.setOnClickListener {
                if (!consumeRowClick()) return@setOnClickListener
                onMatchSourceClick()
            }
        }

        fun bind(row: PlayerListRow.MatchSourceSetting) {
            val ctx = itemView.context
            val mode = row.mode
            val categoryName = row.beinCategoryName
            lastGroupPos = applyGroupChrome(itemView, vDivider, row.groupPos, lastGroupPos)

            if (lastMode != mode || lastCategoryName != categoryName) {
                lastMode = mode
                lastCategoryName = categoryName
                if (mode == MatchSourceMode.BEIN_SPORTS_AR) {
                    tvValue.text = ctx.getString(R.string.match_source_bein_name)
                    tvValue.setTextColor(goldColor)
                } else {
                    tvValue.setText(R.string.match_source_default_name)
                    tvValue.setTextColor(secondaryColor)
                }
            }
        }
    }

    /**
     * Apple HIG labeled-value row rule: keep the leading title intact on one line and
     * let the trailing value occupy remaining width with graceful end-truncation.
     */
    private fun applyTitleValueRowLayout(tvName: TextView, tvValue: TextView) {
        (tvName.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
            lp.weight = 0f
            tvName.layoutParams = lp
        }
        tvName.maxLines = 1
        tvName.isSingleLine = true
        tvName.ellipsize = TextUtils.TruncateAt.END

        (tvValue.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = 0
            lp.weight = 1f
            tvValue.layoutParams = lp
        }
        tvValue.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        tvValue.maxLines = 1
        tvValue.isSingleLine = true
        tvValue.ellipsize = TextUtils.TruncateAt.END
    }

    inner class HideUnmatchedBeinViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val swToggle: ZenRiveSwitchView = itemView.findViewById(R.id.sw_setting_toggle)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)
        private val goldColor = ContextCompat.getColor(itemView.context, R.color.zen_gold)
        private val isTvDevice = MobileScreenHelper.isTelevisionDevice(itemView.context)

        private var boundEnabled: Boolean = false
        private var lastBoundEnabled: Boolean? = null
        private var lastGroupPos: SettingsGroupPosition? = null

        init {
            installRowFeedback(itemView)
            ivIcon.setImageResource(R.drawable.ic_visibility_off)
            ivIcon.setColorFilter(goldColor)
            tvName.setText(R.string.setting_bein_hide_unmatched_title)
            itemView.tag = TAG_HIDE_UNMATCHED_BEIN
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.GONE
            tvValue.visibility = View.GONE
            tvValue.text = ""
            swToggle.visibility = View.VISIBLE
            swToggle.isFocusable = false
            swToggle.isFocusableInTouchMode = false

            val performToggle = {
                val next = !boundEnabled
                boundEnabled = next
                lastBoundEnabled = next
                swToggle.triggerClickPulse()
                swToggle.setChecked(next, animate = true)
                updateHideUnmatchedBein(next)
                onHideUnmatchedBeinToggle(next)
            }

            if (isTvDevice) {
                swToggle.setOnClickListener(null)
                swToggle.isClickable = false
                itemView.setOnClickListener {
                    performToggle()
                }
            } else {
                swToggle.isClickable = true
                installSwitchTouchDelegate(swToggle)
                itemView.setOnClickListener {
                    // Pressing the bar itself on mobile must not toggle the switch.
                }
                swToggle.setOnClickListener {
                    performToggle()
                }
            }
        }

        fun bind(row: PlayerListRow.HideUnmatchedBeinSetting, animateToggle: Boolean = false) {
            boundEnabled = row.enabled
            lastGroupPos = applyGroupChrome(itemView, vDivider, row.groupPos, lastGroupPos)
            val prev = lastBoundEnabled
            if (prev != row.enabled) {
                lastBoundEnabled = row.enabled
                swToggle.setChecked(row.enabled, animate = animateToggle && prev != null)
            }
        }

        fun pauseSwitch() {
            swToggle.pauseIfRunning()
        }
    }

    inner class ExperimentalBeinEpgViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val swToggle: ZenRiveSwitchView = itemView.findViewById(R.id.sw_setting_toggle)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)
        private val goldColor = ContextCompat.getColor(itemView.context, R.color.zen_gold)
        private val isTvDevice = MobileScreenHelper.isTelevisionDevice(itemView.context)

        private var boundEnabled: Boolean = false
        private var lastBoundEnabled: Boolean? = null
        private var lastGroupPos: SettingsGroupPosition? = null

        init {
            installRowFeedback(itemView)
            ivIcon.setImageResource(R.drawable.ic_science)
            ivIcon.setColorFilter(goldColor)
            tvName.setText(R.string.setting_experimental_bein_epg_title)
            itemView.tag = TAG_EXPERIMENTAL_BEIN_EPG
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.GONE
            tvValue.visibility = View.GONE
            tvValue.text = ""
            swToggle.visibility = View.VISIBLE
            swToggle.isFocusable = false
            swToggle.isFocusableInTouchMode = false

            val performToggle = {
                val next = !boundEnabled
                boundEnabled = next
                lastBoundEnabled = next
                swToggle.triggerClickPulse()
                swToggle.setChecked(next, animate = true)
                onExperimentalBeinEpgToggle(next)
                updateExperimentalBeinEpg(next)
            }

            if (isTvDevice) {
                swToggle.setOnClickListener(null)
                swToggle.isClickable = false
                itemView.setOnClickListener {
                    performToggle()
                }
            } else {
                swToggle.isClickable = true
                installSwitchTouchDelegate(swToggle)
                itemView.setOnClickListener {
                    // Pressing the bar itself on mobile must not toggle the switch.
                }
                swToggle.setOnClickListener {
                    performToggle()
                }
            }
        }

        fun bind(row: PlayerListRow.ExperimentalBeinEpgSetting, animateToggle: Boolean = false) {
            boundEnabled = row.enabled
            lastGroupPos = applyGroupChrome(itemView, vDivider, row.groupPos, lastGroupPos)
            val prev = lastBoundEnabled
            if (prev != row.enabled) {
                lastBoundEnabled = row.enabled
                swToggle.setChecked(row.enabled, animate = animateToggle && prev != null)
            }
        }

        fun pauseSwitch() {
            swToggle.pauseIfRunning()
        }
    }

    inner class FullHlsModeViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val swToggle: ZenRiveSwitchView = itemView.findViewById(R.id.sw_setting_toggle)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)
        private val goldColor = ContextCompat.getColor(itemView.context, R.color.zen_gold)
        private val isTvDevice = MobileScreenHelper.isTelevisionDevice(itemView.context)

        private var boundEnabled: Boolean = true
        private var lastBoundEnabled: Boolean? = null
        private var lastGroupPos: SettingsGroupPosition? = null

        init {
            installRowFeedback(itemView)
            ivIcon.setImageResource(R.drawable.ic_hls)
            ivIcon.setColorFilter(goldColor)
            tvName.setText(R.string.setting_full_hls_mode_title)
            itemView.tag = TAG_FULL_HLS_MODE
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.GONE
            tvValue.visibility = View.GONE
            tvValue.text = ""
            swToggle.visibility = View.VISIBLE
            swToggle.isFocusable = false
            swToggle.isFocusableInTouchMode = false

            val performToggle = {
                val next = !boundEnabled
                boundEnabled = next
                lastBoundEnabled = next
                swToggle.triggerClickPulse()
                swToggle.setChecked(next, animate = true)
                updateFullHlsMode(next)
                onFullHlsModeToggle(next)
            }

            if (isTvDevice) {
                swToggle.setOnClickListener(null)
                swToggle.isClickable = false
                itemView.setOnClickListener {
                    performToggle()
                }
            } else {
                swToggle.isClickable = true
                installSwitchTouchDelegate(swToggle)
                itemView.setOnClickListener {
                    // Pressing the bar itself on mobile must not toggle the switch.
                }
                swToggle.setOnClickListener {
                    performToggle()
                }
            }
        }

        fun bind(row: PlayerListRow.FullHlsModeSetting, animateToggle: Boolean = false) {
            boundEnabled = row.enabled
            lastGroupPos = applyGroupChrome(itemView, vDivider, row.groupPos, lastGroupPos)
            val prev = lastBoundEnabled
            if (prev != row.enabled) {
                lastBoundEnabled = row.enabled
                swToggle.setChecked(row.enabled, animate = animateToggle && prev != null)
            }
        }

        fun pauseSwitch() {
            swToggle.pauseIfRunning()
        }
    }

    inner class StalkerhekViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val swToggle: ZenRiveSwitchView = itemView.findViewById(R.id.sw_setting_toggle)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)
        private val goldColor = ContextCompat.getColor(itemView.context, R.color.zen_gold)
        private val isTvDevice = MobileScreenHelper.isTelevisionDevice(itemView.context)

        private var boundEnabled: Boolean = true
        private var lastBoundEnabled: Boolean? = null
        private var lastGroupPos: SettingsGroupPosition? = null

        init {
            installRowFeedback(itemView)
            ivIcon.setImageResource(R.drawable.ic_lan)
            ivIcon.setColorFilter(goldColor)
            tvName.setText(R.string.setting_stalkerhek_title)
            itemView.tag = TAG_STALKERHEK
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.GONE
            tvValue.visibility = View.GONE
            tvValue.text = ""
            swToggle.visibility = View.VISIBLE
            swToggle.isFocusable = false
            swToggle.isFocusableInTouchMode = false

            val performToggle = {
                val next = !boundEnabled
                boundEnabled = next
                lastBoundEnabled = next
                swToggle.triggerClickPulse()
                swToggle.setChecked(next, animate = true)
                updateStalkerhek(next)
                if (next && tokenlessPlaybackEnabled) {
                    updateTokenlessPlayback(false)
                }
                onStalkerhekToggle(next)
            }

            if (isTvDevice) {
                swToggle.setOnClickListener(null)
                swToggle.isClickable = false
                itemView.setOnClickListener {
                    performToggle()
                }
            } else {
                swToggle.isClickable = true
                installSwitchTouchDelegate(swToggle)
                itemView.setOnClickListener {
                    // Pressing the bar itself on mobile must not toggle the switch.
                }
                swToggle.setOnClickListener {
                    performToggle()
                }
            }
        }

        fun bind(row: PlayerListRow.StalkerhekSetting, animateToggle: Boolean = false) {
            boundEnabled = row.enabled
            lastGroupPos = applyGroupChrome(itemView, vDivider, row.groupPos, lastGroupPos)
            val prev = lastBoundEnabled
            if (prev != row.enabled) {
                lastBoundEnabled = row.enabled
                swToggle.setChecked(row.enabled, animate = animateToggle && prev != null)
            }
        }

        fun pauseSwitch() {
            swToggle.pauseIfRunning()
        }
    }

    inner class TokenlessPlaybackViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val swToggle: ZenRiveSwitchView = itemView.findViewById(R.id.sw_setting_toggle)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)
        private val goldColor = ContextCompat.getColor(itemView.context, R.color.zen_gold)
        private val isTvDevice = MobileScreenHelper.isTelevisionDevice(itemView.context)

        private var boundEnabled: Boolean = false
        private var lastBoundEnabled: Boolean? = null
        private var lastGroupPos: SettingsGroupPosition? = null

        init {
            installRowFeedback(itemView)
            ivIcon.setImageResource(R.drawable.ic_key_off)
            ivIcon.setColorFilter(goldColor)
            tvName.setText(R.string.setting_tokenless_playback_title)
            itemView.tag = TAG_TOKENLESS_PLAYBACK
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.GONE
            tvValue.visibility = View.GONE
            tvValue.text = ""
            swToggle.visibility = View.VISIBLE
            swToggle.isFocusable = false
            swToggle.isFocusableInTouchMode = false

            val performToggle = {
                val next = !boundEnabled
                boundEnabled = next
                lastBoundEnabled = next
                swToggle.triggerClickPulse()
                swToggle.setChecked(next, animate = true)
                updateTokenlessPlayback(next)
                if (next && stalkerhekEnabled) {
                    updateStalkerhek(false)
                }
                onTokenlessPlaybackToggle(next)
            }

            if (isTvDevice) {
                swToggle.setOnClickListener(null)
                swToggle.isClickable = false
                itemView.setOnClickListener {
                    performToggle()
                }
            } else {
                swToggle.isClickable = true
                installSwitchTouchDelegate(swToggle)
                itemView.setOnClickListener {
                    // Pressing the bar itself on mobile must not toggle the switch.
                }
                swToggle.setOnClickListener {
                    performToggle()
                }
            }
        }

        fun bind(row: PlayerListRow.TokenlessPlaybackSetting, animateToggle: Boolean = false) {
            boundEnabled = row.enabled
            lastGroupPos = applyGroupChrome(itemView, vDivider, row.groupPos, lastGroupPos)
            val prev = lastBoundEnabled
            if (prev != row.enabled) {
                lastBoundEnabled = row.enabled
                swToggle.setChecked(row.enabled, animate = animateToggle && prev != null)
            }
        }

        fun pauseSwitch() {
            swToggle.pauseIfRunning()
        }
    }

    inner class LoggingViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)
        private val goldColor = ContextCompat.getColor(itemView.context, R.color.zen_gold)
        private val recordingColor = 0xFFFF6B6B.toInt()
        private var lastGroupPos: SettingsGroupPosition? = null

        init {
            installRowFeedback(itemView)
            ivIcon.setImageResource(R.drawable.ic_log_record)
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.GONE
            itemView.tag = TAG_LOGGING
            itemView.setOnClickListener {
                if (!consumeRowClick()) return@setOnClickListener
                onLoggingClick()
            }
        }

        fun bind(row: PlayerListRow.LoggingSetting) {
            lastGroupPos = applyGroupChrome(itemView, vDivider, row.groupPos, lastGroupPos)
            if (row.isLogging) {
                ivIcon.setColorFilter(recordingColor)
                tvName.setText(R.string.setting_logging_stop)
                tvValue.visibility = View.VISIBLE
                tvValue.setText(R.string.setting_logging_status_on)
                tvValue.setTextColor(recordingColor)
            } else {
                ivIcon.setColorFilter(goldColor)
                tvName.setText(R.string.setting_logging_start)
                tvValue.visibility = View.GONE
                tvValue.text = ""
            }
        }
    }
}
