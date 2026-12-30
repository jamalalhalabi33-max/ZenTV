package com.example.ui.adapter

import android.content.Context
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.util.TypedValue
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
import com.example.data.matches.BeinArabicEpgRepository
import com.example.data.matches.MatchStatus
import com.example.data.matches.SportMatch
import com.example.ui.MatchCardDrawableFactory
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper

/**
 * Lightweight 2-column grid adapter for Today's Matches:
 * - Displays vertically centered team crest logos with symmetric proportions across mobile & TV.
 * - Live matches: subtle crimson red tint + bold "VS" (clickable).
 * - Ended matches: muted dark gray tint + final score (not clickable).
 * - Upcoming matches: subtle warm yellow-gold tint + 24-hour kickoff time (not clickable).
 */
class MatchesAdapter(
    private val onMatchClick: (SportMatch, Int) -> Unit
) : ListAdapter<SportMatch, MatchesAdapter.MatchViewHolder>(MatchDiffCallback) {

    private var lastLiveStates: Map<String, Boolean> = emptyMap()
    private var cachedLayoutTier: LayoutTier? = null

    @Volatile
    private var isFastScrolling: Boolean = false

    enum class LayoutTier { MOBILE_PORTRAIT, MOBILE_SHORT_LANDSCAPE, STANDARD }

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        return getItem(position).id.hashCode().toLong()
    }

    fun setScrolling(fastFling: Boolean) {
        isFastScrolling = fastFling
    }

    fun refreshLayoutTier(context: Context) {
        val next = computeLayoutTier(context)
        if (cachedLayoutTier != next) {
            cachedLayoutTier = next
            if (itemCount > 0) {
                notifyItemRangeChanged(0, itemCount, PAYLOAD_LAYOUT_TIER)
            }
        }
    }

    private fun computeLayoutTier(ctx: Context): LayoutTier {
        val isTv = MobileScreenHelper.isTelevisionDevice(ctx)
        if (isTv) return LayoutTier.STANDARD
        val isMobilePortrait = MobileScreenHelper.isPortrait(ctx)
        val isShortLand = !isMobilePortrait && MobileScreenHelper.isShortLandscape(ctx)
        return when {
            isMobilePortrait -> LayoutTier.MOBILE_PORTRAIT
            isShortLand -> LayoutTier.MOBILE_SHORT_LANDSCAPE
            else -> LayoutTier.STANDARD
        }
    }

    private fun currentLayoutTier(ctx: Context): LayoutTier {
        return cachedLayoutTier ?: computeLayoutTier(ctx).also { cachedLayoutTier = it }
    }

    /**
     * Submits a fresh list of matches and ensures any item whose wall-clock `isLiveNow` state
     * changed since the previous bind is rebound immediately even if raw model fields match.
     */
    fun submitMatches(list: List<SportMatch>, onCommitted: (() -> Unit)? = null) {
        val nowMs = System.currentTimeMillis()
        val prevStates = lastLiveStates
        val nextStates = HashMap<String, Boolean>(list.size)
        for (item in list) {
            nextStates[item.id] = item.isLiveNow(nowMs)
        }
        lastLiveStates = nextStates

        submitList(list) {
            for (i in list.indices) {
                val item = list[i]
                val wasLive = prevStates[item.id]
                val isLive = nextStates[item.id] ?: false
                if (wasLive != null && wasLive != isLive) {
                    notifyItemChanged(i)
                }
            }
            onCommitted?.invoke()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MatchViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_match_card, parent, false)
        return MatchViewHolder(view)
    }

    override fun onBindViewHolder(holder: MatchViewHolder, position: Int) {
        val match = getItem(position)
        val nowMs = System.currentTimeMillis()
        holder.bind(match, nowMs, currentLayoutTier(holder.itemView.context))
        if (!isFastScrolling) {
            val ctx = holder.itemView.context
            val loader = TvImageLoader.get(ctx)
            val end = minOf(itemCount, position + 5)
            for (idx in (position + 1) until end) {
                val upcoming = getItem(idx)
                loader.preloadMatchTeamLogo(ctx, upcoming.homeLogo)
                loader.preloadMatchTeamLogo(ctx, upcoming.awayLogo)
            }
        }
    }

    override fun onBindViewHolder(
        holder: MatchViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_LAYOUT_TIER)) {
            val match = getItem(position)
            holder.bind(match, System.currentTimeMillis(), currentLayoutTier(holder.itemView.context))
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: MatchViewHolder) {
        super.onViewRecycled(holder)
        holder.recycle()
    }

    inner class MatchViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivHomeLogo: ImageView = itemView.findViewById(R.id.iv_match_home_logo)
        private val ivAwayLogo: ImageView = itemView.findViewById(R.id.iv_match_away_logo)
        private val centerCol: View = itemView.findViewById(R.id.match_center_column)
        private val tvCenterMain: TextView = itemView.findViewById(R.id.tv_match_vs)
        private val tvCenterSub: TextView = itemView.findViewById(R.id.tv_match_status)

        private val colorPrimary = ContextCompat.getColor(itemView.context, R.color.zen_text_primary)
        private val colorMuted = ContextCompat.getColor(itemView.context, R.color.zen_text_muted)
        private val colorGold = ContextCompat.getColor(itemView.context, R.color.zen_gold)
        private val colorEndedScore = ContextCompat.getColor(itemView.context, R.color.zen_match_ended_score)
        private val strVs = itemView.context.getString(R.string.match_vs)
        private val strFt = itemView.context.getString(R.string.match_ft)
        private val density = itemView.resources.displayMetrics.density

        private var boundMatch: SportMatch? = null
        private var lastAppliedTier: LayoutTier? = null
        private var lastVisualMode: Int = -1 // 0=live, 1=ended_score, 2=ended_ft, 3=upcoming
        private var lastCompactMode: Boolean? = null
        private var lastBgStyle: MatchCardDrawableFactory.Style? = null
        private var lastBgRadiusDp: Float = -1f
        private var lastHomeLogoUrl: String? = null
        private var lastAwayLogoUrl: String? = null
        private var lastKickoffRaw: String? = null
        private var lastKickoffFormatted: String = "TBD"

        private val liveClickListener = View.OnClickListener {
            val pos = bindingAdapterPosition
            val m = boundMatch
            if (pos != RecyclerView.NO_POSITION && m != null && m.isLiveNow(System.currentTimeMillis())) {
                onMatchClick(m, pos)
            }
        }

        init {
            val isTv = MobileScreenHelper.isTelevisionDevice(itemView.context)
            val focusScale = if (isTv) TV_FOCUS_SCALE else 1.0f
            val focusElevation = if (isTv) 2f else 0f
            FocusUtils.applyFocusHighlight(itemView, scale = focusScale, elevationDp = focusElevation, duration = 150L)
            FocusUtils.applyPressFeedback(itemView, pressScale = 0.97f)
            FocusUtils.applyDpadPressFeedback(itemView, pressFactor = 0.97f)
        }

        private fun dp(v: Float): Int = (v * density).toInt()

        private fun applyResponsiveProportions(tier: LayoutTier) {
            if (lastAppliedTier == tier) return
            lastAppliedTier = tier

            val lpCard = itemView.layoutParams as? ViewGroup.MarginLayoutParams
            val lpHome = ivHomeLogo.layoutParams
            val lpAway = ivAwayLogo.layoutParams
            val lpCenter = centerCol.layoutParams as? ViewGroup.MarginLayoutParams

            ivHomeLogo.cropToPadding = false
            ivAwayLogo.cropToPadding = false
            ivHomeLogo.scaleType = ImageView.ScaleType.FIT_CENTER
            ivAwayLogo.scaleType = ImageView.ScaleType.FIT_CENTER
            when (tier) {
                LayoutTier.MOBILE_PORTRAIT -> {
                    itemView.minimumHeight = dp(90f)
                    itemView.setPadding(dp(5f), dp(8f), dp(5f), dp(8f))
                    lpCard?.setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
                    val logoSize = dp(52f)
                    val logoPad = dp(2f)
                    lpHome.width = logoSize
                    lpHome.height = logoSize
                    lpAway.width = logoSize
                    lpAway.height = logoSize
                    ivHomeLogo.setPadding(logoPad, logoPad, logoPad, logoPad)
                    ivAwayLogo.setPadding(logoPad, logoPad, logoPad, logoPad)
                    lpCenter?.width = dp(44f)
                    lpCenter?.marginStart = 0
                    lpCenter?.marginEnd = 0
                }
                LayoutTier.MOBILE_SHORT_LANDSCAPE -> {
                    itemView.minimumHeight = dp(112f)
                    itemView.setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
                    lpCard?.setMargins(dp(6f), dp(6f), dp(6f), dp(6f))
                    val logoSize = dp(82f)
                    val logoPad = dp(3f)
                    lpHome.width = logoSize
                    lpHome.height = logoSize
                    lpAway.width = logoSize
                    lpAway.height = logoSize
                    ivHomeLogo.setPadding(logoPad, logoPad, logoPad, logoPad)
                    ivAwayLogo.setPadding(logoPad, logoPad, logoPad, logoPad)
                    lpCenter?.width = dp(54f)
                    lpCenter?.marginStart = 0
                    lpCenter?.marginEnd = 0
                }
                LayoutTier.STANDARD -> {
                    itemView.minimumHeight = dp(136f)
                    itemView.setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
                    lpCard?.setMargins(dp(6f), dp(6f), dp(6f), dp(6f))
                    val logoSize = dp(96f)
                    val logoPad = dp(4f)
                    lpHome.width = logoSize
                    lpHome.height = logoSize
                    lpAway.width = logoSize
                    lpAway.height = logoSize
                    ivHomeLogo.setPadding(logoPad, logoPad, logoPad, logoPad)
                    ivAwayLogo.setPadding(logoPad, logoPad, logoPad, logoPad)
                    lpCenter?.width = dp(64f)
                    lpCenter?.marginStart = 0
                    lpCenter?.marginEnd = 0
                }
            }
            if (lpCard != null) itemView.layoutParams = lpCard
            ivHomeLogo.layoutParams = lpHome
            ivAwayLogo.layoutParams = lpAway
            if (lpCenter != null) centerCol.layoutParams = lpCenter
        }

        fun bind(match: SportMatch, nowMs: Long, tier: LayoutTier) {
            boundMatch = match
            val ctx = itemView.context
            val isCompact = tier != LayoutTier.STANDARD
            applyResponsiveProportions(tier)

            ivHomeLogo.contentDescription = match.homeName.ifBlank { "Home team" }
            ivAwayLogo.contentDescription = match.awayName.ifBlank { "Away team" }

            val imageLoader = TvImageLoader.get(ctx)
            if (lastHomeLogoUrl != match.homeLogo) {
                lastHomeLogoUrl = match.homeLogo
                imageLoader.loadMatchTeamLogo(ivHomeLogo, match.homeLogo)
            }
            if (lastAwayLogoUrl != match.awayLogo) {
                lastAwayLogoUrl = match.awayLogo
                imageLoader.loadMatchTeamLogo(ivAwayLogo, match.awayLogo)
            }

            val liveNow = match.isLiveNow(nowMs)
            val isFinished = match.status == MatchStatus.FINISHED ||
                (match.stopEpochMs > match.startEpochMs && nowMs >= match.stopEpochMs)

            val finalScore = if (!liveNow && isFinished) match.getFinalScoreText() else ""
            val visualMode = when {
                liveNow -> 0
                isFinished && finalScore.isNotEmpty() -> 1
                isFinished -> 2
                else -> 3
            }

            val bgStyle = when (visualMode) {
                0 -> MatchCardDrawableFactory.Style.LIVE
                1, 2 -> MatchCardDrawableFactory.Style.ENDED
                else -> MatchCardDrawableFactory.Style.UPCOMING
            }
            val radiusDp = MatchCardDrawableFactory.radiusDpFor(tier == LayoutTier.MOBILE_PORTRAIT)
            if (lastBgStyle != bgStyle || lastBgRadiusDp != radiusDp) {
                lastBgStyle = bgStyle
                lastBgRadiusDp = radiusDp
                itemView.background = MatchCardDrawableFactory.create(bgStyle, density, radiusDp)
            }

            if (lastVisualMode != visualMode || lastCompactMode != isCompact) {
                lastVisualMode = visualMode
                lastCompactMode = isCompact
                when (visualMode) {
                    0 -> {
                        itemView.setOnClickListener(liveClickListener)
                        itemView.isClickable = true
                        ivHomeLogo.clearColorFilter()
                        ivAwayLogo.clearColorFilter()
                        ivHomeLogo.alpha = 1.0f
                        ivAwayLogo.alpha = 1.0f

                        tvCenterMain.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isCompact) 15.5f else 20f)
                        tvCenterMain.setTextColor(colorPrimary)
                        tvCenterMain.alpha = 1.0f
                        tvCenterSub.alpha = 1.0f
                        tvCenterSub.visibility = View.GONE
                    }
                    1 -> {
                        itemView.setOnClickListener(null)
                        itemView.isClickable = false
                        ivHomeLogo.colorFilter = ENDED_LOGO_FILTER
                        ivAwayLogo.colorFilter = ENDED_LOGO_FILTER
                        ivHomeLogo.alpha = 0.45f
                        ivAwayLogo.alpha = 0.45f

                        tvCenterMain.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isCompact) 15.5f else 19.5f)
                        tvCenterMain.setTextColor(colorEndedScore)
                        tvCenterMain.alpha = 0.88f
                        tvCenterSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isCompact) 9.5f else 11f)
                        tvCenterSub.setTextColor(colorMuted)
                        tvCenterSub.alpha = 0.58f
                        tvCenterSub.visibility = View.VISIBLE
                    }
                    2 -> {
                        itemView.setOnClickListener(null)
                        itemView.isClickable = false
                        ivHomeLogo.colorFilter = ENDED_LOGO_FILTER
                        ivAwayLogo.colorFilter = ENDED_LOGO_FILTER
                        ivHomeLogo.alpha = 0.45f
                        ivAwayLogo.alpha = 0.45f

                        tvCenterMain.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isCompact) 14f else 17f)
                        tvCenterMain.setTextColor(colorMuted)
                        tvCenterMain.alpha = 0.68f
                        tvCenterSub.alpha = 0.58f
                        tvCenterSub.visibility = View.GONE
                    }
                    else -> {
                        itemView.setOnClickListener(null)
                        itemView.isClickable = false
                        ivHomeLogo.clearColorFilter()
                        ivAwayLogo.clearColorFilter()
                        ivHomeLogo.alpha = 1.0f
                        ivAwayLogo.alpha = 1.0f

                        tvCenterMain.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isCompact) 11f else 13.5f)
                        tvCenterMain.setTextColor(colorGold)
                        tvCenterMain.alpha = 1.0f
                        tvCenterSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isCompact) 13.5f else 16f)
                        tvCenterSub.setTextColor(colorPrimary)
                        tvCenterSub.alpha = 1.0f
                        tvCenterSub.visibility = View.VISIBLE
                    }
                }
            }

            when (visualMode) {
                0 -> if (tvCenterMain.text != strVs) tvCenterMain.text = strVs
                1 -> {
                    if (tvCenterMain.text != finalScore) tvCenterMain.text = finalScore
                    if (tvCenterSub.text != strFt) tvCenterSub.text = strFt
                }
                2 -> if (tvCenterMain.text != strFt) tvCenterMain.text = strFt
                else -> {
                    if (tvCenterMain.text != strVs) tvCenterMain.text = strVs
                    val rawKickoff = match.localTimeText.ifBlank { match.rawTimeText }
                    val formattedKickoff = if (lastKickoffRaw == rawKickoff) {
                        lastKickoffFormatted
                    } else {
                        lastKickoffRaw = rawKickoff
                        BeinArabicEpgRepository.formatRawTime24Hour(rawKickoff).ifBlank { "TBD" }.also {
                            lastKickoffFormatted = it
                        }
                    }
                    if (tvCenterSub.text != formattedKickoff) tvCenterSub.text = formattedKickoff
                }
            }
        }

        fun recycle() {
            boundMatch = null
            lastHomeLogoUrl = null
            lastAwayLogoUrl = null
            val loader = TvImageLoader.get(itemView.context)
            loader.clearMatchLogo(ivHomeLogo)
            loader.clearMatchLogo(ivAwayLogo)
        }
    }

    companion object {
        const val PAYLOAD_LAYOUT_TIER = "payload_layout_tier"
        // Favorites category TV focus enlargement is 1.015f; match bars use 15% less gain:
        // 1.0f + (1.015f - 1.0f) * 0.85f = 1.01275f
        const val TV_FOCUS_SCALE = 1.01275f

        private val ENDED_LOGO_FILTER: ColorMatrixColorFilter by lazy {
            val saturation = ColorMatrix().apply { setSaturation(0.45f) }
            val darken = ColorMatrix(
                floatArrayOf(
                    0.75f, 0f, 0f, 0f, 0f,
                    0f, 0.75f, 0f, 0f, 0f,
                    0f, 0f, 0.75f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            saturation.postConcat(darken)
            ColorMatrixColorFilter(saturation)
        }
    }

    private object MatchDiffCallback : DiffUtil.ItemCallback<SportMatch>() {
        override fun areItemsTheSame(oldItem: SportMatch, newItem: SportMatch): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: SportMatch, newItem: SportMatch): Boolean =
            oldItem == newItem
    }
}
