package com.example.data.matches

import java.io.Serializable

enum class MatchStatus {
    LIVE,
    COMING_SOON,
    NOT_STARTED,
    FINISHED
}

data class SportMatch(
    val id: String,
    val externalMatchId: String,
    val homeName: String,
    val awayName: String,
    val homeLogo: String,
    val awayLogo: String,
    val homeScore: String? = null,
    val awayScore: String? = null,
    val rawTimeText: String,
    val startEpochMs: Long,
    val localTimeText: String,
    val status: MatchStatus,
    val watchUrl: String,
    val stopEpochMs: Long = 0L,
    val beinChannelNumber: Int = 0,
    val channelLabel: String = "",
    val leagueName: String = ""
) {
    fun hasScore(): Boolean = !homeScore.isNullOrBlank() && !awayScore.isNullOrBlank()

    fun getFinalScoreText(): String =
        if (hasScore()) "${homeScore!!.trim()} - ${awayScore!!.trim()}" else ""

    /**
     * Lightweight O(1) check against wall-clock time:
     * returns true when explicitly marked live by source OR when current time is within
     * [startEpochMs - 90_000L, stopEpochMs] (or LIVE_WINDOW_MS fallback) and match isn't finished.
     * The match turns live, red, and clickable 1.5 minutes (90s) before official kickoff.
     */
    fun isLiveNow(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (stopEpochMs > startEpochMs && nowMs >= stopEpochMs) return false
        if (status == MatchStatus.LIVE) return true
        if (status == MatchStatus.FINISHED) return false
        val liveStartThresholdMs = if (startEpochMs > 0L) startEpochMs - EARLY_LIVE_WINDOW_MS else 0L
        val endMs = if (stopEpochMs > startEpochMs) stopEpochMs else startEpochMs + LIVE_WINDOW_MS
        return liveStartThresholdMs > 0L && nowMs >= liveStartThresholdMs && nowMs < endMs
    }

    fun getDisplayStatusText(
        nowMs: Long = System.currentTimeMillis(),
        liveNowLabel: String = "LIVE NOW",
        finishedLabel: String = "FT"
    ): String {
        val effectiveFinished = status == MatchStatus.FINISHED ||
            (stopEpochMs > startEpochMs && nowMs >= stopEpochMs)
        return when {
            isLiveNow(nowMs) -> liveNowLabel
            effectiveFinished -> getFinalScoreText().ifBlank { finishedLabel }
            localTimeText.isNotBlank() -> localTimeText
            else -> rawTimeText.ifBlank { "TBD" }
        }
    }

    companion object {
        // 1.5 minutes (90 seconds) early window before kickoff
        const val EARLY_LIVE_WINDOW_MS = 90_000L
        // 130 minutes covers 90m regulation + 15m halftime + ~25m stoppage/penalties
        const val LIVE_WINDOW_MS = 130L * 60_000L
    }
}

data class MatchServer(
    val name: String,
    val streamUrl: String,
    val fallbackUrls: List<String> = emptyList(),
    val referer: String,
    val origin: String,
    val isHls: Boolean = true
) : Serializable {
    fun allCandidateUrls(): List<String> {
        if (fallbackUrls.isEmpty()) return listOf(streamUrl)
        val out = ArrayList<String>(1 + fallbackUrls.size)
        out.add(streamUrl)
        for (url in fallbackUrls) {
            if (url.isNotBlank() && url != streamUrl && !out.contains(url)) {
                out.add(url)
            }
        }
        return out
    }
}

data class MatchStreamResult(
    val servers: List<MatchServer>,
    val watchUrl: String,
    val errorMessage: String? = null,
    val embedUrl: String? = null,
    val embedReferer: String = ""
)
