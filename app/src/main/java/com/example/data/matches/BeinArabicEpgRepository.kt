package com.example.data.matches

import android.content.Context
import android.content.SharedPreferences
import com.example.data.network.NetworkClients
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight backend EPG repository for beIN SPORTS MENA (channels 1–9).
 *
 * Responsibilities:
 * - Primary backend schedule from [PRIMARY_EPG_URLS] (`al7omed/bein-epg`), automatically falling
 *   back to Yallakora, legacy XMLTV mirrors, and beIN web schedules if unavailable.
 * - Filters out non-numbered channels and non-match content (`AFC`, `beIN Xtra`, `Max`, `News`,
 *   `NBA`, `NFL`, non-Arabic language feeds, replays, highlights, and studio magazines).
 * - Caches the day's channel schedule locally in memory + disk and purges/renews it once daily
 *   after 02:00 AM local time on the user's next app open or resume (no background alarms).
 * - Matches default-source fixtures to exact beIN channels 1..9 across Arabic, English, French,
 *   Spanish, German, Italian, Portuguese, and Turkish club/national names with strict ambiguity
 *   guards so shared city/prefix tokens never collide.
 */
object BeinArabicEpgRepository {

    val PRIMARY_EPG_URLS = listOf(
        "https://al7omed.github.io/bein-epg/guide.xml",
        "https://raw.githubusercontent.com/al7omed/bein-epg/main/docs/guide.xml"
    )

    val FALLBACK_XMLTV_URLS = listOf(
        "https://epgshare01.online/epgshare01/epg_ripper_BEIN1.xml.gz",
        "https://raw.githubusercontent.com/epgshare01/share01/master/epg_ripper_BEIN1.xml.gz"
    )

    const val YALLAKORA_URL = "https://www.yallakora.com/match-center"
    const val BEIN_OPTA_CHANNELS_URL = "https://www.beinsports.com/api/opta/tv-channel?region=en-mena"
    const val BEIN_OPTA_EVENTS_URL = "https://www.beinsports.com/api/opta/tv-event"
    const val ESPN_SCOREBOARD_URL = "https://site.api.espn.com/apis/site/v2/sports/soccer/all/scoreboard"

    @Volatile
    internal var primaryEpgUrlsOverride: List<String>? = null

    @Volatile
    internal var yallakoraUrlOverride: String? = null

    @Volatile
    internal var fallbackXmltvUrlsOverride: List<String>? = null

    @Volatile
    internal var directOptaChannelsUrlOverride: String? = null

    @Volatile
    internal var directOptaEventsBaseUrlOverride: String? = null

    @Volatile
    internal var directEspnScoreboardBaseUrlOverride: String? = null

    @Volatile
    internal var disableDirectOptaForTest: Boolean = false

    private const val DISK_SCHEDULE_PREFS = "zentv_bein_epg_cache_v2"
    private const val KEY_DAY_KEY = "day_key"
    private const val KEY_LAST_FETCHED_HOUR_KEY = "last_fetched_hour_key"
    private const val KEY_FETCHED_AT_MS = "fetched_at_ms"
    private const val KEY_EXPIRATION_MS = "expiration_ms"
    private const val KEY_MATCHES_JSON = "matches_json"
    private const val KEY_DIRECT_MATCHES_JSON = "direct_matches_json"
    private const val KEY_DIRECT_FETCHED_AT_MS = "direct_fetched_at_ms"
    private const val KEY_DIRECT_EXPIRATION_MS = "direct_expiration_ms"
    private const val DAILY_PURGE_HOUR_OF_DAY = 2
    private const val DIRECT_MIN_FULL_MATCH_MINUTES = 90L
    private const val DIRECT_MAX_FULL_MATCH_MINUTES = 420L
    private const val EMPTY_DIRECT_CACHE_TTL_MS = 2L * 60L * 60L * 1000L
    private const val KICKOFF_MATCH_BEFORE_MS = 20L * 60_000L
    private const val KICKOFF_MATCH_AFTER_MS = 90L * 60_000L
    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private const val PRE_KICKOFF_REFRESH_OFFSET_MS = 60_000L
    private const val POST_KICKOFF_REFRESH_OFFSET_MS = 105L * 60_000L
    private const val DIRECT_OPTA_BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    internal const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L

    private const val MIN_MATCH_SCORE = 250

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedSchedule: List<BeinChannelMatchEntry> = emptyList()

    @Volatile
    private var cachedExpirationMs: Long = 0L

    @Volatile
    private var cachedDirectEntries: List<DirectBeinMatchEntry> = emptyList()

    @Volatile
    private var cachedDirectExpirationMs: Long = 0L

    @Volatile
    private var cachedDirectOptaChannelIds: Map<Int, String> = emptyMap()

    @Volatile
    private var cachedPreparedIndex: Pair<List<BeinChannelMatchEntry>, PreparedScheduleIndex>? = null

    private val inFlightFetchLock = Any()

    @Volatile
    private var inFlightFetchDeferred: CompletableDeferred<List<BeinChannelMatchEntry>>? = null

    private val inFlightDirectLock = Any()

    @Volatile
    private var inFlightDirectDeferred: CompletableDeferred<List<DirectBeinMatchEntry>>? = null

    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val TOKEN_SPLIT_REGEX = Regex("""[\s\-_/]+""")
    private val HTML_TAG_REGEX = Regex("<[^>]*>")
    private val YK_TEAMA_IMG_REGEX =
        Regex(
            """class="teams\s+teamA"[^>]*>.*?<img[^>]*?(?:data-src|src)="([^"]+)"[^>]*>.*?<p>([^<]+)</p>""",
            RegexOption.DOT_MATCHES_ALL
        )
    private val YK_TEAMB_IMG_REGEX =
        Regex(
            """class="teams\s+teamB"[^>]*>.*?<img[^>]*?(?:data-src|src)="([^"]+)"[^>]*>.*?<p>([^<]+)</p>""",
            RegexOption.DOT_MATCHES_ALL
        )
    private val YK_SCORE_REGEX = Regex("""class="score">([^<]+)</span>""")
    private val YK_MATCH_STATUS_REGEX = Regex("""class="matchStatus"[^>]*>\s*<span>([^<]+)</span>""")
    private val BEIN_INLINE_CH_REGEX = Regex("""(?:bein|بي ان|بين)[^\d]*([1-9])(?![0-9])""")
    private val ISOLATED_DIGIT_1_9_REGEX = Regex("""(?<!\d)([1-9])(?!\d)""")
    private val WORD_4K_REGEX = Regex("""\b4k\b""", RegexOption.IGNORE_CASE)
    private val XMLTV_BEIN_CH_REGEX = Regex(
        """(?:bein(?:[_\s-]*sports)?(?:[_\s-]*(?:hd|uhd|4k))?[_\s-]*)([1-9])(?![0-9])""",
        RegexOption.IGNORE_CASE
    )
    private val TEAM_LIVE_PREFIX_REGEX = Regex(
        """^(?:بث مباشر|مباشر|مباراة|match|live)\s*[:\-–—|]*\s*""",
        RegexOption.IGNORE_CASE
    )
    private val TEAM_COLON_PREFIX_REGEX = Regex("""^[^:|\-–—]{2,48}[:|]\s*(.+)$""")
    private val PAREN_CONTENT_REGEX = Regex("""\([^)]*\)""")
    private val TRAILING_COMPETITION_SPLIT_REGEX = Regex("""\s+(?:[-–—|])\s+""")
    private val EXCLUDED_LANG_REGEX = Regex(
        """(?:^|[._\s-])(?:en|english|fr|french|tr|turk|es|spain|espanol|aus|usa|hk|my|sg|th|id|ph|nz)(?:$|[._\s-\d])""",
        RegexOption.IGNORE_CASE
    )
    private val EXCLUDED_CHANNEL_KEYWORD_REGEX = Regex(
        """(?:^|[._\s-])(?:xtra|extra|news|max|afc|nba)(?:$|[._\s-\d])""",
        RegexOption.IGNORE_CASE
    )
    private val BEIN_WEB_ROW_REGEX =
        Regex("""<tr[^>]*class=['"][^'"]*event[^'"]*['"][^>]*>(.*?)</tr>""", RegexOption.DOT_MATCHES_ALL)
    private val BEIN_WEB_CH_REGEX = Regex("""bein[_\s-]*sports?[_\s-]*([1-9])""", RegexOption.IGNORE_CASE)
    private val BEIN_WEB_TITLE_REGEX = Regex("""class=['"][^'"]*title[^'"]*['"][^>]*>([^<]+)""", RegexOption.IGNORE_CASE)
    private val ARABIC_CHAR_REGEX = Regex("""[\u0600-\u06FF]""")
    private val CLUB_DESCRIPTOR_TOKEN_REGEX = Regex(
        """\b(?:fc|sc|cf|ac|afc|sfc|rsc|fsc|sk|jk|fk|bk|cd|ud|rc|rcd|as|us|ss|ogc|hsc|sv|fsv|tsg|vfb|vfl|rb|bsc|gnk|ksa|uae|egy|mar|tun|qat|rsa|cmr|tan|moz|ang|alg|jor|oma|irn|uzb|vie|jpn|tha|chn|hkg|sgp|club)\b""",
        RegexOption.IGNORE_CASE
    )

    private val localClockFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("HH:mm", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
    }

    private val xmltvOffsetFmts = object : ThreadLocal<List<SimpleDateFormat>>() {
        override fun initialValue(): List<SimpleDateFormat> = listOf(
            SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US),
            SimpleDateFormat("yyyyMMddHHmmssZ", Locale.US),
            SimpleDateFormat("yyyyMMddHHmm Z", Locale.US)
        )
    }

    private val xmltvNoOffsetFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT+03:00")
            }
    }

    data class BeinChannelMatchEntry(
        val homeName: String,
        val awayName: String,
        val channelNumber: Int,
        val startEpochMs: Long,
        val stopEpochMs: Long,
        val rawTitle: String = "",
        val leagueName: String = ""
    ) {
        fun toSportMatch(): SportMatch {
            val localTime = runCatching {
                localClockFmt.get()?.format(Date(startEpochMs))
            }.getOrNull() ?: "TBD"

            return SportMatch(
                id = "bein_ar_${channelNumber}_${startEpochMs}",
                externalMatchId = "bein_ch_${channelNumber}",
                homeName = homeName,
                awayName = awayName,
                homeLogo = "",
                awayLogo = "",
                rawTimeText = localTime,
                startEpochMs = startEpochMs,
                localTimeText = localTime,
                status = MatchStatus.NOT_STARTED,
                watchUrl = "bein://channel/${channelNumber}",
                stopEpochMs = stopEpochMs,
                beinChannelNumber = channelNumber,
                channelLabel = "beIN SPORTS $channelNumber",
                leagueName = leagueName
            )
        }
    }

    private val epgClient: OkHttpClient
        get() = NetworkClients.epgClient

    private val xmltvClient: OkHttpClient
        get() = NetworkClients.epgXmltvClient

    private val localDayKeyFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
    }

    private val localHourKeyFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd_HH", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
    }

    private val cairoTimeZone = TimeZone.getTimeZone("GMT+02:00")

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
        com.example.player.FastDns.prewarm("al7omed.github.io")
        com.example.player.FastDns.prewarm("raw.githubusercontent.com")
        com.example.player.FastDns.prewarm("www.yallakora.com")
        val now = System.currentTimeMillis()
        val wasPurged = purgeExpiredCacheIfAny(now)
        if (!wasPurged && cachedSchedule.isEmpty()) {
            repositoryScope.launch {
                if (cachedSchedule.isEmpty() && !purgeExpiredCacheIfAny(System.currentTimeMillis())) {
                    val diskEntries = readDiskScheduleCache()
                    if (diskEntries.isNotEmpty()) {
                        cachedSchedule = diskEntries
                        cachedExpirationMs = schedulePrefs()?.getLong(KEY_EXPIRATION_MS, 0L) ?: 0L
                        getOrBuildPreparedIndex(diskEntries)
                    }
                }
            }
        }
    }

    fun prefetchAsync() {
        com.example.player.FastDns.prewarm("al7omed.github.io")
        com.example.player.FastDns.prewarm("www.yallakora.com")
        repositoryScope.launch {
            runCatching { ensureSchedule() }
        }
    }

    fun clearCachesForTest() {
        cachedSchedule = emptyList()
        cachedExpirationMs = 0L
        cachedDirectEntries = emptyList()
        cachedDirectExpirationMs = 0L
        cachedDirectOptaChannelIds = emptyMap()
        cachedPreparedIndex = null
        schedulePrefs()?.edit()?.clear()?.commit()
    }

    private fun schedulePrefs(): SharedPreferences? {
        val ctx = appContext ?: return null
        return runCatching { ctx.getSharedPreferences(DISK_SCHEDULE_PREFS, Context.MODE_PRIVATE) }.getOrNull()
    }

    /**
     * Calculates the daily expiration timestamp for the beIN schedule:
     * 02:00 AM local time on the upcoming morning after [nowMs].
     */
    internal fun computeDayExpirationMs(nowMs: Long): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, DAILY_PURGE_HOUR_OF_DAY)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= nowMs) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    /**
     * Purges disk & memory cache if the daily 02:00 AM local expiration cutoff has passed.
     */
    internal fun purgeExpiredCacheIfAny(nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = schedulePrefs()
        val diskExpMs = prefs?.getLong(KEY_EXPIRATION_MS, 0L) ?: 0L
        val fetchedAtMs = prefs?.getLong(KEY_FETCHED_AT_MS, 0L) ?: 0L
        val fallbackExpMs = if (fetchedAtMs > 0L) computeDayExpirationMs(fetchedAtMs) else 0L
        val effectiveExpMs = listOf(cachedExpirationMs, diskExpMs, fallbackExpMs)
            .filter { it > 0L }
            .minOrNull() ?: 0L
        val expiredByTime = (effectiveExpMs > 0L && nowMs >= effectiveExpMs) ||
            (fetchedAtMs > 0L && (nowMs - fetchedAtMs) >= CACHE_TTL_MS)
        val untimestampedLegacy = prefs != null &&
            !prefs.getString(KEY_MATCHES_JSON, "").isNullOrBlank() &&
            diskExpMs <= 0L && fetchedAtMs <= 0L
        if (expiredByTime || untimestampedLegacy) {
            prefs?.edit()?.clear()?.apply()
            cachedSchedule = emptyList()
            cachedExpirationMs = 0L
            cachedDirectEntries = emptyList()
            cachedDirectExpirationMs = 0L
            cachedPreparedIndex = null
            return true
        }
        val directDiskExpMs = prefs?.getLong(KEY_DIRECT_EXPIRATION_MS, 0L) ?: 0L
        val directFetchedAtMs = prefs?.getLong(KEY_DIRECT_FETCHED_AT_MS, 0L) ?: 0L
        val directFallbackExpMs = if (directFetchedAtMs > 0L) computeDayExpirationMs(directFetchedAtMs) else 0L
        val effectiveDirectExp = listOf(cachedDirectExpirationMs, directDiskExpMs, directFallbackExpMs)
            .filter { it > 0L }
            .minOrNull() ?: 0L
        val directExpired = (effectiveDirectExp > 0L && nowMs >= effectiveDirectExp) ||
            (directFetchedAtMs > 0L && (nowMs - directFetchedAtMs) >= CACHE_TTL_MS)
        if (directExpired) {
            prefs?.edit()
                ?.remove(KEY_DIRECT_MATCHES_JSON)
                ?.remove(KEY_DIRECT_FETCHED_AT_MS)
                ?.remove(KEY_DIRECT_EXPIRATION_MS)
                ?.apply()
            cachedDirectEntries = emptyList()
            cachedDirectExpirationMs = 0L
            return true
        }
        return false
    }

    /**
     * Data entry representing a full live/scheduled football match on beIN SPORTS 1–9
     * parsed directly from `al7omed/bein-epg`, retaining raw parenthesized country codes
     * (e.g., `(KSA)`, `(EGY)`, `(QAT)`) so `FootballLogosCcRepository` can disambiguate crests.
     */
    data class DirectBeinMatchEntry(
        val homeName: String,
        val awayName: String,
        val rawHomeName: String,
        val rawAwayName: String,
        val channelNumber: Int,
        val startEpochMs: Long,
        val stopEpochMs: Long,
        val rawTitle: String = "",
        val leagueName: String = ""
    ) {
        fun toSportMatch(
            nowMs: Long,
            homeLogo: String,
            awayLogo: String
        ): SportMatch {
            val localFmt = SimpleDateFormat("HH:mm", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
            val localTime = runCatching {
                localFmt.format(Date(startEpochMs))
            }.getOrNull() ?: "TBD"
            val effectiveStopMs = if (stopEpochMs > startEpochMs) stopEpochMs else startEpochMs + SportMatch.LIVE_WINDOW_MS
            val status = when {
                nowMs >= effectiveStopMs -> MatchStatus.FINISHED
                nowMs >= (startEpochMs - SportMatch.EARLY_LIVE_WINDOW_MS) && nowMs < effectiveStopMs -> MatchStatus.LIVE
                else -> MatchStatus.NOT_STARTED
            }
            return SportMatch(
                id = "bein_direct_${channelNumber}_${startEpochMs}_${homeName.hashCode()}_${awayName.hashCode()}",
                externalMatchId = "bein_ch_${channelNumber}",
                homeName = homeName,
                awayName = awayName,
                homeLogo = homeLogo,
                awayLogo = awayLogo,
                rawTimeText = localTime,
                startEpochMs = startEpochMs,
                localTimeText = localTime,
                status = status,
                watchUrl = "bein://channel/${channelNumber}",
                stopEpochMs = effectiveStopMs,
                beinChannelNumber = channelNumber,
                channelLabel = "beIN SPORTS $channelNumber",
                leagueName = leagueName
            )
        }
    }

    fun isDirectBeinUpdateDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (purgeExpiredCacheIfAny(nowMs)) return true
        val p = schedulePrefs() ?: return cachedDirectEntries.isEmpty()
        val rawJson = p.getString(KEY_DIRECT_MATCHES_JSON, "").orEmpty()
        if (cachedDirectEntries.isEmpty() && rawJson.isBlank()) return true
        val exp = p.getLong(KEY_DIRECT_EXPIRATION_MS, 0L)
        if (exp > 0L && nowMs >= exp) return true
        val fetchedAt = p.getLong(KEY_DIRECT_FETCHED_AT_MS, 0L)
        if (fetchedAt <= 0L) return true
        if (rawJson.trim() == "[]" && (nowMs - fetchedAt) >= EMPTY_DIRECT_CACHE_TTL_MS) return true
        return (nowMs - fetchedAt) >= CACHE_TTL_MS || nowMs >= computeDayExpirationMs(fetchedAt)
    }

    fun prefetchDirectBeinAsync() {
        com.example.player.FastDns.prewarm("www.beinsports.com")
        com.example.player.FastDns.prewarm("site.api.espn.com")
        com.example.player.FastDns.prewarm("al7omed.github.io")
        com.example.player.FastDns.prewarm("raw.githubusercontent.com")
        FootballLogosCcRepository.prefetchAsync()
        repositoryScope.launch {
            runCatching { fetchDirectBeinTodayMatches() }
        }
    }

    /**
     * Experimental direct beIN EPG mode:
     * Fetches today's genuinely LIVE football matches on beIN SPORTS 1–9 MENA using the official
     * beIN Opta API (`beinsports.com/api/opta/tv-event`, the exact upstream source behind
     * `al7omed/bein-epg`, which preserves `live` / `replay` / `sportType` flags that XMLTV drops).
     *
     * Cross-references ESPN's public soccer scoreboard to refine pre-match studio timestamps to
     * exact kickoff times and drop postponed/canceled fixtures. If the Opta API is unreachable,
     * falls back to `al7omed/bein-epg/guide.xml` strictly filtered against ESPN's real fixture
     * calendar so replays/reruns from past days or months can never leak into Today's Matches.
     *
     * Resolves team crests exclusively from `julianYaman/football-logos` and hides any match
     * whose home or away logo is missing. Never mixes in default match source (`MatchRepository`).
     */
    suspend fun fetchDirectBeinTodayMatches(
        nowMs: Long = System.currentTimeMillis(),
        forceUpdate: Boolean = false
    ): Result<List<SportMatch>> = withContext(Dispatchers.IO) {
        val (dayStartMs, dayEndMs) = computeLocalDayBounds(nowMs)
        val entries = ensureDirectBeinEntries(dayStartMs, dayEndMs, nowMs, forceUpdate)
        if (entries.isEmpty()) {
            return@withContext Result.success(emptyList())
        }
        val logoIndex = FootballLogosCcRepository.ensureCatalog(nowMs = nowMs, forceRefresh = false)
        val resolvedMatches = buildDirectSportMatches(entries, logoIndex, nowMs)
        Result.success(resolvedMatches)
    }

    private suspend fun ensureDirectBeinEntries(
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long,
        forceUpdate: Boolean
    ): List<DirectBeinMatchEntry> = withContext(Dispatchers.IO) {
        purgeExpiredCacheIfAny(nowMs)
        if (!forceUpdate && !isDirectBeinUpdateDue(nowMs)) {
            if (cachedDirectEntries.isNotEmpty()) {
                return@withContext cachedDirectEntries
            }
            val rawDisk = schedulePrefs()?.getString(KEY_DIRECT_MATCHES_JSON, "").orEmpty()
            if (rawDisk.trim() == "[]") {
                return@withContext emptyList()
            }
            val disk = readDirectDiskCache()
            if (disk.isNotEmpty()) {
                cachedDirectEntries = disk
                cachedDirectExpirationMs = schedulePrefs()?.getLong(KEY_DIRECT_EXPIRATION_MS, 0L)
                    ?: computeDayExpirationMs(nowMs)
                return@withContext disk
            }
        }

        val deferredToAwait: CompletableDeferred<List<DirectBeinMatchEntry>>
        var shouldStart = false
        synchronized(inFlightDirectLock) {
            val existing = inFlightDirectDeferred
            if (existing != null && !existing.isCompleted) {
                deferredToAwait = existing
            } else {
                deferredToAwait = CompletableDeferred()
                inFlightDirectDeferred = deferredToAwait
                shouldStart = true
            }
        }

        if (shouldStart) {
            repositoryScope.launch {
                try {
                    val fetchResult = fetchDirectLiveEntriesWithVerification(dayStartMs, dayEndMs, nowMs)
                    if (fetchResult != null) {
                        val expMs = if (fetchResult.isEmpty()) {
                            min(computeDayExpirationMs(nowMs), nowMs + EMPTY_DIRECT_CACHE_TTL_MS)
                        } else {
                            computeDayExpirationMs(nowMs)
                        }
                        cachedDirectEntries = fetchResult
                        cachedDirectExpirationMs = expMs
                        writeDirectDiskCache(nowMs, fetchResult, expMs)
                        deferredToAwait.complete(fetchResult)
                    } else {
                        val fallback = if (!purgeExpiredCacheIfAny(nowMs)) readDirectDiskCache() else emptyList()
                        if (fallback.isNotEmpty()) {
                            cachedDirectEntries = fallback
                            cachedDirectExpirationMs = schedulePrefs()?.getLong(KEY_DIRECT_EXPIRATION_MS, 0L)
                                ?: computeDayExpirationMs(nowMs)
                        }
                        deferredToAwait.complete(cachedDirectEntries)
                    }
                } catch (_: Throwable) {
                    val fallback = if (!purgeExpiredCacheIfAny(nowMs)) readDirectDiskCache() else emptyList()
                    if (fallback.isNotEmpty()) {
                        cachedDirectEntries = fallback
                    }
                    deferredToAwait.complete(cachedDirectEntries)
                } finally {
                    synchronized(inFlightDirectLock) {
                        if (inFlightDirectDeferred === deferredToAwait) {
                            inFlightDirectDeferred = null
                        }
                    }
                }
            }
        }

        deferredToAwait.await()
    }

    internal data class EspnFixture(
        val homeName: String,
        val awayName: String,
        val kickoffMs: Long,
        val state: String,
        val isPostponedOrCanceled: Boolean
    )

    private suspend fun fetchDirectLiveEntriesWithVerification(
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<DirectBeinMatchEntry>? = coroutineScope {
        val espnDeferred = async(Dispatchers.IO) {
            runCatching { fetchEspnRealFixtures(dayStartMs, dayEndMs) }.getOrNull()
        }

        // Primary: official beIN Opta API (has explicit live/replay/sportType flags)
        val optaLive = if (!disableDirectOptaForTest) {
            runCatching { fetchDirectOptaLiveEntries(dayStartMs, dayEndMs, nowMs) }.getOrNull()
        } else {
            null
        }
        val espnFixtures = espnDeferred.await()

        if (optaLive != null) {
            val refined = if (!espnFixtures.isNullOrEmpty()) {
                refineDirectEntriesWithEspn(optaLive, espnFixtures, requireEspnMatch = false, dayStartMs = dayStartMs, dayEndMs = dayEndMs, nowMs = nowMs)
            } else {
                optaLive
            }
            return@coroutineScope refined
        }

        // Fallback: XMLTV guide.xml ONLY when verified against real ESPN fixtures (zero replays!)
        if (espnFixtures.isNullOrEmpty()) {
            return@coroutineScope null
        }
        val urls = primaryEpgUrlsOverride ?: PRIMARY_EPG_URLS
        val xmltvEntries = raceDirectXmltvUrlList(urls, dayStartMs, dayEndMs, nowMs)
        if (xmltvEntries.isEmpty()) {
            return@coroutineScope emptyList()
        }
        refineDirectEntriesWithEspn(
            entries = xmltvEntries,
            espnFixtures = espnFixtures,
            requireEspnMatch = true,
            dayStartMs = dayStartMs,
            dayEndMs = dayEndMs,
            nowMs = nowMs
        )
    }

    private suspend fun fetchDirectOptaLiveEntries(
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<DirectBeinMatchEntry>? = coroutineScope {
        val channelIds = fetchDirectOptaChannelIds()
        if (channelIds.isEmpty()) return@coroutineScope null

        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val endAfterIso = isoFmt.format(Date(dayStartMs - 4L * 3600_000L))
        val startBeforeIso = isoFmt.format(Date(dayEndMs + 3600_000L))
        val baseUrl = directOptaEventsBaseUrlOverride ?: BEIN_OPTA_EVENTS_URL

        val results = channelIds.entries.map { (chNum, chId) ->
            async(Dispatchers.IO) {
                try {
                    val url = "$baseUrl?startBefore=$startBeforeIso&endAfter=$endAfterIso&channelIds=$chId"
                    val req = Request.Builder()
                        .url(url)
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("User-Agent", DIRECT_OPTA_BROWSER_UA)
                        .header("Accept", "application/json, */*")
                        .build()
                    epgClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val body = resp.body?.string().orEmpty()
                        if (body.isBlank()) return@use null
                        parseDirectOptaEventsJson(body, chNum, dayStartMs, dayEndMs, nowMs)
                    }
                } catch (_: Throwable) {
                    null
                }
            }
        }.awaitAll()

        val succeeded = results.filterNotNull()
        val minRequired = if (channelIds.size >= 6) 6 else channelIds.size
        if (succeeded.size < minRequired) return@coroutineScope null

        deduplicateDirectEntries(succeeded.flatten())
    }

    private fun fetchDirectOptaChannelIds(): Map<Int, String> {
        val overrideUrl = directOptaChannelsUrlOverride
        if (overrideUrl == null && cachedDirectOptaChannelIds.size >= 9) {
            return cachedDirectOptaChannelIds
        }
        val url = overrideUrl ?: BEIN_OPTA_CHANNELS_URL
        val req = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", DIRECT_OPTA_BROWSER_UA)
            .header("Accept", "application/json, */*")
            .build()
        val parsed = runCatching {
            epgClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyMap<Int, String>()
                val body = resp.body?.string().orEmpty()
                parseDirectOptaChannelIdsJson(body)
            }
        }.getOrDefault(emptyMap())
        if (overrideUrl == null && parsed.isNotEmpty()) {
            cachedDirectOptaChannelIds = parsed
        }
        return parsed
    }

    internal fun parseDirectOptaChannelIdsJson(jsonText: String): Map<Int, String> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyMap()
        val rows = root.optJSONArray("rows") ?: return emptyMap()
        val exactNameRegex = Regex("""^beIN SPORTS ([1-9])$""", RegexOption.IGNORE_CASE)
        val out = LinkedHashMap<Int, String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val name = row.optString("name").trim()
            val id = row.optString("id").trim()
            val m = exactNameRegex.matchEntire(name) ?: continue
            val num = m.groupValues[1].toIntOrNull() ?: continue
            if (id.isNotEmpty() && !out.containsKey(num)) {
                out[num] = id
            }
        }
        return out
    }

    internal fun parseDirectOptaEventsJson(
        jsonText: String,
        channelNumber: Int,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<DirectBeinMatchEntry> {
        if (channelNumber !in 1..9) return emptyList()
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val rows = root.optJSONArray("rows") ?: return emptyList()
        val out = ArrayList<DirectBeinMatchEntry>()

        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val dataObj = row.optJSONObject("data")
            val isLive = row.optBoolean("live", false) ||
                dataObj?.optString("Live")?.equals("true", ignoreCase = true) == true
            val isReplay = row.optBoolean("replay", false)
            if (!isLive || isReplay) continue

            val sportName = row.optJSONObject("sportType")?.optString("name").orEmpty().trim()
            if (sportName.isNotEmpty() && !sportName.equals("Football", ignoreCase = true)) continue

            val title = row.optString("title").trim()
            val category = row.optString("category").trim()
            if (title.isBlank()) continue
            if (isNonFootballOrNonMatchForDirectMode(title, category, "")) continue

            val startMs = parseIsoUtcMillis(row.optString("startDate"))
            val rawStopMs = parseIsoUtcMillis(row.optString("endDate"))
            if (startMs <= 0L) continue
            val hasExplicitStop = rawStopMs > startMs
            val stopMs = if (hasExplicitStop) rawStopMs else startMs + 115L * 60_000L
            val durationMin = if (hasExplicitStop) (rawStopMs - startMs) / 60_000L else 115L
            val inToday = startMs in dayStartMs until dayEndMs ||
                (startMs in (dayStartMs - 4L * 3600_000L) until dayStartMs && stopMs > nowMs)
            if (!inToday || durationMin !in DIRECT_MIN_FULL_MATCH_MINUTES..DIRECT_MAX_FULL_MATCH_MINUTES) continue

            val parsed = extractDirectTeamsAndLeague(title, "", "") ?: continue
            val effectiveLeague = parsed.league.ifBlank { category }
            out.add(
                DirectBeinMatchEntry(
                    homeName = parsed.cleanHome,
                    awayName = parsed.cleanAway,
                    rawHomeName = parsed.rawHome,
                    rawAwayName = parsed.rawAway,
                    channelNumber = channelNumber,
                    startEpochMs = startMs,
                    stopEpochMs = stopMs,
                    rawTitle = title,
                    leagueName = effectiveLeague
                )
            )
        }
        return out
    }

    private suspend fun fetchEspnRealFixtures(dayStartMs: Long, dayEndMs: Long): List<EspnFixture>? = coroutineScope {
        val utcFmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val dateKeys = linkedSetOf(
            utcFmt.format(Date(dayStartMs - 4L * 3600_000L)),
            utcFmt.format(Date(dayStartMs)),
            utcFmt.format(Date(max(dayStartMs, dayEndMs - 1L)))
        )
        val baseUrl = directEspnScoreboardBaseUrlOverride ?: ESPN_SCOREBOARD_URL
        val responses = dateKeys.map { dk ->
            async(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url("$baseUrl?dates=$dk")
                        .header("User-Agent", DIRECT_OPTA_BROWSER_UA)
                        .header("Accept", "application/json, */*")
                        .build()
                    epgClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val body = resp.body?.string().orEmpty()
                        if (body.isBlank()) return@use null
                        parseEspnScoreboardJson(body)
                    }
                } catch (_: Throwable) {
                    null
                }
            }
        }.awaitAll()
        val ok = responses.filterNotNull()
        if (ok.isEmpty()) return@coroutineScope null
        ok.flatten()
    }

    internal fun parseEspnScoreboardJson(jsonText: String): List<EspnFixture> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val events = root.optJSONArray("events") ?: return emptyList()
        val out = ArrayList<EspnFixture>(events.length())
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val kickoffMs = parseIsoUtcMillis(ev.optString("date"))
            if (kickoffMs <= 0L) continue
            val comps = ev.optJSONArray("competitions") ?: continue
            val comp = comps.optJSONObject(0) ?: continue
            val competitors = comp.optJSONArray("competitors") ?: continue
            var home = ""
            var away = ""
            for (j in 0 until competitors.length()) {
                val c = competitors.optJSONObject(j) ?: continue
                val ha = c.optString("homeAway")
                val teamName = c.optJSONObject("team")?.let { t ->
                    t.optString("displayName").ifBlank { t.optString("name") }
                }.orEmpty().trim()
                if (ha == "home") home = teamName
                else if (ha == "away") away = teamName
            }
            if (home.isBlank() || away.isBlank()) continue
            val typeObj = ev.optJSONObject("status")?.optJSONObject("type")
            val state = typeObj?.optString("state").orEmpty().lowercase(Locale.US)
            val statusName = typeObj?.optString("name").orEmpty().uppercase(Locale.US)
            val desc = typeObj?.optString("description").orEmpty().uppercase(Locale.US)
            val postponedOrCanceled = statusName.contains("POSTPONE") || statusName.contains("CANCEL") ||
                desc.contains("POSTPONE") || desc.contains("CANCEL")
            out.add(
                EspnFixture(
                    homeName = home,
                    awayName = away,
                    kickoffMs = kickoffMs,
                    state = state,
                    isPostponedOrCanceled = postponedOrCanceled
                )
            )
        }
        return out
    }

    internal fun refineDirectEntriesWithEspn(
        entries: List<DirectBeinMatchEntry>,
        espnFixtures: List<EspnFixture>,
        requireEspnMatch: Boolean,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<DirectBeinMatchEntry> {
        val out = ArrayList<DirectBeinMatchEntry>(entries.size)
        for (entry in entries) {
            val matched = espnFixtures.firstOrNull { fx ->
                val sameTeams = (isSameTeam(entry.homeName, fx.homeName) && isSameTeam(entry.awayName, fx.awayName)) ||
                    (isSameTeam(entry.homeName, fx.awayName) && isSameTeam(entry.awayName, fx.homeName))
                if (!sameTeams) return@firstOrNull false
                fx.kickoffMs in (entry.startEpochMs - KICKOFF_MATCH_BEFORE_MS)..(entry.startEpochMs + KICKOFF_MATCH_AFTER_MS)
            }
            if (matched != null) {
                if (matched.isPostponedOrCanceled) continue
                val refinedStopMs = max(entry.stopEpochMs, matched.kickoffMs + 115L * 60_000L)
                val inToday = matched.kickoffMs in dayStartMs until dayEndMs ||
                    (matched.kickoffMs in (dayStartMs - 4L * 3600_000L) until dayStartMs && refinedStopMs > nowMs)
                if (!inToday) continue
                out.add(
                    entry.copy(
                        startEpochMs = matched.kickoffMs,
                        stopEpochMs = refinedStopMs
                    )
                )
            } else if (!requireEspnMatch) {
                out.add(entry)
            }
        }
        return deduplicateDirectEntries(out)
    }

    private fun deduplicateDirectEntries(candidates: List<DirectBeinMatchEntry>): List<DirectBeinMatchEntry> {
        val byPairKey = LinkedHashMap<String, DirectBeinMatchEntry>()
        for (entry in candidates.sortedBy { it.startEpochMs }) {
            val hKey = FootballLogosCcRepository.normalizeText(entry.homeName)
            val aKey = FootballLogosCcRepository.normalizeText(entry.awayName)
            val pairKey = if (hKey <= aKey) "$hKey|$aKey" else "$aKey|$hKey"
            if (!byPairKey.containsKey(pairKey)) {
                byPairKey[pairKey] = entry
            }
        }
        return byPairKey.values.toList()
    }

    private fun parseIsoUtcMillis(raw: String): Long {
        val s = raw.trim()
        if (s.isEmpty()) return 0L
        val normalized = when {
            s.endsWith("Z", ignoreCase = true) -> s.dropLast(1) + "+0000"
            else -> s
        }
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
            "yyyy-MM-dd'T'HH:mm:ssZ",
            "yyyy-MM-dd'T'HH:mmZ"
        )
        for (pat in patterns) {
            val fmt = SimpleDateFormat(pat, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            val parsed = runCatching { fmt.parse(normalized)?.time }.getOrNull()
            if (parsed != null && parsed > 0L) return parsed
        }
        return 0L
    }

    private fun readDirectDiskCache(): List<DirectBeinMatchEntry> {
        val raw = schedulePrefs()?.getString(KEY_DIRECT_MATCHES_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<DirectBeinMatchEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val home = o.optString("h")
                val away = o.optString("a")
                val ch = o.optInt("ch")
                if (home.isBlank() || away.isBlank() || ch !in 1..9) continue
                out.add(
                    DirectBeinMatchEntry(
                        homeName = home,
                        awayName = away,
                        rawHomeName = o.optString("rh", home),
                        rawAwayName = o.optString("ra", away),
                        channelNumber = ch,
                        startEpochMs = o.optLong("start"),
                        stopEpochMs = o.optLong("stop"),
                        rawTitle = o.optString("title"),
                        leagueName = o.optString("lg")
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writeDirectDiskCache(
        nowMs: Long,
        entries: List<DirectBeinMatchEntry>,
        expirationMs: Long = computeDayExpirationMs(nowMs)
    ) {
        runCatching {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(
                    JSONObject().apply {
                        put("h", e.homeName)
                        put("a", e.awayName)
                        put("rh", e.rawHomeName)
                        put("ra", e.rawAwayName)
                        put("ch", e.channelNumber)
                        put("start", e.startEpochMs)
                        put("stop", e.stopEpochMs)
                        put("title", e.rawTitle)
                        put("lg", e.leagueName)
                    }
                )
            }
            schedulePrefs()?.edit()
                ?.putString(KEY_DIRECT_MATCHES_JSON, arr.toString())
                ?.putLong(KEY_DIRECT_FETCHED_AT_MS, nowMs)
                ?.putLong(KEY_DIRECT_EXPIRATION_MS, expirationMs)
                ?.apply()
        }
    }

    internal fun buildDirectSportMatches(
        entries: List<DirectBeinMatchEntry>,
        logoIndex: FootballLogosCcRepository.CatalogIndex?,
        nowMs: Long
    ): List<SportMatch> {
        val matches = entries.mapNotNull { e ->
            val hLogo = if (logoIndex != null) {
                FootballLogosCcRepository.resolveLogoUrlFromIndex(logoIndex, e.rawHomeName, e.leagueName)
            } else ""
            val aLogo = if (logoIndex != null) {
                FootballLogosCcRepository.resolveLogoUrlFromIndex(logoIndex, e.rawAwayName, e.leagueName)
            } else ""
            if (hLogo.isBlank() || aLogo.isBlank()) return@mapNotNull null
            e.toSportMatch(nowMs, hLogo, aLogo)
        }
        return matches.sortedWith(
            compareBy<SportMatch>(
                {
                    when {
                        it.isLiveNow(nowMs) -> 0
                        it.status == MatchStatus.FINISHED || (it.stopEpochMs > it.startEpochMs && nowMs >= it.stopEpochMs) -> 2
                        else -> 1
                    }
                },
                { it.startEpochMs },
                { it.beinChannelNumber }
            )
        )
    }

    private suspend fun raceDirectXmltvUrlList(
        urls: List<String>,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<DirectBeinMatchEntry> = coroutineScope {
        if (urls.isEmpty()) return@coroutineScope emptyList()
        val winner = CompletableDeferred<List<DirectBeinMatchEntry>>()
        val jobs = urls.map { url ->
            async(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("User-Agent", DEFAULT_USER_AGENT)
                        .header("Accept", "application/xml, text/xml, application/gzip, */*")
                        .build()
                    val parsed = xmltvClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use emptyList()
                        val rawStream = resp.body?.byteStream() ?: return@use emptyList()
                        parseDirectXmltvAutoStream(rawStream, dayStartMs, dayEndMs, nowMs)
                    }
                    if (parsed.isNotEmpty() && !winner.isCompleted) {
                        winner.complete(parsed)
                    }
                } catch (_: Throwable) {
                }
            }
        }
        val watcher = launch {
            jobs.awaitAll()
            if (!winner.isCompleted) winner.complete(emptyList())
        }
        val result = winner.await()
        jobs.forEach { it.cancel() }
        watcher.cancel()
        result
    }

    private fun parseDirectXmltvAutoStream(
        rawStream: InputStream,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<DirectBeinMatchEntry> {
        val buffered = BufferedInputStream(rawStream, 65536)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        val stream: InputStream = if (b0 == 0x1f && b1 == 0x8b) {
            GZIPInputStream(buffered, 65536)
        } else {
            buffered
        }
        return stream.use { s ->
            parseDirectXmltvStreamInternal(s, dayStartMs, dayEndMs, nowMs)
        }
    }

    internal fun parseDirectXmltvText(
        xmlText: String,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<DirectBeinMatchEntry> {
        return parseDirectXmltvStreamInternal(
            stream = java.io.ByteArrayInputStream(xmlText.toByteArray(Charsets.UTF_8)),
            dayStartMs = dayStartMs,
            dayEndMs = dayEndMs,
            nowMs = nowMs
        )
    }

    private fun parseDirectXmltvStreamInternal(
        stream: InputStream,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<DirectBeinMatchEntry> {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val parser = factory.newPullParser()
        parser.setInput(stream, "UTF-8")

        val channelMap = HashMap<String, Pair<Int, String>>()
        val candidates = ArrayList<DirectBeinMatchEntry>()

        var currentChannelId = ""
        val currentDisplayNames = ArrayList<String>()

        var progChannelId = ""
        var progStartStr = ""
        var progStopStr = ""
        var progTitle = ""
        var progSubTitle = ""
        var progDesc = ""
        var inTitle = false
        var inSubTitle = false
        var inDesc = false
        var inDisplayName = false

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "channel" -> {
                            currentChannelId = parser.getAttributeValue(null, "id").orEmpty()
                            currentDisplayNames.clear()
                        }
                        "display-name" -> inDisplayName = true
                        "programme" -> {
                            progChannelId = parser.getAttributeValue(null, "channel").orEmpty()
                            progStartStr = parser.getAttributeValue(null, "start").orEmpty()
                            progStopStr = parser.getAttributeValue(null, "stop").orEmpty()
                            progTitle = ""
                            progSubTitle = ""
                            progDesc = ""
                        }
                        "title" -> inTitle = true
                        "sub-title" -> inSubTitle = true
                        "desc" -> inDesc = true
                    }
                }
                XmlPullParser.TEXT -> {
                    val text = parser.text.orEmpty()
                    when {
                        inDisplayName -> currentDisplayNames.add(text)
                        inTitle -> progTitle += text
                        inSubTitle -> progSubTitle += text
                        inDesc -> progDesc += text
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "display-name" -> inDisplayName = false
                        "title" -> inTitle = false
                        "sub-title" -> inSubTitle = false
                        "desc" -> inDesc = false
                        "channel" -> {
                            val resolved = resolveArabicBeinChannel1To9(currentChannelId, currentDisplayNames)
                            if (resolved != null) {
                                channelMap[currentChannelId] = resolved
                            }
                        }
                        "programme" -> {
                            val resolved = channelMap[progChannelId]
                            if (resolved != null) {
                                val (startMs, rawStopMs) = parseProgrammeTimes(progStartStr, progStopStr)
                                val hasExplicitStop = rawStopMs > startMs && startMs > 0L
                                val stopMs = if (hasExplicitStop) rawStopMs else if (startMs > 0L) startMs + 115L * 60_000L else 0L
                                val durationMin = if (hasExplicitStop) (rawStopMs - startMs) / 60_000L else 115L
                                val inToday = startMs in dayStartMs until dayEndMs ||
                                    (startMs in (dayStartMs - 4L * 60L * 60_000L) until dayStartMs && stopMs > nowMs)
                                if (inToday &&
                                    durationMin in DIRECT_MIN_FULL_MATCH_MINUTES..DIRECT_MAX_FULL_MATCH_MINUTES &&
                                    !isNonFootballOrNonMatchForDirectMode(progTitle, progSubTitle, progDesc)
                                ) {
                                    val parsed = extractDirectTeamsAndLeague(progTitle, progSubTitle, progDesc)
                                    if (parsed != null) {
                                        candidates.add(
                                            DirectBeinMatchEntry(
                                                homeName = parsed.cleanHome,
                                                awayName = parsed.cleanAway,
                                                rawHomeName = parsed.rawHome,
                                                rawAwayName = parsed.rawAway,
                                                channelNumber = resolved.first,
                                                startEpochMs = startMs,
                                                stopEpochMs = stopMs,
                                                rawTitle = progTitle,
                                                leagueName = parsed.league
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            eventType = parser.next()
        }

        // Deduplicate identical match airings on the same day, keeping the earliest full broadcast window
        val byPairKey = LinkedHashMap<String, DirectBeinMatchEntry>()
        for (entry in candidates.sortedBy { it.startEpochMs }) {
            val hKey = FootballLogosCcRepository.normalizeText(entry.homeName)
            val aKey = FootballLogosCcRepository.normalizeText(entry.awayName)
            val pairKey = if (hKey <= aKey) "$hKey|$aKey" else "$aKey|$hKey"
            if (!byPairKey.containsKey(pairKey)) {
                byPairKey[pairKey] = entry
            }
        }
        return byPairKey.values.toList()
    }

    private data class DirectParsedMatch(
        val cleanHome: String,
        val cleanAway: String,
        val rawHome: String,
        val rawAway: String,
        val league: String
    )

    private fun isNonFootballOrNonMatchForDirectMode(title: String, subTitle: String, desc: String): Boolean {
        if (title.contains(" / ")) return true // tennis / padel doubles
        val combined = "$title $subTitle $desc".lowercase(Locale.US)
        val nonFootballOrNonMatchKeywords = listOf(
            "إعادة", "تسجيل", "مسجل", "ملخص", "replay", "rerun", "highlight", "mini match", "mini-match",
            "magazine", "review", "preview", "stories", "netbusters", "behind the scene", "farewell",
            "all goals", "best of", "in the footsteps", "press conference", "post-match", "pre-match",
            "countdown", "show", "analysis",
            // Non-football sports on beIN SPORTS 1-9
            "nba", "nfl", "national football league", "formula 1", "grand prix", "f1 ",
            "tennis", "wta", "atp", "roland garros", "australian open", "wimbledon", "us open",
            "philippe-chatrier", "arthur ashe", "rod laver", "centre court", "court 1",
            "singles final", "double final", "doubles final", "evening session", "day session",
            "padel", "fip ", "handball", "starligue", "volleyball", "volstar",
            "triathlon", "utmb", "athletics", "diamond league", "snooker", "golf", "rugby",
            "cycling", "motogp", "darts", "swimming", "boxing", "ufc", "mma", "cricket",
            "nhl", "hockey", "baseball", "mlb", "squash", "badminton", "table tennis",
            "practice 1", "practice 2", "practice 3", "qualifying",
            "sabalenka", "alcaraz", "djokovic", "rybakina", "zverev", "shelton", "sinner", "swiatek"
        )
        return nonFootballOrNonMatchKeywords.any { combined.contains(it) }
    }

    private val JAMMED_LEAGUE_SPLIT_REGEX = Regex("""\s+-(?=[A-Za-z])""")

    private fun extractDirectTeamsAndLeague(title: String, subTitle: String, desc: String): DirectParsedMatch? {
        val sources = listOf(title, subTitle).filter { it.isNotBlank() }
        for (rawSource in sources) {
            var cleaned = TEAM_LIVE_PREFIX_REGEX.replace(rawSource.trim(), "")
            val prefixed = TEAM_COLON_PREFIX_REGEX.find(cleaned)
            if (prefixed != null && PRIMARY_TEAM_SPLIT_PATTERNS.any { it.containsMatchIn(prefixed.groupValues[1]) }) {
                cleaned = prefixed.groupValues[1].trim()
            }
            for (pat in PRIMARY_TEAM_SPLIT_PATTERNS) {
                val parts = cleaned.split(pat, limit = 2)
                if (parts.size == 2) {
                    val rawHome = trimJammedLeagueSuffix(splitDirectTeamFromPrefix(parts[0]))
                    val rightAndLeague = splitDirectRightAndLeague(parts[1])
                    val rawAway = trimJammedLeagueSuffix(rightAndLeague.first)
                    val league = rightAndLeague.second
                    val cleanHome = PAREN_CONTENT_REGEX.replace(rawHome, " ").replace(WHITESPACE_REGEX, " ").trim()
                    val cleanAway = PAREN_CONTENT_REGEX.replace(rawAway, " ").replace(WHITESPACE_REGEX, " ").trim()
                    if (cleanHome.length >= 2 && cleanAway.length >= 2) {
                        return DirectParsedMatch(
                            cleanHome = cleanHome,
                            cleanAway = cleanAway,
                            rawHome = rawHome,
                            rawAway = rawAway,
                            league = league
                        )
                    }
                }
            }
        }
        return null
    }

    private fun splitDirectTeamFromPrefix(rawLeft: String): String {
        val beforePipe = rawLeft.substringBefore("|").trim()
        val segments = TRAILING_COMPETITION_SPLIT_REGEX.split(beforePipe)
        if (segments.size >= 2) {
            val looksLikePrefixLeague = segments[0].lowercase(Locale.US).let { seg ->
                seg.contains("league") || seg.contains("laliga") || seg.contains("cup") ||
                    seg.contains("championship") || seg.contains("efl") || seg.contains("bundesliga") ||
                    seg.contains("serie") || seg.contains("ligue") || seg.contains("final") ||
                    seg.contains("202") || seg.contains("fifa") || seg.contains("uefa") ||
                    seg.contains("caf") || seg.contains("afc")
            }
            if (looksLikePrefixLeague) {
                return segments.drop(1).joinToString(" - ").trim()
            }
            return beforePipe
        }
        return beforePipe
    }

    private fun splitDirectRightAndLeague(rawRight: String): Pair<String, String> {
        val beforePipe = rawRight.substringBefore("|")
        // Preserve hyphenated team names like "Thể Công – Viettel - AFC Champions League Two 2026/2027"
        val segments = TRAILING_COMPETITION_SPLIT_REGEX.split(beforePipe)
        if (segments.size >= 2) {
            // Find the first segment after index 0 that looks like a competition/season/round descriptor
            val leagueIdx = (1 until segments.size).firstOrNull { idx ->
                val seg = segments[idx].lowercase(Locale.US)
                seg.contains("league") || seg.contains("laliga") || seg.contains("cup") ||
                    seg.contains("championship") || seg.contains("efl") || seg.contains("bundesliga") ||
                    seg.contains("serie") || seg.contains("ligue") || seg.contains("week") ||
                    seg.contains("md") || seg.contains("202") || seg.contains("super") ||
                    seg.contains("fifa") || seg.contains("uefa") || seg.contains("caf") || seg.contains("afc")
            } ?: 1
            val teamPart = segments.take(leagueIdx).joinToString(" - ").trim()
            val leaguePart = segments.drop(leagueIdx).joinToString(" - ").trim()
            return trimJammedLeagueSuffix(teamPart) to leaguePart
        }
        val jammedSplit = JAMMED_LEAGUE_SPLIT_REGEX.split(beforePipe, limit = 2)
        if (jammedSplit.size == 2) {
            return jammedSplit[0].trim() to jammedSplit[1].trim()
        }
        return beforePipe.trim() to ""
    }

    private fun trimJammedLeagueSuffix(chunk: String): String {
        val split = JAMMED_LEAGUE_SPLIT_REGEX.split(chunk, limit = 2)
        return if (split.size == 2) {
            val tail = split[1].lowercase(Locale.US)
            if (tail.contains("ligue") || tail.contains("league") || tail.contains("cup") ||
                tail.contains("laliga") || tail.contains("championship") || tail.contains("efl")
            ) {
                split[0].trim()
            } else {
                chunk.trim()
            }
        } else {
            chunk.trim()
        }
    }

    /**
     * Checks if the cached beIN schedule needs a daily refresh (expired past 02:00 AM or empty).
     */
    fun isHourlyUpdateDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (purgeExpiredCacheIfAny(nowMs)) return true
        val prefs = schedulePrefs() ?: return true
        if (cachedSchedule.isEmpty() && prefs.getString(KEY_MATCHES_JSON, "").isNullOrBlank()) return true
        val expMs = prefs.getLong(KEY_EXPIRATION_MS, 0L)
        if (expMs > 0L && nowMs >= expMs) return true
        val fetchedAtMs = prefs.getLong(KEY_FETCHED_AT_MS, 0L)
        if (fetchedAtMs <= 0L) return true
        return (nowMs - fetchedAtMs) >= CACHE_TTL_MS || nowMs >= computeDayExpirationMs(fetchedAtMs)
    }

    /**
     * Triggers a lightweight background refresh only when cached data has expired after 02:00 AM
     * or has never been populated.
     */
    fun checkAndTriggerHourlyUpdate(nowMs: Long = System.currentTimeMillis()) {
        if (!isHourlyUpdateDue(nowMs)) return
        repositoryScope.launch {
            ensureSchedule(nowMs, forceUpdate = true)
        }
    }

    /**
     * Ensures the beIN channel schedule is cached in memory and disk until the next 02:00 AM.
     * Coalesces concurrent requests into a single shared fetch on [repositoryScope]
     * so short caller timeouts never discard an almost-finished download.
     */
    suspend fun ensureSchedule(
        nowMs: Long = System.currentTimeMillis(),
        forceUpdate: Boolean = false
    ): List<BeinChannelMatchEntry> = withContext(Dispatchers.IO) {
        purgeExpiredCacheIfAny(nowMs)

        if (!forceUpdate && cachedSchedule.isNotEmpty() && !isHourlyUpdateDue(nowMs)) {
            return@withContext cachedSchedule
        }

        // Try reading disk cache if valid
        if (!forceUpdate && !isHourlyUpdateDue(nowMs)) {
            val diskEntries = readDiskScheduleCache()
            if (diskEntries.isNotEmpty()) {
                cachedSchedule = diskEntries
                cachedExpirationMs = schedulePrefs()?.getLong(KEY_EXPIRATION_MS, 0L) ?: computeDayExpirationMs(nowMs)
                getOrBuildPreparedIndex(diskEntries)
                return@withContext diskEntries
            }
        }

        // Single-flight coalescing across concurrent callers (warmup, tab switch, match click)
        val deferredToAwait: CompletableDeferred<List<BeinChannelMatchEntry>>
        var shouldStart = false
        synchronized(inFlightFetchLock) {
            val existing = inFlightFetchDeferred
            if (existing != null && !existing.isCompleted) {
                deferredToAwait = existing
            } else {
                deferredToAwait = CompletableDeferred()
                inFlightFetchDeferred = deferredToAwait
                shouldStart = true
            }
        }

        if (shouldStart) {
            repositoryScope.launch {
                try {
                    val fetched = fetchBackendBeinSchedule(nowMs)
                    if (fetched.isNotEmpty()) {
                        cachedSchedule = fetched
                        cachedExpirationMs = computeDayExpirationMs(nowMs)
                        getOrBuildPreparedIndex(fetched)
                        writeDiskScheduleCache(nowMs, fetched)
                        deferredToAwait.complete(fetched)
                    } else {
                        val fallback = if (!purgeExpiredCacheIfAny(nowMs)) readDiskScheduleCache() else emptyList()
                        if (fallback.isNotEmpty()) {
                            cachedSchedule = fallback
                            cachedExpirationMs = schedulePrefs()?.getLong(KEY_EXPIRATION_MS, 0L) ?: computeDayExpirationMs(nowMs)
                            getOrBuildPreparedIndex(fallback)
                        }
                        deferredToAwait.complete(cachedSchedule)
                    }
                } catch (_: Throwable) {
                    val fallback = if (!purgeExpiredCacheIfAny(nowMs)) readDiskScheduleCache() else emptyList()
                    if (fallback.isNotEmpty()) {
                        cachedSchedule = fallback
                        cachedExpirationMs = schedulePrefs()?.getLong(KEY_EXPIRATION_MS, 0L) ?: computeDayExpirationMs(nowMs)
                        getOrBuildPreparedIndex(fallback)
                    }
                    deferredToAwait.complete(cachedSchedule)
                } finally {
                    synchronized(inFlightFetchLock) {
                        if (inFlightFetchDeferred === deferredToAwait) {
                            inFlightFetchDeferred = null
                        }
                    }
                }
            }
        }

        deferredToAwait.await()
    }

    /**
     * Finds which beIN SPORTS channel (1..9) is broadcasting the given match.
     * Returns null if beIN is not broadcasting it (signaling the caller to fall back to default source).
     */
    suspend fun findBeinChannelForMatch(
        match: SportMatch,
        nowMs: Long = System.currentTimeMillis()
    ): Int? = withContext(Dispatchers.IO) {
        val schedule = ensureSchedule(nowMs)
        if (schedule.isEmpty()) return@withContext null
        val index = getOrBuildPreparedIndex(schedule)
        val keyCache = HashMap<String, PreparedTeamKey>(4)
        index.findBestChannel(
            match = match,
            homeKey = keyCache.getOrPut(match.homeName) { prepareTeamKey(match.homeName) },
            awayKey = keyCache.getOrPut(match.awayName) { prepareTeamKey(match.awayName) }
        )
    }

    /**
     * Annotates default-source fixtures confirmed on a beIN SPORTS channel (1..9).
     * When [hideUnmatched] is true, filters out fixtures that did not match any beIN channel.
     */
    suspend fun filterMatchesForBeinMode(
        defaultMatches: List<SportMatch>,
        hideUnmatched: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): List<SportMatch> = withContext(Dispatchers.IO) {
        if (defaultMatches.isEmpty()) return@withContext emptyList()
        val schedule = ensureSchedule(nowMs)
        if (schedule.isEmpty()) return@withContext defaultMatches

        val index = getOrBuildPreparedIndex(schedule)
        if (index.entries.isEmpty()) return@withContext defaultMatches

        val keyCache = HashMap<String, PreparedTeamKey>(defaultMatches.size * 2)
        val annotated = ArrayList<SportMatch>(defaultMatches.size)
        for (match in defaultMatches) {
            val homeKey = keyCache.getOrPut(match.homeName) { prepareTeamKey(match.homeName) }
            val awayKey = keyCache.getOrPut(match.awayName) { prepareTeamKey(match.awayName) }
            val bestChannel = index.findBestChannel(match, homeKey, awayKey)
            if (bestChannel != null) {
                annotated.add(
                    match.copy(
                        beinChannelNumber = bestChannel,
                        channelLabel = "beIN SPORTS $bestChannel"
                    )
                )
            } else if (!hideUnmatched) {
                annotated.add(match)
            }
        }
        annotated
    }

    /**
     * Computes similarity between a clicked fixture and a candidate beIN broadcast.
     * Resilient to Arabic vs English/European/Turkish team names and minor kickoff offsets.
     */
    internal fun computeMatchSimilarityScore(
        clicked: SportMatch,
        candidate: BeinChannelMatchEntry
    ): Int {
        val homeKey = prepareTeamKey(clicked.homeName)
        val awayKey = prepareTeamKey(clicked.awayName)
        val candHomeKey = prepareTeamKey(candidate.homeName)
        val candAwayKey = prepareTeamKey(candidate.awayName)
        val rawNoAl = if (candidate.rawTitle.isNotBlank()) {
            FootballTeamLogoResolver.stripArabicDefiniteArticle(
                FootballTeamLogoResolver.normalizeTeamName(candidate.rawTitle)
            )
        } else {
            ""
        }
        return computePreparedScore(
            clicked = clicked,
            homeA = homeKey,
            awayA = awayKey,
            candidate = PreparedScheduleEntry(candidate, candHomeKey, candAwayKey, rawNoAl)
        )
    }

    /**
     * Multilingual team name comparison across Arabic, English, French, Spanish, German, Italian,
     * Portuguese, and Turkish team names with strict ambiguity guards.
     */
    internal fun isSameTeam(nameA: String, nameB: String): Boolean {
        if (nameA.isBlank() || nameB.isBlank()) return false
        return isSamePreparedTeam(prepareTeamKey(nameA), prepareTeamKey(nameB))
    }

    private fun isTeamInText(teamName: String, text: String): Boolean {
        if (teamName.isBlank() || text.isBlank()) return false
        val rawNoAl = FootballTeamLogoResolver.stripArabicDefiniteArticle(
            FootballTeamLogoResolver.normalizeTeamName(text)
        )
        return isPreparedTeamInText(prepareTeamKey(teamName), rawNoAl)
    }

    private class PreparedTeamKey(
        val wikiHintLower: String,
        val norm: String,
        val noAl: String,
        val cleanNoAl: String,
        val alias: String,
        val tokens: List<String>,
        val rawTokens: List<String>,
        val distinguishingTokens: List<String>,
        val latinSkeleton: String,
        val hasArabic: Boolean
    ) {
        val isEmpty: Boolean get() = norm.isEmpty() && wikiHintLower.isEmpty() && noAl.isEmpty()
        val canonicalId: String
            get() = when {
                alias.isNotEmpty() -> "a:$alias"
                wikiHintLower.isNotEmpty() -> "w:$wikiHintLower"
                else -> ""
            }
    }

    private class PreparedScheduleEntry(
        val entry: BeinChannelMatchEntry,
        val home: PreparedTeamKey,
        val away: PreparedTeamKey,
        val rawTitleNoAl: String
    )

    private class PreparedScheduleIndex(
        val entries: List<PreparedScheduleEntry>,
        private val byWikiHint: Map<String, List<PreparedScheduleEntry>>,
        private val byNoAl: Map<String, List<PreparedScheduleEntry>>,
        private val byAlias: Map<String, List<PreparedScheduleEntry>>,
        private val byDistToken: Map<String, List<PreparedScheduleEntry>>
    ) {
        fun findBestChannel(
            match: SportMatch,
            homeKey: PreparedTeamKey,
            awayKey: PreparedTeamKey
        ): Int? {
            // 1. O(1) inverted bucket lookup on exact hints / normalized names / aliases / distinguishing tokens
            val candidates = LinkedHashSet<PreparedScheduleEntry>(8)
            fun addBucket(key: PreparedTeamKey) {
                if (key.wikiHintLower.isNotEmpty()) byWikiHint[key.wikiHintLower]?.let { candidates.addAll(it) }
                if (key.noAl.isNotEmpty()) byNoAl[key.noAl]?.let { candidates.addAll(it) }
                if (key.cleanNoAl.isNotEmpty() && key.cleanNoAl != key.noAl) {
                    byNoAl[key.cleanNoAl]?.let { candidates.addAll(it) }
                }
                if (key.alias.isNotEmpty()) byAlias[key.alias]?.let { candidates.addAll(it) }
                for (tok in key.distinguishingTokens) {
                    byDistToken[tok]?.let { candidates.addAll(it) }
                }
            }
            addBucket(homeKey)
            addBucket(awayKey)

            var bestChannel: Int? = null
            var bestScore = -1
            for (cand in candidates) {
                val score = computePreparedScore(match, homeKey, awayKey, cand)
                if (score > bestScore && score >= MIN_MATCH_SCORE) {
                    bestScore = score
                    bestChannel = cand.entry.channelNumber
                }
            }
            if (bestScore >= 850) {
                return bestChannel
            }

            // 2. Fuzzy / cross-script / rawTitle fallback over remaining entries
            for (cand in entries) {
                if (candidates.contains(cand)) continue
                val score = computePreparedScore(match, homeKey, awayKey, cand)
                if (score > bestScore && score >= MIN_MATCH_SCORE) {
                    bestScore = score
                    bestChannel = cand.entry.channelNumber
                }
            }
            return bestChannel
        }
    }

    private fun prepareTeamKey(name: String): PreparedTeamKey {
        if (name.isBlank()) {
            return PreparedTeamKey("", "", "", "", "", emptyList(), emptyList(), emptyList(), "", false)
        }
        val rawNorm = FootballTeamLogoResolver.normalizeTeamName(name)
        val rawTokens = if (rawNorm.isNotEmpty()) {
            rawNorm.split(TOKEN_SPLIT_REGEX).mapNotNull { t -> t.trim().takeIf { it.isNotEmpty() } }
        } else {
            emptyList()
        }
        val strippedParen = PAREN_CONTENT_REGEX.replace(name, " ")
        val norm = FootballTeamLogoResolver.normalizeTeamName(strippedParen)
        val noAl = if (norm.isNotEmpty()) FootballTeamLogoResolver.stripArabicDefiniteArticle(norm) else ""
        val cleanNorm = CLUB_DESCRIPTOR_TOKEN_REGEX.replace(norm, " ").replace(WHITESPACE_REGEX, " ").trim()
        val cleanNoAl = if (cleanNorm.isNotEmpty()) FootballTeamLogoResolver.stripArabicDefiniteArticle(cleanNorm) else ""

        val hintLower = (
            FootballTeamLogoResolver.lookupWikipediaTitleHint(name)
                ?: FootballTeamLogoResolver.lookupWikipediaTitleHint(strippedParen)
                ?: FootballTeamLogoResolver.lookupWikipediaTitleHint(cleanNorm)
            )?.lowercase(Locale.US).orEmpty()

        val alias = lookupMultilingualAlias(noAl).ifEmpty {
            if (cleanNoAl != noAl) lookupMultilingualAlias(cleanNoAl) else ""
        }.ifEmpty {
            if (norm != noAl) lookupMultilingualAlias(norm) else ""
        }.ifEmpty {
            if (hintLower.isNotEmpty()) {
                val hintNoAl = FootballTeamLogoResolver.stripArabicDefiniteArticle(
                    FootballTeamLogoResolver.normalizeTeamName(hintLower)
                )
                lookupMultilingualAlias(hintNoAl)
            } else {
                ""
            }
        }

        val tokens = if (cleanNoAl.isNotEmpty()) extractSignificantTokens(cleanNoAl) else emptyList()
        val distinguishing = tokens.filter { it !in NON_UNIQUE_CLUB_TOKENS }
        val hasArabic = ARABIC_CHAR_REGEX.containsMatchIn(noAl)
        val skeleton = buildPhoneticLatinSkeleton(cleanNoAl.ifEmpty { noAl }, hasArabic)

        return PreparedTeamKey(
            wikiHintLower = hintLower,
            norm = norm,
            noAl = noAl,
            cleanNoAl = cleanNoAl,
            alias = alias,
            tokens = tokens,
            rawTokens = rawTokens,
            distinguishingTokens = distinguishing,
            latinSkeleton = skeleton,
            hasArabic = hasArabic
        )
    }

    private fun getOrBuildPreparedIndex(schedule: List<BeinChannelMatchEntry>): PreparedScheduleIndex {
        cachedPreparedIndex?.let { (cachedList, idx) ->
            if (cachedList === schedule) return idx
        }
        val keyCache = HashMap<String, PreparedTeamKey>(schedule.size * 2)
        val prepared = ArrayList<PreparedScheduleEntry>(schedule.size)
        val byWikiHint = HashMap<String, ArrayList<PreparedScheduleEntry>>()
        val byNoAl = HashMap<String, ArrayList<PreparedScheduleEntry>>()
        val byAlias = HashMap<String, ArrayList<PreparedScheduleEntry>>()
        val byDistToken = HashMap<String, ArrayList<PreparedScheduleEntry>>()

        fun indexKey(key: PreparedTeamKey, p: PreparedScheduleEntry) {
            if (key.wikiHintLower.isNotEmpty()) {
                byWikiHint.getOrPut(key.wikiHintLower) { ArrayList(2) }.add(p)
            }
            if (key.noAl.isNotEmpty()) {
                byNoAl.getOrPut(key.noAl) { ArrayList(2) }.add(p)
            }
            if (key.cleanNoAl.isNotEmpty() && key.cleanNoAl != key.noAl) {
                byNoAl.getOrPut(key.cleanNoAl) { ArrayList(2) }.add(p)
            }
            if (key.alias.isNotEmpty()) {
                byAlias.getOrPut(key.alias) { ArrayList(2) }.add(p)
            }
            for (tok in key.distinguishingTokens) {
                byDistToken.getOrPut(tok) { ArrayList(4) }.add(p)
            }
        }

        for (e in schedule) {
            if (e.channelNumber !in 1..9) continue
            if (isReplayOrNonLiveProgramme(e.rawTitle, "", "")) continue
            val h = keyCache.getOrPut(e.homeName) { prepareTeamKey(e.homeName) }
            val a = keyCache.getOrPut(e.awayName) { prepareTeamKey(e.awayName) }
            val rawNoAl = if (e.rawTitle.isNotBlank()) {
                FootballTeamLogoResolver.stripArabicDefiniteArticle(
                    FootballTeamLogoResolver.normalizeTeamName(e.rawTitle)
                )
            } else {
                ""
            }
            val p = PreparedScheduleEntry(e, h, a, rawNoAl)
            prepared.add(p)
            indexKey(h, p)
            indexKey(a, p)
        }

        val built = PreparedScheduleIndex(prepared, byWikiHint, byNoAl, byAlias, byDistToken)
        cachedPreparedIndex = schedule to built
        return built
    }

    private fun isSamePreparedTeam(a: PreparedTeamKey, b: PreparedTeamKey): Boolean {
        if (a.isEmpty || b.isEmpty) return false

        // Reject senior vs women/youth squad collisions before any alias shortcut
        if (hasSquadQualifierMismatch(a.rawTokens, b.rawTokens)) return false

        // 1. Canonical multilingual aliases & Wikipedia titles (exact, zero false-positive risk)
        if (a.alias.isNotEmpty() && b.alias.isNotEmpty()) {
            return a.alias == b.alias
        }
        if (a.wikiHintLower.isNotEmpty() && b.wikiHintLower.isNotEmpty()) {
            return a.wikiHintLower == b.wikiHintLower
        }
        if (a.norm.isNotEmpty() && a.norm == b.norm) return true
        if (a.noAl.isNotEmpty() && a.noAl == b.noAl) return true
        if (a.cleanNoAl.isNotEmpty() && b.cleanNoAl.isNotEmpty() && a.cleanNoAl == b.cleanNoAl) return true

        // 2. Distinguishing token verification (all unique tokens of the shorter name must match)
        val distA = a.distinguishingTokens
        val distB = b.distinguishingTokens
        if (distA.isNotEmpty() && distB.isNotEmpty()) {
            val (shorter, longer) = if (distA.size <= distB.size) distA to distB else distB to distA
            val allMatch = shorter.all { sTok ->
                longer.any { lTok ->
                    sTok == lTok ||
                        (sTok.length >= 4 && lTok.length >= 4 &&
                            sTok[0] == lTok[0] &&
                            kotlin.math.abs(sTok.length - lTok.length) <= 2 &&
                            jaroWinkler(sTok, lTok) >= 0.90)
                }
            }
            if (allMatch) return true
        }

        // 3. Cross-script Arabic <-> Latin phonetic comparison (guarded strictly against short noise)
        if (a.hasArabic != b.hasArabic) {
            val skA = a.latinSkeleton
            val skB = b.latinSkeleton
            if (skA.length >= 5 && skB.length >= 5) {
                val sim = jaroWinkler(skA.replace(" ", ""), skB.replace(" ", ""))
                if (sim >= 0.89 && skA.first() == skB.first()) {
                    return true
                }
            }
        }

        // 4. Same-script strict Jaro-Winkler fallback (only when distinguishing tokens don't contradict)
        if (a.hasArabic == b.hasArabic && a.cleanNoAl.length >= 5 && b.cleanNoAl.length >= 5) {
            if (distA.isNotEmpty() && distB.isNotEmpty() &&
                distA.none { dA -> distB.any { dB -> jaroWinkler(dA, dB) >= 0.86 } }
            ) {
                return false
            }
            val sim = jaroWinkler(a.cleanNoAl, b.cleanNoAl)
            if (sim >= 0.91) return true
        }

        return false
    }

    private fun hasSquadQualifierMismatch(tokensA: List<String>, tokensB: List<String>): Boolean {
        val womenA = tokensA.any { it in WOMEN_TOKENS }
        val womenB = tokensB.any { it in WOMEN_TOKENS }
        if (womenA != womenB) return true
        val youthA = tokensA.firstOrNull { it in YOUTH_TOKENS }
        val youthB = tokensB.firstOrNull { it in YOUTH_TOKENS }
        return youthA != youthB
    }

    private fun isPreparedTeamInText(team: PreparedTeamKey, rawTitleNoAl: String): Boolean {
        if (rawTitleNoAl.isEmpty() || team.isEmpty) return false
        val probe = team.cleanNoAl.ifEmpty { team.noAl }
        if (probe.length >= 4 && containsWholePhrase(rawTitleNoAl, probe)) return true
        if (team.wikiHintLower.isNotEmpty()) {
            val normHint = CLUB_DESCRIPTOR_TOKEN_REGEX.replace(
                FootballTeamLogoResolver.normalizeTeamName(team.wikiHintLower),
                " "
            ).replace(WHITESPACE_REGEX, " ").trim()
            if (normHint.length >= 4 && containsWholePhrase(rawTitleNoAl, normHint)) return true
        }
        return false
    }

    private fun containsWholePhrase(haystack: String, needle: String): Boolean {
        val idx = haystack.indexOf(needle)
        if (idx < 0) return false
        val beforeOk = idx == 0 || !haystack[idx - 1].isLetterOrDigit()
        val endIdx = idx + needle.length
        val afterOk = endIdx >= haystack.length || !haystack[endIdx].isLetterOrDigit()
        return beforeOk && afterOk
    }

    private fun areKnownDifferentClubs(a: PreparedTeamKey, b: PreparedTeamKey): Boolean {
        val cA = a.canonicalId
        val cB = b.canonicalId
        if (cA.isNotEmpty() && cB.isNotEmpty() && cA != cB) return true
        val distA = a.distinguishingTokens
        val distB = b.distinguishingTokens
        if (distA.isNotEmpty() && distB.isNotEmpty()) {
            val anyOverlap = distA.any { tA ->
                distB.any { tB -> tA == tB || (tA.length >= 4 && tB.length >= 4 && jaroWinkler(tA, tB) >= 0.85) }
            }
            if (!anyOverlap && a.hasArabic == b.hasArabic) return true
        }
        return false
    }

    private fun computePreparedScore(
        clicked: SportMatch,
        homeA: PreparedTeamKey,
        awayA: PreparedTeamKey,
        candidate: PreparedScheduleEntry
    ): Int {
        val candEntry = candidate.entry
        val hMatchesH = isSamePreparedTeam(homeA, candidate.home)
        val aMatchesA = isSamePreparedTeam(awayA, candidate.away)
        val hMatchesA = isSamePreparedTeam(homeA, candidate.away)
        val aMatchesH = isSamePreparedTeam(awayA, candidate.home)

        // 1. Both teams match (direct or swapped)
        if ((hMatchesH && aMatchesA) || (hMatchesA && aMatchesH)) {
            var score = 1000
            if (clicked.startEpochMs > 0L && candEntry.startEpochMs > 0L) {
                val diffMin = kotlin.math.abs(clicked.startEpochMs - candEntry.startEpochMs) / 60_000L
                if (diffMin <= 20L) score += 50
                score -= diffMin.toInt().coerceAtMost(250)
            }
            return score
        }

        // 2. Single-team match ONLY if the opponent is NOT a known conflicting club
        val matchedPair = when {
            hMatchesH -> awayA to candidate.away
            aMatchesA -> homeA to candidate.home
            hMatchesA -> awayA to candidate.home
            aMatchesH -> homeA to candidate.away
            else -> null
        }
        if (matchedPair != null) {
            val (unmatchedClicked, unmatchedCand) = matchedPair
            if (!areKnownDifferentClubs(unmatchedClicked, unmatchedCand)) {
                var score = 500
                if (clicked.startEpochMs > 0L && candEntry.startEpochMs > 0L) {
                    val diffMin = kotlin.math.abs(clicked.startEpochMs - candEntry.startEpochMs) / 60_000L
                    if (diffMin <= 180L) {
                        score -= (diffMin * 2L).toInt().coerceAtMost(240)
                        return score
                    }
                } else {
                    return 400
                }
            }
        }

        // 3. Raw program title fallback (requires explicit whole-phrase matches)
        if (candidate.rawTitleNoAl.isNotEmpty()) {
            val titleHome = isPreparedTeamInText(homeA, candidate.rawTitleNoAl)
            val titleAway = isPreparedTeamInText(awayA, candidate.rawTitleNoAl)
            if (titleHome && titleAway) {
                if (clicked.startEpochMs > 0L && candEntry.startEpochMs > 0L) {
                    val diffMin = kotlin.math.abs(clicked.startEpochMs - candEntry.startEpochMs) / 60_000L
                    return 900 - diffMin.toInt().coerceAtMost(250)
                }
                return 900
            }
        }
        return 0
    }

    internal fun extractSignificantTokens(normalized: String): List<String> {
        val ignored = SIGNIFICANT_IGNORED_TOKENS
        return normalized.split(TOKEN_SPLIT_REGEX)
            .mapNotNull { raw ->
                val t = raw.trim()
                if (t.length >= 2 && !ignored.contains(t)) t else null
            }
    }

    private fun buildPhoneticLatinSkeleton(cleanNoAl: String, isArabic: Boolean): String {
        if (cleanNoAl.isEmpty()) return ""
        if (!isArabic) {
            return cleanNoAl.filter { it in 'a'..'z' || it in '0'..'9' || it == ' ' }
                .replace("ph", "f")
                .replace("ou", "o")
                .replace("oo", "o")
                .replace("ee", "i")
                .replace("ch", "sh")
                .replace("c", "k")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
        }
        val sb = StringBuilder(cleanNoAl.length * 2)
        for (ch in cleanNoAl) {
            when (ch) {
                'ا', 'ع', 'ء' -> Unit
                'ب' -> sb.append('b')
                'ت', 'ط' -> sb.append('t')
                'ث' -> sb.append("th")
                'ج', 'غ' -> sb.append('g')
                'ح', 'ه' -> sb.append('h')
                'خ' -> sb.append("kh")
                'د', 'ض' -> sb.append('d')
                'ذ', 'ز', 'ظ' -> sb.append('z')
                'ر' -> sb.append('r')
                'س', 'ص' -> sb.append('s')
                'ش' -> sb.append("sh")
                'ف' -> sb.append('f')
                'ق', 'ك' -> sb.append('k')
                'ل' -> sb.append('l')
                'م' -> sb.append('m')
                'ن' -> sb.append('n')
                'و' -> sb.append('o')
                'ي' -> sb.append('i')
                'پ' -> sb.append('b')
                'ڤ' -> sb.append('v')
                'چ' -> sb.append('j')
                ' ' -> sb.append(' ')
                in 'a'..'z', in '0'..'9' -> sb.append(ch)
            }
        }
        return sb.toString().replace(WHITESPACE_REGEX, " ").trim()
    }

    private val SIGNIFICANT_IGNORED_TOKENS = setOf(
        "fc", "sc", "cf", "afc", "sfc", "rsc", "fsc", "ac", "club", "team", "de", "del", "da", "do", "el", "al", "la", "le", "les",
        "du", "des", "di", "of", "and", "the", "a",
        "نادي", "فريق", "منتخب", "المنتخب", "مدينة"
    )

    private val WOMEN_TOKENS = setOf("women", "womens", "ladies", "w", "feminine", "feminin", "femenino", "frauen", "سيدات", "نسائي", "للسيدات")
    private val YOUTH_TOKENS = setOf("u17", "u18", "u19", "u20", "u21", "u23", "b", "ii", "youth", "reserves", "الشباب", "الناشئين", "تحت")

    private val NON_UNIQUE_CLUB_TOKENS = setOf(
        "real", "city", "united", "madrid", "manchester", "milan", "milano", "inter",
        "saint", "st", "san", "santa", "sporting", "olympique", "olympic", "athletic", "atletico",
        "dynamo", "dinamo", "borussia", "eintracht", "club", "deportivo", "racing",
        "royal", "union", "red", "star", "west", "east", "north", "south", "new", "port",
        "sheffield", "bristol", "nottingham", "al", "el", "ahly", "ahli", "hilal", "ittihad",
        "nasr", "nassr", "shabab", "wahda", "wehda", "arab", "arabi", "faisaly",
        "riyadh", "saudi", "qatar", "egypt", "morocco", "tunisia",
        "ريال", "سيتي", "يونايتد", "مانشستر", "مدريد", "ميلان", "ميلانو", "إنتر", "انتر",
        "سان", "سانت", "سبورتينغ", "سبورتنج", "أولمبيك", "اولمبيك", "أتلتيك", "اتلتيك",
        "أتلتيكو", "اتلتيكو", "بوروسيا", "بروسيا", "دينامو", "ديبورتيفو", "كلوب",
        "اتحاد", "اهلي", "اهلى", "هلال", "شباب", "وحدة", "عربي", "نجم", "نهضة", "شبيبة", "مولودية",
        "الرياضي", "رياضي", "بيضاوي", "تونس", "السعودي", "المصري", "الإماراتي", "الاماراتي", "القطري"
    )

    private val MULTILINGUAL_ALIASES: Map<String, String> = buildMap {
        fun add(canonical: String, vararg names: String) {
            for (n in names) {
                val norm = FootballTeamLogoResolver.stripArabicDefiniteArticle(
                    FootballTeamLogoResolver.normalizeTeamName(n)
                )
                if (norm.isNotEmpty()) put(norm, canonical)
                val stripped = CLUB_DESCRIPTOR_TOKEN_REGEX.replace(norm, " ")
                    .replace(WHITESPACE_REGEX, " ")
                    .trim()
                if (stripped.isNotEmpty()) putIfAbsent(stripped, canonical)
            }
        }

        // Premier League & EFL
        add("arsenal", "أرسنال", "ارسنال", "آرسنال", "arsenal", "arsenal fc")
        add("astonvilla", "أستون فيلا", "استون فيلا", "aston villa")
        add("bournemouth", "بورنموث", "bournemouth", "afc bournemouth")
        add("brentford", "برينتفورد", "برنتفورد", "brentford")
        add("brighton", "برايتون", "برايتون هوف ألبيون", "brighton", "brighton hove albion", "brighton and hove albion")
        add("chelsea", "تشيلسي", "تشلسي", "chelsea", "chelsea fc")
        add("crystalpalace", "كريستال بالاس", "crystal palace")
        add("everton", "إيفرتون", "ايفرتون", "everton")
        add("fulham", "فولهام", "fulham")
        add("liverpool", "ليفربول", "ليفرپول", "liverpool", "liverpool fc")
        add("mancity", "مانشستر سيتي", "مان سيتي", "السيتي", "سيتي", "manchester city", "man city")
        add("manutd", "مانشستر يونايتد", "مان يونايتد", "اليونايتد", "يونايتد", "manchester united", "man united", "man utd")
        add("newcastle", "نيوكاسل يونايتد", "نيوكاسل", "newcastle", "newcastle united")
        add("nottinghamforest", "نوتينغهام فورست", "نوتنغهام فورست", "نوتنجهام فورست", "نوتنجهام", "nottingham forest")
        add("tottenham", "توتنهام", "توتنهام هوتسبير", "توتنهام هوتسبر", "tottenham", "tottenham hotspur", "spurs")
        add("westham", "وست هام", "وست هام يونايتد", "ويست هام", "west ham", "west ham united")
        add("wolves", "وولفرهامبتون", "ولفرهامبتون", "wolves", "wolverhampton", "wolverhampton wanderers")
        add("ipswich", "إيبسويتش تاون", "ايبسويتش", "إيبسويتش", "ipswich", "ipswich town")
        add("leicester", "ليستر سيتي", "ليستر", "leicester", "leicester city")
        add("southampton", "ساوثهامبتون", "ساوثامبتون", "southampton")
        add("leeds", "ليدز يونايتد", "ليدز", "leeds", "leeds united")
        add("sunderland", "سندرلاند", "sunderland")
        add("burnley", "بيرنلي", "برنلي", "burnley")
        add("sheffutd", "شيفيلد يونايتد", "sheffield united", "sheff utd")
        add("sheffwed", "شيفيلد وينزداي", "sheffield wednesday", "sheff wed")
        add("coventry", "كوفنتري سيتي", "كوفنتري", "coventry", "coventry city")
        add("blackburn", "بلاكبيرن", "بلاكبيرن روفرز", "blackburn", "blackburn rovers")
        add("birmingham", "برمنغهام", "برمنجهام", "برمنغهام سيتي", "birmingham", "birmingham city")
        add("middlesbrough", "ميدلزبره", "ميدلزبره", "middlesbrough")
        add("norwich", "نورويتش سيتي", "نوريتش سيتي", "نورويتش", "norwich", "norwich city")
        add("westbrom", "وست بروميتش", "وست بروميتش ألبيون", "west bromwich", "west bromwich albion", "west brom")
        add("luton", "لوتون تاون", "لوتون", "luton", "luton town")

        // La Liga & Segunda
        add("realmadrid", "ريال مدريد", "الريال", "ريال", "real madrid", "real madrid cf")
        add("barcelona", "برشلونة", "برشلونه", "البرسا", "برسا", "barcelona", "fc barcelona", "barca")
        add("atleticomadrid", "أتلتيكو مدريد", "أتليتكو مدريد", "اتلتيكو مدريد", "اتليتكو مدريد", "أتلتيكو", "اتلتيكو", "atletico madrid", "atletico de madrid", "atletico")
        add("athleticbilbao", "أتلتيك بلباو", "أتليتك بلباو", "اتلتيك بلباو", "بلباو", "athletic bilbao", "athletic club")
        add("realsociedad", "ريال سوسيداد", "سوسيداد", "real sociedad")
        add("realbetis", "ريال بيتيس", "بيتيس", "real betis", "betis")
        add("villarreal", "فياريال", "villarreal")
        add("valencia", "فالنسيا", "valencia")
        add("sevilla", "إشبيلية", "اشبيلية", "sevilla", "seville")
        add("girona", "جيرونا", "girona")
        add("celtavigo", "سيلتا فيغو", "سيلتا فيجو", "celta vigo", "rc celta", "celta")
        add("osasuna", "أوساسونا", "اوساسونا", "osasuna")
        add("mallorca", "مايوركا", "ريال مايوركا", "mallorca", "rcd mallorca")
        add("rayovallecano", "رايو فاليكانو", "rayo vallecano")
        add("getafe", "خيتافي", "خيتافى", "getafe")
        add("espanyol", "إسبانيول", "اسبانيول", "espanyol", "rcd espanyol")
        add("alaves", "ألافيس", "ديبورتيفو ألافيس", "ديبورتيفو الافيس", "الافيس", "alaves", "deportivo alaves")
        add("deportivolacoruna", "ديبورتيفو لاكورونيا", "لاكورونيا", "deportivo la coruna", "deportivo de a coruna", "deportivo coruna")
        add("leganes", "ليغانيس", "ليجانيس", "leganes")
        add("laspalmas", "لاس بالماس", "las palmas")
        add("valladolid", "بلد الوليد", "ريال بلد الوليد", "valladolid", "real valladolid")
        add("malaga", "مالاجا", "مالقا", "مالقة", "malaga")
        add("levante", "ليفانتي", "ليفانتى", "levante")
        add("cadiz", "قادش", "cadiz")
        add("granada", "غرناطة", "granada")
        add("almeria", "ألميريا", "الميريا", "almeria")
        add("elche", "إلتشي", "التيش", "التشي", "elche")
        add("zaragoza", "سرقسطة", "ريال سرقسطة", "zaragoza", "real zaragoza")
        add("realoviedo", "ريال أوفييدو", "ريال اوفييدو", "أوفييدو", "real oviedo", "oviedo")

        // Serie A
        add("inter", "إنتر ميلان", "انتر ميلان", "إنتر ميلانو", "انتر ميلانو", "إنتر", "انتر", "inter milan", "inter", "internazionale")
        add("acmilan", "أي سي ميلان", "اي سي ميلان", "إي سي ميلان", "ميلان", "الميلان", "ac milan", "milan")
        add("juventus", "يوفنتوس", "يوفي", "juventus", "juve")
        add("napoli", "نابولي", "نابولى", "napoli", "ssc napoli")
        add("roma", "روما", "إي إس روما", "اي اس روما", "as roma", "roma")
        add("lazio", "لاتسيو", "لاتزيو", "lazio", "ss lazio")
        add("atalanta", "أتالانتا", "اتالانتا", "atalanta")
        add("fiorentina", "فيورنتينا", "fiorentina")
        add("bologna", "بولونيا", "bologna")
        add("torino", "تورينو", "torino")
        add("udinese", "أودينيزي", "اودينيزي", "udinese")
        add("como", "كومو", "como")
        add("cagliari", "كالياري", "cagliari")
        add("parma", "بارما", "parma")
        add("monza", "مونزا", "monza")
        add("genoa", "جنوى", "جنوة", "genoa")
        add("venezia", "فينيزيا", "venezia")
        add("sassuolo", "ساسولو", "sassuolo")
        add("verona", "هيلاس فيرونا", "فيرونا", "verona", "hellas verona")
        add("lecce", "ليتشي", "lecce")
        add("empoli", "إمبولي", "امبولي", "empoli")

        // Bundesliga
        add("bayern", "بايرن ميونخ", "بايرن ميونيخ", "البايرن", "بايرن", "bayern", "bayern munich", "bayern munchen")
        add("dortmund", "بروسيا دورتموند", "بوروسيا دورتموند", "دورتموند", "dortmund", "borussia dortmund", "bvb")
        add("leverkusen", "باير ليفركوزن", "بايرن ليفركوزن", "ليفركوزن", "leverkusen", "bayer leverkusen")
        add("leipzig", "لايبزيغ", "ار بي لايبزيج", "لايبزيج", "rb leipzig", "leipzig")
        add("stuttgart", "شتوتغارت", "شتوتجارت", "stuttgart", "vfb stuttgart")
        add("frankfurt", "آينتراخت فرانكفورت", "اينتراخت فرانكفورت", "فرانكفورت", "eintracht frankfurt", "frankfurt")
        add("wolfsburg", "فولفسبورغ", "فولفسبورج", "wolfsburg")
        add("freiburg", "فرايبورغ", "فرايبورج", "freiburg")
        add("monchengladbach", "بوروسيا مونشنغلادباخ", "مونشنغلادباخ", "مونشنجلادباخ", "monchengladbach", "borussia monchengladbach", "gladbach")
        add("hoffenheim", "هوفنهايم", "hoffenheim")
        add("werderbremen", "فيردر بريمن", "بريمن", "werder bremen", "bremen")
        add("unionberlin", "يونيون برلين", "أونيون برلين", "union berlin")
        add("mainz", "ماينز", "ماينتس", "mainz", "mainz 05")
        add("augsburg", "أوغسبورغ", "اوغسبورج", "augsburg")
        add("stpauli", "سانت باولي", "st pauli", "fc st pauli")
        add("hsv", "هامبورغ", "هامبورج", "hamburger sv", "hamburger", "hsv")
        add("koln", "كولن", "koln", "fc koln", "cologne")

        // Ligue 1 & Ligue 2
        add("psg", "باريس سان جيرمان", "باريس سانجيرمان", "باريس", "بي اس جي", "psg", "paris saint germain", "paris sg")
        add("marseille", "مارسيليا", "أولمبيك مارسيليا", "اولمبيك مارسيليا", "marseille", "olympique marseille", "olympique de marseille")
        add("monaco", "موناكو", "monaco", "as monaco")
        add("lyon", "ليون", "أولمبيك ليون", "اولمبيك ليون", "lyon", "olympique lyonnais", "olympique lyon")
        add("lille", "ليل", "lille", "losc", "lille osc")
        add("nice", "نيس", "nice", "ogc nice")
        add("rennes", "رين", "ستاد رين", "rennes", "stade rennais")
        add("lens", "لانس", "لنس", "lens", "rc lens")
        add("brest", "بريست", "ستاد بريست", "brest", "stade brestois", "stade brestois 29")
        add("strasbourg", "ستراسبورغ", "ستراسبورج", "strasbourg", "rc strasbourg")
        add("nantes", "نانت", "nantes", "fc nantes")
        add("toulouse", "تولوز", "toulouse")
        add("lehavre", "لوهافر", "لو هافر", "le havre", "havre", "havre ac")
        add("lorient", "لوريان", "lorient", "fc lorient")
        add("montpellier", "مونبلييه", "مونبيلييه", "montpellier")
        add("stetienne", "سانت إيتيان", "سانت ايتيان", "سانت إتيان", "saint etienne", "st etienne", "asse")
        add("reims", "ريمس", "ستاد ريمس", "reims", "stade de reims")
        add("auxerre", "أوكسير", "اوكسير", "auxerre", "aj auxerre")
        add("angers", "أنجيه", "انجيه", "angers", "angers sco")
        add("troyes", "تروا", "troyes", "estac troyes")
        add("sochaux", "سوشو", "sochaux")

        // Europe, Turkey, Americas
        add("ajax", "أياكس", "اياكس", "أياكس أمستردام", "ajax")
        add("psv", "أيندهوفن", "ايندهوفن", "psv", "psv eindhoven")
        add("feyenoord", "فينورد", "فاينورد", "feyenoord")
        add("az", "ألكمار", "الكمار", "az alkmaar", "alkmaar")
        add("twente", "تفينتي", "twente")
        add("benfica", "بنفيكا", "benfica", "sl benfica")
        add("porto", "بورتو", "porto", "fc porto")
        add("sportingcp", "سبورتينغ لشبونة", "سبورتنج لشبونة", "sporting cp", "sporting lisbon")
        add("braga", "سبورتينغ براغا", "براغا", "سبورتنج براجا", "braga", "sc braga")
        add("galatasaray", "غلطة سراي", "جالطة سراي", "جالاطا سراي", "غلاطة سراي", "galatasaray", "galatasaray sk")
        add("fenerbahce", "فنربخشة", "فنربخشه", "فنار بخشه", "فنربهتشه", "fenerbahce", "fenerbahce sk")
        add("besiktas", "بشكتاش", "بشيكتاش", "besiktas", "besiktas jk")
        add("trabzonspor", "طرابزون سبور", "ترابزون سبور", "طرابزون", "trabzonspor")
        add("basaksehir", "باشاك شهير", "إسطنبول باشاك شهير", "basaksehir", "istanbul basaksehir")
        add("kasimpasa", "قاسم باشا", "kasimpasa")
        add("samsunspor", "سامسون سبور", "samsunspor")
        add("konyaspor", "قونيا سبور", "كونيا سبور", "konyaspor")
        add("antalyaspor", "أنطاليا سبور", "انطاليا سبور", "antalyaspor")
        add("goztepe", "غوزتيبي", "جوزتيبي", "goztepe")
        add("celtic", "سيلتك", "سلتيك", "celtic")
        add("rangers", "رينجرز", "جلاسكو رينجرز", "rangers")
        add("salzburg", "ريد بول سالزبورغ", "سالزبورغ", "سالزبورج", "salzburg", "rb salzburg")
        add("shakhtar", "شاختار دونيتسك", "شاختار", "shakhtar", "shakhtar donetsk")
        add("dynamokyiv", "دينامو كييف", "dynamo kyiv")
        add("clubbrugge", "كلوب بروج", "club brugge", "brugge")
        add("anderlecht", "أندرلخت", "اندرلخت", "anderlecht")
        add("olympiacos", "أولمبياكوس", "اولمبياكوس", "olympiacos")
        add("paok", "باوك", "paok")
        add("panathinaikos", "باناثينايكوس", "panathinaikos")
        add("dinamozagreb", "دينامو زغرب", "dinamo zagreb")
        add("spartaprague", "سبارتا براغ", "sparta prague")
        add("slaviaprague", "سلافيا براغ", "slavia prague")
        add("youngboys", "يانغ بويز", "يونغ بويز", "young boys")
        add("copenhagen", "كوبنهاغن", "كوبنهاجن", "copenhagen", "fc copenhagen")
        add("bodoglimt", "بودو غليمت", "بودو جليمت", "bodo glimt")
        add("intermiami", "إنتر ميامي", "انتر ميامي", "inter miami")
        add("flamengo", "فلامينغو", "فلامنجو", "flamengo")
        add("palmeiras", "بالميراس", "palmeiras")
        add("riverplate", "ريفر بليت", "river plate")
        add("bocajuniors", "بوكا جونيورز", "boca juniors")

        // MENA, CAF & AFC clubs (common in beIN schedules)
        add("alhilal", "الهلال", "الهلال السعودي", "al hilal", "al hilal sfc")
        add("alnassr", "النصر", "النصر السعودي", "al nassr", "al nassr club")
        add("alittihad", "الاتحاد", "الاتحاد السعودي", "اتحاد جدة", "al ittihad")
        add("alahlisaudi", "الأهلي السعودي", "الاهلي السعودي", "اهلي جدة", "أهلي جدة", "al ahli saudi", "al ahli")
        add("alshabab", "الشباب", "الشباب السعودي", "al shabab")
        add("alettifaq", "الاتفاق", "الاتفاق السعودي", "al ettifaq")
        add("alqadsiah", "القادسية", "القادسية السعودي", "al qadsiah", "al qadisiya")
        add("altaawoun", "التعاون", "al taawoun")
        add("alfateh", "الفتح", "al fateh")
        add("alahlyegy", "الأهلي", "الأهلي المصري", "الاهلي المصري", "الاهلي", "al ahly", "al ahly sc")
        add("zamalek", "الزمالك", "zamalek", "zamalek sc")
        add("pyramids", "بيراميدز", "pyramids", "pyramids fc")
        add("wydad", "الوداد", "الوداد البيضاوي", "الوداد الرياضي", "wydad", "wydad ac", "wac")
        add("raja", "الرجاء", "الرجاء البيضاوي", "الرجاء الرياضي", "raja", "raja casablanca", "rca")
        add("asfar", "الجيش الملكي", "as far", "asfar")
        add("rsberkane", "نهضة بركان", "بركان", "rs berkane", "rsb")
        add("masfes", "المغرب الفاسي", "المغرب الفاسى", "mas de fes", "mas fes")
        add("esperance", "الترجي", "الترجي التونسي", "الترجي الرياضي", "esperance", "esperance de tunis", "est")
        add("etoilesahel", "النجم الساحلي", "النجم الرياضي الساحلي", "etoile du sahel", "ess")
        add("cssfaxien", "الصفاقسي", "النادي الصفاقسي", "cs sfaxien", "sfaxien")
        add("clubafricain", "الإفريقي", "الافريقي", "النادي الإفريقي", "النادي الافريقي", "club africain")
        add("mcalger", "مولودية الجزائر", "mc alger", "mca")
        add("crbelouizdad", "شباب بلوزداد", "cr belouizdad", "crb")
        add("jskabylie", "شبيبة القبائل", "js kabylie", "jsk")
        add("usmalger", "اتحاد الجزائر", "اتحاد العاصمة", "usm alger", "usma")
        add("sundowns", "صن داونز", "ماميلودي صن داونز", "mamelodi sundowns", "sundowns")
        add("orlandopirates", "أورلاندو بايرتس", "اورلاندو بايرتس", "orlando pirates", "opfc")
        add("simbasc", "سيمبا", "simba", "simba sc")
        add("yanga", "يانج أفريكانز", "يانغ أفريكانز", "young africans", "yanga")
        add("tpmazembe", "مازيمبي", "تي بي مازيمبي", "tp mazembe", "mazembe")
        add("alain", "العين", "العين الإماراتي", "العين الاماراتي", "al ain")
        add("alwasl", "الوصل", "الوصل الإماراتي", "الوصل الاماراتي", "al wasl")
        add("shababalahli", "شباب الأهلي", "شباب اهلي دبي", "shabab al ahli")
        add("sharjah", "الشارقة", "sharjah")
        add("aljazira", "الجزيرة", "الجزيرة الإماراتي", "al jazira")
        add("alsadd", "السد", "السد القطري", "al sadd")
        add("alduhail", "الدحيل", "al duhail")
        add("alrayyan", "الريان", "الريان القطري", "al rayyan")
        add("algharafa", "الغرافة", "al gharafa")
        add("alshorta", "الشرطة", "الشرطة العراقي", "al shorta")
        add("alquwa", "القوة الجوية", "al quwa al jawiya")
        add("alfaisalyjor", "الفيصلي", "الفيصلي الأردني", "al faisaly")
        add("esteghlal", "الاستقلال", "الإستقلال", "esteghlal")
        add("persepolis", "برسبوليس", "بيرسبوليس", "persepolis")
        add("tractor", "تراكتور", "تراكتور سازي", "tractor")
        add("pakhtakor", "باختاكور", "باختاكور", "pakhtakor")
        add("neftchi", "نيفتشي", "نيفتشي فرغانة", "neftchi", "pfc neftchi")

        // National teams
        add("nat_france", "فرنسا", "منتخب فرنسا", "france")
        add("nat_spain", "إسبانيا", "اسبانيا", "منتخب اسبانيا", "spain")
        add("nat_england", "إنجلترا", "انجلترا", "منتخب انجلترا", "england")
        add("nat_germany", "ألمانيا", "المانيا", "منتخب المانيا", "germany")
        add("nat_italy", "إيطاليا", "ايطاليا", "منتخب ايطاليا", "italy")
        add("nat_portugal", "البرتغال", "منتخب البرتغال", "portugal")
        add("nat_netherlands", "هولندا", "منتخب هولندا", "netherlands", "holland")
        add("nat_belgium", "بلجيكا", "منتخب بلجيكا", "belgium")
        add("nat_croatia", "كرواتيا", "منتخب كرواتيا", "croatia")
        add("nat_switzerland", "سويسرا", "منتخب سويسرا", "switzerland")
        add("nat_turkey", "تركيا", "منتخب تركيا", "turkey", "turkiye")
        add("nat_brazil", "البرازيل", "منتخب البرازيل", "brazil")
        add("nat_argentina", "الأرجنتين", "الارجنتين", "منتخب الارجنتين", "argentina")
        add("nat_uruguay", "أوروغواي", "اوروغواي", "uruguay")
        add("nat_colombia", "كولومبيا", "colombia")
        add("nat_usa", "الولايات المتحدة", "أمريكا", "امريكا", "usa", "united states")
        add("nat_mexico", "المكسيك", "mexico")
        add("nat_morocco", "المغرب", "منتخب المغرب", "morocco")
        add("nat_egypt", "مصر", "منتخب مصر", "egypt")
        add("nat_algeria", "الجزائر", "منتخب الجزائر", "algeria")
        add("nat_tunisia", "تونس", "منتخب تونس", "tunisia")
        add("nat_saudi", "السعودية", "السعوديه", "منتخب السعودية", "saudi arabia")
        add("nat_qatar", "قطر", "منتخب قطر", "qatar")
        add("nat_iraq", "العراق", "منتخب العراق", "iraq")
        add("nat_jordan", "الأردن", "الاردن", "منتخب الاردن", "jordan")
        add("nat_uae", "الإمارات", "الامارات", "uae", "united arab emirates")
        add("nat_bahrain", "البحرين", "bahrain")
        add("nat_oman", "عمان", "سلطنة عمان", "oman")
        add("nat_kuwait", "الكويت", "منتخب الكويت", "kuwait")
        add("nat_syria", "سوريا", "منتخب سوريا", "syria")
        add("nat_palestine", "فلسطين", "منتخب فلسطين", "palestine")
        add("nat_ivorycoast", "كوت ديفوار", "ساحل العاج", "ivory coast", "cote divoire")
        add("nat_senegal", "السنغال", "senegal")
        add("nat_nigeria", "نيجيريا", "nigeria")
        add("nat_cameroon", "الكاميرون", "cameroon")
        add("nat_ghana", "غانا", "منتخب غانا", "ghana")
        add("nat_japan", "اليابان", "japan")
        add("nat_southkorea", "كوريا الجنوبية", "south korea", "korea republic")
        add("nat_iran", "إيران", "ايران", "iran")
        add("nat_uzbekistan", "أوزبكستان", "اوزبكستان", "uzbekistan")
        add("nat_australia", "أستراليا", "استراليا", "australia")
    }

    private fun lookupMultilingualAlias(noAlName: String): String {
        MULTILINGUAL_ALIASES[noAlName]?.let { return it }
        return ""
    }

    /**
     * Fast Jaro-Winkler string similarity (range 0.0 to 1.0).
     */
    internal fun jaroWinkler(s1: String, s2: String): Double {
        if (s1 == s2) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0

        val maxDist = max(s1.length, s2.length) / 2 - 1
        val matchIndexes1 = BooleanArray(s1.length)
        val matchIndexes2 = BooleanArray(s2.length)

        var matches = 0
        for (i in s1.indices) {
            val start = max(0, i - maxDist)
            val end = min(i + maxDist + 1, s2.length)
            for (j in start until end) {
                if (matchIndexes2[j]) continue
                if (s1[i] == s2[j]) {
                    matchIndexes1[i] = true
                    matchIndexes2[j] = true
                    matches++
                    break
                }
            }
        }
        if (matches == 0) return 0.0

        var transpositions = 0
        var k = 0
        for (i in s1.indices) {
            if (!matchIndexes1[i]) continue
            while (!matchIndexes2[k]) k++
            if (s1[i] != s2[k]) transpositions++
            k++
        }

        val m = matches.toDouble()
        val jaro = (m / s1.length + m / s2.length + (m - transpositions / 2.0) / m) / 3.0

        var prefix = 0
        val maxPrefix = min(4, min(s1.length, s2.length))
        for (i in 0 until maxPrefix) {
            if (s1[i] == s2[i]) prefix++ else break
        }
        return jaro + prefix * 0.1 * (1.0 - jaro)
    }

    /**
     * Fetches today's beIN channel schedule:
     * 1. Primary: `al7omed/bein-epg` auto-updating guide (`guide.xml` + GitHub raw mirror)
     * 2. Fallback 1: Yallakora match center
     * 3. Fallback 2: Legacy XMLTV mirrors
     * 4. Fallback 3: beIN official web schedule
     */
    private suspend fun fetchBackendBeinSchedule(nowMs: Long): List<BeinChannelMatchEntry> {
        val (dayStartMs, dayEndMs) = computeLocalDayBounds(nowMs)

        // Support legacy isolated tests that only set yallakoraUrlOverride
        if (yallakoraUrlOverride != null && primaryEpgUrlsOverride == null) {
            val ykOverrideMatches = runCatching { fetchYallakoraMatches(nowMs) }.getOrDefault(emptyList())
            if (ykOverrideMatches.isNotEmpty()) return ykOverrideMatches
        }

        // 1. Primary: al7omed/bein-epg XMLTV feed
        val primaryUrls = primaryEpgUrlsOverride ?: PRIMARY_EPG_URLS
        val primaryMatches = runCatching {
            raceXmltvUrlList(primaryUrls, dayStartMs, dayEndMs, nowMs)
        }.getOrDefault(emptyList())
        if (primaryMatches.isNotEmpty()) {
            return primaryMatches
        }

        // 2. Fallback 1: Yallakora match center
        val ykMatches = runCatching { fetchYallakoraMatches(nowMs) }.getOrDefault(emptyList())
        if (ykMatches.isNotEmpty()) {
            return ykMatches
        }

        // 3. Fallback 2: Legacy XMLTV mirrors
        val fallbackXmltvUrls = fallbackXmltvUrlsOverride ?: FALLBACK_XMLTV_URLS
        val xmltvMatches = runCatching {
            raceXmltvUrlList(fallbackXmltvUrls, dayStartMs, dayEndMs, nowMs)
        }.getOrDefault(emptyList())
        if (xmltvMatches.isNotEmpty()) {
            return xmltvMatches
        }

        // 4. Fallback 3: beIN official web schedule
        return runCatching { fetchBeinWebFallbackMatches(nowMs, dayStartMs, dayEndMs) }.getOrDefault(emptyList())
    }

    private fun readDiskScheduleCache(): List<BeinChannelMatchEntry> {
        val prefs = schedulePrefs() ?: return emptyList()
        val expMs = prefs.getLong(KEY_EXPIRATION_MS, 0L)
        if (expMs > 0L && System.currentTimeMillis() >= expMs) {
            prefs.edit().clear().apply()
            return emptyList()
        }
        val rawJson = prefs.getString(KEY_MATCHES_JSON, "").orEmpty()
        if (rawJson.isBlank()) return emptyList()

        return runCatching {
            val arr = JSONArray(rawJson)
            val list = ArrayList<BeinChannelMatchEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    BeinChannelMatchEntry(
                        homeName = obj.optString("h"),
                        awayName = obj.optString("a"),
                        channelNumber = obj.optInt("ch"),
                        startEpochMs = obj.optLong("start"),
                        stopEpochMs = obj.optLong("stop"),
                        rawTitle = obj.optString("title", ""),
                        leagueName = obj.optString("lg", "")
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun writeDiskScheduleCache(nowMs: Long, entries: List<BeinChannelMatchEntry>) {
        val prefs = schedulePrefs() ?: return
        runCatching {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(
                    JSONObject().apply {
                        put("h", e.homeName)
                        put("a", e.awayName)
                        put("ch", e.channelNumber)
                        put("start", e.startEpochMs)
                        put("stop", e.stopEpochMs)
                        if (e.rawTitle.isNotBlank()) put("title", e.rawTitle)
                        if (e.leagueName.isNotBlank()) put("lg", e.leagueName)
                    }
                )
            }
            val currentDay = localDayKeyFmt.get()?.format(Date(nowMs)).orEmpty()
            val currentHour = localHourKeyFmt.get()?.format(Date(nowMs)).orEmpty()
            val expMs = computeDayExpirationMs(nowMs)

            prefs.edit()
                .putString(KEY_DAY_KEY, currentDay)
                .putString(KEY_LAST_FETCHED_HOUR_KEY, currentHour)
                .putLong(KEY_FETCHED_AT_MS, nowMs)
                .putLong(KEY_EXPIRATION_MS, expMs)
                .putString(KEY_MATCHES_JSON, arr.toString())
                .apply()
        }
    }

    /**
     * Backward-compatible helper for legacy test suites or callers.
     */
    suspend fun fetchTodayBeinMatches(
        nowMs: Long = System.currentTimeMillis(),
        onProgressiveUpdate: (suspend (List<SportMatch>) -> Unit)? = null
    ): Result<List<SportMatch>> = runCatching {
        val schedule = ensureSchedule(nowMs)
        val sportMatches = schedule.map { it.toSportMatch() }
        onProgressiveUpdate?.invoke(sportMatches)
        sportMatches
    }

    // -----------------------------------------------------------------------------------------
    // HTML / XMLTV Schedule Fetching & Parsing
    // -----------------------------------------------------------------------------------------

    private val YK_TOUR_HEADER_REGEX = Regex(
        """(?:class="[^"]*tour(?:Title|Name)[^"]*"[^>]*>.*?<h[1-4][^>]*>|<h2[^>]*>)(.*?)</h[1-4]>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val YK_CHANNEL_REGEX = Regex("""class="channel[^"]*">([^<]+)</div>""")
    private val YK_TEAMA_P_REGEX =
        Regex("""class="teams\s+teamA"[^>]*>.*?<p>([^<]+)</p>""", RegexOption.DOT_MATCHES_ALL)
    private val YK_TEAMB_P_REGEX =
        Regex("""class="teams\s+teamB"[^>]*>.*?<p>([^<]+)</p>""", RegexOption.DOT_MATCHES_ALL)
    private val YK_TIME_REGEX = Regex("""class="time">([^<]+)</span>""")

    private fun fetchYallakoraMatches(nowMs: Long): List<BeinChannelMatchEntry> {
        val targetUrl = yallakoraUrlOverride?.takeIf { it.isNotBlank() } ?: YALLAKORA_URL
        val req = Request.Builder()
            .url(targetUrl)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "ar,en-US;q=0.8,en;q=0.6")
            .build()

        val html = epgClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        if (html.isBlank()) return emptyList()
        return parseYallakoraHtml(html, nowMs).map { m ->
            BeinChannelMatchEntry(
                homeName = m.homeName,
                awayName = m.awayName,
                channelNumber = m.beinChannelNumber,
                startEpochMs = m.startEpochMs,
                stopEpochMs = m.stopEpochMs,
                leagueName = m.leagueName
            )
        }
    }

    internal fun parseYallakoraHtml(html: String, nowMs: Long): List<SportMatch> {
        if (html.isBlank()) return emptyList()
        val matches = ArrayList<SportMatch>()
        val seen = HashSet<String>()
        var currentLeague = ""

        var pos = 0
        while (pos < html.length) {
            val markerIdx = html.indexOf("liItem", startIndex = pos)
            if (markerIdx < 0) break
            val divStart = html.lastIndexOf("<div", markerIdx)
            val divTagClose = if (divStart >= 0) html.indexOf('>', divStart) else -1
            if (divStart < 0 || markerIdx - divStart > 160 || (divTagClose in 0 until markerIdx)) {
                pos = markerIdx + 6
                continue
            }
            if (divStart > pos) {
                val preamble = html.substring(pos, divStart)
                if (preamble.contains("<h", ignoreCase = true)) {
                    val headerMatch = YK_TOUR_HEADER_REGEX.findAll(preamble).lastOrNull()
                    if (headerMatch != null) {
                        val cleanHeader = headerMatch.groupValues[1]
                            .replace(HTML_TAG_REGEX, " ")
                            .replace("&nbsp;", " ")
                            .replace("&amp;", "&")
                            .replace(WHITESPACE_REGEX, " ")
                            .trim()
                        if (cleanHeader.length in 2..80) {
                            currentLeague = cleanHeader
                        }
                    }
                }
            }
            val nextMarker = html.indexOf("liItem", markerIdx + 6)
            val endAnchor = html.indexOf("</a>", markerIdx)
            val blockEnd = when {
                endAnchor > markerIdx && (nextMarker < 0 || endAnchor < nextMarker) ->
                    minOf(html.length, endAnchor + 16)
                nextMarker > markerIdx -> nextMarker
                else -> minOf(html.length, markerIdx + 2500)
            }
            val block = html.substring(divStart, blockEnd)
            pos = maxOf(markerIdx + 6, blockEnd)

            val chMatch = YK_CHANNEL_REGEX.find(block) ?: continue
            val chRaw = chMatch.groupValues[1].trim()
            val chNum = extractBeinChannelNumber(chRaw) ?: continue

            val teamAImg = YK_TEAMA_IMG_REGEX.find(block)
            val teamBImg = YK_TEAMB_IMG_REGEX.find(block)

            val homeName = (teamAImg?.groupValues?.get(2) ?: YK_TEAMA_P_REGEX.find(block)?.groupValues?.get(1))
                ?.replace("&nbsp;", " ")?.replace("&amp;", "&")?.replace(WHITESPACE_REGEX, " ")?.trim().orEmpty()
            val awayName = (teamBImg?.groupValues?.get(2) ?: YK_TEAMB_P_REGEX.find(block)?.groupValues?.get(1))
                ?.replace("&nbsp;", " ")?.replace("&amp;", "&")?.replace(WHITESPACE_REGEX, " ")?.trim().orEmpty()
            if (homeName.length < 2 || awayName.length < 2) continue

            val homeLogo = teamAImg?.groupValues?.get(1)?.trim().orEmpty().replace('\\', '/')
            val awayLogo = teamBImg?.groupValues?.get(1)?.trim().orEmpty().replace('\\', '/')

            val scores = YK_SCORE_REGEX.findAll(block).map { it.groupValues[1].trim() }.toList()
            val homeScore = scores.getOrNull(0)?.takeIf { it.all { c -> c.isDigit() } }
            val awayScore = scores.getOrNull(1)?.takeIf { it.all { c -> c.isDigit() } }

            val statusRaw = YK_MATCH_STATUS_REGEX.find(block)?.groupValues?.get(1)?.trim().orEmpty()
            val isLive = statusRaw.contains("مباشر") || statusRaw.contains("جاري") || statusRaw.contains("الشوط") || block.contains("class=\"item now liItem\"")

            val timeMatch = YK_TIME_REGEX.find(block)
            val hhmm = timeMatch?.groupValues?.get(1)?.trim().orEmpty()
            val startMs = parseCairoTodayClockMs(hhmm, nowMs)
            val stopMs = if (startMs > 0L) startMs + 115L * 60_000L else 0L

            val dedupeKey = "$chNum:$homeName:$awayName"
            if (seen.add(dedupeKey)) {
                matches.add(
                    SportMatch(
                        id = "bein_ar_${chNum}_$startMs",
                        externalMatchId = "bein_ch_$chNum",
                        homeName = homeName,
                        awayName = awayName,
                        homeLogo = homeLogo,
                        awayLogo = awayLogo,
                        homeScore = homeScore,
                        awayScore = awayScore,
                        rawTimeText = hhmm.ifBlank { "TBD" },
                        startEpochMs = startMs,
                        localTimeText = hhmm.ifBlank { "TBD" },
                        status = if (isLive) MatchStatus.LIVE else MatchStatus.NOT_STARTED,
                        watchUrl = "bein://channel/$chNum",
                        stopEpochMs = stopMs,
                        beinChannelNumber = chNum,
                        channelLabel = "beIN SPORTS $chNum",
                        leagueName = currentLeague
                    )
                )
            }
        }
        return matches
    }

    private fun extractBeinChannelNumber(raw: String): Int? {
        val normalized = normalizeArabicDigits(raw).lowercase(Locale.US)
        if (!normalized.contains("bein") && !normalized.contains("بي ان") && !normalized.contains("بين")) {
            return null
        }
        if (EXCLUDED_CHANNEL_KEYWORD_REGEX.containsMatchIn(normalized) ||
            EXCLUDED_LANG_REGEX.containsMatchIn(normalized)
        ) {
            return null
        }
        val match = BEIN_INLINE_CH_REGEX.find(normalized)
        val num = match?.groupValues?.get(1)?.toIntOrNull()
        if (num != null && num in 1..9) return num

        val isolated = ISOLATED_DIGIT_1_9_REGEX.find(normalized)
        return isolated?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..9 }
    }

    private fun parseCairoTodayClockMs(hhmm: String, nowMs: Long): Long {
        if (hhmm.isBlank()) return 0L
        val clean = normalizeArabicDigits(hhmm).trim()
        val parts = clean.split(':', '：')
        if (parts.size != 2) return 0L
        val h = parts[0].trim().toIntOrNull() ?: return 0L
        val m = parts[1].trim().toIntOrNull() ?: return 0L
        if (h !in 0..23 || m !in 0..59) return 0L

        val cal = Calendar.getInstance(cairoTimeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    private suspend fun raceXmltvUrlList(
        urls: List<String>,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<BeinChannelMatchEntry> = coroutineScope {
        if (urls.isEmpty()) return@coroutineScope emptyList()
        val winner = CompletableDeferred<List<BeinChannelMatchEntry>>()
        val jobs = urls.map { url ->
            async(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("User-Agent", DEFAULT_USER_AGENT)
                        .header("Accept", "application/xml, text/xml, application/gzip, */*")
                        .build()
                    val matches = xmltvClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use emptyList()
                        val rawStream = resp.body?.byteStream() ?: return@use emptyList()
                        parseXmltvAutoStream(rawStream, dayStartMs, dayEndMs, nowMs)
                    }
                    if (matches.isNotEmpty() && !winner.isCompleted) {
                        winner.complete(matches)
                    }
                } catch (_: Throwable) {
                    // Race other mirrors or return empty so fallback sources can handle it
                }
            }
        }
        val watcher = launch {
            jobs.awaitAll()
            if (!winner.isCompleted) {
                winner.complete(emptyList())
            }
        }
        val result = winner.await()
        jobs.forEach { it.cancel() }
        watcher.cancel()
        result
    }

    private fun parseXmltvAutoStream(
        rawStream: InputStream,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<BeinChannelMatchEntry> {
        val buffered = BufferedInputStream(rawStream, 65536)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        val stream: InputStream = if (b0 == 0x1f && b1 == 0x8b) {
            GZIPInputStream(buffered, 65536)
        } else {
            buffered
        }
        return stream.use { s ->
            parseXmltvStreamInternal(s, dayStartMs, dayEndMs, nowMs)
        }
    }

    private fun parseXmltvStreamInternal(
        stream: InputStream,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<BeinChannelMatchEntry> {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val parser = factory.newPullParser()
        parser.setInput(stream, "UTF-8")

        val channelMap = HashMap<String, Pair<Int, String>>()
        val matches = ArrayList<BeinChannelMatchEntry>()
        val seen = HashSet<String>()

        var currentChannelId = ""
        val currentDisplayNames = ArrayList<String>()

        var progChannelId = ""
        var progStartStr = ""
        var progStopStr = ""
        var progTitle = ""
        var progSubTitle = ""
        var progDesc = ""
        var inTitle = false
        var inSubTitle = false
        var inDesc = false
        var inDisplayName = false

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "channel" -> {
                            currentChannelId = parser.getAttributeValue(null, "id").orEmpty()
                            currentDisplayNames.clear()
                        }
                        "display-name" -> inDisplayName = true
                        "programme" -> {
                            progChannelId = parser.getAttributeValue(null, "channel").orEmpty()
                            progStartStr = parser.getAttributeValue(null, "start").orEmpty()
                            progStopStr = parser.getAttributeValue(null, "stop").orEmpty()
                            progTitle = ""
                            progSubTitle = ""
                            progDesc = ""
                        }
                        "title" -> inTitle = true
                        "sub-title" -> inSubTitle = true
                        "desc" -> inDesc = true
                    }
                }
                XmlPullParser.TEXT -> {
                    val text = parser.text.orEmpty()
                    when {
                        inDisplayName -> currentDisplayNames.add(text)
                        inTitle -> progTitle += text
                        inSubTitle -> progSubTitle += text
                        inDesc -> progDesc += text
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "display-name" -> inDisplayName = false
                        "title" -> inTitle = false
                        "sub-title" -> inSubTitle = false
                        "desc" -> inDesc = false
                        "channel" -> {
                            val resolved = resolveArabicBeinChannel1To9(currentChannelId, currentDisplayNames)
                            if (resolved != null) {
                                channelMap[currentChannelId] = resolved
                            }
                        }
                        "programme" -> {
                            val resolved = channelMap[progChannelId]
                            if (resolved != null) {
                                val (startMs, rawStopMs) = parseProgrammeTimes(progStartStr, progStopStr)
                                val stopMs = if (rawStopMs > 0L) rawStopMs else if (startMs > 0L) startMs + 115L * 60_000L else 0L
                                if (isProgrammeInDayWindow(startMs, stopMs, dayStartMs, dayEndMs) &&
                                    !isReplayOrNonLiveProgramme(progTitle, progSubTitle, progDesc)
                                ) {
                                    val (home, away) = extractTeams(progTitle, progSubTitle, progDesc) ?: (null to null)
                                    if (home != null && away != null) {
                                        val league = extractLeagueSuffix(progTitle)
                                        val dedupeKey = "${resolved.first}:$startMs:$home:$away"
                                        if (seen.add(dedupeKey)) {
                                            matches.add(
                                                BeinChannelMatchEntry(
                                                    homeName = home,
                                                    awayName = away,
                                                    channelNumber = resolved.first,
                                                    startEpochMs = startMs,
                                                    stopEpochMs = stopMs,
                                                    rawTitle = progTitle,
                                                    leagueName = league
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            eventType = parser.next()
        }
        return matches
    }

    private fun isReplayOrNonLiveProgramme(title: String, subTitle: String, desc: String): Boolean {
        val combined = "$title $subTitle $desc".lowercase(Locale.US)
        val nonMatchKeywords = listOf(
            "إعادة", "تسجيل", "مسجل", "ملخص", "replay", "rerun", "highlight", "mini match",
            "magazine", "review", "stories", "netbusters", "behind the scene", "farewell",
            "all goals", "best of", "in the footsteps",
            // Non-football events broadcast on beIN SPORTS 1-8
            "nba", "nfl", "national football league", "formula 1", "grand prix",
            "roland garros", "australian open", "wimbledon", "us open",
            "singles final", "double final", "padel", "fip ", "handball", "starligue",
            "volleyball", "volstar", "triathlon", "utmb", "athletics",
            "practice 1", "practice 2", "practice 3", "qualifying"
        )
        return nonMatchKeywords.any { combined.contains(it) }
    }

    /**
     * Resolves channels 1..9 from either MENA XMLTV (`beINSports1.qa@MENA` .. `beINSports9.qa@MENA`)
     * or Arabic beIN feeds while strictly excluding `AFC`, `beIN Xtra`, `Max`, `News`, `NBA`,
     * open non-numbered `beINSports.qa@MENA`, and foreign language feeds (`EN`, `FR`, `TR`, `ES`).
     */
    internal fun resolveArabicBeinChannel1To9(
        channelId: String,
        displayNames: List<String>
    ): Pair<Int, String>? {
        val idLower = channelId.lowercase(Locale.US)
        val joinedDisplay = displayNames.joinToString(" ").trim()
        val combinedLower = "$idLower ${joinedDisplay.lowercase(Locale.US)}"

        if (!combinedLower.contains("bein") && !combinedLower.contains("بي ان") && !combinedLower.contains("بين")) {
            return null
        }
        if (EXCLUDED_CHANNEL_KEYWORD_REGEX.containsMatchIn(idLower) ||
            EXCLUDED_CHANNEL_KEYWORD_REGEX.containsMatchIn(joinedDisplay.lowercase(Locale.US))
        ) {
            return null
        }
        if (EXCLUDED_LANG_REGEX.containsMatchIn(idLower) ||
            EXCLUDED_LANG_REGEX.containsMatchIn(joinedDisplay.lowercase(Locale.US))
        ) {
            return null
        }

        val chNum = extractChannelNumber1To9(normalizeArabicDigits(channelId))
            ?: extractChannelNumber1To9(normalizeArabicDigits(joinedDisplay))
            ?: return null

        val hasArabicOrMenaIndicator = idLower.contains("_ar") ||
            idLower.contains(".ar") ||
            idLower.contains("@mena") ||
            joinedDisplay.any { it in '\u0600'..'\u06FF' } ||
            combinedLower.contains("arabic") ||
            combinedLower.contains("العربية") ||
            combinedLower.contains("mena") ||
            combinedLower.contains("bein sports $chNum")

        if (!hasArabicOrMenaIndicator) return null
        return chNum to "beIN SPORTS $chNum"
    }

    private fun extractChannelNumber1To9(raw: String): Int? {
        if (raw.isBlank()) return null
        val no4k = WORD_4K_REGEX.replace(raw, " ")
        XMLTV_BEIN_CH_REGEX.find(no4k)?.groupValues?.get(1)?.toIntOrNull()?.let {
            if (it in 1..9) return it
        }
        val allDigits = ISOLATED_DIGIT_1_9_REGEX.findAll(no4k).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
        return if (allDigits.size == 1 && allDigits[0] in 1..9) allDigits[0] else null
    }

    private val PRIMARY_TEAM_SPLIT_PATTERNS = listOf(
        Regex("""\s+(?:ضد|أمام|امام|في مواجهة|x|vs\.?|v\.?)\s+""", RegexOption.IGNORE_CASE),
        Regex("""\s*[×]\s*""")
    )

    private val FALLBACK_DASH_SPLIT_PATTERN = Regex("""\s+[-–—]\s+""")

    private fun trimTrailingCompetition(teamChunk: String): String {
        var clean = teamChunk.substringBefore("|")
        val split = TRAILING_COMPETITION_SPLIT_REGEX.split(clean, limit = 2)
        if (split.isNotEmpty()) {
            clean = split[0]
        }
        return clean.replace(WHITESPACE_REGEX, " ").trim()
    }

    private fun extractLeagueSuffix(title: String): String {
        val afterVs = PRIMARY_TEAM_SPLIT_PATTERNS
            .asSequence()
            .mapNotNull { pat ->
                val parts = pat.split(title, limit = 2)
                if (parts.size == 2) parts[1] else null
            }
            .firstOrNull() ?: return ""
        val parts = TRAILING_COMPETITION_SPLIT_REGEX.split(afterVs, limit = 2)
        return parts.getOrNull(1)?.trim().orEmpty()
    }

    internal fun extractTeams(title: String, subTitle: String, desc: String): Pair<String, String>? {
        val candidates = listOf(title, subTitle, desc).filter { it.isNotBlank() }
        for (raw in candidates) {
            var cleaned = TEAM_LIVE_PREFIX_REGEX.replace(raw.trim(), "")
            val prefixed = TEAM_COLON_PREFIX_REGEX.find(cleaned)
            val allSplitters = PRIMARY_TEAM_SPLIT_PATTERNS + FALLBACK_DASH_SPLIT_PATTERN
            if (prefixed != null && allSplitters.any { it.containsMatchIn(prefixed.groupValues[1]) }) {
                cleaned = prefixed.groupValues[1].trim()
            }
            cleaned = PAREN_CONTENT_REGEX.replace(cleaned, " ").replace(WHITESPACE_REGEX, " ").trim()

            // Pass 1: explicit vs / ضد / × separators (safe against trailing `- League Name`)
            for (regex in PRIMARY_TEAM_SPLIT_PATTERNS) {
                val parts = cleaned.split(regex, limit = 2)
                if (parts.size == 2) {
                    val left = trimTrailingCompetition(parts[0])
                    val right = trimTrailingCompetition(parts[1])
                    if (left.length >= 2 && right.length >= 2) {
                        return left to right
                    }
                }
            }

            // Pass 2: bare ` - ` separator (legacy titles without `vs`)
            val dashParts = cleaned.split(FALLBACK_DASH_SPLIT_PATTERN, limit = 3)
            if (dashParts.size == 2) {
                val left = dashParts[0].substringBefore("|").trim()
                val right = dashParts[1].substringBefore("|").trim()
                if (left.length >= 2 && right.length >= 2) {
                    return left to right
                }
            }
        }
        return null
    }

    private fun parseProgrammeTimes(startStr: String, stopStr: String): Pair<Long, Long> {
        val startMs = parseXmltvTimestamp(startStr)
        val stopMs = parseXmltvTimestamp(stopStr)
        return startMs to stopMs
    }

    private fun parseXmltvTimestamp(raw: String): Long {
        if (raw.isBlank()) return 0L
        val clean = raw.trim()
        val offsetList = xmltvOffsetFmts.get().orEmpty()
        for (fmt in offsetList) {
            val parsed = runCatching { fmt.parse(clean)?.time }.getOrNull()
            if (parsed != null && parsed > 0L) return parsed
        }
        val noOffsetFmt = xmltvNoOffsetFmt.get() ?: return 0L
        val digitsOnly = clean.take(14)
        return runCatching { noOffsetFmt.parse(digitsOnly)?.time }.getOrNull() ?: 0L
    }

    private fun isProgrammeInDayWindow(startMs: Long, stopMs: Long, dayStartMs: Long, dayEndMs: Long): Boolean {
        if (startMs <= 0L && stopMs <= 0L) return false
        val paddedStart = dayStartMs - 4L * 60L * 60_000L
        val paddedEnd = dayEndMs + 6L * 60L * 60_000L
        return stopMs > dayStartMs && startMs < paddedEnd && stopMs > paddedStart
    }

    internal fun computeLocalDayBounds(nowMs: Long): Pair<Long, Long> {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        cal.add(Calendar.DAY_OF_YEAR, 1)
        val end = cal.timeInMillis
        return start to end
    }

    internal fun parseXmltvText(
        xmlText: String,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<SportMatch> {
        return parseXmltvStreamInternal(
            stream = java.io.ByteArrayInputStream(xmlText.toByteArray(Charsets.UTF_8)),
            dayStartMs = dayStartMs,
            dayEndMs = dayEndMs,
            nowMs = nowMs
        ).map { it.toSportMatch() }
    }

    private suspend fun fetchBeinWebFallbackMatches(nowMs: Long, dayStartMs: Long, dayEndMs: Long): List<BeinChannelMatchEntry> = coroutineScope {
        val urls = listOf("https://www.bein.com/ar/todays-schedule/", "https://www.bein.com/ar/epg/")
        val winner = CompletableDeferred<List<BeinChannelMatchEntry>>()
        val jobs = urls.map { url ->
            async(Dispatchers.IO) {
                val html = runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", DEFAULT_USER_AGENT)
                        .build()
                    epgClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                    }
                }.getOrDefault("")
                if (html.isNotBlank()) {
                    val parsed = parseBeinArabicHtmlSchedule(html, nowMs, dayStartMs)
                    if (parsed.isNotEmpty() && !winner.isCompleted) {
                        winner.complete(parsed)
                    }
                }
            }
        }
        val watcher = launch {
            jobs.awaitAll()
            if (!winner.isCompleted) winner.complete(emptyList())
        }
        val result = winner.await()
        jobs.forEach { it.cancel() }
        watcher.cancel()
        result
    }

    private fun parseBeinArabicHtmlSchedule(html: String, nowMs: Long, dayStartMs: Long): List<BeinChannelMatchEntry> {
        val entries = ArrayList<BeinChannelMatchEntry>()
        for (m in BEIN_WEB_ROW_REGEX.findAll(html)) {
            val row = m.groupValues[1]
            val chNum = BEIN_WEB_CH_REGEX.find(row)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val title = BEIN_WEB_TITLE_REGEX.find(row)?.groupValues?.get(1)?.trim().orEmpty()
            val (home, away) = extractTeams(title, "", "") ?: (null to null)
            if (home != null && away != null) {
                entries.add(
                    BeinChannelMatchEntry(
                        homeName = home,
                        awayName = away,
                        channelNumber = chNum,
                        startEpochMs = nowMs,
                        stopEpochMs = nowMs + 115L * 60_000L,
                        rawTitle = title
                    )
                )
            }
        }
        return entries
    }

    internal fun buildDefaultLogoIndex(matches: List<SportMatch>): Map<String, String> {
        val map = HashMap<String, String>()
        for (m in matches) {
            val h = FootballTeamLogoResolver.normalizeTeamName(m.homeName)
            val a = FootballTeamLogoResolver.normalizeTeamName(m.awayName)
            if (m.homeLogo.isNotBlank()) {
                map[h] = m.homeLogo
                val hint = FootballTeamLogoResolver.lookupWikipediaTitleHint(m.homeName)
                if (hint != null) map[FootballTeamLogoResolver.normalizeTeamName(hint)] = m.homeLogo
            }
            if (m.awayLogo.isNotBlank()) {
                map[a] = m.awayLogo
                val hint = FootballTeamLogoResolver.lookupWikipediaTitleHint(m.awayName)
                if (hint != null) map[FootballTeamLogoResolver.normalizeTeamName(hint)] = m.awayLogo
            }
        }
        return map
    }

    internal fun resolveLogosFromDefaultIndex(
        homeName: String,
        awayName: String,
        index: Any?
    ): Pair<String, String> {
        @Suppress("UNCHECKED_CAST")
        val map = (index as? Map<String, String>) ?: emptyMap()
        val hHint = FootballTeamLogoResolver.lookupWikipediaTitleHint(homeName)
        val aHint = FootballTeamLogoResolver.lookupWikipediaTitleHint(awayName)
        val hNorm = FootballTeamLogoResolver.normalizeTeamName(homeName)
        val aNorm = FootballTeamLogoResolver.normalizeTeamName(awayName)
        val hLogo = map[hNorm] ?: (if (hHint != null) map[FootballTeamLogoResolver.normalizeTeamName(hHint)] else null).orEmpty()
        val aLogo = map[aNorm] ?: (if (aHint != null) map[FootballTeamLogoResolver.normalizeTeamName(aHint)] else null).orEmpty()
        return hLogo to aLogo
    }

    internal fun normalizeArabicDigits(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                '٠' -> sb.append('0')
                '١' -> sb.append('1')
                '٢' -> sb.append('2')
                '٣' -> sb.append('3')
                '٤' -> sb.append('4')
                '٥' -> sb.append('5')
                '٦' -> sb.append('6')
                '٧' -> sb.append('7')
                '٨' -> sb.append('8')
                '٩' -> sb.append('9')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun sportMatchToJson(m: SportMatch): JSONObject = JSONObject().apply {
        put("id", m.id)
        put("externalMatchId", m.externalMatchId)
        put("homeName", m.homeName)
        put("awayName", m.awayName)
        put("homeLogo", m.homeLogo)
        put("awayLogo", m.awayLogo)
        put("homeScore", m.homeScore ?: JSONObject.NULL)
        put("awayScore", m.awayScore ?: JSONObject.NULL)
        put("rawTimeText", m.rawTimeText)
        put("startEpochMs", m.startEpochMs)
        put("localTimeText", m.localTimeText)
        put("status", m.status.name)
        put("watchUrl", m.watchUrl)
        put("stopEpochMs", m.stopEpochMs)
        put("beinChannelNumber", m.beinChannelNumber)
        put("channelLabel", m.channelLabel)
        put("leagueName", m.leagueName)
    }

    private fun beinEntryToJson(e: BeinChannelMatchEntry): JSONObject = JSONObject().apply {
        put("homeName", e.homeName)
        put("awayName", e.awayName)
        put("channelNumber", e.channelNumber)
        put("startEpochMs", e.startEpochMs)
        put("stopEpochMs", e.stopEpochMs)
        put("rawTitle", e.rawTitle)
        put("leagueName", e.leagueName)
    }

    private fun scheduleToJsonArray(schedule: List<BeinChannelMatchEntry>): JSONArray =
        JSONArray().apply { schedule.forEach { put(beinEntryToJson(it)) } }

    private fun beinEntriesFromJsonArray(arr: JSONArray): List<BeinChannelMatchEntry> {
        val out = ArrayList<BeinChannelMatchEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                BeinChannelMatchEntry(
                    homeName = o.optString("h", o.optString("homeName")),
                    awayName = o.optString("a", o.optString("awayName")),
                    channelNumber = o.optInt("ch", o.optInt("channelNumber")),
                    startEpochMs = o.optLong("start", o.optLong("startEpochMs")),
                    stopEpochMs = o.optLong("stop", o.optLong("stopEpochMs")),
                    rawTitle = o.optString("title", o.optString("rawTitle")),
                    leagueName = o.optString("lg", o.optString("leagueName"))
                )
            )
        }
        return out
    }

    internal fun computeNextMatchRefreshDelayMs(
        matches: List<SportMatch>,
        nowMs: Long
    ): Long? {
        var nextWakeMs = Long.MAX_VALUE
        for (match in matches) {
            val kickoffMs = match.startEpochMs
            if (kickoffMs <= 0L) continue
            val preKickoffMs = kickoffMs - PRE_KICKOFF_REFRESH_OFFSET_MS
            val postKickoffMs = kickoffMs + POST_KICKOFF_REFRESH_OFFSET_MS
            val candidateMs = when {
                preKickoffMs > nowMs -> preKickoffMs
                postKickoffMs > nowMs -> postKickoffMs
                else -> continue
            }
            if (candidateMs < nextWakeMs) {
                nextWakeMs = candidateMs
            }
        }
        if (nextWakeMs == Long.MAX_VALUE) return null
        return ((nextWakeMs - nowMs) + 250L).coerceAtLeast(1_000L)
    }

    fun formatRawTime24Hour(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val regex = Regex("""\b(\d{1,2}):(\d{2})(?:\s*([AaPp][Mm]|[صم]))?""")
        val m = regex.find(trimmed) ?: return trimmed
        var hour = m.groupValues[1].toIntOrNull() ?: return trimmed
        val minute = m.groupValues[2].toIntOrNull() ?: return trimmed
        val ampm = m.groupValues[3].uppercase(Locale.US)
        if (ampm == "PM" || ampm == "م") {
            if (hour in 1..11) hour += 12
        } else if (ampm == "AM" || ampm == "ص") {
            if (hour == 12) hour = 0
        }
        return if (hour in 0..23 && minute in 0..59) {
            String.format(Locale.US, "%02d:%02d", hour, minute)
        } else {
            trimmed
        }
    }
}
