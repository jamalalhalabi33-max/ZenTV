package com.example.data.matches

import android.content.Context
import android.content.SharedPreferences
import com.example.player.FastDns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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

/**
 * Arabic beIN SPORTS (channels 1-9) permanent XMLTV EPG repository.
 *
 * Fetches today's live and upcoming/finished matches exclusively from Arabic beIN SPORTS feeds
 * (`epgshare01.online` / GitHub mirror `epg_ripper_BEIN1.xml.gz`, strictly selecting `_AR` channels
 * 1..9 and excluding English/French/Turkish feeds), parses match teams & broadcast windows,
 * enriches team crests via [FootballTeamLogoResolver], and maps each match to `beinChannelNumber` (1..9).
 */
object BeinArabicEpgRepository {

    val PRIMARY_EPG_URLS = listOf(
        "https://epgshare01.online/epgshare01/epg_ripper_BEIN1.xml.gz",
        "https://raw.githubusercontent.com/epgshare01/share01/master/epg_ripper_BEIN1.xml.gz"
    )

    const val YALLAKORA_URL = "https://www.yallakora.com/match-center"

    @Volatile
    internal var yallakoraUrlOverride: String? = null

    private const val MEM_CACHE_TTL_MS = 90_000L
    private const val DISK_SCHEDULE_PREFS = "zentv_bein_epg_cache_v2"
    private const val KEY_CACHE_DAY = "day_key"
    private const val KEY_CACHE_JSON = "matches_json"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedMatches: List<SportMatch> = emptyList()
    @Volatile
    private var cacheTimestampMs: Long = 0L

    internal data class DefaultFixtureLogoEntry(
        val homeNorm: String,
        val awayNorm: String,
        val homeCanonical: String,
        val awayCanonical: String,
        val homeLogo: String,
        val awayLogo: String
    )

    internal data class DefaultLogoIndex(
        val fetchedAtMs: Long,
        val fixtures: List<DefaultFixtureLogoEntry>,
        val teamLogos: Map<String, String>
    )

    private const val DEFAULT_LOGO_INDEX_TTL_MS = 5L * 60_000L

    @Volatile
    private var cachedDefaultLogoIndex: DefaultLogoIndex? = null

    private val cairoTimeZone = TimeZone.getTimeZone("GMT+02:00")

    private val epgClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(FastDns)
            .dispatcher(Dispatcher().apply {
                maxRequests = 48
                maxRequestsPerHost = 12
            })
            .connectionPool(ConnectionPool(16, 60, TimeUnit.SECONDS))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .build()
    }

    private val logoClient: OkHttpClient by lazy {
        epgClient.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val xmltvClient: OkHttpClient by lazy {
        epgClient.newBuilder()
            .readTimeout(14, TimeUnit.SECONDS)
            .build()
    }

    private val dayKeyFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyyMMdd", Locale.US).apply {
                timeZone = cairoTimeZone
            }
    }

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
        FootballLogosCcResolver.init(context)
    }

    fun clearCachesForTest() {
        cachedMatches = emptyList()
        cacheTimestampMs = 0L
        cachedDefaultLogoIndex = null
        schedulePrefs()?.edit()?.clear()?.commit()
        FootballLogosCcResolver.clearCachesForTest()
    }

    private fun schedulePrefs(): SharedPreferences? {
        val ctx = appContext ?: return null
        return runCatching { ctx.getSharedPreferences(DISK_SCHEDULE_PREFS, Context.MODE_PRIVATE) }.getOrNull()
    }

    private fun buildDayCacheKey(nowMs: Long): String {
        val cairoDay = runCatching { dayKeyFmt.get()?.format(Date(nowMs)) }.getOrNull().orEmpty()
        return "${cairoDay}_${TimeZone.getDefault().id}"
    }

    private val localTimeFmt = object : ThreadLocal<SimpleDateFormat>() {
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
        ).onEach { it.isLenient = true }
    }

    private val xmltvNoOffsetFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                isLenient = true
                // MENA beIN official EPG uses AST (+0300)
                timeZone = TimeZone.getTimeZone("GMT+03:00")
            }
    }

    private val EXCLUDED_LANG_MARKERS = listOf(
        "_en", ".en", "english", "_fr", ".fr", "french", "_tr", ".tr", "turk",
        "_es", "spain", "espanol", "aus", "usa", "hk", "my", "sg", "th", "id", "ph", "nz"
    )
    private val NON_MATCH_PREFIX_OR_WORD = listOf(
        "إعادة", "اعادة", "ملخص", "أهداف", "اهداف", "استوديو", "ستوديو",
        "نشرة", "أخبار", "اخبار", "مجلة", "برنامج", "مقابلة", "تقرير", "كواليس",
        "replay", "highlights", "highlight", "recap", "studio", "magazine",
        "news", "interview", "preview", "countdown", "review", "documentary",
        "classic match", "all access", "weekly"
    )
    private val SPORTS66_REGEX = Regex("""sports\s*66""", RegexOption.IGNORE_CASE)
    private val BEIN_CHAN_NUM_REGEX =
        Regex("""(?:bein(?:[_\s-]*sports)?(?:[_\s-]*(?:hd|uhd|4k))?[_\s-]*)([1-9])(?![0-9])""", RegexOption.IGNORE_CASE)
    private val ISOLATED_DIGIT_REGEX = Regex("""(?<!\d)([1-9])(?![0-9])""")
    private val LEAGUE_PREFIX_REGEX = Regex("""^[^:|\-–—]{2,48}[:|]\s*(.+)$""")
    private val LIVE_TAG_REGEX =
        Regex("""^(?:بث مباشر|مباشر|مباراة|match|live)\s*[:\-–—|]*\s*""", RegexOption.IGNORE_CASE)
    private val SCORE_REGEX = Regex("""\b(\d{1,2})\s*[-–:]\s*(\d{1,2})\b""")
    private val TEAM_SPLIT_PATTERNS = listOf(
        Regex("""\s+(?:ضد|أمام|امام|في مواجهة|x|vs\.?|v\.?)\s+""", RegexOption.IGNORE_CASE),
        Regex("""\s*[×]\s*"""),
        Regex("""\s+[-–—]\s+""")
    )

    internal data class RawEpgProgramme(
        val channelId: String,
        val channelNumber: Int,
        val channelName: String,
        val title: String,
        val subTitle: String,
        val desc: String,
        val startMs: Long,
        val stopMs: Long
    )

    private val YK_TOUR_HEADER_REGEX = Regex(
        """(?:class="[^"]*tour(?:Title|Name)[^"]*"[^>]*>.*?<h[1-4][^>]*>|<h2[^>]*>)(.*?)</h[1-4]>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val YK_CHANNEL_REGEX = Regex("""class="channel[^"]*">([^<]+)</div>""")
    private val YK_TEAMA_IMG_REGEX =
        Regex("""class="teams\s+teamA"[^>]*>.*?<img[^>]*?(?:data-src|src)="([^"]+)"[^>]*>.*?<p>([^<]+)</p>""", RegexOption.DOT_MATCHES_ALL)
    private val YK_TEAMB_IMG_REGEX =
        Regex("""class="teams\s+teamB"[^>]*>.*?<img[^>]*?(?:data-src|src)="([^"]+)"[^>]*>.*?<p>([^<]+)</p>""", RegexOption.DOT_MATCHES_ALL)
    private val YK_TEAMA_P_REGEX =
        Regex("""class="teams\s+teamA"[^>]*>.*?<p>([^<]+)</p>""", RegexOption.DOT_MATCHES_ALL)
    private val YK_TEAMB_P_REGEX =
        Regex("""class="teams\s+teamB"[^>]*>.*?<p>([^<]+)</p>""", RegexOption.DOT_MATCHES_ALL)
    private val YK_STATUS_REGEX = Regex("""class="matchStatus"[^>]*>\s*<span>([^<]+)</span>""")
    private val YK_TIME_REGEX = Regex("""class="time">([^<]+)</span>""")
    private val YK_SCORE_REGEX = Regex("""class="score">([^<]+)</span>""")

    suspend fun fetchTodayBeinMatches(
        nowMs: Long = System.currentTimeMillis(),
        onProgressiveUpdate: (suspend (List<SportMatch>) -> Unit)? = null
    ): Result<List<SportMatch>> = withContext(Dispatchers.IO) {
        runCatching {
            val cached = cachedMatches
            if (cached.isNotEmpty() &&
                (nowMs - cacheTimestampMs in 0L..MEM_CACHE_TTL_MS) &&
                cached.all { it.homeLogo.isNotBlank() && it.awayLogo.isNotBlank() }
            ) {
                val refreshedLogos = attachCachedWebLogosAndOrder(cached, nowMs)
                preloadMatchLogos(refreshedLogos)
                return@runCatching refreshedLogos
            }

            // 0ms instant disk paint while live schedule & uncached logos load cleanly behind it
            val diskCached = readDiskMatchesCache(nowMs)
            if (diskCached.isNotEmpty() && onProgressiveUpdate != null) {
                onProgressiveUpdate(attachCachedWebLogosAndOrder(diskCached, nowMs))
            }

            // Prewarm primary schedule & Football-Logos.cc / CDN hosts concurrently
            runCatching {
                FastDns.prewarm("www.yallakora.com")
                FastDns.prewarm("football-logos.cc")
                FastDns.prewarm("assets.football-logos.cc")
                FastDns.prewarm("cdn.jsdelivr.net")
            }

            var parsedMatches: List<SportMatch> = emptyList()
            var usedXmltvOrWebFallback = false

            // 1. Primary: Fast real-time Arabic beIN SPORTS 1-9 fixtures from Yallakora (unchanged source)
            try {
                parsedMatches = fetchYallakoraMatches(nowMs)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
            }

            // 2. Secondary fallback: race XMLTV permanent EPG mirrors concurrently
            if (parsedMatches.isEmpty()) {
                usedXmltvOrWebFallback = true
                val (dayStartMs, dayEndMs) = computeLocalDayBounds(nowMs)
                var lastError: Throwable? = null
                try {
                    parsedMatches = raceXmltvMirrors(dayStartMs, dayEndMs, nowMs)
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    lastError = t
                }

                // 3. Web schedule fallback
                if (parsedMatches.isEmpty()) {
                    val fallback = runCatching {
                        fetchBeinWebFallbackMatches(nowMs, dayStartMs, dayEndMs)
                    }.getOrDefault(emptyList())
                    if (fallback.isNotEmpty()) {
                        parsedMatches = fallback
                    } else if (diskCached.isNotEmpty()) {
                        return@runCatching attachCachedWebLogosAndOrder(diskCached, nowMs)
                    } else if (lastError != null) {
                        throw lastError
                    }
                }
            }

            val finalMatches = enrichWithLogosAndOrder(
                rawMatches = parsedMatches,
                nowMs = nowMs,
                fetchScoreboard = usedXmltvOrWebFallback,
                onProgressiveUpdate = onProgressiveUpdate
            )
            if (finalMatches.isNotEmpty()) {
                cachedMatches = finalMatches
                cacheTimestampMs = nowMs
                writeDiskMatchesCache(nowMs, finalMatches)
            }
            finalMatches
        }
    }

    private suspend fun raceXmltvMirrors(
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<SportMatch> = coroutineScope {
        if (PRIMARY_EPG_URLS.isEmpty()) return@coroutineScope emptyList()
        val winner = CompletableDeferred<List<SportMatch>>()
        var lastError: Throwable? = null
        val jobs = PRIMARY_EPG_URLS.map { url ->
            async(Dispatchers.IO) {
                try {
                    val fetched = fetchAndParseXmltvUrl(url, dayStartMs, dayEndMs, nowMs)
                    if (fetched.isNotEmpty()) {
                        winner.complete(fetched)
                    }
                    fetched
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    lastError = t
                    emptyList()
                }
            }
        }
        val watcher = async {
            val allResults = jobs.awaitAll()
            if (!winner.isCompleted) {
                val nonEmpty = allResults.firstOrNull { it.isNotEmpty() }
                if (nonEmpty != null) {
                    winner.complete(nonEmpty)
                } else {
                    winner.complete(emptyList())
                }
            }
        }
        val result = winner.await()
        jobs.forEach { it.cancel() }
        watcher.cancel()
        val err = lastError
        if (result.isEmpty() && err != null) throw err
        result
    }

    private fun fetchYallakoraMatches(nowMs: Long): List<SportMatch> {
        val targetUrl = yallakoraUrlOverride?.takeIf { it.isNotBlank() } ?: YALLAKORA_URL
        val req = Request.Builder()
            .url(targetUrl)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "ar,en-US;q=0.8,en;q=0.6")
            .build()

        val html = epgClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        if (html.isBlank()) return emptyList()
        return parseYallakoraHtml(html, nowMs)
    }

    internal fun parseYallakoraHtml(html: String, nowMs: Long): List<SportMatch> {
        if (html.isBlank()) return emptyList()
        val matches = ArrayList<SportMatch>()
        val seen = HashSet<String>()
        val timeFormatter = localTimeFmt.get()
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

            val teamAImgMatch = YK_TEAMA_IMG_REGEX.find(block)
            val teamBImgMatch = YK_TEAMB_IMG_REGEX.find(block)
            val homeName = (teamAImgMatch?.groupValues?.get(2) ?: YK_TEAMA_P_REGEX.find(block)?.groupValues?.get(1))
                ?.replace("&nbsp;", " ")
                ?.replace("&amp;", "&")
                ?.replace(Regex("""\s+"""), " ")
                ?.trim().orEmpty()
            val awayName = (teamBImgMatch?.groupValues?.get(2) ?: YK_TEAMB_P_REGEX.find(block)?.groupValues?.get(1))
                ?.replace("&nbsp;", " ")
                ?.replace("&amp;", "&")
                ?.replace(Regex("""\s+"""), " ")
                ?.trim().orEmpty()
            if (homeName.length < 2 || awayName.length < 2) continue

            val homeLogo = teamAImgMatch?.groupValues?.get(1)?.trim().orEmpty().replace('\\', '/')
            val awayLogo = teamBImgMatch?.groupValues?.get(1)?.trim().orEmpty().replace('\\', '/')

            val statusMatch = YK_STATUS_REGEX.find(block)
            val statusRaw = statusMatch?.groupValues?.get(1)?.trim().orEmpty()

            val timeMatch = YK_TIME_REGEX.find(block)
            val hhmm = timeMatch?.groupValues?.get(1)?.trim().orEmpty()

            val scores = YK_SCORE_REGEX.findAll(block).map { it.groupValues[1].trim() }.toList()
            val homeScore = scores.getOrNull(0)?.takeIf { it.all { c -> c.isDigit() } }
            val awayScore = scores.getOrNull(1)?.takeIf { it.all { c -> c.isDigit() } }

            val startMs = parseCairoTodayClockMs(hhmm, nowMs)
            val stopMs = if (startMs > 0L) startMs + 115L * 60_000L else 0L

            val isFinished = statusRaw.contains("انتهت") || statusRaw.contains("نهاية")
            val isLiveByText = statusRaw.contains("مباشر") || statusRaw.contains("جاري") ||
                statusRaw.contains("الشوط") || statusRaw.contains("'") ||
                block.contains("class=\"item now liItem\"")
            val isLiveByWindow = startMs > 0L &&
                (nowMs >= startMs - SportMatch.EARLY_LIVE_WINDOW_MS && nowMs < stopMs)

            val status = when {
                isFinished -> MatchStatus.FINISHED
                isLiveByText || (!isFinished && isLiveByWindow) -> MatchStatus.LIVE
                startMs > 0L && (startMs - nowMs in 1L..20L * 60_000L) -> MatchStatus.COMING_SOON
                else -> MatchStatus.NOT_STARTED
            }

            val localTime = if (startMs > 0L) {
                runCatching { timeFormatter?.format(Date(startMs)).orEmpty() }.getOrDefault(hhmm)
            } else {
                hhmm.ifBlank { "TBD" }
            }

            val matchId = "bein_yk_${chNum}_${if (startMs > 0L) startMs else homeName.hashCode()}"
            if (seen.add(matchId)) {
                matches.add(
                    SportMatch(
                        id = matchId,
                        externalMatchId = "bein_ch_$chNum",
                        homeName = homeName,
                        awayName = awayName,
                        homeLogo = homeLogo,
                        awayLogo = awayLogo,
                        homeScore = homeScore,
                        awayScore = awayScore,
                        rawTimeText = localTime,
                        startEpochMs = startMs,
                        localTimeText = localTime,
                        status = status,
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

    internal fun parseCairoTodayClockMs(hhmm: String, nowMs: Long): Long {
        val parts = hhmm.split(':')
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return 0L
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return 0L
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

    internal fun extractBeinChannelNumber(raw: String): Int? {
        if (raw.isBlank()) return null
        val norm = normalizeArabicDigits(raw).lowercase(Locale.US)
        if (!norm.contains("bein") && !norm.contains("بي ان") && !norm.contains("بي إن")) {
            return null
        }
        val m = Regex("""(?:bein|بي\s*ان|بي\s*إن)[^\d]*([1-9])(?!\d)""").find(norm)
        if (m != null) {
            val num = m.groupValues[1].toIntOrNull()
            if (num in 1..9) return num
        }
        return extractChannelNumber1To9(norm)
    }

    private fun fetchAndParseXmltvUrl(
        url: String,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<SportMatch> {
        val req = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
            .header("Accept", "application/xml,text/xml,application/gzip,*/*;q=0.9")
            .build()

        xmltvClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw java.io.IOException("EPG HTTP ${resp.code}")
            }
            val rawStream = resp.body?.byteStream() ?: return emptyList()
            val buffered = BufferedInputStream(rawStream, 16 * 1024)
            buffered.mark(4)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            val isGzip = (b0 == 0x1F && b1 == 0x8B)
            val xmlStream: InputStream = if (isGzip) {
                GZIPInputStream(buffered, 16 * 1024)
            } else {
                buffered
            }
            xmlStream.use { stream ->
                val parser = XmlPullParserFactory.newInstance().apply {
                    isNamespaceAware = false
                }.newPullParser()
                parser.setInput(stream, "UTF-8")
                return parseXmltvFromParser(parser, dayStartMs, dayEndMs, nowMs)
            }
        }
    }

    internal fun parseXmltvText(
        xmlText: String,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<SportMatch> {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }.newPullParser()
        parser.setInput(StringReader(xmlText))
        return parseXmltvFromParser(parser, dayStartMs, dayEndMs, nowMs)
    }

    private fun parseXmltvFromParser(
        parser: XmlPullParser,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long
    ): List<SportMatch> {
        // channelId -> Pair(channelNumber 1..9, displayName)
        val arabicBeinChannels = LinkedHashMap<String, Pair<Int, String>>(12)
        val programmes = ArrayList<RawEpgProgramme>(48)

        var eventType = parser.eventType
        var currentTag: String? = null
        var inChannel = false
        var inProgramme = false

        var curChanId = ""
        var curChanDisplays = ArrayList<String>(2)

        var progChanId = ""
        var progStartStr = ""
        var progStopStr = ""
        var progTitle = ""
        var progSubTitle = ""
        var progDesc = ""

        val textBuf = StringBuilder(128)

        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name?.lowercase(Locale.US).orEmpty()
                    currentTag = tag
                    textBuf.setLength(0)
                    when (tag) {
                        "channel" -> {
                            inChannel = true
                            curChanId = parser.getAttributeValue(null, "id")?.trim().orEmpty()
                            curChanDisplays.clear()
                        }
                        "programme" -> {
                            val chId = parser.getAttributeValue(null, "channel")?.trim().orEmpty()
                            if (arabicBeinChannels.containsKey(chId)) {
                                inProgramme = true
                                progChanId = chId
                                progStartStr = parser.getAttributeValue(null, "start")?.trim().orEmpty()
                                progStopStr = parser.getAttributeValue(null, "stop")?.trim().orEmpty()
                                progTitle = ""
                                progSubTitle = ""
                                progDesc = ""
                            }
                        }
                    }
                }

                XmlPullParser.TEXT -> {
                    if (inChannel || inProgramme) {
                        textBuf.append(parser.text.orEmpty())
                    }
                }

                XmlPullParser.END_TAG -> {
                    val tag = parser.name?.lowercase(Locale.US).orEmpty()
                    val text = textBuf.toString().trim()
                    if (inChannel) {
                        when (tag) {
                            "display-name" -> if (text.isNotEmpty()) curChanDisplays.add(text)
                            "channel" -> {
                                val mapped = resolveArabicBeinChannel1To9(curChanId, curChanDisplays)
                                if (mapped != null) {
                                    arabicBeinChannels[curChanId] = mapped
                                }
                                inChannel = false
                            }
                        }
                    } else if (inProgramme) {
                        when (tag) {
                            "title" -> if (progTitle.isEmpty()) progTitle = text
                            "sub-title" -> if (progSubTitle.isEmpty()) progSubTitle = text
                            "desc" -> if (progDesc.isEmpty()) progDesc = text
                            "programme" -> {
                                inProgramme = false
                                val chanInfo = arabicBeinChannels[progChanId]
                                if (chanInfo != null) {
                                    val startMs = parseXmltvEpochMs(progStartStr)
                                    val rawStopMs = parseXmltvEpochMs(progStopStr)
                                    val stopMs = if (rawStopMs > startMs) rawStopMs else startMs + 115L * 60_000L
                                    if (startMs > 0L && overlapsDayWindow(startMs, stopMs, dayStartMs, dayEndMs)) {
                                        programmes.add(
                                            RawEpgProgramme(
                                                channelId = progChanId,
                                                channelNumber = chanInfo.first,
                                                channelName = chanInfo.second,
                                                title = progTitle,
                                                subTitle = progSubTitle,
                                                desc = progDesc,
                                                startMs = startMs,
                                                stopMs = stopMs
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                    textBuf.setLength(0)
                    currentTag = null
                }
            }
            eventType = parser.next()
        }

        val matches = ArrayList<SportMatch>(programmes.size)
        val seenKeys = HashSet<String>(programmes.size)
        val timeFormatter = localTimeFmt.get()

        for (prog in programmes) {
            val match = convertProgrammeToMatch(prog, nowMs, timeFormatter) ?: continue
            val dedupeKey = "${match.beinChannelNumber}:${match.startEpochMs}:${match.homeName}:${match.awayName}"
            if (seenKeys.add(dedupeKey)) {
                matches.add(match)
            }
        }
        return matches
    }

    /**
     * Strictly resolves Arabic beIN SPORTS channels 1..9 only.
     * Excludes `_EN` / `_FR` / `_TR` / `XTRA` / `MAX` / `NEWS` feeds so the matches grid
     * reflects only official Arabic beIN SPORTS 1..9 broadcasts.
     */
    internal fun resolveArabicBeinChannel1To9(
        channelId: String,
        displayNames: List<String>
    ): Pair<Int, String>? {
        val idLower = channelId.lowercase(Locale.US)
        val joinedDisplay = displayNames.joinToString(" ").trim()
        val combinedLower = "$idLower ${joinedDisplay.lowercase(Locale.US)}"

        if (!combinedLower.contains("bein")) return null
        if (combinedLower.contains("xtra") ||
            combinedLower.contains("extra") ||
            combinedLower.contains("news") ||
            combinedLower.contains("afc") ||
            combinedLower.contains("nba")
        ) {
            return null
        }

        for (marker in EXCLUDED_LANG_MARKERS) {
            if (idLower.contains(marker) || combinedLower.contains(marker)) {
                return null
            }
        }

        val hasArabicIndicator = idLower.contains("_ar") ||
            idLower.contains(".ar") ||
            joinedDisplay.any { it in '\u0600'..'\u06FF' } ||
            combinedLower.contains("arabic") ||
            combinedLower.contains("العربية")
        if (!hasArabicIndicator) return null

        val normalizedDigitsId = normalizeArabicDigits(channelId).let {
            SPORTS66_REGEX.replace(it, "SPORTS6")
        }
        val normalizedDigitsDisplay = normalizeArabicDigits(joinedDisplay).let {
            SPORTS66_REGEX.replace(it, "SPORTS6")
        }

        val chNum = extractChannelNumber1To9(normalizedDigitsId)
            ?: extractChannelNumber1To9(normalizedDigitsDisplay)
            ?: return null

        val label = displayNames.firstOrNull { it.isNotBlank() }?.trim() ?: "beIN SPORTS $chNum"
        return chNum to label
    }

    private fun extractChannelNumber1To9(raw: String): Int? {
        if (raw.isBlank()) return null
        val no4k = raw.replace(Regex("""\b4k\b""", RegexOption.IGNORE_CASE), " ")
        BEIN_CHAN_NUM_REGEX.find(no4k)?.groupValues?.get(1)?.toIntOrNull()?.let {
            if (it in 1..9) return it
        }
        val allDigits = ISOLATED_DIGIT_REGEX.findAll(no4k).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
        return if (allDigits.size == 1 && allDigits[0] in 1..9) allDigits[0] else null
    }

    internal fun convertProgrammeToMatch(
        prog: RawEpgProgramme,
        nowMs: Long,
        timeFormatter: SimpleDateFormat?
    ): SportMatch? {
        val rawCombined = listOf(prog.title, prog.subTitle, prog.desc)
            .filter { it.isNotBlank() }
            .joinToString(" | ")
        val lowerCombined = rawCombined.lowercase(Locale.US)

        val isExcludedProgram = NON_MATCH_PREFIX_OR_WORD.any { word ->
            prog.title.lowercase(Locale.US).startsWith(word) ||
                prog.title.lowercase(Locale.US).contains(" $word") ||
                lowerCombined.contains(word) && !hasMatchSeparator(prog.title)
        }
        if (isExcludedProgram) return null

        val (home, away) = extractTeams(prog.title, prog.subTitle, prog.desc) ?: return null
        val scores = extractScoreIfFinished(prog.title, prog.desc, nowMs >= prog.stopMs)

        val status = when {
            nowMs >= prog.stopMs -> MatchStatus.FINISHED
            nowMs in prog.startMs until prog.stopMs -> MatchStatus.LIVE
            prog.startMs - nowMs in 1L..20L * 60_000L -> MatchStatus.COMING_SOON
            else -> MatchStatus.NOT_STARTED
        }

        val localTime = runCatching {
            timeFormatter?.format(Date(prog.startMs)).orEmpty()
        }.getOrDefault("")

        val extractedLeague = listOf(prog.title, prog.subTitle)
            .firstNotNullOfOrNull { text ->
                val prefixed = LEAGUE_PREFIX_REGEX.find(text.trim())
                if (prefixed != null && hasMatchSeparator(prefixed.groupValues[1])) {
                    text.trim().substringBefore(':').substringBefore('|').trim()
                } else null
            }.orEmpty()

        return SportMatch(
            id = "bein_ar_${prog.channelNumber}_${prog.startMs}",
            externalMatchId = "bein_ch_${prog.channelNumber}",
            homeName = home,
            awayName = away,
            homeLogo = "",
            awayLogo = "",
            homeScore = scores?.first,
            awayScore = scores?.second,
            rawTimeText = localTime.ifBlank { "TBD" },
            startEpochMs = prog.startMs,
            localTimeText = localTime.ifBlank { "TBD" },
            status = status,
            watchUrl = "bein://channel/${prog.channelNumber}",
            stopEpochMs = prog.stopMs,
            beinChannelNumber = prog.channelNumber,
            channelLabel = "beIN SPORTS ${prog.channelNumber}",
            leagueName = extractedLeague
        )
    }

    internal fun extractTeams(title: String, subTitle: String, desc: String): Pair<String, String>? {
        val candidates = listOf(title, subTitle, desc).filter { it.isNotBlank() }
        for (raw in candidates) {
            var cleaned = raw.trim()
            cleaned = LIVE_TAG_REGEX.replace(cleaned, "")
            // If prefix looks like "الدوري الإنجليزي: أرسنال ضد تشيلسي", unwrap after ':'/'|'
            val prefixed = LEAGUE_PREFIX_REGEX.find(cleaned)
            if (prefixed != null && hasMatchSeparator(prefixed.groupValues[1])) {
                cleaned = prefixed.groupValues[1].trim()
            }
            cleaned = cleaned.replace(Regex("""\([^)]*\)"""), " ").trim()

            for (regex in TEAM_SPLIT_PATTERNS) {
                val parts = cleaned.split(regex, limit = 2)
                if (parts.size == 2) {
                    val left = cleanTeamPiece(parts[0])
                    val right = cleanTeamPiece(parts[1])
                    if (isValidTeamPiece(left) && isValidTeamPiece(right)) {
                        return left to right
                    }
                }
            }
        }
        return null
    }

    private fun hasMatchSeparator(text: String): Boolean {
        return TEAM_SPLIT_PATTERNS.any { it.containsMatchIn(text) }
    }

    private fun cleanTeamPiece(piece: String): String {
        return piece
            .substringBefore("|")
            .substringBefore("(")
            .replace(Regex("""\b\d{1,2}\s*[-:]\s*\d{1,2}\b"""), "")
            .replace(Regex("""^[:\-–—\s]+|[:\-–—\s]+$"""), "")
            .trim()
    }

    private fun isValidTeamPiece(name: String): Boolean {
        if (name.length < 2 || name.length > 46) return false
        if (name.all { it.isDigit() || !it.isLetterOrDigit() }) return false
        return true
    }

    private fun extractScoreIfFinished(
        title: String,
        desc: String,
        isEnded: Boolean
    ): Pair<String, String>? {
        if (!isEnded) return null
        val m = SCORE_REGEX.find(title) ?: SCORE_REGEX.find(desc) ?: return null
        return m.groupValues[1] to m.groupValues[2]
    }

    private suspend fun fetchDefaultLogoIndexIfNeeded(nowMs: Long): DefaultLogoIndex? {
        val current = cachedDefaultLogoIndex
        if (current != null &&
            current.fixtures.isNotEmpty() &&
            nowMs - current.fetchedAtMs in 0L..DEFAULT_LOGO_INDEX_TTL_MS
        ) {
            return current
        }
        val defaultMatches = kotlinx.coroutines.withTimeoutOrNull(4_500L) {
            MatchRepository.fetchTodayMatches().getOrNull()
        }
        if (defaultMatches.isNullOrEmpty()) return current
        val index = buildDefaultLogoIndex(defaultMatches, nowMs)
        cachedDefaultLogoIndex = index
        return index
    }

    internal fun buildDefaultLogoIndex(
        defaultMatches: List<SportMatch>,
        nowMs: Long = System.currentTimeMillis()
    ): DefaultLogoIndex {
        val fixtures = ArrayList<DefaultFixtureLogoEntry>(defaultMatches.size)
        val teamLogos = HashMap<String, String>(defaultMatches.size * 3)
        for (m in defaultMatches) {
            val hLogo = FootballTeamLogoResolver.sanitizeLogoUrl(m.homeLogo)
            val aLogo = FootballTeamLogoResolver.sanitizeLogoUrl(m.awayLogo)
            val hNorm = FootballTeamLogoResolver.normalizeTeamName(m.homeName)
            val aNorm = FootballTeamLogoResolver.normalizeTeamName(m.awayName)
            val hCan = canonicalTeamKey(hNorm)
            val aCan = canonicalTeamKey(aNorm)
            if (hNorm.isNotEmpty() && hLogo.isNotEmpty()) {
                teamLogos.putIfAbsent(hNorm, hLogo)
                val hNoAl = FootballTeamLogoResolver.stripArabicDefiniteArticle(hNorm)
                if (hNoAl.isNotEmpty()) teamLogos.putIfAbsent(hNoAl, hLogo)
                if (hCan.isNotEmpty()) teamLogos.putIfAbsent(hCan, hLogo)
            }
            if (aNorm.isNotEmpty() && aLogo.isNotEmpty()) {
                teamLogos.putIfAbsent(aNorm, aLogo)
                val aNoAl = FootballTeamLogoResolver.stripArabicDefiniteArticle(aNorm)
                if (aNoAl.isNotEmpty()) teamLogos.putIfAbsent(aNoAl, aLogo)
                if (aCan.isNotEmpty()) teamLogos.putIfAbsent(aCan, aLogo)
            }
            if ((hLogo.isNotEmpty() || aLogo.isNotEmpty()) && hNorm.isNotEmpty() && aNorm.isNotEmpty()) {
                fixtures.add(
                    DefaultFixtureLogoEntry(
                        homeNorm = hNorm,
                        awayNorm = aNorm,
                        homeCanonical = hCan,
                        awayCanonical = aCan,
                        homeLogo = hLogo,
                        awayLogo = aLogo
                    )
                )
            }
        }
        return DefaultLogoIndex(
            fetchedAtMs = nowMs,
            fixtures = fixtures,
            teamLogos = teamLogos
        )
    }

    internal fun canonicalTeamKey(normalizedName: String): String {
        if (normalizedName.isBlank()) return ""
        CANONICAL_TEAM_MAP[normalizedName]?.let { return it }
        val noAl = FootballTeamLogoResolver.stripArabicDefiniteArticle(normalizedName)
        CANONICAL_TEAM_MAP[noAl]?.let { return it }
        return normalizedName
    }

    private fun canonicalTeamsEquivalent(normA: String, canA: String, normB: String, canB: String): Boolean {
        if (normA.isEmpty() || normB.isEmpty()) return false
        if (normA == normB) return true
        if (canA.isNotEmpty() && canA == canB) return true
        val noAlA = FootballTeamLogoResolver.stripArabicDefiniteArticle(normA)
        val noAlB = FootballTeamLogoResolver.stripArabicDefiniteArticle(normB)
        return noAlA.isNotEmpty() && noAlA == noAlB
    }

    internal fun resolveLogosFromDefaultIndex(
        homeName: String,
        awayName: String,
        index: DefaultLogoIndex?
    ): Pair<String, String> {
        if (index == null) return "" to ""
        val hNorm = FootballTeamLogoResolver.normalizeTeamName(homeName)
        val aNorm = FootballTeamLogoResolver.normalizeTeamName(awayName)
        val hCan = canonicalTeamKey(hNorm)
        val aCan = canonicalTeamKey(aNorm)

        // 1. Exact/canonical fixture pair match against tvsiir.co (guarantees 100% disambiguated crests)
        for (fx in index.fixtures) {
            if (canonicalTeamsEquivalent(hNorm, hCan, fx.homeNorm, fx.homeCanonical) &&
                canonicalTeamsEquivalent(aNorm, aCan, fx.awayNorm, fx.awayCanonical)
            ) {
                return fx.homeLogo to fx.awayLogo
            }
            if (canonicalTeamsEquivalent(hNorm, hCan, fx.awayNorm, fx.awayCanonical) &&
                canonicalTeamsEquivalent(aNorm, aCan, fx.homeNorm, fx.homeCanonical)
            ) {
                return fx.awayLogo to fx.homeLogo
            }
        }

        // 2. Strict per-team lookup against tvsiir.co canonical logo index
        fun lookupSingleTeam(norm: String, can: String): String {
            if (norm.isEmpty()) return ""
            index.teamLogos[norm]?.let { return it }
            val noAl = FootballTeamLogoResolver.stripArabicDefiniteArticle(norm)
            if (noAl.isNotEmpty()) index.teamLogos[noAl]?.let { return it }
            if (can.isNotEmpty()) index.teamLogos[can]?.let { return it }
            return ""
        }
        return lookupSingleTeam(hNorm, hCan) to lookupSingleTeam(aNorm, aCan)
    }

    internal fun resolveLogosForMatch(
        match: SportMatch,
        @Suppress("UNUSED_PARAMETER") defaultIndex: DefaultLogoIndex? = null,
        @Suppress("UNUSED_PARAMETER") scoreboard: List<FootballTeamLogoResolver.ScoreboardFixture> = emptyList()
    ): Pair<String, String> {
        val ccHome = FootballLogosCcResolver.getCachedLogoUrl(match.homeName, match.awayName, match.leagueName)
            .ifBlank { FootballLogosCcResolver.resolveLogoUrlSync(logoClient, match.homeName, match.awayName, match.leagueName) }
        val ccAway = FootballLogosCcResolver.getCachedLogoUrl(match.awayName, match.homeName, match.leagueName)
            .ifBlank { FootballLogosCcResolver.resolveLogoUrlSync(logoClient, match.awayName, match.homeName, match.leagueName) }
        return ccHome to ccAway
    }

    private fun attachCachedWebLogosAndOrder(
        rawMatches: List<SportMatch>,
        nowMs: Long,
        scoreboard: List<FootballTeamLogoResolver.ScoreboardFixture> = emptyList()
    ): List<SportMatch> {
        if (rawMatches.isEmpty()) return emptyList()
        val mapped = rawMatches.map { match ->
            val fx = if (scoreboard.isNotEmpty()) {
                FootballTeamLogoResolver.matchScoreboardFixture(
                    homeRaw = match.homeName,
                    awayRaw = match.awayName,
                    scoreboard = scoreboard
                )
            } else null
            val cachedHome = FootballLogosCcResolver.getCachedLogoUrl(match.homeName, match.awayName, match.leagueName)
                .ifBlank { match.homeLogo.takeIf { FootballLogosCcResolver.isValidLogosCcPng(it) }.orEmpty() }
            val cachedAway = FootballLogosCcResolver.getCachedLogoUrl(match.awayName, match.homeName, match.leagueName)
                .ifBlank { match.awayLogo.takeIf { FootballLogosCcResolver.isValidLogosCcPng(it) }.orEmpty() }
            val finalHomeScore = match.homeScore ?: fx?.homeScore
            val finalAwayScore = match.awayScore ?: fx?.awayScore
            val updatedStatus = when {
                fx?.isCompleted == true && nowMs >= match.startEpochMs -> MatchStatus.FINISHED
                match.status == MatchStatus.FINISHED -> MatchStatus.FINISHED
                fx?.isLive == true -> MatchStatus.LIVE
                else -> match.status
            }
            match.copy(
                homeLogo = cachedHome,
                awayLogo = cachedAway,
                homeScore = finalHomeScore,
                awayScore = finalAwayScore,
                status = updatedStatus
            )
        }
        return orderMatches(mapped, nowMs)
    }

    private fun preloadMatchLogos(matches: List<SportMatch>) {
        val ctx = appContext ?: return
        runCatching {
            val loader = com.example.data.image.TvImageLoader.get(ctx)
            for (match in matches) {
                if (match.homeLogo.isNotBlank()) {
                    loader.preloadMatchTeamLogo(ctx, match.homeLogo)
                }
                if (match.awayLogo.isNotBlank()) {
                    loader.preloadMatchTeamLogo(ctx, match.awayLogo)
                }
            }
        }
    }

    private suspend fun enrichWithLogosAndOrder(
        rawMatches: List<SportMatch>,
        nowMs: Long,
        fetchScoreboard: Boolean,
        onProgressiveUpdate: (suspend (List<SportMatch>) -> Unit)? = null
    ): List<SportMatch> = coroutineScope {
        if (rawMatches.isEmpty()) return@coroutineScope emptyList()

        // Stage 1: emit live schedule immediately (0ms) with any cached Football-Logos.cc crests
        // and zero white-box opaque JPGs while missing logos resolve from Football-Logos.cc index.
        val initialOrdered = attachCachedWebLogosAndOrder(rawMatches, nowMs)
        preloadMatchLogos(initialOrdered)
        if (onProgressiveUpdate != null) {
            onProgressiveUpdate(initialOrdered)
        }

        val scoreboardDeferred = if (fetchScoreboard) {
            async {
                kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                    runCatching {
                        FootballTeamLogoResolver.getTodayScoreboard(logoClient, nowMs)
                    }.getOrDefault(emptyList())
                } ?: emptyList()
            }
        } else null

        val logoJob = async {
            runCatching {
                FootballLogosCcResolver.prefetchLogosForMatches(
                    client = logoClient,
                    matches = rawMatches,
                    nowMs = nowMs,
                    onBatchProgress = {
                        val updated = attachCachedWebLogosAndOrder(rawMatches, nowMs)
                        preloadMatchLogos(updated)
                        if (onProgressiveUpdate != null) {
                            onProgressiveUpdate(updated)
                        }
                    }
                )
            }
        }

        logoJob.await()
        val scoreboard = scoreboardDeferred?.await().orEmpty()
        val finalOrdered = attachCachedWebLogosAndOrder(rawMatches, nowMs, scoreboard)
        preloadMatchLogos(finalOrdered)
        if (onProgressiveUpdate != null) {
            onProgressiveUpdate(finalOrdered)
        }
        finalOrdered
    }

    private fun orderMatches(matches: List<SportMatch>, nowMs: Long): List<SportMatch> {
        return matches.sortedWith(
            compareBy<SportMatch> { m ->
                when {
                    m.isLiveNow(nowMs) -> 0
                    m.status != MatchStatus.FINISHED && !(m.stopEpochMs > m.startEpochMs && nowMs >= m.stopEpochMs) -> 1
                    else -> 2
                }
            }.thenBy { m ->
                if (m.status == MatchStatus.FINISHED) -m.startEpochMs else m.startEpochMs
            }.thenBy { it.beinChannelNumber }
        )
    }

    private fun readDiskMatchesCache(nowMs: Long): List<SportMatch> {
        val sp = schedulePrefs() ?: return emptyList()
        val expectedDay = buildDayCacheKey(nowMs)
        val savedDay = sp.getString(KEY_CACHE_DAY, null) ?: return emptyList()
        if (savedDay != expectedDay) return emptyList()
        val jsonRaw = sp.getString(KEY_CACHE_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(jsonRaw)
            val out = ArrayList<SportMatch>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val statusName = obj.optString("status", MatchStatus.NOT_STARTED.name)
                val status = runCatching { MatchStatus.valueOf(statusName) }.getOrDefault(MatchStatus.NOT_STARTED)
                out.add(
                    SportMatch(
                        id = obj.optString("id"),
                        externalMatchId = obj.optString("externalMatchId"),
                        homeName = obj.optString("homeName"),
                        awayName = obj.optString("awayName"),
                        homeLogo = obj.optString("homeLogo"),
                        awayLogo = obj.optString("awayLogo"),
                        homeScore = obj.optString("homeScore").takeIf { it.isNotEmpty() },
                        awayScore = obj.optString("awayScore").takeIf { it.isNotEmpty() },
                        rawTimeText = obj.optString("rawTimeText"),
                        startEpochMs = obj.optLong("startEpochMs", 0L),
                        localTimeText = obj.optString("localTimeText"),
                        status = status,
                        watchUrl = obj.optString("watchUrl"),
                        stopEpochMs = obj.optLong("stopEpochMs", 0L),
                        beinChannelNumber = obj.optInt("beinChannelNumber", 0),
                        channelLabel = obj.optString("channelLabel"),
                        leagueName = obj.optString("leagueName")
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writeDiskMatchesCache(nowMs: Long, matches: List<SportMatch>) {
        val sp = schedulePrefs() ?: return
        runCatching {
            val arr = JSONArray()
            for (m in matches) {
                arr.put(
                    JSONObject().apply {
                        put("id", m.id)
                        put("externalMatchId", m.externalMatchId)
                        put("homeName", m.homeName)
                        put("awayName", m.awayName)
                        put("homeLogo", m.homeLogo)
                        put("awayLogo", m.awayLogo)
                        put("homeScore", m.homeScore ?: "")
                        put("awayScore", m.awayScore ?: "")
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
                )
            }
            sp.edit()
                .putString(KEY_CACHE_DAY, buildDayCacheKey(nowMs))
                .putString(KEY_CACHE_JSON, arr.toString())
                .apply()
        }
    }

    private val CANONICAL_TEAM_MAP: Map<String, String> = buildMap {
        fun alias(canonicalKey: String, vararg names: String) {
            for (n in names) {
                val norm = FootballTeamLogoResolver.normalizeTeamName(n)
                if (norm.isNotEmpty()) put(norm, canonicalKey)
                val noAl = FootballTeamLogoResolver.stripArabicDefiniteArticle(norm)
                if (noAl.isNotEmpty()) putIfAbsent(noAl, canonicalKey)
            }
        }
        alias("real_madrid", "ريال مدريد", "الريال", "real madrid")
        alias("barcelona", "برشلونة", "برشلونه", "البرسا", "barcelona", "fc barcelona")
        alias("atletico_madrid", "أتلتيكو مدريد", "أتليتكو مدريد", "اتلتيكو مدريد", "اتليتكو مدريد", "atletico madrid")
        alias("athletic_bilbao", "أتلتيك بلباو", "أتليتك بلباو", "اتلتيك بلباو", "athletic bilbao", "athletic club")
        alias("sevilla", "إشبيلية", "اشبيلية", "sevilla")
        alias("man_city", "مانشستر سيتي", "مان سيتي", "السيتي", "manchester city", "man city")
        alias("man_utd", "مانشستر يونايتد", "مان يونايتد", "manchester united", "man united")
        alias("liverpool", "ليفربول", "liverpool")
        alias("arsenal", "أرسنال", "ارسنال", "الارسنال", "arsenal")
        alias("chelsea", "تشيلسي", "chelsea")
        alias("tottenham", "توتنهام", "توتنهام هوتسبير", "tottenham", "tottenham hotspur")
        alias("newcastle", "نيوكاسل", "نيوكاسل يونايتد", "newcastle", "newcastle united")
        alias("aston_villa", "أستون فيلا", "استون فيلا", "aston villa")
        alias("nottingham", "نوتنغهام فورست", "نوتنجهام فورست", "nottingham forest")
        alias("wolverhampton", "وولفرهامبتون", "ولفرهامبتون", "wolves", "wolverhampton")
        alias("bayern", "بايرن ميونخ", "بايرن ميونيخ", "البايرن", "bayern munich")
        alias("dortmund", "بروسيا دورتموند", "بوروسيا دورتموند", "دورتموند", "borussia dortmund")
        alias("leverkusen", "باير ليفركوزن", "بايرن ليفركوزن", "ليفركوزن", "bayer leverkusen")
        alias("rb_leipzig", "لايبزيغ", "لايبزيج", "ار بي لايبزيج", "rb leipzig")
        alias("psg", "باريس سان جيرمان", "باريس سانجيرمان", "بي اس جي", "paris saint germain", "psg")
        alias("inter_milan", "إنتر ميلان", "انتر ميلان", "انتر ميلانو", "إنتر ميلانو", "إنتر", "انتر", "inter milan", "inter")
        alias("inter_miami", "إنتر ميامي", "انتر ميامي", "inter miami")
        alias("ac_milan", "ميلان", "إي سي ميلان", "اي سي ميلان", "الميلان", "ac milan", "milan")
        alias("juventus", "يوفنتوس", "يوفي", "juventus")
        alias("napoli", "نابولي", "napoli")
        alias("roma", "روما", "إي إس روما", "اي اس روما", "roma", "as roma")
        alias("sporting_cp", "سبورتينغ لشبونة", "سبورتنج لشبونة", "sporting cp", "sporting lisbon")
        alias("galatasaray", "غلطة سراي", "جالطة سراي", "جالاطا سراي", "galatasaray")
        alias("fenerbahce", "فنربخشة", "فنربخشه", "فنار بخشه", "fenerbahce")
        alias("besiktas", "بشكتاش", "بشيكتاش", "besiktas")
        alias("ahly_eg", "الأهلي", "الاهلي", "الأهلي المصري", "الاهلي المصري", "al ahly")
        alias("ahly_sa", "الأهلي السعودي", "الاهلي السعودي", "أهلي جدة", "اهلي جدة", "al ahli saudi")
        alias("ittihad_sa", "الاتحاد", "الاتحاد السعودي", "اتحاد جدة", "al ittihad")
        alias("hilal_sa", "الهلال", "الهلال السعودي", "al hilal")
        alias("nassr_sa", "النصر", "النصر السعودي", "al nassr")
        alias("zamalek", "الزمالك", "zamalek")
        alias("egypt", "مصر", "منتخب مصر", "egypt")
        alias("ivory_coast", "كوت ديفوار", "ساحل العاج", "ivory coast", "cote divoire")
        alias("morocco", "المغرب", "منتخب المغرب", "morocco")
        alias("algeria", "الجزائر", "منتخب الجزائر", "algeria")
        alias("tunisia", "تونس", "منتخب تونس", "tunisia")
        alias("saudi_arabia", "السعودية", "السعوديه", "منتخب السعودية", "saudi arabia")
        alias("benfica", "بنفيكا", "benfica", "sl benfica")
        alias("porto", "بورتو", "porto", "fc porto")
        alias("ajax", "أياكس", "اياكس", "ajax", "afc ajax")
        alias("psv", "أيندهوفن", "ايندهوفن", "psv", "psv eindhoven")
        alias("feyenoord", "فينورد", "فاينورد", "feyenoord")
        alias("celtic", "سيلتك", "سلتيك", "celtic")
        alias("rangers", "رينجرز", "rangers")
        alias("atalanta", "أتالانتا", "اتالانتا", "atalanta")
        alias("lazio", "لاتسيو", "lazio", "ss lazio")
        alias("fiorentina", "فيورنتينا", "fiorentina")
        alias("bologna", "بولونيا", "bologna")
        alias("monaco", "موناكو", "monaco", "as monaco")
        alias("marseille", "مارسيليا", "مرسيليا", "أولمبيك مارسيليا", "marseille")
        alias("lyon", "ليون", "أولمبيك ليون", "lyon", "olympique lyonnais")
        alias("lille", "ليل", "lille", "losc")
        alias("villarreal", "فياريال", "villarreal")
        alias("real_sociedad", "ريال سوسيداد", "real sociedad")
        alias("real_betis", "ريال بيتيس", "بيتيس", "real betis", "betis")
        alias("valencia", "فالنسيا", "valencia")
        alias("girona", "جيرونا", "girona")
        alias("stuttgart", "شتوتغارت", "شتوتجارت", "stuttgart", "vfb stuttgart")
        alias("frankfurt", "آينتراخت فرانكفورت", "فرانكفورت", "eintracht frankfurt")
    }

    /**
     * Secondary Arabic fallback: scrapes public beIN official Arabic today's schedule page if XMLTV
     * servers are temporarily down. Returns empty cleanly if HTML structure isn't match-populated.
     */
    private fun fetchBeinWebFallbackMatches(
        nowMs: Long,
        dayStartMs: Long,
        dayEndMs: Long
    ): List<SportMatch> {
        val urls = listOf(
            "https://www.bein.com/ar/todays-schedule/",
            "https://www.bein.com/ar/epg/"
        )
        for (url in urls) {
            val html = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
                    .header("Accept-Language", "ar,en-US;q=0.7")
                    .build()
                epgClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
            }.getOrDefault("")
            if (html.isBlank()) continue

            val parsed = parseBeinArabicHtmlSchedule(html, nowMs, dayStartMs)
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    private fun parseBeinArabicHtmlSchedule(
        html: String,
        nowMs: Long,
        dayStartMs: Long
    ): List<SportMatch> {
        val itemRegex = Regex(
            """beIN\s*SPORTS\s*(?:HD\s*)?([1-9])(?![0-9]).{0,220}?(\d{1,2}:\d{2}).{0,180}?([^\n<>]{4,80}?(?:\s+(?:ضد|أمام|vs|x)\s+|[-–×])[^\n<>]{4,80})""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val out = ArrayList<SportMatch>()
        val seen = HashSet<String>()
        val timeFmt = localTimeFmt.get()
        for (m in itemRegex.findAll(html)) {
            val ch = m.groupValues[1].toIntOrNull() ?: continue
            val hhmm = m.groupValues[2].trim()
            val titleRaw = m.groupValues[3].replace(Regex("<[^>]*>"), "").trim()
            val teams = extractTeams(titleRaw, "", "") ?: continue
            val startMs = parseTodayClockMs(hhmm, dayStartMs)
            if (startMs <= 0L) continue
            val stopMs = startMs + 115L * 60_000L
            val status = when {
                nowMs >= stopMs -> MatchStatus.FINISHED
                nowMs in startMs until stopMs -> MatchStatus.LIVE
                else -> MatchStatus.NOT_STARTED
            }
            val localTime = runCatching { timeFmt?.format(Date(startMs)).orEmpty() }.getOrDefault(hhmm)
            val id = "bein_ar_web_${ch}_$startMs"
            if (seen.add(id)) {
                out.add(
                    SportMatch(
                        id = id,
                        externalMatchId = "bein_ch_$ch",
                        homeName = teams.first,
                        awayName = teams.second,
                        homeLogo = "",
                        awayLogo = "",
                        rawTimeText = localTime,
                        startEpochMs = startMs,
                        localTimeText = localTime,
                        status = status,
                        watchUrl = "bein://channel/$ch",
                        stopEpochMs = stopMs,
                        beinChannelNumber = ch,
                        channelLabel = "beIN SPORTS $ch"
                    )
                )
            }
        }
        return out
    }

    internal fun parseXmltvEpochMs(raw: String): Long {
        val clean = raw.trim()
        if (clean.isEmpty()) return 0L
        xmltvOffsetFmts.get()?.forEach { fmt ->
            runCatching { fmt.parse(clean) }.getOrNull()?.let { return it.time }
        }
        val compact = clean.substringBefore(' ').trim()
        if (compact.length >= 14) {
            runCatching { xmltvNoOffsetFmt.get()?.parse(compact.substring(0, 14)) }
                .getOrNull()?.let { return it.time }
        }
        return 0L
    }

    private fun parseTodayClockMs(hhmm: String, dayStartMs: Long): Long {
        val parts = hhmm.split(':')
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return 0L
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return 0L
        if (h !in 0..23 || m !in 0..59) return 0L
        val cal = Calendar.getInstance().apply {
            timeInMillis = dayStartMs
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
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
        cal.add(Calendar.DAY_OF_MONTH, 1)
        val end = cal.timeInMillis
        return start to end
    }

    private fun overlapsDayWindow(startMs: Long, stopMs: Long, dayStartMs: Long, dayEndMs: Long): Boolean {
        val paddedStart = dayStartMs - 60L * 60_000L
        val paddedEnd = dayEndMs + 3L * 60L * 60_000L
        return stopMs > dayStartMs && startMs < paddedEnd && stopMs > paddedStart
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
}
