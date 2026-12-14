package com.example.ui.adapter

import android.content.Context
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.model.VideoPlayerApp
import com.example.data.search.SearchMatcher
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.StarterTab
import com.example.ui.util.FocusUtils
import com.example.ui.view.ZenSpringSwitch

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
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.SINGLE
    ) : PlayerListRow()

    data class LiveM3u8Setting(
        val enabled: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.TOP
    ) : PlayerListRow()

    data class HlsProxySetting(
        val enabled: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.MIDDLE
    ) : PlayerListRow()

    data class FastRecoverySetting(
        val enabled: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.BOTTOM
    ) : PlayerListRow()

    data class StarterTabSetting(
        val starterTab: StarterTab,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.TOP
    ) : PlayerListRow()

    data class MatchSourceSetting(
        val mode: MatchSourceMode,
        val beinCategoryName: String,
        val useKooraDefault: Boolean = false,
        val baseSource: com.example.data.settings.BaseMatchSource =
            if (useKooraDefault) com.example.data.settings.BaseMatchSource.KOORA else com.example.data.settings.BaseMatchSource.DEFAULT,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.MIDDLE
    ) : PlayerListRow()

    data class SmoothAnimationsSetting(
        val enabled: Boolean,
        val groupPos: SettingsGroupPosition = SettingsGroupPosition.BOTTOM
    ) : PlayerListRow()
}

class PlayerAdapter(
    private val onPlayerSelected: (VideoPlayerApp) -> Unit,
    private val onLiveM3u8Toggled: (Boolean) -> Unit = {},
    private val onFastRecoveryToggled: (Boolean) -> Unit = {},
    private val onStarterTabClick: () -> Unit = {},
    private val onMatchSourceClick: () -> Unit = {},
    private val onSmoothAnimationsToggled: (Boolean) -> Unit = {},
    private val onHlsProxyToggled: (Boolean) -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<PlayerListRow>()
    private var rawPlayers: List<VideoPlayerApp> = emptyList()
    private var selectedPackage: String? = null
    private var liveM3u8Enabled: Boolean = false
    private var hlsProxyEnabled: Boolean = true
    private var fastRecoveryEnabled: Boolean = true
    private var starterTab: StarterTab = StarterTab.FAVORITES
    private var matchSourceMode: MatchSourceMode = MatchSourceMode.DEFAULT
    private var beinCategoryName: String = ""
    private var useKooraDefault: Boolean = false
    private var baseSource: com.example.data.settings.BaseMatchSource = com.example.data.settings.BaseMatchSource.DEFAULT
    private var smoothAnimationsEnabled: Boolean = true
    private var searchQuery: String = ""
    private var boundContext: Context? = null
    private var lastRowClickAtMs: Long = Long.MIN_VALUE

    init {
        setHasStableIds(true)
    }

    companion object {
        private const val VIEW_TYPE_PLAYER = 0
        private const val VIEW_TYPE_SETTING_M3U8 = 1
        private const val VIEW_TYPE_SETTING_FAST_RECOVERY = 2
        private const val VIEW_TYPE_SETTING_STARTER_TAB = 4
        private const val VIEW_TYPE_SETTING_MATCH_SOURCE = 5
        private const val VIEW_TYPE_HEADER = 6
        private const val VIEW_TYPE_FOOTER = 7
        private const val VIEW_TYPE_SETTING_SMOOTH_ANIMATIONS = 8
        private const val VIEW_TYPE_SETTING_HLS_PROXY = 9
        private const val ROW_CLICK_DEBOUNCE_MS = 220L

        const val TAG_PLAYER_BUILTIN = "setting_player_builtin"
        const val TAG_PLAYER_DEFAULT = "setting_player_default"
        const val TAG_LIVE_M3U8 = "setting_live_m3u8"
        const val TAG_HLS_PROXY = "setting_hls_proxy"
        const val TAG_FAST_RECOVERY = "setting_fast_recovery"
        const val TAG_STARTER_TAB = "setting_starter_tab"
        const val TAG_MATCH_SOURCE = "setting_matches_source"
        const val TAG_SMOOTH_ANIMATIONS = "setting_smooth_animations"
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
            is PlayerListRow.LiveM3u8Setting -> TAG_LIVE_M3U8
            is PlayerListRow.HlsProxySetting -> TAG_HLS_PROXY
            is PlayerListRow.FastRecoverySetting -> TAG_FAST_RECOVERY
            is PlayerListRow.StarterTabSetting -> TAG_STARTER_TAB
            is PlayerListRow.MatchSourceSetting -> TAG_MATCH_SOURCE
            is PlayerListRow.SmoothAnimationsSetting -> TAG_SMOOTH_ANIMATIONS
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
        return when (val row = items[position]) {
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
            is PlayerListRow.LiveM3u8Setting -> 4L shl 32
            is PlayerListRow.HlsProxySetting -> 10L shl 32
            is PlayerListRow.FastRecoverySetting -> 5L shl 32
            is PlayerListRow.StarterTabSetting -> 7L shl 32
            is PlayerListRow.MatchSourceSetting -> 8L shl 32
            is PlayerListRow.SmoothAnimationsSetting -> 9L shl 32
        }
    }

    fun submitData(
        newList: List<VideoPlayerApp>,
        currentPrefPackage: String?,
        liveM3u8Enabled: Boolean = false,
        fastRecoveryEnabled: Boolean = true,
        starterTab: StarterTab = StarterTab.FAVORITES,
        matchSourceMode: MatchSourceMode = MatchSourceMode.DEFAULT,
        beinCategoryName: String = "",
        useKooraDefault: Boolean = false,
        baseSource: com.example.data.settings.BaseMatchSource =
            if (useKooraDefault) com.example.data.settings.BaseMatchSource.KOORA else com.example.data.settings.BaseMatchSource.DEFAULT,
        smoothAnimationsEnabled: Boolean = true,
        hlsProxyEnabled: Boolean = this.hlsProxyEnabled,
        query: String = searchQuery
    ) {
        this.rawPlayers = newList
        this.selectedPackage = currentPrefPackage
        this.liveM3u8Enabled = liveM3u8Enabled
        this.hlsProxyEnabled = hlsProxyEnabled
        this.fastRecoveryEnabled = fastRecoveryEnabled
        this.starterTab = starterTab
        this.matchSourceMode = matchSourceMode
        this.beinCategoryName = beinCategoryName
        this.useKooraDefault = useKooraDefault
        this.baseSource = baseSource
        this.smoothAnimationsEnabled = smoothAnimationsEnabled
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

    private fun groupPositionFor(index: Int, count: Int): SettingsGroupPosition = when {
        count <= 1 -> SettingsGroupPosition.SINGLE
        index == 0 -> SettingsGroupPosition.TOP
        index == count - 1 -> SettingsGroupPosition.BOTTOM
        else -> SettingsGroupPosition.MIDDLE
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
            matchingPlayers.forEachIndexed { idx, app ->
                items.add(
                    PlayerListRow.PlayerOption(
                        app = app,
                        groupPos = groupPositionFor(idx, matchingPlayers.size)
                    )
                )
            }
            items.add(PlayerListRow.SectionFooter(R.string.settings_footer_playback))
        }

        val showLiveM3u8 = prepared == null || context == null ||
            prepared.matches(context.getString(R.string.setting_live_m3u8_title))
        val showHlsProxy = prepared == null || context == null ||
            prepared.matches(context.getString(R.string.setting_hls_proxy_title))
        val showFastRecovery = prepared == null || context == null ||
            prepared.matches(context.getString(R.string.setting_fast_recovery_title))
        val videoCount = (if (showLiveM3u8) 1 else 0) +
            (if (showHlsProxy) 1 else 0) +
            (if (showFastRecovery) 1 else 0)
        if (videoCount > 0) {
            items.add(PlayerListRow.SectionHeader(R.string.settings_section_video))
            var vIdx = 0
            if (showLiveM3u8) {
                items.add(
                    PlayerListRow.LiveM3u8Setting(
                        enabled = liveM3u8Enabled,
                        groupPos = groupPositionFor(vIdx++, videoCount)
                    )
                )
            }
            if (showHlsProxy) {
                items.add(
                    PlayerListRow.HlsProxySetting(
                        enabled = hlsProxyEnabled,
                        groupPos = groupPositionFor(vIdx++, videoCount)
                    )
                )
            }
            if (showFastRecovery) {
                items.add(
                    PlayerListRow.FastRecoverySetting(
                        enabled = fastRecoveryEnabled,
                        groupPos = groupPositionFor(vIdx, videoCount)
                    )
                )
            }
            items.add(PlayerListRow.SectionFooter(R.string.settings_footer_video))
        }

        val showStarter = prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_starter_tab_title)} ${starterTab.getDisplayName(context)}"
            )
        val showMatchSource = prepared == null || context == null ||
            prepared.matches(
                "${context.getString(R.string.setting_matches_source_title)} ${matchSourceMode.getDisplayName(context)} $beinCategoryName"
            )
        val showSmoothAnimations = prepared == null || context == null ||
            prepared.matches(context.getString(R.string.setting_smooth_animations_title))
        val generalCount = (if (showStarter) 1 else 0) +
            (if (showMatchSource) 1 else 0) +
            (if (showSmoothAnimations) 1 else 0)
        if (generalCount > 0) {
            items.add(PlayerListRow.SectionHeader(R.string.settings_section_general))
            var idx = 0
            if (showStarter) {
                items.add(
                    PlayerListRow.StarterTabSetting(
                        starterTab = starterTab,
                        groupPos = groupPositionFor(idx++, generalCount)
                    )
                )
            }
            if (showMatchSource) {
                items.add(
                    PlayerListRow.MatchSourceSetting(
                        mode = matchSourceMode,
                        beinCategoryName = beinCategoryName,
                        useKooraDefault = useKooraDefault,
                        baseSource = baseSource,
                        groupPos = groupPositionFor(idx++, generalCount)
                    )
                )
            }
            if (showSmoothAnimations) {
                items.add(
                    PlayerListRow.SmoothAnimationsSetting(
                        enabled = smoothAnimationsEnabled,
                        groupPos = groupPositionFor(idx, generalCount)
                    )
                )
            }
            items.add(PlayerListRow.SectionFooter(R.string.settings_footer_general))
        }
    }

    fun updateStarterTab(newTab: StarterTab) {
        this.starterTab = newTab
        val idx = items.indexOfFirst { it is PlayerListRow.StarterTabSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.StarterTabSetting
            items[idx] = prev.copy(starterTab = newTab)
            notifyItemChanged(idx)
        } else {
            notifyDataSetChanged()
        }
    }

    fun updateMatchSource(
        mode: MatchSourceMode,
        categoryName: String,
        useKooraDefault: Boolean = this.useKooraDefault,
        baseSource: com.example.data.settings.BaseMatchSource =
            if (useKooraDefault) com.example.data.settings.BaseMatchSource.KOORA else this.baseSource
    ) {
        this.matchSourceMode = mode
        this.beinCategoryName = categoryName
        this.useKooraDefault = useKooraDefault
        this.baseSource = baseSource
        val idx = items.indexOfFirst { it is PlayerListRow.MatchSourceSetting }
        if (idx >= 0) {
            val prev = items[idx] as PlayerListRow.MatchSourceSetting
            items[idx] = prev.copy(
                mode = mode,
                beinCategoryName = categoryName,
                useKooraDefault = useKooraDefault,
                baseSource = baseSource
            )
            notifyItemChanged(idx)
        } else {
            notifyDataSetChanged()
        }
    }

    override fun getItemViewType(position: Int): Int {
        return when (items[position]) {
            is PlayerListRow.SectionHeader -> VIEW_TYPE_HEADER
            is PlayerListRow.SectionFooter -> VIEW_TYPE_FOOTER
            is PlayerListRow.PlayerOption -> VIEW_TYPE_PLAYER
            is PlayerListRow.LiveM3u8Setting -> VIEW_TYPE_SETTING_M3U8
            is PlayerListRow.HlsProxySetting -> VIEW_TYPE_SETTING_HLS_PROXY
            is PlayerListRow.FastRecoverySetting -> VIEW_TYPE_SETTING_FAST_RECOVERY
            is PlayerListRow.StarterTabSetting -> VIEW_TYPE_SETTING_STARTER_TAB
            is PlayerListRow.MatchSourceSetting -> VIEW_TYPE_SETTING_MATCH_SOURCE
            is PlayerListRow.SmoothAnimationsSetting -> VIEW_TYPE_SETTING_SMOOTH_ANIMATIONS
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
            VIEW_TYPE_SETTING_M3U8,
            VIEW_TYPE_SETTING_HLS_PROXY,
            VIEW_TYPE_SETTING_FAST_RECOVERY,
            VIEW_TYPE_SETTING_SMOOTH_ANIMATIONS -> SettingToggleViewHolder(
                inflater.inflate(R.layout.item_player_row, parent, false)
            )
            VIEW_TYPE_SETTING_STARTER_TAB -> StarterTabViewHolder(
                inflater.inflate(R.layout.item_player_row, parent, false)
            )
            VIEW_TYPE_SETTING_MATCH_SOURCE -> MatchSourceViewHolder(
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
            is PlayerListRow.LiveM3u8Setting -> (holder as SettingToggleViewHolder).bindLiveM3u8(row)
            is PlayerListRow.HlsProxySetting -> (holder as SettingToggleViewHolder).bindHlsProxy(row)
            is PlayerListRow.FastRecoverySetting -> (holder as SettingToggleViewHolder).bindFastRecovery(row)
            is PlayerListRow.StarterTabSetting -> (holder as StarterTabViewHolder).bind(row)
            is PlayerListRow.MatchSourceSetting -> (holder as MatchSourceViewHolder).bind(row)
            is PlayerListRow.SmoothAnimationsSetting -> (holder as SettingToggleViewHolder).bindSmoothAnimations(row)
        }
    }

    override fun getItemCount(): Int = items.size

    private fun applyGroupChrome(
        itemView: View,
        divider: View,
        groupPos: SettingsGroupPosition
    ) {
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
    }

    private fun installRowFeedback(itemView: View) {
        FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(itemView)
        FocusUtils.applyDpadPressFeedback(itemView)
    }

    inner class HeaderViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvHeader: TextView = itemView.findViewById(R.id.tv_settings_section_header)
        fun bind(@StringRes titleRes: Int) {
            tvHeader.setText(titleRes)
        }
    }

    inner class FooterViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvFooter: TextView = itemView.findViewById(R.id.tv_settings_section_footer)
        fun bind(@StringRes textRes: Int) {
            tvFooter.setText(textRes)
        }
    }

    inner class PlayerViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvSelected: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val swToggle: ZenSpringSwitch = itemView.findViewById(R.id.sw_setting_toggle)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)

        init {
            installRowFeedback(itemView)
        }

        fun bind(row: PlayerListRow.PlayerOption) {
            val ctx = itemView.context
            val player = row.app
            tvName.text = player.label
            itemView.tag = when {
                player.isBuiltIn -> TAG_PLAYER_BUILTIN
                player.isSystemDefault -> TAG_PLAYER_DEFAULT
                else -> "setting_player_${player.packageName}"
            }
            applyGroupChrome(itemView, vDivider, row.groupPos)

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
            swToggle.visibility = View.GONE
            ivChevron.visibility = View.GONE
            ivCheck.visibility = if (isSelected) View.VISIBLE else View.GONE

            itemView.setOnClickListener {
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
                    notifyItemChanged(oldPos)
                }
                if (clickedPos != RecyclerView.NO_POSITION) {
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
    }

    inner class SettingToggleViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvBadge: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val swToggle: ZenSpringSwitch = itemView.findViewById(R.id.sw_setting_toggle)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)

        init {
            installRowFeedback(itemView)
        }

        private fun bindToggle(
            @DrawableRes iconRes: Int,
            @StringRes titleRes: Int,
            tag: String,
            enabled: Boolean,
            groupPos: SettingsGroupPosition,
            onToggleClick: (Boolean, Int) -> Unit
        ) {
            val ctx = itemView.context
            ivIcon.setImageResource(iconRes)
            ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
            tvName.text = ctx.getString(titleRes)
            itemView.tag = tag
            applyGroupChrome(itemView, vDivider, groupPos)

            tvBadge.visibility = View.GONE
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.GONE
            swToggle.visibility = View.VISIBLE
            swToggle.setChecked(enabled, animate = false)

            itemView.setOnClickListener {
                if (!consumeRowClick()) return@setOnClickListener
                val pos = bindingAdapterPosition
                onToggleClick(pos != RecyclerView.NO_POSITION, pos)
            }
        }

        fun bindLiveM3u8(row: PlayerListRow.LiveM3u8Setting) {
            bindToggle(
                iconRes = R.drawable.ic_stalker_live,
                titleRes = R.string.setting_live_m3u8_title,
                tag = TAG_LIVE_M3U8,
                enabled = row.enabled,
                groupPos = row.groupPos
            ) { hasPos, pos ->
                val newState = !liveM3u8Enabled
                liveM3u8Enabled = newState
                if (hasPos) {
                    items[pos] = PlayerListRow.LiveM3u8Setting(newState, row.groupPos)
                }
                swToggle.setChecked(newState, animate = true)
                onLiveM3u8Toggled(newState)
            }
        }

        fun bindHlsProxy(row: PlayerListRow.HlsProxySetting) {
            bindToggle(
                iconRes = R.drawable.ic_hls_proxy,
                titleRes = R.string.setting_hls_proxy_title,
                tag = TAG_HLS_PROXY,
                enabled = row.enabled,
                groupPos = row.groupPos
            ) { hasPos, pos ->
                val newState = !hlsProxyEnabled
                hlsProxyEnabled = newState
                if (hasPos) {
                    items[pos] = PlayerListRow.HlsProxySetting(newState, row.groupPos)
                }
                swToggle.setChecked(newState, animate = true)
                onHlsProxyToggled(newState)
            }
        }

        fun bindFastRecovery(row: PlayerListRow.FastRecoverySetting) {
            bindToggle(
                iconRes = R.drawable.ic_fast_recovery,
                titleRes = R.string.setting_fast_recovery_title,
                tag = TAG_FAST_RECOVERY,
                enabled = row.enabled,
                groupPos = row.groupPos
            ) { hasPos, pos ->
                val newState = !fastRecoveryEnabled
                fastRecoveryEnabled = newState
                if (hasPos) {
                    items[pos] = PlayerListRow.FastRecoverySetting(newState, row.groupPos)
                }
                swToggle.setChecked(newState, animate = true)
                onFastRecoveryToggled(newState)
            }
        }

        fun bindSmoothAnimations(row: PlayerListRow.SmoothAnimationsSetting) {
            bindToggle(
                iconRes = R.drawable.ic_smooth_animations,
                titleRes = R.string.setting_smooth_animations_title,
                tag = TAG_SMOOTH_ANIMATIONS,
                enabled = row.enabled,
                groupPos = row.groupPos
            ) { hasPos, pos ->
                val newState = !smoothAnimationsEnabled
                smoothAnimationsEnabled = newState
                if (hasPos) {
                    items[pos] = PlayerListRow.SmoothAnimationsSetting(newState, row.groupPos)
                }
                swToggle.setChecked(newState, animate = true)
                onSmoothAnimationsToggled(newState)
            }
        }
    }

    inner class StarterTabViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val swToggle: ZenSpringSwitch = itemView.findViewById(R.id.sw_setting_toggle)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)

        init {
            installRowFeedback(itemView)
        }

        fun bind(row: PlayerListRow.StarterTabSetting) {
            val ctx = itemView.context
            val tab = row.starterTab
            val tabIconRes = when (tab) {
                StarterTab.HOME -> R.drawable.ic_nav_home
                StarterTab.FAVORITES -> R.drawable.ic_nav_favorites
                StarterTab.MATCHES -> R.drawable.ic_nav_matches
                StarterTab.SETTINGS -> R.drawable.ic_nav_settings
            }
            ivIcon.setImageResource(tabIconRes)
            ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
            tvName.text = ctx.getString(R.string.setting_starter_tab_title)
            itemView.tag = TAG_STARTER_TAB
            applyGroupChrome(itemView, vDivider, row.groupPos)

            swToggle.visibility = View.GONE
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.VISIBLE
            tvValue.visibility = View.VISIBLE
            tvValue.text = tab.getDisplayName(ctx)
            tvValue.setTextColor(ContextCompat.getColor(ctx, R.color.zen_text_secondary))

            itemView.setOnClickListener {
                if (!consumeRowClick()) return@setOnClickListener
                onStarterTabClick()
            }
        }
    }

    inner class MatchSourceViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.iv_player_icon)
        private val tvName: TextView = itemView.findViewById(R.id.tv_player_name)
        private val tvValue: TextView = itemView.findViewById(R.id.tv_player_selected)
        private val swToggle: ZenSpringSwitch = itemView.findViewById(R.id.sw_setting_toggle)
        private val ivCheck: ImageView = itemView.findViewById(R.id.iv_setting_check)
        private val ivChevron: ImageView = itemView.findViewById(R.id.iv_setting_chevron)
        private val vDivider: View = itemView.findViewById(R.id.v_settings_divider)

        init {
            installRowFeedback(itemView)
        }

        fun bind(row: PlayerListRow.MatchSourceSetting) {
            val ctx = itemView.context
            val mode = row.mode
            val categoryName = row.beinCategoryName
            ivIcon.setImageResource(R.drawable.ic_nav_matches)
            ivIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.zen_gold))
            tvName.text = ctx.getString(R.string.setting_matches_source_title)
            itemView.tag = TAG_MATCH_SOURCE
            applyGroupChrome(itemView, vDivider, row.groupPos)

            swToggle.visibility = View.GONE
            ivCheck.visibility = View.GONE
            ivChevron.visibility = View.VISIBLE
            tvValue.visibility = View.VISIBLE
            val baseName = when (row.baseSource) {
                com.example.data.settings.BaseMatchSource.KOORA -> ctx.getString(R.string.match_source_koora_name)
                com.example.data.settings.BaseMatchSource.KOORA_TV -> ctx.getString(R.string.match_source_kooratv_name)
                com.example.data.settings.BaseMatchSource.DEFAULT -> ctx.getString(R.string.match_source_default_name)
            }
            if (mode == MatchSourceMode.BEIN_SPORTS_AR) {
                val beinBase = if (row.baseSource != com.example.data.settings.BaseMatchSource.DEFAULT) {
                    "${ctx.getString(R.string.match_source_bein_name)} ($baseName)"
                } else {
                    ctx.getString(R.string.match_source_bein_name)
                }
                val label = if (categoryName.isNotBlank()) {
                    "$beinBase • $categoryName"
                } else {
                    beinBase
                }
                tvValue.text = label
                tvValue.setTextColor(ContextCompat.getColor(ctx, R.color.zen_gold))
            } else if (row.baseSource != com.example.data.settings.BaseMatchSource.DEFAULT) {
                tvValue.text = baseName
                tvValue.setTextColor(ContextCompat.getColor(ctx, R.color.zen_gold))
            } else {
                tvValue.text = ctx.getString(R.string.match_source_default_name)
                tvValue.setTextColor(ContextCompat.getColor(ctx, R.color.zen_text_secondary))
            }

            itemView.setOnClickListener {
                if (!consumeRowClick()) return@setOnClickListener
                onMatchSourceClick()
            }
        }
    }
}
