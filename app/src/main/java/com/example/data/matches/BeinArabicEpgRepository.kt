package com.example.data.matches

import android.content.Context
import android.content.SharedPreferences
import com.example.player.FastDns
import com.stalkerhek.tv.engine.RustEngineBridge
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
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight backend EPG repository for Arabic beIN SPORTS (channels 1–9).
 *
 * Responsibilities:
 * - Operates strictly in the app backend to map today's matches to beIN SPORTS channels 1..9.
 * - Updates only on the hour (e.g. 18:00, 19:00, 20:00 local time), never every minute.
 * - Keeps today's match-to-channel schedule for the entire day, and purges it automatically 3 hours
 *   after the day is over (at 03:00 AM on the following day, cleaned up on next app launch/access).
 * - Matches clicked fixtures to beIN broadcast channels using multilingual Arabic/English aliases,
 *   token stripping, canonical hints, and fuzzy similarity, with seamless fallback to the default source.
 */
object BeinArabicEpgRepository {

    val PRIMARY_EPG_URLS = listOf(
        "https://epgshare01.online/epgshare01/epg_ripper_BEIN1.xml.gz",
        "https://raw.githubusercontent.com/epgshare01/share01/master/epg_ripper_BEIN1.xml.gz"
    )

    const val YALLAKORA_URL = "https://www.yallakora.com/match-center"

    @Volatile
    internal var yallakoraUrlOverride: String? = null

    private const val DISK_SCHEDULE_PREFS = "zentv_bein_epg_cache_v2"
    private const val KEY_DAY_KEY = "day_key"
    private const val KEY_LAST_FETCHED_HOUR_KEY = "last_fetched_hour_key"
    private const val KEY_EXPIRATION_MS = "expiration_ms"
    private const val KEY_MATCHES_JSON = "matches_json"

    private const val MIN_MATCH_SCORE = 200

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedSchedule: List<BeinChannelMatchEntry> = emptyList()

    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
                SimpleDateFormat("HH:mm", Locale.US).apply {
                    timeZone = TimeZone.getDefault()
                }.format(Date(startEpochMs))
            }.getOrDefault("TBD")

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

    private val epgClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(FastDns)
            .dispatcher(Dispatcher().apply {
                maxRequests = 16
                maxRequestsPerHost = 6
            })
            .connectionPool(ConnectionPool(8, 60, TimeUnit.SECONDS))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .build()
    }

    private val xmltvClient: OkHttpClient by lazy {
        epgClient.newBuilder()
            .readTimeout(14, TimeUnit.SECONDS)
            .build()
    }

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
        purgeExpiredCacheIfAny(System.currentTimeMillis())
    }

    fun clearCachesForTest() {
        cachedSchedule = emptyList()
        schedulePrefs()?.edit()?.clear()?.commit()
    }

    private fun schedulePrefs(): SharedPreferences? {
        val ctx = appContext ?: return null
        return runCatching { ctx.getSharedPreferences(DISK_SCHEDULE_PREFS, Context.MODE_PRIVATE) }.getOrNull()
    }

    /**
     * Calculates the expiration timestamp for the day's beIN schedule:
     * exactly 3 hours after the day is over (03:00 AM on the subsequent day, in user local time).
     */
    internal fun computeDayExpirationMs(nowMs: Long): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 3)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // If now is >= 03:00 today, this day's schedule stays valid until 03:00 tomorrow morning.
        // If now is before 03:00 today (early hours), the current active day's cutoff is 03:00 today.
        if (cal.timeInMillis <= nowMs) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    /**
     * Purges disk & memory cache if the 03:00 AM expiration cutoff has passed.
     */
    internal fun purgeExpiredCacheIfAny(nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = schedulePrefs() ?: return false
        val expMs = prefs.getLong(KEY_EXPIRATION_MS, 0L)
        if (expMs > 0L && nowMs >= expMs) {
            prefs.edit().clear().commit()
            cachedSchedule = emptyList()
            return true
        }
        return false
    }

    /**
     * Checks if an hourly update is due.
     * The beIN EPG updates strictly at every o'clock (18:00, 19:00, 20:00, etc.) in user local time.
     */
    fun isHourlyUpdateDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (purgeExpiredCacheIfAny(nowMs)) return true
        val prefs = schedulePrefs() ?: return true
        val currentDay = localDayKeyFmt.get()?.format(Date(nowMs)).orEmpty()
        val currentHour = localHourKeyFmt.get()?.format(Date(nowMs)).orEmpty()
        val cachedDay = prefs.getString(KEY_DAY_KEY, "").orEmpty()
        val lastFetchedHour = prefs.getString(KEY_LAST_FETCHED_HOUR_KEY, "").orEmpty()

        if (cachedDay != currentDay) return true
        if (lastFetchedHour != currentHour) return true
        if (cachedSchedule.isEmpty() && prefs.getString(KEY_MATCHES_JSON, "").isNullOrBlank()) return true
        return false
    }

    /**
     * Triggers a lightweight hourly background update if a new hour (o'clock) has started.
     */
    fun checkAndTriggerHourlyUpdate(nowMs: Long = System.currentTimeMillis()) {
        if (!isHourlyUpdateDue(nowMs)) return
        repositoryScope.launch {
            ensureSchedule(nowMs, forceUpdate = true)
        }
    }

    /**
     * Ensures the beIN channel schedule is cached in memory and disk for today.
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
                return@withContext diskEntries
            }
        }

        // Perform lightweight fetch (Yallakora, with XMLTV/web fallback)
        val fetched = fetchBackendBeinSchedule(nowMs)
        if (fetched.isNotEmpty()) {
            cachedSchedule = fetched
            writeDiskScheduleCache(nowMs, fetched)
            return@withContext fetched
        }

        // Return whatever is available
        val fallback = readDiskScheduleCache()
        if (fallback.isNotEmpty()) {
            cachedSchedule = fallback
        }
        cachedSchedule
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

        if (RustEngineBridge.isFullRustBackendActive) {
            val ch = RustEngineBridge.safeFindBeinChannelForMatch(
                sportMatchToJson(match).toString(),
                scheduleToJsonArray(schedule).toString()
            )
            if (ch != null && ch in 1..9) return@withContext ch
        }

        var bestChannel: Int? = null
        var bestScore = -1

        for (entry in schedule) {
            if (entry.channelNumber !in 1..9) continue
            val score = computeMatchSimilarityScore(match, entry)
            if (score > bestScore && score >= MIN_MATCH_SCORE) {
                bestScore = score
                bestChannel = entry.channelNumber
            }
        }
        bestChannel
    }

    /**
     * Annotates default-source fixtures confirmed on a beIN SPORTS Arabic channel (1..9) while
     * preserving all remaining default-source matches (live, upcoming, and ended) so no matches are hidden.
     */
    suspend fun filterMatchesForBeinMode(
        defaultMatches: List<SportMatch>,
        nowMs: Long = System.currentTimeMillis()
    ): List<SportMatch> = withContext(Dispatchers.IO) {
        if (defaultMatches.isEmpty()) return@withContext emptyList()
        val schedule = ensureSchedule(nowMs)

        if (RustEngineBridge.isFullRustBackendActive && schedule.isNotEmpty()) {
            val mArr = JSONArray().apply { defaultMatches.forEach { put(sportMatchToJson(it)) } }
            val sArr = scheduleToJsonArray(schedule)
            val annotatedJson = RustEngineBridge.safeAnnotateMatchesForBeinMode(mArr.toString(), sArr.toString())
            if (!annotatedJson.isNullOrBlank()) {
                val parsed = runCatching { MatchRepository.sportMatchesFromJsonArray(JSONArray(annotatedJson)) }.getOrNull()
                if (parsed != null && parsed.size == defaultMatches.size) {
                    return@withContext parsed
                }
            }
        }

        val annotated = ArrayList<SportMatch>(defaultMatches.size)
        for (match in defaultMatches) {
            var bestChannel: Int? = null
            if (schedule.isNotEmpty()) {
                var bestScore = -1
                for (entry in schedule) {
                    if (entry.channelNumber !in 1..9) continue
                    val score = computeMatchSimilarityScore(match, entry)
                    if (score > bestScore && score >= MIN_MATCH_SCORE) {
                        bestScore = score
                        bestChannel = entry.channelNumber
                    }
                }
            }
            if (bestChannel != null) {
                annotated.add(
                    match.copy(
                        beinChannelNumber = bestChannel,
                        channelLabel = "beIN SPORTS $bestChannel"
                    )
                )
            } else {
                annotated.add(match)
            }
        }
        annotated
    }

    /**
     * Computes similarity between a clicked fixture and a candidate beIN broadcast.
     * Resilient to Arabic vs English team names, typos, and slight kickoff offsets.
     */
    internal fun computeMatchSimilarityScore(
        clicked: SportMatch,
        candidate: BeinChannelMatchEntry
    ): Int {
        if (RustEngineBridge.isFullRustBackendActive) {
            RustEngineBridge.safeComputeMatchSimilarity(
                sportMatchToJson(clicked).toString(),
                beinEntryToJson(candidate).toString()
            )?.let { return it }
        }
        val homeA = clicked.homeName
        val awayA = clicked.awayName
        val homeB = candidate.homeName
        val awayB = candidate.awayName

        val hMatchesH = isSameTeam(homeA, homeB)
        val aMatchesA = isSameTeam(awayA, awayB)
        val hMatchesA = isSameTeam(homeA, awayB)
        val aMatchesH = isSameTeam(awayA, homeB)

        // 1. Both teams match (direct or reversed)
        if ((hMatchesH && aMatchesA) || (hMatchesA && aMatchesH)) {
            var score = 1000
            if (clicked.startEpochMs > 0L && candidate.startEpochMs > 0L) {
                val diffMin = Math.abs(clicked.startEpochMs - candidate.startEpochMs) / 60_000L
                score -= diffMin.toInt().coerceAtMost(300)
            }
            return score
        }

        // 2. At least one team matches
        if (hMatchesH || aMatchesA || hMatchesA || aMatchesH) {
            var score = 500
            if (clicked.startEpochMs > 0L && candidate.startEpochMs > 0L) {
                val diffMin = Math.abs(clicked.startEpochMs - candidate.startEpochMs) / 60_000L
                if (diffMin <= 180L) {
                    score -= diffMin.toInt().coerceAtMost(200)
                    return score
                }
            } else {
                return 400
            }
        }

        // 3. Candidate raw title check (e.g. EPG program description mentioning teams)
        val titleHome = isTeamInText(homeA, candidate.rawTitle)
        val titleAway = isTeamInText(awayA, candidate.rawTitle)
        if (titleHome && titleAway) {
            return 900
        }
        if (titleHome || titleAway) {
            if (clicked.startEpochMs > 0L && candidate.startEpochMs > 0L) {
                val diffMin = Math.abs(clicked.startEpochMs - candidate.startEpochMs) / 60_000L
                if (diffMin <= 180L) return 450 - diffMin.toInt().coerceAtMost(200)
            } else {
                return 350
            }
        }

        return 0
    }

    /**
     * Multilingual team name comparison:
     * - Canonical Wikipedia title hints
     * - Arabic normalization & definite article ("ال") stripping
     * - Multilingual translation dictionary
     * - Token overlap and Jaro-Winkler string similarity
     */
    internal fun isSameTeam(nameA: String, nameB: String): Boolean {
        if (nameA.isBlank() || nameB.isBlank()) return false

        // 1. Wikipedia / Canonical title hint
        val hintA = FootballTeamLogoResolver.lookupWikipediaTitleHint(nameA)
        val hintB = FootballTeamLogoResolver.lookupWikipediaTitleHint(nameB)
        if (hintA != null && hintB != null && hintA.equals(hintB, ignoreCase = true)) {
            return true
        }
        if (RustEngineBridge.isFullRustBackendActive) {
            RustEngineBridge.safeIsSameTeam(nameA, nameB)?.let { return it }
        }

        // 2. Normalized team names
        val normA = FootballTeamLogoResolver.normalizeTeamName(nameA)
        val normB = FootballTeamLogoResolver.normalizeTeamName(nameB)
        if (normA.isNotEmpty() && normA == normB) return true

        // 3. Strip Arabic definite article ("ال")
        val noAlA = FootballTeamLogoResolver.stripArabicDefiniteArticle(normA)
        val noAlB = FootballTeamLogoResolver.stripArabicDefiniteArticle(normB)
        if (noAlA.isNotEmpty() && noAlA == noAlB) return true

        // 4. Multilingual alias lookup
        val aliasA = lookupMultilingualAlias(noAlA)
        val aliasB = lookupMultilingualAlias(noAlB)
        if (aliasA.isNotEmpty() && aliasB.isNotEmpty() && aliasA == aliasB) {
            return true
        }

        // 5. Significant token overlap
        val tokensA = extractSignificantTokens(noAlA)
        val tokensB = extractSignificantTokens(noAlB)
        for (tA in tokensA) {
            for (tB in tokensB) {
                if (tA == tB) return true
                if (tA.length >= 4 && tB.length >= 4) {
                    if (tA.contains(tB) || tB.contains(tA)) return true
                    if (jaroWinkler(tA, tB) >= 0.82) return true
                }
            }
        }

        // 6. Direct string similarity if lengths are sufficient
        if (noAlA.length >= 4 && noAlB.length >= 4 && jaroWinkler(noAlA, noAlB) >= 0.82) {
            return true
        }

        return false
    }

    private fun isTeamInText(teamName: String, text: String): Boolean {
        if (teamName.isBlank() || text.isBlank()) return false
        val normTeam = FootballTeamLogoResolver.stripArabicDefiniteArticle(
            FootballTeamLogoResolver.normalizeTeamName(teamName)
        )
        if (normTeam.length < 3) return false
        val normText = FootballTeamLogoResolver.stripArabicDefiniteArticle(
            FootballTeamLogoResolver.normalizeTeamName(text)
        )
        if (normText.contains(normTeam)) return true
        val hint = FootballTeamLogoResolver.lookupWikipediaTitleHint(teamName)
        if (hint != null) {
            val normHint = FootballTeamLogoResolver.normalizeTeamName(hint)
            if (normHint.length >= 4 && normText.contains(normHint)) return true
        }
        return false
    }

    private fun extractSignificantTokens(normalized: String): List<String> {
        val ignored = setOf(
            "fc", "sc", "cf", "afc", "ac", "club", "team", "de", "del", "el", "al", "la", "le",
            "نادي", "فريق", "سبورتينغ", "سبورتنج", "اتحاد", "اهلي", "اهلى", "مدينة", "سيتي", "يونايتد"
        )
        return normalized.split(Regex("""[\s\-_/]+"""))
            .map { it.trim() }
            .filter { it.length >= 3 && !ignored.contains(it) }
    }

    private val MULTILINGUAL_ALIASES: Map<String, String> = buildMap {
        fun add(canonical: String, vararg names: String) {
            for (n in names) {
                val norm = FootballTeamLogoResolver.stripArabicDefiniteArticle(
                    FootballTeamLogoResolver.normalizeTeamName(n)
                )
                if (norm.isNotEmpty()) put(norm, canonical)
            }
        }

        add("bayern", "بايرن ميونخ", "بايرن ميونيخ", "بايرن", "bayern", "bayern munich", "bayern munchen")
        add("dortmund", "بوروسيا دورتموند", "دورتموند", "dortmund", "borussia dortmund")
        add("leverkusen", "باير ليفركوزن", "ليفركوزن", "leverkusen", "bayer leverkusen")
        add("psg", "باريس سان جيرمان", "باريس", "psg", "paris saint germain")
        add("mancity", "مانشستر سيتي", "مان سيتي", "سيتي", "manchester city", "man city")
        add("manutd", "مانشستر يونايتد", "مان يونايتد", "يونايتد", "manchester united", "man utd")
        add("arsenal", "أرسنال", "ارسنال", "arsenal")
        add("liverpool", "ليفربول", "liverpool")
        add("chelsea", "تشيلسي", "تشلسي", "chelsea")
        add("tottenham", "توتنهام", "توتنهام هوتسبير", "tottenham", "spurs")
        add("realmadrid", "ريال مدريد", "ريال", "real madrid")
        add("barcelona", "برشلونة", "برشلونه", "برسا", "barcelona", "barca")
        add("atleticomadrid", "أتلتيكو مدريد", "اتلتيكو مدريد", "أتلتيكو", "atletico madrid", "atletico")
        add("inter", "إنتر ميلان", "انتر ميلان", "إنتر", "انتر", "inter milan", "inter")
        add("acmilan", "أي سي ميلان", "اي سي ميلان", "ميلان", "ac milan", "milan")
        add("juventus", "يوفنتوس", "يوفي", "juventus", "juve")
        add("roma", "روما", "roma")
        add("napoli", "نابولي", "napoli")
        add("alhilal", "الهلال", "hilal", "al hilal")
        add("alnassr", "النصر", "nassr", "al nassr")
        add("alittihad", "الاتحاد", "ittihad", "al ittihad")
        add("alahly", "الأهلي", "الاهلي", "ahly", "al ahly")
        add("zamalek", "الزمالك", "zamalek")
        add("esperance", "الترجي", "ترجي", "esperance")
        add("wydad", "الوداد", "wydad")
        add("raja", "الرجاء", "raja")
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

        // Winkler prefix bonus (up to 4 matching initial chars)
        var prefix = 0
        val maxPrefix = min(4, min(s1.length, s2.length))
        for (i in 0 until maxPrefix) {
            if (s1[i] == s2[i]) prefix++ else break
        }
        return jaro + prefix * 0.1 * (1.0 - jaro)
    }

    /**
     * Fetches today's beIN channel schedule using Yallakora and fallbacks.
     */
    private suspend fun fetchBackendBeinSchedule(nowMs: Long): List<BeinChannelMatchEntry> {
        // 1. Primary: Yallakora match center
        val ykMatches = runCatching { fetchYallakoraMatches(nowMs) }.getOrDefault(emptyList())
        if (ykMatches.isNotEmpty()) {
            return ykMatches
        }

        // 2. Secondary fallback: race XMLTV mirrors
        val (dayStartMs, dayEndMs) = computeLocalDayBounds(nowMs)
        val xmltvMatches = runCatching { raceXmltvMirrors(dayStartMs, dayEndMs, nowMs) }.getOrDefault(emptyList())
        if (xmltvMatches.isNotEmpty()) {
            return xmltvMatches
        }

        // 3. Tertiary fallback: beIN official web schedule
        val webMatches = runCatching { fetchBeinWebFallbackMatches(nowMs, dayStartMs, dayEndMs) }.getOrDefault(emptyList())
        return webMatches
    }

    private fun readDiskScheduleCache(): List<BeinChannelMatchEntry> {
        val prefs = schedulePrefs() ?: return emptyList()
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
    // HTML / XMLTV Schedule Fetching & Parsing (Preserved for lightweight schedule extraction)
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
        val html = if (RustEngineBridge.isFullRustBackendActive && yallakoraUrlOverride.isNullOrBlank()) {
            val headersJson = JSONObject(
                mapOf(
                    "User-Agent" to MatchRepository.DEFAULT_USER_AGENT,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "ar,en-US;q=0.8,en;q=0.6"
                )
            ).toString()
            val raw = RustEngineBridge.safeHttpGetJson(targetUrl, headersJson, 12_000)
            if (!raw.isNullOrBlank()) {
                val res = JSONObject(raw)
                if (res.optBoolean("ok", false)) res.optString("body", "") else ""
            } else {
                ""
            }
        } else {
            val req = Request.Builder()
                .url(targetUrl)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "ar,en-US;q=0.8,en;q=0.6")
                .build()

            epgClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string().orEmpty()
            }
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
        if (RustEngineBridge.isFullRustBackendActive) {
            val json = RustEngineBridge.safeParseYallakoraMatches(html, nowMs)
            if (!json.isNullOrBlank()) {
                val parsed = runCatching { MatchRepository.sportMatchesFromJsonArray(JSONArray(json)) }.getOrNull()
                if (parsed != null) return parsed
            }
        }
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
                val headerMatch = YK_TOUR_HEADER_REGEX.findAll(preamble).lastOrNull()
                if (headerMatch != null) {
                    val cleanHeader = headerMatch.groupValues[1]
                        .replace(Regex("<[^>]*>"), " ")
                        .replace("&nbsp;", " ")
                        .replace("&amp;", "&")
                        .replace(Regex("""\s+"""), " ")
                        .trim()
                    if (cleanHeader.length in 2..80) {
                        currentLeague = cleanHeader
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

            val teamAImg = Regex("""class="teams\s+teamA"[^>]*>.*?<img[^>]*?(?:data-src|src)="([^"]+)"[^>]*>.*?<p>([^<]+)</p>""", RegexOption.DOT_MATCHES_ALL).find(block)
            val teamBImg = Regex("""class="teams\s+teamB"[^>]*>.*?<img[^>]*?(?:data-src|src)="([^"]+)"[^>]*>.*?<p>([^<]+)</p>""", RegexOption.DOT_MATCHES_ALL).find(block)

            val homeName = (teamAImg?.groupValues?.get(2) ?: YK_TEAMA_P_REGEX.find(block)?.groupValues?.get(1))
                ?.replace("&nbsp;", " ")?.replace("&amp;", "&")?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
            val awayName = (teamBImg?.groupValues?.get(2) ?: YK_TEAMB_P_REGEX.find(block)?.groupValues?.get(1))
                ?.replace("&nbsp;", " ")?.replace("&amp;", "&")?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
            if (homeName.length < 2 || awayName.length < 2) continue

            val homeLogo = teamAImg?.groupValues?.get(1)?.trim().orEmpty().replace('\\', '/')
            val awayLogo = teamBImg?.groupValues?.get(1)?.trim().orEmpty().replace('\\', '/')

            val scores = Regex("""class="score">([^<]+)</span>""").findAll(block).map { it.groupValues[1].trim() }.toList()
            val homeScore = scores.getOrNull(0)?.takeIf { it.all { c -> c.isDigit() } }
            val awayScore = scores.getOrNull(1)?.takeIf { it.all { c -> c.isDigit() } }

            val statusRaw = Regex("""class="matchStatus"[^>]*>\s*<span>([^<]+)</span>""").find(block)?.groupValues?.get(1)?.trim().orEmpty()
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
        if (normalized.contains("xtra") || normalized.contains("extra") || normalized.contains("news") ||
            normalized.contains("max") || normalized.contains("afc") || normalized.contains("en") ||
            normalized.contains("fr")
        ) {
            return null
        }
        val match = Regex("""(?:bein|بي ان|بين)[^\d]*([1-9])(?![0-9])""").find(normalized)
        val num = match?.groupValues?.get(1)?.toIntOrNull()
        if (num != null && num in 1..9) return num

        val isolated = Regex("""(?<!\d)([1-9])(?!\d)""").find(normalized)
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

    private suspend fun raceXmltvMirrors(
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<BeinChannelMatchEntry> = coroutineScope {
        if (RustEngineBridge.isFullRustBackendActive) {
            val urlsJson = JSONArray(PRIMARY_EPG_URLS).toString()
            val json = RustEngineBridge.safeFetchAndParseBeinXmltv(urlsJson, dayStartMs, dayEndMs)
            if (!json.isNullOrBlank()) {
                val parsed = runCatching { beinEntriesFromJsonArray(JSONArray(json)) }.getOrNull()
                if (parsed != null && parsed.isNotEmpty()) return@coroutineScope parsed
            }
        }
        val winner = CompletableDeferred<List<BeinChannelMatchEntry>>()
        var lastError: Throwable? = null
        val jobs = PRIMARY_EPG_URLS.map { url ->
            async(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
                        .header("Accept", "application/xml, application/gzip, */*")
                        .build()
                    val matches = xmltvClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use emptyList()
                        val rawStream = resp.body?.byteStream() ?: return@use emptyList()
                        parseXmltvGzipStream(rawStream, dayStartMs, dayEndMs, nowMs)
                    }
                    if (matches.isNotEmpty() && !winner.isCompleted) {
                        winner.complete(matches)
                    }
                } catch (t: Throwable) {
                    lastError = t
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
        val err = lastError
        if (result.isEmpty() && err != null) throw err
        result
    }

    private fun parseXmltvGzipStream(
        rawStream: InputStream,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<BeinChannelMatchEntry> {
        val buffered = BufferedInputStream(rawStream, 65536)
        val gzip = GZIPInputStream(buffered, 65536)
        return gzip.use { gz ->
            parseXmltvStreamInternal(gz, dayStartMs, dayEndMs, nowMs)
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
                                val (startMs, stopMs) = parseProgrammeTimes(progStartStr, progStopStr)
                                if (isProgrammeInDayWindow(startMs, stopMs, dayStartMs, dayEndMs) &&
                                    !isReplayOrNonLiveProgramme(progTitle, progSubTitle, progDesc)
                                ) {
                                    val (home, away) = extractTeams(progTitle, progSubTitle, progDesc) ?: (null to null)
                                    if (home != null && away != null) {
                                        val dedupeKey = "${resolved.first}:$startMs:$home:$away"
                                        if (seen.add(dedupeKey)) {
                                            matches.add(
                                                BeinChannelMatchEntry(
                                                    homeName = home,
                                                    awayName = away,
                                                    channelNumber = resolved.first,
                                                    startEpochMs = startMs,
                                                    stopEpochMs = stopMs,
                                                    rawTitle = progTitle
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
        val replayKeywords = listOf(
            "إعادة", "تسجيل", "مسجل", "ملخص", "replay", "rerun", "highlights", "magazine"
        )
        return replayKeywords.any { combined.contains(it) }
    }

    private val EXCLUDED_LANG_MARKERS = listOf(
        "_en", ".en", "english", "_fr", ".fr", "french", "_tr", ".tr", "turk",
        "_es", "spain", "espanol", "aus", "usa", "hk", "my", "sg", "th", "id", "ph", "nz"
    )

    internal fun resolveArabicBeinChannel1To9(
        channelId: String,
        displayNames: List<String>
    ): Pair<Int, String>? {
        val idLower = channelId.lowercase(Locale.US)
        val joinedDisplay = displayNames.joinToString(" ").trim()
        val combinedLower = "$idLower ${joinedDisplay.lowercase(Locale.US)}"

        if (!combinedLower.contains("bein")) return null
        if (combinedLower.contains("xtra") || combinedLower.contains("extra") ||
            combinedLower.contains("news") || combinedLower.contains("afc") || combinedLower.contains("nba")
        ) {
            return null
        }
        for (marker in EXCLUDED_LANG_MARKERS) {
            if (idLower.contains(marker) || combinedLower.contains(marker)) return null
        }
        val hasArabicIndicator = idLower.contains("_ar") || idLower.contains(".ar") ||
            joinedDisplay.any { it in '\u0600'..'\u06FF' } || combinedLower.contains("arabic") || combinedLower.contains("العربية")
        if (!hasArabicIndicator) return null

        val chNum = extractChannelNumber1To9(normalizeArabicDigits(channelId))
            ?: extractChannelNumber1To9(normalizeArabicDigits(joinedDisplay))
            ?: return null

        return chNum to "beIN SPORTS $chNum"
    }

    private fun extractChannelNumber1To9(raw: String): Int? {
        if (raw.isBlank()) return null
        val no4k = raw.replace(Regex("""\b4k\b""", RegexOption.IGNORE_CASE), " ")
        Regex("""(?:bein(?:[_\s-]*sports)?(?:[_\s-]*(?:hd|uhd|4k))?[_\s-]*)([1-9])(?![0-9])""", RegexOption.IGNORE_CASE)
            .find(no4k)?.groupValues?.get(1)?.toIntOrNull()?.let {
                if (it in 1..9) return it
            }
        val allDigits = Regex("""(?<!\d)([1-9])(?![0-9])""").findAll(no4k).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
        return if (allDigits.size == 1 && allDigits[0] in 1..9) allDigits[0] else null
    }

    private val TEAM_SPLIT_PATTERNS = listOf(
        Regex("""\s+(?:ضد|أمام|امام|في مواجهة|x|vs\.?|v\.?)\s+""", RegexOption.IGNORE_CASE),
        Regex("""\s*[×]\s*"""),
        Regex("""\s+[-–—]\s+""")
    )

    internal fun extractTeams(title: String, subTitle: String, desc: String): Pair<String, String>? {
        val candidates = listOf(title, subTitle, desc).filter { it.isNotBlank() }
        for (raw in candidates) {
            var cleaned = raw.trim()
                .replace(Regex("""^(?:بث مباشر|مباشر|مباراة|match|live)\s*[:\-–—|]*\s*""", RegexOption.IGNORE_CASE), "")
            val prefixed = Regex("""^[^:|\-–—]{2,48}[:|]\s*(.+)$""").find(cleaned)
            if (prefixed != null && TEAM_SPLIT_PATTERNS.any { it.containsMatchIn(prefixed.groupValues[1]) }) {
                cleaned = prefixed.groupValues[1].trim()
            }
            cleaned = cleaned.replace(Regex("""\([^)]*\)"""), " ").trim()

            for (regex in TEAM_SPLIT_PATTERNS) {
                val parts = cleaned.split(regex, limit = 2)
                if (parts.size == 2) {
                    val left = parts[0].substringBefore("|").substringBefore("(").trim()
                    val right = parts[1].substringBefore("|").substringBefore("(").trim()
                    if (left.length >= 2 && right.length >= 2) {
                        return left to right
                    }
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
        val offsetFmts = listOf(
            SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US),
            SimpleDateFormat("yyyyMMddHHmmssZ", Locale.US),
            SimpleDateFormat("yyyyMMddHHmm Z", Locale.US)
        )
        for (fmt in offsetFmts) {
            val parsed = runCatching { fmt.parse(clean)?.time }.getOrNull()
            if (parsed != null && parsed > 0L) return parsed
        }
        val noOffsetFmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT+03:00")
        }
        val digitsOnly = clean.take(14)
        return runCatching { noOffsetFmt.parse(digitsOnly)?.time }.getOrNull() ?: 0L
    }

    private fun isProgrammeInDayWindow(startMs: Long, stopMs: Long, dayStartMs: Long, dayEndMs: Long): Boolean {
        if (startMs <= 0L && stopMs <= 0L) return false
        val paddedStart = dayStartMs - 3L * 60L * 60_000L
        val paddedEnd = dayEndMs + 3L * 60L * 60_000L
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

    private fun fetchBeinWebFallbackMatches(nowMs: Long, dayStartMs: Long, dayEndMs: Long): List<BeinChannelMatchEntry> {
        val urls = listOf("https://www.bein.com/ar/todays-schedule/", "https://www.bein.com/ar/epg/")
        for (url in urls) {
            val html = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
                    .build()
                epgClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
            }.getOrDefault("")
            if (html.isNotBlank()) {
                val parsed = parseBeinArabicHtmlSchedule(html, nowMs, dayStartMs)
                if (parsed.isNotEmpty()) return parsed
            }
        }
        return emptyList()
    }

    private fun parseBeinArabicHtmlSchedule(html: String, nowMs: Long, dayStartMs: Long): List<BeinChannelMatchEntry> {
        val entries = ArrayList<BeinChannelMatchEntry>()
        val rowRegex = Regex("""<tr[^>]*class=['"][^'"]*event[^'"]*['"][^>]*>(.*?)</tr>""", RegexOption.DOT_MATCHES_ALL)
        for (m in rowRegex.findAll(html)) {
            val row = m.groupValues[1]
            val chNum = Regex("""bein[_\s-]*sports?[_\s-]*([1-9])""", RegexOption.IGNORE_CASE)
                .find(row)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val title = Regex("""class=['"][^'"]*title[^'"]*['"][^>]*>([^<]+)""", RegexOption.IGNORE_CASE)
                .find(row)?.groupValues?.get(1)?.trim().orEmpty()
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
                    homeName = o.optString("homeName"),
                    awayName = o.optString("awayName"),
                    channelNumber = o.optInt("channelNumber"),
                    startEpochMs = o.optLong("startEpochMs"),
                    stopEpochMs = o.optLong("stopEpochMs"),
                    rawTitle = o.optString("rawTitle"),
                    leagueName = o.optString("leagueName")
                )
            )
        }
        return out
    }
}
