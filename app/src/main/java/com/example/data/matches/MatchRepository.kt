package com.example.data.matches

import android.net.Uri
import android.util.Base64
import com.example.data.network.NetworkClients
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Lightweight parser & stream resolver for Today's Matches (`fabor-tv.to/fabor5/` provider).
 * Designed for zero background activity and minimal memory footprint on 1GB armv7a devices:
 * - Only fetches when user enters/re-enters or when an upcoming match refresh window arrives.
 * - Cancels in-flight OkHttp Calls immediately when coroutine is cancelled.
 * - ThreadLocal date formatters prevent repeated allocation during HTML parsing.
 */
object MatchRepository {
    const val BASE_URL = "https://fabor-tv.to/fabor5/"
    const val BASE_ORIGIN = "https://fabor-tv.to/"
    const val BOARD_API_URL = "https://siretv.net/api/board"
    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    fun getHttpClient(): OkHttpClient = NetworkClients.matchClient

    suspend fun fetchTodayMatches(): Result<List<SportMatch>> = withContext(Dispatchers.IO) {
        runCatching {
            val html = fetchHtml(BASE_URL, BASE_ORIGIN)
            val matches = MatchHtmlParser.parseTodayMatches(html)
            TeamLogoMatcher.recordLogos(matches)
            matches
        }
    }

    suspend fun resolveMatchStreams(
        watchUrl: String,
        externalMatchId: String = "",
        matchCardId: String = ""
    ): MatchStreamResult = withContext(Dispatchers.IO) {
        MatchStreamResolver.resolveWithFinalUrl(
            watchUrl = watchUrl,
            externalMatchId = externalMatchId,
            matchCardId = matchCardId,
            pageFetcher = { url, referer -> fetchPage(url, referer) }
        )
    }

    /**
     * Lightweight background probe that inspects each HLS server's master playlist (max 64 KB)
     * and pairs adaptive entries ("Server 1") with their highest-quality fixed variant ("Server 1 HD").
     */
    suspend fun expandServersWithHdVariants(servers: List<MatchServer>): List<MatchServer> =
        withContext(Dispatchers.IO) {
            HlsMasterPlaylistParser.expandServersWithHdVariants(servers) { url, referer, origin ->
                fetchPlaylistHead(url, referer, origin)
            }
        }

    // 1 minute before kickoff and 1 hour 45 minutes after kickoff
    internal const val PRE_KICKOFF_REFRESH_OFFSET_MS = 60_000L
    internal const val POST_KICKOFF_REFRESH_OFFSET_MS = 105L * 60_000L

    /**
     * Computes milliseconds until the next match refresh moment across ALL matches:
     * - 1 minute before kickoff (`kickoff - 60_000L`)
     * - 1 hour 45 minutes after kickoff (`kickoff + 105 * 60_000L`)
     * Never clears daily cached logos. Returns null when no upcoming refresh boundary remains.
     */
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
        // Small buffer past the boundary prevents re-triggering the same target due to clock jitter.
        return ((nextWakeMs - nowMs) + 250L).coerceAtLeast(1_000L)
    }

    /**
     * Preserves previously known kickoff timestamps when `siretv.net` moves a match into
     * `<section class="comp live-strip">` and omits `data-kickoff`, so its +1h45m refresh still fires.
     */
    internal fun preserveKnownKickoffTimes(
        freshMatches: List<SportMatch>,
        previousMatches: List<SportMatch>
    ): List<SportMatch> {
        if (freshMatches.isEmpty() || previousMatches.isEmpty()) return freshMatches
        val knownById = HashMap<String, SportMatch>(previousMatches.size)
        for (prev in previousMatches) {
            if (prev.id.isNotBlank() && prev.startEpochMs > 0L) {
                knownById[prev.id] = prev
            }
        }
        if (knownById.isEmpty()) return freshMatches
        return freshMatches.map { fresh ->
            if (fresh.startEpochMs > 0L) {
                fresh
            } else {
                val prev = knownById[fresh.id]
                if (prev != null && prev.startEpochMs > 0L) {
                    fresh.copy(
                        startEpochMs = prev.startEpochMs,
                        localTimeText = fresh.localTimeText.ifBlank { prev.localTimeText }
                            .let { if (it == "TBD" && prev.localTimeText.isNotBlank()) prev.localTimeText else it }
                    )
                } else {
                    fresh
                }
            }
        }
    }

    internal fun optNullableString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.opt(key) ?: return null
        if (v === JSONObject.NULL) return null
        return v.toString().takeIf { it.isNotBlank() }
    }

    internal fun sportMatchesFromJsonArray(arr: JSONArray?): List<SportMatch> {
        if (arr == null || arr.length() == 0) return emptyList()
        val list = ArrayList<SportMatch>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val statusStr = o.optString("status", "NOT_STARTED")
            val status = runCatching { MatchStatus.valueOf(statusStr) }.getOrDefault(MatchStatus.NOT_STARTED)
            list.add(
                SportMatch(
                    id = o.optString("id"),
                    externalMatchId = o.optString("externalMatchId"),
                    homeName = o.optString("homeName"),
                    awayName = o.optString("awayName"),
                    homeLogo = o.optString("homeLogo"),
                    awayLogo = o.optString("awayLogo"),
                    homeScore = optNullableString(o, "homeScore"),
                    awayScore = optNullableString(o, "awayScore"),
                    rawTimeText = o.optString("rawTimeText"),
                    startEpochMs = o.optLong("startEpochMs", 0L),
                    localTimeText = o.optString("localTimeText"),
                    status = status,
                    watchUrl = o.optString("watchUrl"),
                    stopEpochMs = o.optLong("stopEpochMs", 0L),
                    beinChannelNumber = o.optInt("beinChannelNumber", 0),
                    channelLabel = o.optString("channelLabel"),
                    leagueName = o.optString("leagueName")
                )
            )
        }
        return list
    }

    private fun matchStreamResultFromJson(root: JSONObject): MatchStreamResult {
        val serversArr = root.optJSONArray("servers")
        val servers = ArrayList<MatchServer>(serversArr?.length() ?: 0)
        if (serversArr != null) {
            for (i in 0 until serversArr.length()) {
                val s = serversArr.optJSONObject(i) ?: continue
                val fbArr = s.optJSONArray("fallbackUrls")
                val fallbacks = ArrayList<String>(fbArr?.length() ?: 0)
                if (fbArr != null) {
                    for (j in 0 until fbArr.length()) {
                        val u = fbArr.optString(j).trim()
                        if (u.isNotEmpty()) fallbacks.add(u)
                    }
                }
                servers.add(
                    MatchServer(
                        name = s.optString("name", "Server ${i + 1}"),
                        streamUrl = s.optString("streamUrl"),
                        fallbackUrls = fallbacks,
                        referer = s.optString("referer"),
                        origin = s.optString("origin"),
                        isHls = s.optBoolean("isHls", true)
                    )
                )
            }
        }
        return MatchStreamResult(
            servers = servers,
            watchUrl = root.optString("watchUrl"),
            errorMessage = optNullableString(root, "errorMessage")
        )
    }

    internal data class FetchedPage(val finalUrl: String, val body: String)

    private suspend fun fetchHtml(url: String, referer: String): String =
        fetchPage(url, referer).body

    private suspend fun fetchPage(url: String, referer: String): FetchedPage {
        val request = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Cache-Control", "no-cache, no-store, max-age=0")
            .header("Pragma", "no-cache")
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Referer", referer)
            .header("Accept", "text/html,application/xhtml+xml,application/json,*/*;q=0.9")
            .header("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
            .build()

        return awaitCallPage(NetworkClients.matchClient.newCall(request))
    }

    private suspend fun fetchPlaylistHead(url: String, referer: String, origin: String): String? {
        val requestBuilder = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Accept", "application/vnd.apple.mpegurl,application/x-mpegURL,text/plain,*/*")
        if (referer.isNotBlank()) requestBuilder.header("Referer", referer)
        if (origin.isNotBlank()) requestBuilder.header("Origin", origin)

        return awaitCallBoundedText(
            NetworkClients.matchClient.newCall(requestBuilder.build()),
            HlsMasterPlaylistParser.MAX_PLAYLIST_BYTES
        )
    }

    private suspend fun awaitCallBoundedText(call: Call, maxBytes: Int): String? =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            val stream = resp.body?.byteStream()
                            if (stream == null) {
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            val buf = ByteArray(4096)
                            val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 8192))
                            var total = 0
                            while (total < maxBytes) {
                                val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                total += read
                            }
                            if (cont.isActive) cont.resume(out.toString(Charsets.UTF_8.name()))
                        }
                    } catch (_: Throwable) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            })
        }

    private suspend fun awaitCallPage(call: Call): FetchedPage =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                if (cont.isActive) {
                                    cont.resumeWithException(IOException("HTTP ${resp.code}"))
                                }
                                return
                            }
                            val finalUrl = resp.request.url.toString()
                            val text = resp.body?.string().orEmpty()
                            if (cont.isActive) {
                                cont.resume(FetchedPage(finalUrl = finalUrl, body = text))
                            }
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) {
                            cont.resumeWithException(t)
                        }
                    }
                }
            })
        }
}

object MatchHtmlParser {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val HTML_TAG_REGEX = Regex("<[^>]*>")
    private val MATCH_HEADER_REGEX = Regex("""<div class="AY_Match([^"]*)"([^>]*)>""")
    private val ATTR_ID_REGEX = Regex("""id="([^"]+)"""")
    private val ATTR_DATA_START_REGEX = Regex("""data-start="([^"]+)"""")
    private val TM1_BLOCK_REGEX =
        Regex("""<div class=['"]MT_Team TM1['"]>(.*?)<div class=["']MT_Data["']>""", RegexOption.DOT_MATCHES_ALL)
    private val TM2_BLOCK_REGEX =
        Regex(
            """<div class=['"]MT_Team TM2['"]>(.*?)(?:<div class=["']MT_Info["']|<a\s+href=)""",
            RegexOption.DOT_MATCHES_ALL
        )
    private val DATA_BLOCK_REGEX =
        Regex("""<div class=["']MT_Data["']>(.*?)<div class=['"]MT_Team TM2['"]>""", RegexOption.DOT_MATCHES_ALL)
    private val MT_STAT_REGEX =
        Regex("""<div class=['"]MT_Stat['"]>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
    private val RS_GOALS_REGEX =
        Regex("""<span class=["'][^"']*\bRS-goals\b[^"']*["']>(.*?)</span>""", RegexOption.DOT_MATCHES_ALL)
    private val IMG_SRC_OR_DATA_SRC_REGEX =
        Regex("""<img[^>]+?(?:data-src|src)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val IMG_DATA_SRC_ONLY_REGEX =
        Regex("""<img[^>]+?data-src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val IMG_SRC_ONLY_REGEX =
        Regex("""<img[^>]+?src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val TEAM_NAME_REGEX =
        Regex("""<div class=['"]TM_Name['"]>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
    private val TIME_DATA_START_REGEX =
        Regex("""<span class=['"]MT_Time['"][^>]*data-start=["']([^"']+)["']""")
    private val TIME_TEXT_REGEX =
        Regex("""<span class=['"]MT_Time['"][^>]*>(.*?)</span>""", RegexOption.DOT_MATCHES_ALL)
    private val WATCH_HREF_REGEX =
        Regex("""<a\s+href=["']([^"']+)["']([^>]*)>\s*<div class=['"]MT_Mask['"]>""", RegexOption.DOT_MATCHES_ALL)
    private val QUERY_MATCH_ID_REGEX = Regex("""[?&](?:m|match)=(\d+)""")
    private val PATH_MATCH_ID_REGEX = Regex("""/(\d+)/?(?:\?.*)?$""")

    private val INPUT_DATE_PATTERNS = arrayOf(
        "yyyy-MM-dd HH:mmXXX",
        "yyyy-MM-dd HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd HH:mmZ"
    )

    private val localTimeFormatter = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat {
            return SimpleDateFormat("HH:mm", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
        }
    }

    private val raw12HourFormatters = object : ThreadLocal<List<SimpleDateFormat>>() {
        override fun initialValue(): List<SimpleDateFormat> {
            return listOf("h:mm a", "hh:mm a", "h:mma", "hh:mma", "H:mm").map { pattern ->
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = TimeZone.getDefault()
                }
            }
        }
    }

    private val inputFormatters = object : ThreadLocal<List<SimpleDateFormat>>() {
        override fun initialValue(): List<SimpleDateFormat> {
            return INPUT_DATE_PATTERNS.map { pattern ->
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = true
                    if (pattern.endsWith("'Z'")) {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }
                }
            }
        }
    }

    private val SIRE_SECTION_REGEX =
        Regex("""<section\s+class="comp(?:\s+[^"]*)?"[^>]*>(.*?)</section>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_LEAGUE_NAME_REGEX =
        Regex("""<h2\s+class="comp-head"[^>]*>.*?<a[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_CARD_REGEX =
        Regex("""<a\s+class="card([^"]*)"([^>]*)>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_HREF_REGEX = Regex("""href=["']([^"']+)["']""")
    private val SIRE_MID_REGEX = Regex("""data-mid=["']([^"']+)["']""")
    private val SIRE_HOME_SIDE_REGEX =
        Regex("""<div\s+class="side\s+home"[^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_AWAY_SIDE_REGEX =
        Regex("""<div\s+class="side\s+away"[^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_TNAME_REGEX =
        Regex("""<span\s+class="tname"[^>]*>(.*?)</span>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_KICK_REGEX =
        Regex("""<b\s+class="kick"[^>]*data-kickoff=["']([^"']+)["'][^>]*>(.*?)</b>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_SCORE_REGEX =
        Regex("""<(?:b|span)\s+class="score"[^>]*>(.*?)</(?:b|span)>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_PILL_REGEX =
        Regex("""<span\s+class="pill([^"]*)"[^>]*>(.*?)</span>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_CHANNEL_REGEX =
        Regex("""<span\s+class="mi\s+ch"[^>]*>(.*?)</span>""", RegexOption.DOT_MATCHES_ALL)
    private val SIRE_SCORE_SPLIT_REGEX = Regex("""(\d+)\s*[-–:]\s*(\d+)""")

    fun parseTodayMatches(html: String): List<SportMatch> {
        if (html.isBlank()) return emptyList()

        // 1. Primary: AY_Match markup (fabor-tv.to/fabor5/ provider)
        val parts = html.split("<div class=\"AY_Match")
        if (parts.size > 1) {
            val matches = ArrayList<SportMatch>(parts.size - 1)
            val seenIds = HashSet<String>(parts.size)
            for (i in 1 until parts.size) {
                val block = "<div class=\"AY_Match" + parts[i].substringBefore("<div class=\"AYa")
                val match = parseMatchBlock(block, i) ?: continue
                if (seenIds.add(match.id)) {
                    matches.add(match)
                }
            }
            if (matches.isNotEmpty()) {
                return matches
            }
        }

        // 2. Fallback: siretv.net card markup (<section class="comp"> / <a class="card ...">)
        if (html.contains("class=\"card ") || html.contains("data-kickoff=") || html.contains("data-mid=")) {
            val sireMatches = parseSireTvMatches(html)
            if (sireMatches.isNotEmpty()) {
                return sireMatches
            }
        }
        return emptyList()
    }

    internal fun parseSireTvMatches(html: String): List<SportMatch> {
        val matches = ArrayList<SportMatch>()
        val seenIds = HashSet<String>()

        fun parseCardMatch(
            cardClassRaw: String,
            cardAttrs: String,
            cardBody: String,
            leagueName: String,
            idx: Int
        ): SportMatch? {
            val classes = cardClassRaw.trim().lowercase(Locale.US)
                .split(WHITESPACE_REGEX)
                .filterTo(HashSet()) { it.isNotEmpty() }

            var watchUrl = SIRE_HREF_REGEX.find(cardAttrs)?.groupValues?.get(1).orEmpty().trim()
            if (watchUrl.isNotEmpty() && !watchUrl.startsWith("http", ignoreCase = true)) {
                watchUrl = "https://siretv.net/" + watchUrl.trimStart('/')
            }
            val mid = SIRE_MID_REGEX.find(cardAttrs)?.groupValues?.get(1).orEmpty().trim()

            val homeBlock = SIRE_HOME_SIDE_REGEX.find(cardBody)?.groupValues?.get(1).orEmpty()
            val homeLogo = extractLogoUrl(homeBlock)
            val homeName = cleanHtmlText(SIRE_TNAME_REGEX.find(homeBlock)?.groupValues?.get(1).orEmpty())

            val awayBlock = SIRE_AWAY_SIDE_REGEX.find(cardBody)?.groupValues?.get(1).orEmpty()
            val awayLogo = extractLogoUrl(awayBlock)
            val awayName = cleanHtmlText(SIRE_TNAME_REGEX.find(awayBlock)?.groupValues?.get(1).orEmpty())

            if (homeName.isBlank() && awayName.isBlank()) return null

            val kickMatch = SIRE_KICK_REGEX.find(cardBody)
            val kickoffIso = kickMatch?.groupValues?.get(1).orEmpty().trim()
            val rawKickText = cleanHtmlText(kickMatch?.groupValues?.get(2).orEmpty())

            val scoreRaw = cleanHtmlText(SIRE_SCORE_REGEX.find(cardBody)?.groupValues?.get(1).orEmpty())
            val scorePair = SIRE_SCORE_SPLIT_REGEX.find(scoreRaw)
            val homeScore = scorePair?.groupValues?.get(1)
            val awayScore = scorePair?.groupValues?.get(2)

            val pillMatch = SIRE_PILL_REGEX.find(cardBody)
            val pillClass = pillMatch?.groupValues?.get(1).orEmpty().lowercase(Locale.US)
            val pillText = cleanHtmlText(pillMatch?.groupValues?.get(2).orEmpty())

            val status = when {
                "live" in classes || pillClass.contains("live") ||
                    pillText.contains("مباشر") || pillText.contains("جاري") ||
                    pillText.contains("الشوط") || pillText.contains("'") -> MatchStatus.LIVE
                "ended" in classes || pillClass.contains("ended") ||
                    pillText.contains("انتهت") || pillText.equals("FT", ignoreCase = true) ||
                    pillText.contains("ملغاة") -> MatchStatus.FINISHED
                "soon" in classes || pillClass.contains("soon") ||
                    pillText.contains("لم تبدأ") -> MatchStatus.NOT_STARTED
                "off" in classes || pillClass.contains("off") -> MatchStatus.COMING_SOON
                else -> MatchStatus.NOT_STARTED
            }

            val channelLabel = cleanHtmlText(SIRE_CHANNEL_REGEX.find(cardBody)?.groupValues?.get(1).orEmpty())
            val startEpochMs = parseIsoEpochMs(kickoffIso)
            val localTime = if (startEpochMs > 0L) {
                formatLocalTime(startEpochMs)
            } else {
                formatRawTime24Hour(rawKickText).ifBlank { "TBD" }
            }
            val urlMatchId = extractExternalMatchId(watchUrl).orEmpty()
            // Live stream links carry the real player match id in `?m=<id>` while `data-mid` is the board card id.
            val externalId = urlMatchId.ifBlank { mid }
            val stableId = mid.ifBlank { externalId.ifBlank { "sire_${idx}_${watchUrl.hashCode()}" } }

            return SportMatch(
                id = stableId,
                externalMatchId = externalId,
                homeName = homeName,
                awayName = awayName,
                homeLogo = homeLogo,
                awayLogo = awayLogo,
                homeScore = homeScore,
                awayScore = awayScore,
                rawTimeText = rawKickText.ifBlank { pillText },
                startEpochMs = startEpochMs,
                localTimeText = localTime,
                status = status,
                watchUrl = watchUrl.ifBlank { MatchRepository.BASE_URL },
                channelLabel = channelLabel,
                leagueName = leagueName
            )
        }

        val sections = SIRE_SECTION_REGEX.findAll(html).toList()
        var idx = 0
        if (sections.isNotEmpty()) {
            for (sec in sections) {
                val secHtml = sec.groupValues[1]
                val leagueName = cleanHtmlText(SIRE_LEAGUE_NAME_REGEX.find(secHtml)?.groupValues?.get(1).orEmpty())
                for (card in SIRE_CARD_REGEX.findAll(secHtml)) {
                    idx++
                    val m = parseCardMatch(
                        cardClassRaw = card.groupValues[1],
                        cardAttrs = card.groupValues[2],
                        cardBody = card.groupValues[3],
                        leagueName = leagueName,
                        idx = idx
                    ) ?: continue
                    if (seenIds.add(m.id)) {
                        matches.add(m)
                    }
                }
            }
        }
        if (matches.isEmpty()) {
            for (card in SIRE_CARD_REGEX.findAll(html)) {
                idx++
                val m = parseCardMatch(
                    cardClassRaw = card.groupValues[1],
                    cardAttrs = card.groupValues[2],
                    cardBody = card.groupValues[3],
                    leagueName = "",
                    idx = idx
                ) ?: continue
                if (seenIds.add(m.id)) {
                    matches.add(m)
                }
            }
        }
        return matches
    }

    private fun parseMatchBlock(block: String, indexFallback: Int): SportMatch? {
        val headerMatch = MATCH_HEADER_REGEX.find(block)
        val classStr = headerMatch?.groupValues?.get(1).orEmpty().lowercase(Locale.US)
        val classes = classStr.trim()
            .split(WHITESPACE_REGEX)
            .filterTo(HashSet()) { it.isNotEmpty() }
        val attrStr = headerMatch?.groupValues?.get(2).orEmpty()

        val idAttr = ATTR_ID_REGEX.find(attrStr)?.groupValues?.get(1).orEmpty()
        val blockStartAttr = ATTR_DATA_START_REGEX.find(attrStr)?.groupValues?.get(1).orEmpty()

        val tm1Html = TM1_BLOCK_REGEX.find(block)?.groupValues?.get(1).orEmpty()
        val homeLogo = extractLogoUrl(tm1Html)
        val homeName = cleanHtmlText(TEAM_NAME_REGEX.find(tm1Html)?.groupValues?.get(1).orEmpty())

        val tm2Html = TM2_BLOCK_REGEX.find(block)?.groupValues?.get(1).orEmpty()
        val awayLogo = extractLogoUrl(tm2Html)
        val awayName = cleanHtmlText(TEAM_NAME_REGEX.find(tm2Html)?.groupValues?.get(1).orEmpty())

        val dataHtml = DATA_BLOCK_REGEX.find(block)?.groupValues?.get(1).orEmpty()
        val rawStat = cleanHtmlText(MT_STAT_REGEX.find(dataHtml)?.groupValues?.get(1).orEmpty())
        val goals = RS_GOALS_REGEX.findAll(dataHtml)
            .map { cleanHtmlText(it.groupValues[1]) }
            .toList()
        val homeScore = goals.getOrNull(0)?.takeIf { it.isNotBlank() && it != "-" }
        val awayScore = goals.getOrNull(1)?.takeIf { it.isNotBlank() && it != "-" }
        val startIso = TIME_DATA_START_REGEX.find(dataHtml)?.groupValues?.get(1)
            ?.ifBlank { null }
            ?: blockStartAttr
        val rawTimeText = cleanHtmlText(TIME_TEXT_REGEX.find(dataHtml)?.groupValues?.get(1).orEmpty())

        // Exact CSS class token matching prevents "not-started" from matching "started".
        // Check FINISHED and LIVE before NOT_STARTED so live cards always render red & playable.
        val status = when {
            "finished" in classes || "ended" in classes ||
                rawStat.contains("انتهت") || rawStat.equals("FT", ignoreCase = true) ||
                rawStat.contains("ملغاة") -> MatchStatus.FINISHED
            "live" in classes || "started" in classes || "match-break" in classes ||
                rawStat.contains("مباشر") || rawStat.contains("جاري") ||
                rawStat.contains("الشوط") -> MatchStatus.LIVE
            "not-started" in classes || "not_started" in classes ||
                rawStat.contains("لم تبدأ") -> MatchStatus.NOT_STARTED
            "comming-soon" in classes || "coming-soon" in classes ||
                rawStat.contains("قريباً") || rawStat.contains("قريبا") -> MatchStatus.COMING_SOON
            else -> MatchStatus.NOT_STARTED
        }

        val hrefMatch = WATCH_HREF_REGEX.find(block)
        var watchUrl = hrefMatch?.groupValues?.get(1).orEmpty().trim()
        if (watchUrl.isNotEmpty() && !watchUrl.startsWith("http", ignoreCase = true)) {
            watchUrl = MatchRepository.BASE_ORIGIN.trimEnd('/') + "/" + watchUrl.trimStart('/')
        }

        // Skip invalid cards that have neither watch URL nor team logos
        if (watchUrl.isBlank() || (homeLogo.isBlank() && awayLogo.isBlank() && homeName.isBlank())) {
            return null
        }

        val externalId = extractExternalMatchId(watchUrl).orEmpty()
        val stableId = idAttr.ifBlank { externalId.ifBlank { "match_${indexFallback}_${watchUrl.hashCode()}" } }
        val startEpochMs = parseIsoEpochMs(startIso)
        val localTime = if (startEpochMs > 0L) {
            formatLocalTime(startEpochMs)
        } else {
            formatRawTime24Hour(rawTimeText).ifBlank { "TBD" }
        }

        return SportMatch(
            id = stableId,
            externalMatchId = externalId,
            homeName = homeName,
            awayName = awayName,
            homeLogo = homeLogo,
            awayLogo = awayLogo,
            homeScore = homeScore,
            awayScore = awayScore,
            rawTimeText = rawTimeText,
            startEpochMs = startEpochMs,
            localTimeText = localTime,
            status = status,
            watchUrl = watchUrl
        )
    }

    fun extractExternalMatchId(url: String): String? {
        if (url.isBlank()) return null
        QUERY_MATCH_ID_REGEX.find(url)?.let { return it.groupValues[1] }
        PATH_MATCH_ID_REGEX.find(url)?.let { return it.groupValues[1] }
        return null
    }

    private fun extractLogoUrl(teamHtml: String): String {
        if (teamHtml.isBlank()) return ""
        val dataSrc = IMG_DATA_SRC_ONLY_REGEX.find(teamHtml)?.groupValues?.get(1)?.trim().orEmpty()
        val src = IMG_SRC_ONLY_REGEX.find(teamHtml)?.groupValues?.get(1)?.trim().orEmpty()
        val raw = when {
            dataSrc.isNotBlank() && !dataSrc.startsWith("data:image/gif", ignoreCase = true) -> dataSrc
            src.isNotBlank() && !src.startsWith("data:image/gif", ignoreCase = true) -> src
            else -> IMG_SRC_OR_DATA_SRC_REGEX.find(teamHtml)?.groupValues?.get(1)?.trim().orEmpty()
        }
        return normalizeImageUrl(raw)
    }

    internal fun normalizeImageUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> {
                val origin = if (trimmed.startsWith("/uploads/teams/", ignoreCase = true)) {
                    "https://siretv.net"
                } else {
                    MatchRepository.BASE_ORIGIN.trimEnd('/')
                }
                origin + trimmed
            }
            else -> trimmed
        }
    }

    internal fun parseIsoEpochMs(rawIso: String): Long {
        val clean = rawIso.trim()
        if (clean.isEmpty()) return 0L
        val formatters = inputFormatters.get() ?: return 0L
        for (fmt in formatters) {
            try {
                val parsed = fmt.parse(clean)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {
            }
        }
        return 0L
    }

    private fun formatLocalTime(epochMs: Long): String {
        return try {
            localTimeFormatter.get()?.format(Date(epochMs)).orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    internal fun formatRawTime24Hour(raw: String): String {
        val clean = raw.trim().replace(WHITESPACE_REGEX, " ")
        if (clean.isEmpty()) return ""
        val fmts = raw12HourFormatters.get() ?: return clean
        val outFmt = localTimeFormatter.get() ?: return clean
        for (fmt in fmts) {
            try {
                val parsed = fmt.parse(clean)
                if (parsed != null) return outFmt.format(parsed)
            } catch (_: Exception) {
            }
        }
        return clean
    }

    private fun cleanHtmlText(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw.replace(HTML_TAG_REGEX, "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&#039;", "'")
            .replace("&quot;", "\"")
            .trim()
    }
}

object MatchStreamResolver {
    private val DEFAULT_ACTIVE_DOMAINS = listOf(
        "https://jqyjghfms1mu8zcd1.livekooravip.com/",
        "https://912ac5c8a38e08cd2.livekooravip.com/",
        "https://65ddcb63cafd3.livekooravip.com/"
    )

    private val random = SecureRandom()
    private val PLAYER_HOST_REGEX = Regex("""var\s+PLAYER_HOST\s*=\s*['"]([^'"]+)['"]""")
    private val PLAYER_PID_REGEX = Regex("""var\s+pid\s*=\s*['"]([^'"]+)['"]""")
    private val URL_PID_REGEX = Regex("""[?&]p=([A-Za-z0-9]{1,32})""")
    private val PATH_PREFIX_REGEX =
        Regex("""location\.replace\(\s*['"]https?://['"]\s*\+\s*PLAYER_HOST\s*\+\s*['"]([^'"]+)['"]""")
    private val PATH_MID_REGEX =
        Regex("""\+\s*pid\s*\+\s*['"]([^'"]+)['"]\s*(?:\+\s*encodeURIComponent|\))""")
    private val PLAYER_SRC_EXPR_REGEX =
        Regex("""__playerSrc\s*=\s*['"]([^'"]+)['"]\s*\+\s*encodeURIComponent\([^)]+\)\s*\+\s*['"]([^'"]+)['"]""")
    private val PLAYER_SRC_DIRECT_REGEX = Regex("""__playerSrc\s*=\s*['"](https?://[^'"]+)['"]""")
    private val IFRAME_SRC_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val DIRECT_M3U8_REGEX = Regex("""(https?://[^\s"'<>\\]+\.m3u8(?:\?[^\s"'<>\\]*)?)""", RegexOption.IGNORE_CASE)
    private val OBF_0X_REGEX = Regex("""var\s+_0x\s*=\s*["']([^"']+)["']""")
    private val OBF_KEY_REGEX = Regex("""var\s+k\s*=\s*["']([^"']+)["']""")
    private val OBF_SECRET_REGEX = Regex("""var\s+_e\s*=\s*["']([^"']+)["']""")
    private val RELATIVE_JS_REDIRECT_REGEX =
        Regex(
            """(?:window\.)?location(?:\.(?:replace|assign)\(\s*|\.href\s*=\s*)['"]([^'"]+)['"](?:\s*\+\s*location\.search)?(?:\s*\+\s*location\.hash)?\s*\)?""",
            RegexOption.IGNORE_CASE
        )
    private val META_REFRESH_URL_REGEX =
        Regex("""<meta[^>]+http-equiv=["']refresh["'][^>]+content=["']\s*\d+\s*;\s*url=([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val FLAG_TAG_REGEX = Regex("""\[flag:[^\]]+\]""")
    private val CFW_PREFIX_REGEX = Regex("""^(cfw\d+)/(.+)$""")

    suspend fun resolve(
        watchUrl: String,
        externalMatchId: String,
        fetcher: suspend (url: String, referer: String) -> String
    ): MatchStreamResult = resolveWithFinalUrl(
        watchUrl = watchUrl,
        externalMatchId = externalMatchId,
        pageFetcher = { url, referer -> MatchRepository.FetchedPage(url, fetcher(url, referer)) }
    )

    internal suspend fun resolveWithFinalUrl(
        watchUrl: String,
        externalMatchId: String,
        matchCardId: String = "",
        pageFetcher: suspend (url: String, referer: String) -> MatchRepository.FetchedPage
    ): MatchStreamResult {
        if (watchUrl.isBlank()) {
            return MatchStreamResult(
                servers = emptyList(),
                watchUrl = watchUrl,
                errorMessage = "Match stream link is unavailable."
            )
        }

        val normalizedWatchUrl = if (watchUrl.startsWith("http", ignoreCase = true)) {
            watchUrl
        } else {
            MatchRepository.BASE_ORIGIN.trimEnd('/') + "/" + watchUrl.trimStart('/')
        }

        return try {
            val matchId = externalMatchId.ifBlank { null }
                ?: MatchHtmlParser.extractExternalMatchId(normalizedWatchUrl)

            var effectiveWatchUrl = normalizedWatchUrl

            // If user clicked a match card cached just before kickoff (`fabor-tv.to/matches/...`),
            // check the live fabor5 listing once to grab its updated `kora-live.app` stream link.
            if (matchCardId.isNotBlank() &&
                normalizedWatchUrl.contains("fabor-tv.to/matches/", ignoreCase = true)
            ) {
                val freshHref = runCatching {
                    val boardHtml = pageFetcher(MatchRepository.BASE_URL, MatchRepository.BASE_ORIGIN).body
                    MatchHtmlParser.parseTodayMatches(boardHtml)
                        .firstOrNull { it.id == matchCardId }
                        ?.watchUrl
                        ?.takeIf { it.isNotBlank() && !it.contains("fabor-tv.to/matches/", ignoreCase = true) }
                }.getOrNull()
                if (!freshHref.isNullOrBlank()) {
                    effectiveWatchUrl = freshHref
                }
            }

            // Legacy siretv.net /api/board swap if watchUrl points to siretv.net/matches/
            if (matchId != null &&
                matchId.all { it.isDigit() } &&
                effectiveWatchUrl.contains("siretv.net/matches/", ignoreCase = true)
            ) {
                val liveHref = runCatching {
                    val boardUrl = "${MatchRepository.BOARD_API_URL}?d=${System.currentTimeMillis()}"
                    val boardJson = pageFetcher(boardUrl, MatchRepository.BASE_URL).body
                    extractBoardLiveHref(boardJson, matchId)
                }.getOrNull()
                if (!liveHref.isNullOrBlank()) {
                    effectiveWatchUrl = if (liveHref.startsWith("http", ignoreCase = true)) {
                        liveHref
                    } else {
                        "https://siretv.net/" + liveHref.trimStart('/')
                    }
                }
            }

            val firstReferer = if (effectiveWatchUrl.contains("siretv.net", ignoreCase = true)) {
                "https://siretv.net/"
            } else {
                MatchRepository.BASE_URL
            }
            val hop1 = pageFetcher(effectiveWatchUrl, firstReferer)
            val hop1Url = hop1.finalUrl.ifBlank { effectiveWatchUrl }
            val hop1Html = hop1.body
            // Prefer query/path stream ID from the final redirected URL or live href (`?match=4750744` / `?m=4750744`) over card `data-mid` (`70542`).
            val resolvedMatchId = MatchHtmlParser.extractExternalMatchId(hop1Url)
                ?: MatchHtmlParser.extractExternalMatchId(effectiveWatchUrl)
                ?: matchId
            var wrapperUrl = buildWrapperRedirectUrl(hop1Url, hop1Html, resolvedMatchId)
                ?: hop1Url
            var wrapperHtml = if (wrapperUrl != hop1Url) {
                val hop2 = pageFetcher(wrapperUrl, hop1Url)
                wrapperUrl = hop2.finalUrl.ifBlank { wrapperUrl }
                hop2.body
            } else {
                hop1Html
            }

            // Follow bounded JS/meta/wrapper redirects against the actual final URL after HTTP redirects
            var redirectHops = 0
            while (redirectHops < 3 &&
                !wrapperHtml.contains("__playerSrc") &&
                !OBF_0X_REGEX.containsMatchIn(wrapperHtml) &&
                !DIRECT_M3U8_REGEX.containsMatchIn(wrapperHtml) &&
                extractPlayerSrc(wrapperHtml, resolvedMatchId, wrapperUrl).isNullOrBlank()
            ) {
                val nextUrl = buildWrapperRedirectUrl(wrapperUrl, wrapperHtml, resolvedMatchId)
                    ?: extractRelativeRedirectUrl(wrapperUrl, wrapperHtml)
                    ?: break
                if (nextUrl == wrapperUrl) break
                val nextPage = pageFetcher(nextUrl, wrapperUrl)
                val resolvedNextUrl = nextPage.finalUrl.ifBlank { nextUrl }
                if (resolvedNextUrl == wrapperUrl) break
                wrapperUrl = resolvedNextUrl
                wrapperHtml = nextPage.body
                redirectHops++
            }

            // If wrapper HTML directly embeds obfuscated server config, parse without extra hop
            if (OBF_0X_REGEX.containsMatchIn(wrapperHtml) && OBF_SECRET_REGEX.containsMatchIn(wrapperHtml)) {
                val parsedUri = Uri.parse(wrapperUrl)
                val scheme = parsedUri.scheme ?: "https"
                val host = parsedUri.host.orEmpty()
                val playerOrigin = if (host.isNotEmpty()) "$scheme://$host" else wrapperUrl
                val playerReferer = if (host.isNotEmpty()) "$playerOrigin/" else wrapperUrl
                val directServers = extractServersFromPlayerHtml(wrapperHtml, playerReferer, playerOrigin)
                if (directServers.isNotEmpty()) {
                    return MatchStreamResult(servers = directServers, watchUrl = effectiveWatchUrl)
                }
            }

            // If match page directly embeds a playable m3u8 URL (no iframe wrapper)
            val playerSrc = extractPlayerSrc(wrapperHtml, resolvedMatchId, wrapperUrl)
            if (playerSrc.isNullOrBlank()) {
                val directM3u8 = DIRECT_M3U8_REGEX.find(wrapperHtml)?.groupValues?.get(1)
                if (!directM3u8.isNullOrBlank()) {
                    val parsedUri = Uri.parse(wrapperUrl)
                    val scheme = parsedUri.scheme ?: "https"
                    val host = parsedUri.host.orEmpty()
                    val origin = if (host.isNotEmpty()) "$scheme://$host" else wrapperUrl
                    val referer = if (host.isNotEmpty()) "$origin/" else wrapperUrl
                    return MatchStreamResult(
                        servers = listOf(
                            MatchServer(
                                name = "Server 1",
                                streamUrl = directM3u8,
                                fallbackUrls = emptyList(),
                                referer = referer,
                                origin = origin,
                                isHls = true
                            )
                        ),
                        watchUrl = effectiveWatchUrl
                    )
                }
                val isUpcomingPage = wrapperHtml.contains("لم تبدأ بعد") ||
                    wrapperHtml.contains("not-started") ||
                    wrapperHtml.contains("يُفتح رابط المشاهدة قبل انطلاق المباراة") ||
                    wrapperHtml.contains("class=\"cta-off\"")
                return MatchStreamResult(
                    servers = emptyList(),
                    watchUrl = effectiveWatchUrl,
                    errorMessage = if (isUpcomingPage) {
                        "This match has not started yet. Stream servers appear near kickoff."
                    } else {
                        "No live stream available yet for this match."
                    }
                )
            }

            if (shouldLoadDirectlyInEmbedView(playerSrc)) {
                return MatchStreamResult(
                    servers = emptyList(),
                    watchUrl = effectiveWatchUrl,
                    embedUrl = playerSrc,
                    embedReferer = wrapperUrl
                )
            }

            val playerPage = pageFetcher(playerSrc, wrapperUrl)
            val effectivePlayerUrl = playerPage.finalUrl.ifBlank { playerSrc }
            val playerHtml = playerPage.body
            val parsedUri = Uri.parse(effectivePlayerUrl)
            val scheme = parsedUri.scheme ?: "https"
            val host = parsedUri.host.orEmpty()
            val playerOrigin = if (host.isNotEmpty()) "$scheme://$host" else effectivePlayerUrl
            val playerReferer = if (host.isNotEmpty()) "$playerOrigin/" else effectivePlayerUrl

            var servers = extractServersFromPlayerHtml(
                html = playerHtml,
                playerReferer = playerReferer,
                playerOrigin = playerOrigin
            )

            // Fallback: if playerHtml doesn't hold _0x directly, check for direct m3u8 URL
            if (servers.isEmpty()) {
                val directM3u8 = DIRECT_M3U8_REGEX.find(playerHtml)?.groupValues?.get(1)
                if (!directM3u8.isNullOrBlank()) {
                    servers = listOf(
                        MatchServer(
                            name = "Server 1",
                            streamUrl = directM3u8,
                            fallbackUrls = emptyList(),
                            referer = playerReferer,
                            origin = playerOrigin,
                            isHls = true
                        )
                    )
                }
            }

            if (servers.isEmpty()) {
                MatchStreamResult(
                    servers = emptyList(),
                    watchUrl = effectiveWatchUrl,
                    embedUrl = effectivePlayerUrl,
                    embedReferer = wrapperUrl
                )
            } else {
                MatchStreamResult(
                    servers = servers,
                    watchUrl = effectiveWatchUrl,
                    embedUrl = effectivePlayerUrl,
                    embedReferer = wrapperUrl
                )
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            MatchStreamResult(
                servers = emptyList(),
                watchUrl = normalizedWatchUrl,
                errorMessage = t.localizedMessage ?: "Connection failed while resolving live servers."
            )
        }
    }

    internal fun buildWrapperRedirectUrl(
        watchUrl: String,
        watchHtml: String,
        externalMatchId: String?
    ): String? {
        if (watchHtml.contains("__playerSrc")) return null

        val playerHost = PLAYER_HOST_REGEX.find(watchHtml)?.groupValues?.get(1) ?: return null
        val pidFromHtml = PLAYER_PID_REGEX.find(watchHtml)?.groupValues?.get(1) ?: "87351"
        val pidFromUrl = URL_PID_REGEX.find(watchUrl)?.groupValues?.get(1)
        val pid = if (!pidFromUrl.isNullOrBlank()) pidFromUrl else pidFromHtml

        val m = externalMatchId?.takeIf { it.isNotBlank() }
            ?: MatchHtmlParser.extractExternalMatchId(watchUrl)
            ?: return null

        val pathPrefix = PATH_PREFIX_REGEX.find(watchHtml)?.groupValues?.get(1) ?: "/hard/2908c7d4425d"
        val pathMid = PATH_MID_REGEX.find(watchHtml)?.groupValues?.get(1) ?: ".html?match="

        return "https://$playerHost$pathPrefix$pid$pathMid${URLEncoder.encode(m, "UTF-8")}"
    }

    internal fun shouldLoadDirectlyInEmbedView(playerSrc: String): Boolean {
        val lower = playerSrc.lowercase(Locale.US)
        return lower.contains("siiir.online") ||
            lower.contains("playerv5") ||
            lower.contains("playervv5")
    }

    internal fun extractRelativeRedirectUrl(currentUrl: String, html: String): String? {
        if (currentUrl.isBlank() || html.isBlank()) return null
        val jsMatch = RELATIVE_JS_REDIRECT_REGEX.find(html)
        val rawTarget = jsMatch?.groupValues?.get(1)?.trim()
            ?: META_REFRESH_URL_REGEX.find(html)?.groupValues?.get(1)?.trim()
            ?: return null
        if (rawTarget.isEmpty() || rawTarget.startsWith("javascript:", ignoreCase = true)) return null
        return runCatching {
            val base = java.net.URI(currentUrl)
            val resolved = base.resolve(rawTarget)
            val baseQuery = base.rawQuery
            val includeSearch = jsMatch != null &&
                jsMatch.value.contains("location.search", ignoreCase = true) &&
                resolved.rawQuery.isNullOrBlank() &&
                !baseQuery.isNullOrBlank()
            val finalUri = if (includeSearch) {
                java.net.URI(
                    resolved.scheme,
                    resolved.rawAuthority,
                    resolved.rawPath,
                    baseQuery,
                    resolved.rawFragment
                )
            } else {
                resolved
            }
            val out = finalUri.toString()
            out.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
        }.getOrNull()
    }

    internal fun extractBoardLiveHref(boardJson: String, matchId: String): String? {
        if (boardJson.isBlank() || matchId.isBlank()) return null
        return runCatching {
            val rows = JSONObject(boardJson).optJSONObject("rows") ?: return null
            val row = rows.optJSONObject(matchId) ?: return null
            val streamVal = row.opt("stream")
            val isStreamable = when (streamVal) {
                is Boolean -> streamVal
                is Number -> streamVal.toInt() != 0
                is String -> streamVal == "1" || streamVal.equals("true", ignoreCase = true)
                else -> false
            }
            if (!isStreamable) return null
            row.optString("href").trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    internal fun extractPlayerSrc(
        html: String,
        externalMatchId: String?,
        baseUrl: String = ""
    ): String? {
        val concatMatch = PLAYER_SRC_EXPR_REGEX.find(html)
        if (concatMatch != null && !externalMatchId.isNullOrBlank()) {
            val rawConcat = concatMatch.groupValues[1] +
                URLEncoder.encode(externalMatchId, "UTF-8") +
                concatMatch.groupValues[2]
            resolveAgainstBase(rawConcat, baseUrl)?.let { return it }
        }
        PLAYER_SRC_DIRECT_REGEX.find(html)?.let { return it.groupValues[1] }

        // Select best non-ad iframe when multiple iframes exist on a page (supports relative & // URLs)
        var firstValidIframe: String? = null
        for (m in IFRAME_SRC_REGEX.findAll(html)) {
            val src = resolveAgainstBase(m.groupValues[1].trim(), baseUrl) ?: continue
            val lower = src.lowercase(Locale.US)
            if (lower.contains("googlesyndication") ||
                lower.contains("doubleclick") ||
                lower.contains("facebook.com/plugins") ||
                lower.contains("googletagmanager")
            ) {
                continue
            }
            if (firstValidIframe == null) firstValidIframe = src
            if (lower.contains("player") ||
                lower.contains("siiir") ||
                lower.contains("siretv") ||
                lower.contains("sirl") ||
                lower.contains("embed") ||
                lower.contains("?match=") ||
                lower.contains("?m=")
            ) {
                return src
            }
        }
        return firstValidIframe
    }

    private fun resolveAgainstBase(rawUrl: String, baseUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() ||
            trimmed.startsWith("about:", ignoreCase = true) ||
            trimmed.startsWith("javascript:", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true)
        ) {
            return null
        }
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        if (baseUrl.isBlank()) return null
        return runCatching {
            val base = java.net.URI(baseUrl)
            val resolved = if (trimmed.startsWith("//")) {
                "${base.scheme ?: "https"}:$trimmed"
            } else {
                base.resolve(trimmed).toString()
            }
            resolved.takeIf {
                it.startsWith("http://", ignoreCase = true) ||
                    it.startsWith("https://", ignoreCase = true)
            }
        }.getOrNull()
    }

    internal fun extractServersFromPlayerHtml(
        html: String,
        playerReferer: String,
        playerOrigin: String
    ): List<MatchServer> {
        val obfMatch = OBF_0X_REGEX.find(html) ?: return emptyList()
        val keyMatch = OBF_KEY_REGEX.find(html)
        val secretMatch = OBF_SECRET_REGEX.find(html) ?: return emptyList()

        val key = keyMatch?.groupValues?.get(1) ?: "k9f2m7x1"
        val configJsonStr = xorDecodeBase64(obfMatch.groupValues[1], key)
        val secret = String(Base64.decode(secretMatch.groupValues[1], Base64.DEFAULT), Charsets.UTF_8)

        val config = JSONObject(configJsonStr)
        val activeDomains = mutableListOf<String>()
        config.optJSONArray("activeDomains")?.let { arr ->
            for (i in 0 until arr.length()) {
                val dom = arr.optString(i).trim()
                if (dom.isNotEmpty()) activeDomains.add(ensureTrailingSlash(dom))
            }
        }
        if (activeDomains.isEmpty()) {
            activeDomains.addAll(DEFAULT_ACTIVE_DOMAINS)
        }

        val cfDomains = mutableListOf<String>()
        config.optJSONArray("cfDomains")?.let { arr ->
            for (i in 0 until arr.length()) {
                val dom = arr.optString(i).trim()
                if (dom.isNotEmpty()) cfDomains.add(ensureTrailingSlash(dom))
            }
        }

        val cfPools = mutableMapOf<String, List<String>>()
        config.optJSONObject("cfPools")?.let { poolsObj ->
            val keys = poolsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val arr = poolsObj.optJSONArray(k) ?: continue
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val dom = arr.optString(i).trim().trimEnd('/')
                    if (dom.isNotEmpty()) list.add(dom)
                }
                if (list.isNotEmpty()) cfPools[k] = list
            }
        }

        val tabs = config.optJSONArray("tabs") ?: return emptyList()
        val result = ArrayList<MatchServer>(tabs.length())

        for (i in 0 until tabs.length()) {
            val tab = tabs.optJSONObject(i) ?: continue
            val rawName = tab.optString("name", "Server ${i + 1}")
                .replace(FLAG_TAG_REGEX, "")
                .trim()
                .ifBlank { "Server ${i + 1}" }

            val rawPath = tab.optString("mobile_path").ifBlank { tab.optString("path") }.trim()
            if (rawPath.isEmpty()) continue

            val urls = buildCandidateStreamUrls(
                rawPath = rawPath,
                secret = secret,
                activeDomains = activeDomains,
                cfDomains = cfDomains,
                cfPools = cfPools
            )
            if (urls.isNotEmpty()) {
                val first = urls.first()
                val isHlsStream = first.contains("/kooora/") ||
                    first.contains(".m3u8", ignoreCase = true) ||
                    !first.contains(".mp4", ignoreCase = true)
                result.add(
                    MatchServer(
                        name = rawName,
                        streamUrl = first,
                        fallbackUrls = urls.drop(1),
                        referer = playerReferer,
                        origin = playerOrigin,
                        isHls = isHlsStream
                    )
                )
            }
        }
        return result
    }

    private fun buildCandidateStreamUrls(
        rawPath: String,
        secret: String,
        activeDomains: List<String>,
        cfDomains: List<String>,
        cfPools: Map<String, List<String>>
    ): List<String> {
        val sid = randomHex(32)
        val nonce = randomNonce(10)
        val ts = System.currentTimeMillis() / 1000L
        var path = rawPath.trimStart('/')

        val cfwMatch = CFW_PREFIX_REGEX.find(path)
        if (cfwMatch != null) {
            val poolKey = cfwMatch.groupValues[1]
            val poolSuffix = cfwMatch.groupValues[2].trimStart('/')
            val poolBases = cfPools[poolKey]
            if (!poolBases.isNullOrEmpty()) {
                val shuffledBases = poolBases.toMutableList()
                shuffledBases.shuffle(random)
                val poolUrls = ArrayList<String>(shuffledBases.size)
                for (base in shuffledBases) {
                    val fullUrl = "$base/kooora/$poolSuffix"
                    poolUrls.add(signDirectKoooraUrlIfNeeded(fullUrl, sid, nonce, ts, secret))
                }
                return poolUrls
            }
        }

        if (path.startsWith("http://", ignoreCase = true) ||
            path.startsWith("https://", ignoreCase = true)
        ) {
            return listOf(signDirectKoooraUrlIfNeeded(path, sid, nonce, ts, secret))
        }

        var stripped = path
        if (stripped.startsWith("kooora/")) stripped = stripped.removePrefix("kooora/")
        if (stripped.startsWith("lc/")) stripped = "loco/" + stripped.removePrefix("lc/")
        var useCf = false

        val rewritten = when {
            stripped.startsWith("nmx/") -> "kooora/" + stripped.removePrefix("nmx/") + "_nmx"
            stripped.startsWith("adx/") -> "kooora/" + stripped.removePrefix("adx/") + "_adx"
            stripped.startsWith("tvv/") -> "kooora/" + stripped.removePrefix("tvv/") + "_tvv"
            stripped.startsWith("ttd/") -> "kooora/" + stripped.removePrefix("ttd/") + "_ttd"
            stripped.startsWith("am/") -> "kooora/" + stripped.removePrefix("am/") + "_hlv"
            stripped.startsWith("tw/") -> "kooora/" + stripped.removePrefix("tw/") + "_hlv"
            stripped.startsWith("mx/") -> "kooora/" + stripped.removePrefix("mx/") + "_mux"
            stripped.startsWith("bg/") -> "kooora/" + stripped.removePrefix("bg/") + "_bg"
            stripped.startsWith("kc/") -> "kooora/" + stripped.removePrefix("kc/") + "_kc"
            stripped.startsWith("loco/") -> "kooora/" + stripped.removePrefix("loco/") + "_loco"
            stripped.startsWith("sc/") -> "kooora/" + stripped.removePrefix("sc/") + "_sc"
            stripped.startsWith("cf/") -> {
                useCf = true
                "kooora/" + stripped.removePrefix("cf/")
            }
            else -> path
        }.trimStart('/').removeSuffix(".m3u8")

        if (rewritten.startsWith("snrt/")) {
            return activeDomains.map { "${it}$rewritten" }
        }

        val tokenPath = if (rewritten.startsWith("kooora/")) rewritten else "kooora/$rewritten"
        val token = md5(tokenPath + sid + secret)
        val domains = if (useCf && cfDomains.isNotEmpty()) cfDomains + activeDomains else activeDomains

        return domains.map { dom ->
            "${dom}$rewritten?ts=$ts&nonce=$nonce&token=$token&sid=$sid"
        }
    }

    private fun signDirectKoooraUrlIfNeeded(
        rawUrl: String,
        sid: String,
        nonce: String,
        ts: Long,
        secret: String
    ): String {
        if (rawUrl.contains("cloudfront.net", ignoreCase = true) && rawUrl.contains("/kooora/")) {
            val cleanUrl = rawUrl.substringBefore("?")
            val parsed = Uri.parse(cleanUrl)
            val segs = parsed.pathSegments.filter { it.isNotBlank() }
            var tokenPath = segs.joinToString("/")
            if (tokenPath.endsWith(".m3u8", ignoreCase = true)) {
                tokenPath = tokenPath.dropLast(5)
            }
            val token = md5(tokenPath + sid + secret)
            return "$cleanUrl?ts=$ts&nonce=$nonce&token=$token&sid=$sid"
        }
        return rawUrl
    }

    private fun ensureTrailingSlash(url: String): String =
        if (url.endsWith('/')) url else "$url/"

    internal fun xorDecodeBase64(b64: String, key: String): String {
        val rawBytes = Base64.decode(b64, Base64.DEFAULT)
        val out = ByteArray(rawBytes.size)
        for (i in rawBytes.indices) {
            out[i] = (rawBytes[i].toInt() xor key[i % key.length].code).toByte()
        }
        return String(out, Charsets.UTF_8)
    }

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 16) sb.append('0')
            sb.append(v.toString(16))
        }
        return sb.toString()
    }

    private fun randomHex(length: Int): String {
        val chars = "0123456789abcdef"
        val sb = StringBuilder(length)
        for (i in 0 until length) {
            sb.append(chars[random.nextInt(chars.length)])
        }
        return sb.toString()
    }

    private fun randomNonce(length: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val sb = StringBuilder(length)
        for (i in 0 until length) {
            sb.append(chars[random.nextInt(chars.length)])
        }
        return sb.toString()
    }
}

object TeamLogoMatcher {
    private val logoCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    init {
        // Pre-populate canonical football crests from default source
        val seed = mapOf(
            "arsenal" to "https://siretv.net/uploads/arsenal.png",
            "ارسنال" to "https://siretv.net/uploads/arsenal.png",
            "أرسنال" to "https://siretv.net/uploads/arsenal.png",
            "real madrid" to "https://siretv.net/uploads/real-madrid.png",
            "ريال مدريد" to "https://siretv.net/uploads/real-madrid.png",
            "barcelona" to "https://siretv.net/uploads/barcelona.png",
            "برشلونة" to "https://siretv.net/uploads/barcelona.png",
            "liverpool" to "https://siretv.net/uploads/liverpool.png",
            "ليفربول" to "https://siretv.net/uploads/liverpool.png",
            "manchester city" to "https://siretv.net/uploads/manchester-city.png",
            "مانشستر سيتي" to "https://siretv.net/uploads/manchester-city.png",
            "manchester united" to "https://siretv.net/uploads/manchester-united.png",
            "مانشستر يونايتد" to "https://siretv.net/uploads/manchester-united.png",
            "chelsea" to "https://siretv.net/uploads/chelsea.png",
            "تشيلسي" to "https://siretv.net/uploads/chelsea.png",
            "al hilal" to "https://siretv.net/uploads/al-hilal.png",
            "الهلال" to "https://siretv.net/uploads/al-hilal.png",
            "al nassr" to "https://siretv.net/uploads/al-nassr.png",
            "النصر" to "https://siretv.net/uploads/al-nassr.png",
            "al ahly" to "https://siretv.net/uploads/al-ahly.png",
            "الاهلي" to "https://siretv.net/uploads/al-ahly.png",
            "الأهلي" to "https://siretv.net/uploads/al-ahly.png",
            "zamalek" to "https://siretv.net/uploads/zamalek.png",
            "الزمالك" to "https://siretv.net/uploads/zamalek.png",
            "roma" to "https://siretv.net/uploads/roma.png",
            "روما" to "https://siretv.net/uploads/roma.png",
            "lazio" to "https://siretv.net/uploads/lazio.png",
            "لاتسيو" to "https://siretv.net/uploads/lazio.png"
        )
        for ((k, v) in seed) {
            logoCache[normalizeTeam(k)] = v
        }
    }

    fun recordLogos(matches: List<SportMatch>) {
        for (m in matches) {
            if (m.homeName.isNotBlank() && m.homeLogo.isNotBlank()) {
                val key = normalizeTeam(m.homeName)
                if (key.isNotBlank()) logoCache[key] = m.homeLogo
            }
            if (m.awayName.isNotBlank() && m.awayLogo.isNotBlank()) {
                val key = normalizeTeam(m.awayName)
                if (key.isNotBlank()) logoCache[key] = m.awayLogo
            }
        }
    }

    fun findLogo(teamName: String): String? {
        if (teamName.isBlank()) return null
        val norm = normalizeTeam(teamName)
        if (norm.isBlank()) return null

        logoCache[norm]?.let { return it }

        for ((k, v) in logoCache) {
            if (k.length > 3 && norm.length > 3 && (k.contains(norm) || norm.contains(k))) {
                return v
            }
        }
        return null
    }

    fun applyLogos(matches: List<SportMatch>): List<SportMatch> {
        if (logoCache.isEmpty()) return matches
        return matches.map { m ->
            val hLogo = findLogo(m.homeName)?.takeIf { it.isNotBlank() } ?: m.homeLogo
            val aLogo = findLogo(m.awayName)?.takeIf { it.isNotBlank() } ?: m.awayLogo
            if (hLogo != m.homeLogo || aLogo != m.awayLogo) {
                m.copy(homeLogo = hLogo, awayLogo = aLogo)
            } else {
                m
            }
        }
    }

    fun normalizeTeam(raw: String): String {
        return raw.lowercase(Locale.US)
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
