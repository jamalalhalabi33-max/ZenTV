package com.example.data.matches

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Native, zero-WebView repository & stream resolver for Koora TV (https://koora-tv.xyz/).
 *
 * Features:
 * - Fetches today's matches from https://koora-tv.xyz/ (and fallback mirrors).
 * - Converts Cairo kickoff times (م / ص meridiem) accurately to the user device's local timezone.
 * - Extracts high-res team crests with graceful fallback to default source crests.
 * - Resolves live streams natively for hardware-decoded ExoPlayer playback with multi-server pills.
 */
object KooraTvMatchRepository {

    const val ROOT_URL = "https://koora-tv.xyz/"
    const val LOOKUP_SCHEME = "kooratv-lookup"

    private val FALLBACK_MATCHES_URLS = listOf(
        "https://koora-tv.xyz/",
        "https://koora-tv.xyz/matches"
    )

    @Volatile
    internal var rootUrlOverride: String? = null

    private const val CAIRO_TIMEZONE_ID = "Africa/Cairo"
    private val cairoTimeZone: TimeZone by lazy { TimeZone.getTimeZone(CAIRO_TIMEZONE_ID) }

    private val MATCH_ARTICLE_REGEX = Regex(
        """<(?:article|div)\b[^>]*class=["'][^"']*\bmatch\b[^"']*["'][^>]*>(.*?)</(?:article|div)>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val DATA_IS_LIVE_REGEX = Regex("""data-is-live=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val TEAM_NAME_REGEX = Regex(
        """<(?:div|span|p|h4)\b[^>]*class=["'][^"']*\bteam-name\b[^"']*["'][^>]*>(.*?)</(?:div|span|p|h4)>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val IMG_SRC_REGEX = Regex(
        """<img\b[^>]*?(?:data-src|src)=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val CENTER_BLOCK_HREF_REGEX = Regex(
        """<a\b[^>]*class=["'][^"']*\bcenter-block\b[^"']*["'][^>]*href=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val ANY_HREF_REGEX = Regex("""href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val SCORE_REGEX = Regex(
        """<span\b[^>]*class=["'][^"']*\bscore\b[^"']*["'][^>]*>(.*?)</span>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val TIME_BLOCK_REGEX = Regex(
        """<div\b[^>]*class=["'][^"']*\btime\b[^"']*["'][^>]*>(.*?)</div>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val STATUS_BADGE_REGEX = Regex(
        """<span\b[^>]*class=["'][^"']*\bstatus-badge\b[^"']*["'][^>]*>(.*?)</span>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val LEAGUE_HEADER_REGEX = Regex(
        """<span\b[^>]*class=["'][^"']*\bleague-name\b[^"']*["'][^>]*>(.*?)</span>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val TIME_HH_MM_REGEX = Regex(
        """(\d{1,2})\s*:\s*(\d{2})(?:\s*(am|pm|ص|م|صباحا|صباحاً|مساء|مساءً))?""",
        RegexOption.IGNORE_CASE
    )
    private val HTML_TAG_REGEX = Regex("<[^>]*>")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private fun cleanHtmlText(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw.replace(HTML_TAG_REGEX, "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&#039;", "'")
            .replace("&quot;", "\"")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    fun isKooraTvUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.startsWith("$LOOKUP_SCHEME://") || lower.contains("koora-tv.xyz")
    }

    suspend fun fetchTodayMatches(): Result<List<SportMatch>> = withContext(Dispatchers.IO) {
        runCatching {
            val override = rootUrlOverride
            if (!override.isNullOrBlank()) {
                val resp = fetchHtml(override, override)
                val parsed = parseTodayMatchesHtml(resp.body, deriveOriginBaseUrl(resp.finalUrl))
                if (parsed.isNotEmpty()) return@runCatching parsed
            }

            var lastError: Throwable? = null
            for (candidateUrl in FALLBACK_MATCHES_URLS) {
                try {
                    val resp = fetchHtml(candidateUrl, candidateUrl)
                    val base = deriveOriginBaseUrl(resp.finalUrl)
                    val parsed = parseTodayMatchesHtml(resp.body, base)
                    if (parsed.isNotEmpty()) {
                        return@runCatching parsed
                    }
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    lastError = t
                }
            }
            if (lastError != null) throw lastError
            emptyList()
        }
    }

    suspend fun resolveMatchStreams(
        watchUrl: String,
        externalMatchId: String = ""
    ): MatchStreamResult = withContext(Dispatchers.IO) {
        if (watchUrl.isBlank()) {
            return@withContext MatchStreamResult(
                servers = emptyList(),
                watchUrl = watchUrl,
                errorMessage = "Match stream link is unavailable."
            )
        }

        // 1. If watchUrl points to a concrete matchdetails or watch page, inspect for direct stream/iframe
        if (!watchUrl.startsWith("$LOOKUP_SCHEME://") && watchUrl.contains("koora-tv.xyz")) {
            try {
                val resp = fetchHtml(watchUrl, watchUrl)
                val direct = KooraMatchRepository.extractDirectPlayableServers(
                    html = resp.body,
                    pageUrl = resp.finalUrl,
                    defaultName = "KooraTV HD"
                )
                if (direct.isNotEmpty()) {
                    return@withContext MatchStreamResult(servers = direct, watchUrl = resp.finalUrl)
                }
                val iframes = KooraMatchRepository.extractValidIframes(resp.body, resp.finalUrl)
                for (iframeUrl in iframes) {
                    val ifrResp = fetchHtml(iframeUrl, resp.finalUrl)
                    val ifrDirect = KooraMatchRepository.extractDirectPlayableServers(
                        html = ifrResp.body,
                        pageUrl = ifrResp.finalUrl,
                        defaultName = "KooraTV Live"
                    )
                    if (ifrDirect.isNotEmpty()) {
                        return@withContext MatchStreamResult(servers = ifrDirect, watchUrl = ifrResp.finalUrl)
                    }
                }
            } catch (_: Throwable) {}
        }

        // 2. Cross-match team names against active native live streams (Koora backend)
        val uri = runCatching { Uri.parse(watchUrl) }.getOrNull()
        val homeName = uri?.getQueryParameter("home").orEmpty().ifBlank {
            extractTeamNamesFromUrl(watchUrl).firstOrNull().orEmpty()
        }
        val awayName = uri?.getQueryParameter("away").orEmpty().ifBlank {
            extractTeamNamesFromUrl(watchUrl).getOrNull(1).orEmpty()
        }

        if (homeName.isNotBlank() || awayName.isNotBlank()) {
            val kooraMatches = runCatching { KooraMatchRepository.fetchTodayMatches().getOrNull() }.getOrNull()
            if (!kooraMatches.isNullOrEmpty()) {
                val matched = kooraMatches.firstOrNull { cand ->
                    matchesTeamsLoose(cand.homeName, cand.awayName, homeName, awayName)
                }
                if (matched != null && matched.watchUrl.isNotBlank()) {
                    val resolved = KooraMatchRepository.resolveMatchStreams(
                        watchUrl = matched.watchUrl,
                        externalMatchId = matched.externalMatchId
                    )
                    if (resolved.servers.isNotEmpty()) {
                        return@withContext resolved
                    }
                }
            }
        }

        MatchStreamResult(
            servers = emptyList(),
            watchUrl = watchUrl,
            errorMessage = "Streams are not published yet for this match. Try again near kickoff."
        )
    }

    internal fun parseTodayMatchesHtml(
        html: String,
        originBaseUrl: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<SportMatch> {
        if (html.isBlank()) return emptyList()

        val matches = ArrayList<SportMatch>()
        val seenIds = HashSet<String>()

        val parts = html.split(Regex("""<(?:article|div)\b[^>]*class=["'][^"']*\bmatch\b""", RegexOption.IGNORE_CASE))
        for (i in 1 until parts.size) {
            val block = "<article " + parts[i].substringBefore("</article>")
            val isLiveAttr = DATA_IS_LIVE_REGEX.find(block)?.groupValues?.get(1)?.trim() == "1"

            val parsedMatch = parseMatchArticleBlock(
                block = block,
                isLiveAttr = isLiveAttr,
                originBaseUrl = originBaseUrl,
                leagueName = "",
                indexFallback = matches.size + 1,
                nowMs = nowMs
            ) ?: continue

            if (seenIds.add(parsedMatch.id)) {
                matches.add(parsedMatch)
            }
        }

        return TeamLogoMatcher.applyLogos(matches)
    }

    private fun parseMatchArticleBlock(
        block: String,
        isLiveAttr: Boolean,
        originBaseUrl: String,
        leagueName: String,
        indexFallback: Int,
        nowMs: Long
    ): SportMatch? {
        val tm1Html = block.substringBefore("center-block")
        val tm2Html = block.substringAfter("center-block", "")

        val homeName = cleanHtmlText(TEAM_NAME_REGEX.find(tm1Html)?.groupValues?.get(1).orEmpty())
        val awayName = cleanHtmlText(TEAM_NAME_REGEX.find(tm2Html)?.groupValues?.get(1).orEmpty())
        val homeLogo = resolveUrl(originBaseUrl, IMG_SRC_REGEX.find(tm1Html)?.groupValues?.get(1).orEmpty())
        val awayLogo = resolveUrl(originBaseUrl, IMG_SRC_REGEX.find(tm2Html)?.groupValues?.get(1).orEmpty())

        if (homeName.isBlank() && awayName.isBlank() && homeLogo.isBlank() && awayLogo.isBlank()) {
            return null
        }

        val rawScores = SCORE_REGEX.findAll(block).map { cleanHtmlText(it.groupValues[1]) }.toList()
        val homeScore = rawScores.getOrNull(0)?.takeIf { it.isNotBlank() && it != "-" }
        val awayScore = rawScores.getOrNull(1)?.takeIf { it.isNotBlank() && it != "-" }

        val rawTimeText = cleanHtmlText(TIME_BLOCK_REGEX.find(block)?.groupValues?.get(1).orEmpty())
        val statusText = cleanHtmlText(STATUS_BADGE_REGEX.find(block)?.groupValues?.get(1).orEmpty())

        val status = when {
            isLiveAttr || statusText.contains("جارية") || statusText.contains("مباشر") ||
                statusText.contains("الشوط") || statusText.contains("استراحة") -> MatchStatus.LIVE
            statusText.contains("انتهت") || statusText.equals("FT", true) ||
                statusText.contains("ملغاة") -> MatchStatus.FINISHED
            statusText.contains("لم تبدأ") || statusText.contains("قادمة") -> MatchStatus.NOT_STARTED
            else -> if (isLiveAttr) MatchStatus.LIVE else MatchStatus.NOT_STARTED
        }

        val centerHref = CENTER_BLOCK_HREF_REGEX.find(block)?.groupValues?.get(1).orEmpty().trim()
            .ifBlank { ANY_HREF_REGEX.find(block)?.groupValues?.get(1).orEmpty().trim() }
        val resolvedDetailsUrl = resolveUrl(originBaseUrl, centerHref)

        val watchUrl = if (resolvedDetailsUrl.isNotBlank() && !resolvedDetailsUrl.endsWith("/")) {
            resolvedDetailsUrl
        } else {
            buildLookupWatchUrl(originBaseUrl, homeName, awayName)
        }

        val startEpochMs = parseSourceTimeToEpochMs(rawTimeText, nowMs)
        val stopEpochMs = if (startEpochMs > 0L) startEpochMs + SportMatch.LIVE_WINDOW_MS else 0L

        val localTime = if (startEpochMs > 0L) {
            formatDeviceLocalTime(startEpochMs)
        } else {
            rawTimeText.ifBlank { "TBD" }
        }

        val externalId = MatchHtmlParser.extractExternalMatchId(watchUrl).orEmpty()
        val stableId = externalId.ifBlank {
            "kooratv_${indexFallback}_${homeName.hashCode()}_${awayName.hashCode()}"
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
            watchUrl = watchUrl,
            stopEpochMs = stopEpochMs,
            leagueName = leagueName
        )
    }

    internal fun parseSourceTimeToEpochMs(
        rawTime: String,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val normalized = KooraMatchRepository.normalizeDigits(rawTime).trim()
        val match = TIME_HH_MM_REGEX.find(normalized) ?: return 0L
        var hour = match.groupValues[1].toIntOrNull() ?: return 0L
        val minute = match.groupValues[2].toIntOrNull() ?: return 0L
        val meridiem = match.groupValues[3].lowercase(Locale.US)

        if (meridiem.isNotEmpty()) {
            val isPm = meridiem == "pm" || meridiem.startsWith("م")
            val isAm = meridiem == "am" || meridiem.startsWith("ص")
            if (isPm && hour in 1..11) {
                hour += 12
            } else if (isAm && hour == 12) {
                hour = 0
            }
        }
        if (hour !in 0..23 || minute !in 0..59) return 0L

        val cal = Calendar.getInstance(cairoTimeZone, Locale.US)
        cal.timeInMillis = nowMs
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun formatDeviceLocalTime(epochMs: Long): String {
        return try {
            SimpleDateFormat("HH:mm", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }.format(Date(epochMs))
        } catch (_: Exception) {
            ""
        }
    }

    private fun buildLookupWatchUrl(originBaseUrl: String, homeName: String, awayName: String): String {
        val encOrigin = URLEncoder.encode(originBaseUrl, "UTF-8")
        val encHome = URLEncoder.encode(homeName, "UTF-8")
        val encAway = URLEncoder.encode(awayName, "UTF-8")
        return "$LOOKUP_SCHEME://match?origin=$encOrigin&home=$encHome&away=$encAway"
    }

    private fun extractTeamNamesFromUrl(url: String): List<String> {
        val decoded = runCatching { URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
        val slug = decoded.substringAfterLast("/").replace('-', ' ')
        val words = slug.split(WHITESPACE_REGEX).filter { it.length > 2 }
        return if (words.size >= 2) listOf(words[0], words[1]) else emptyList()
    }

    private fun matchesTeamsLoose(h1: String, a1: String, h2: String, a2: String): Boolean {
        val nh1 = normalizeTeamForMatch(h1)
        val na1 = normalizeTeamForMatch(a1)
        val nh2 = normalizeTeamForMatch(h2)
        val na2 = normalizeTeamForMatch(a2)
        if (nh1.isBlank() || nh2.isBlank()) return false
        return (nh1 == nh2 || nh1.contains(nh2) || nh2.contains(nh1)) &&
            (na1.isBlank() || na2.isBlank() || na1 == na2 || na1.contains(na2) || na2.contains(na1))
    }

    private fun normalizeTeamForMatch(raw: String): String {
        return raw.lowercase(Locale.US)
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    internal fun resolveUrl(baseUrl: String, raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("javascript:", true) || trimmed == "#") return ""
        if (trimmed.startsWith("//")) return "https:$trimmed"
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        val baseHttp = baseUrl.toHttpUrlOrNull() ?: return trimmed
        return baseHttp.resolve(trimmed)?.toString() ?: trimmed
    }

    private fun deriveOriginBaseUrl(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return ROOT_URL
        val defaultPort = okhttp3.HttpUrl.defaultPort(parsed.scheme)
        return if (parsed.port == defaultPort) {
            "${parsed.scheme}://${parsed.host}/"
        } else {
            "${parsed.scheme}://${parsed.host}:${parsed.port}/"
        }
    }

    private data class HttpFetchResult(val finalUrl: String, val body: String)

    private suspend fun fetchHtml(url: String, referer: String): HttpFetchResult {
        val request = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Cache-Control", "no-cache, no-store, max-age=0")
            .header("Pragma", "no-cache")
            .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
            .header("Referer", referer)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
            .build()
        return awaitCallWithFinalUrl(MatchRepository.getHttpClient().newCall(request))
    }

    private suspend fun awaitCallWithFinalUrl(call: Call): HttpFetchResult =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                if (cont.isActive) cont.resumeWithException(IOException("HTTP ${resp.code}"))
                                return
                            }
                            val finalUrl = resp.request.url.toString()
                            val text = resp.body?.string().orEmpty()
                            if (cont.isActive) cont.resume(HttpFetchResult(finalUrl, text))
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                }
            })
        }
}
