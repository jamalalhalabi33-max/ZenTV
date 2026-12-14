package com.example.data.matches

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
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
 * Native, zero-WebView repository & stream extractor for https://kooralive.info/
 * (currently 301-redirecting to https://lkoora.net/ AlbaYallaShoot v12 backend).
 *
 * Capabilities:
 * - Follows live mirror redirects cleanly and derives the canonical base origin dynamically.
 * - Parses `.AY_Match` cards + `.tmz-name` timezone header (`Africa/Cairo` by default) and converts
 *   kickoff times accurately to the user's device timezone (`TimeZone.getDefault()`).
 * - Resolves pre-kickoff `<a href="/">` match cards lazily via fresh homepage check,
 *   `alba-matches-sitemap.xml` slug matching, or WordPress search.
 * - Extracts multi-server live streams natively (`.video-serv`, `#yalla-ajax-server`,
 *   `admin-ajax.php`, AlbaPlayer `?serv=`, Dean Edwards `p,a,c,k,e,d` unpacking, `atob`,
 *   JS player configs, and nested iframes) with accurate `Referer` & `Origin` headers for HW ExoPlayer.
 */
object KooraMatchRepository {

    const val ROOT_URL = "https://kooralive.info/"
    const val LOOKUP_SCHEME = "koora-lookup"

    private val FALLBACK_ROOT_URLS = listOf(
        "https://kooralive.info/matches-today/",
        "https://lkoora.net/matches-today/",
        "https://kooralive.info/",
        "https://lkoora.net/"
    )

    @Volatile
    internal var rootUrlOverride: String? = null

    private const val MAX_IFRAME_DEPTH = 4
    private const val DEFAULT_SOURCE_TIMEZONE_ID = "Africa/Cairo"

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val HTML_TAG_REGEX = Regex("<[^>]*>")
    private val TMZ_HEADER_REGEX = Regex("""<div class=["']tmz-name["'][^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
    private val MATCH_HEADER_REGEX = Regex("""<div class=["']AY_Match([^"']*)["']([^>]*)>""")
    private val ATTR_ID_REGEX = Regex("""id=["']([^"']+)["']""")
    private val ATTR_DATA_START_REGEX = Regex("""data-start=["']([^"']+)["']""")
    private val TM1_BLOCK_REGEX =
        Regex("""<div class=['"]MT_Team TM1['"]>(.*?)<div class=["']MT_Data["']>""", RegexOption.DOT_MATCHES_ALL)
    private val TM2_BLOCK_REGEX =
        Regex("""<div class=['"]MT_Team TM2['"]>(.*?)(?:<div class=["']MT_Info["']|<a\s+href=)""", RegexOption.DOT_MATCHES_ALL)
    private val DATA_BLOCK_REGEX =
        Regex("""<div class=["']MT_Data["']>(.*?)<div class=['"]MT_Team TM2['"]>""", RegexOption.DOT_MATCHES_ALL)
    private val MT_INFO_BLOCK_REGEX =
        Regex("""<div class=["']MT_Info["'][^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
    private val LI_SPAN_REGEX =
        Regex("""<li>\s*<span>(.*?)</span>\s*</li>""", RegexOption.DOT_MATCHES_ALL)
    private val MT_STAT_REGEX =
        Regex("""<div class=['"]MT_Stat['"]>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
    private val RS_GOALS_REGEX =
        Regex("""<span class=["']RS-goals["']>(.*?)</span>""", RegexOption.DOT_MATCHES_ALL)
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
    private val WATCH_ANCHOR_REGEX =
        Regex("""<a\s+([^>]*?)>\s*<div class=['"]MT_Mask['"]>""", RegexOption.DOT_MATCHES_ALL)
    private val ATTR_HREF_REGEX = Regex("""href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ATTR_TITLE_REGEX = Regex("""title=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val DATE_IN_TITLE_REGEX = Regex("""(\d{4}-\d{2}-\d{2})""")
    private val TIME_HH_MM_REGEX = Regex("""(\d{1,2})\s*:\s*(\d{2})(?:\s*(am|pm|ص|م|صباحا|صباحاً|مساء|مساءً))?""", RegexOption.IGNORE_CASE)

    // Server / embed extraction regexes
    private val VIDEO_SERV_CONTAINER_REGEX = Regex(
        """<(?:div|ul|nav)\b[^>]*class=["'][^"']*(?:video-serv|servers-list|match-servers|albaplayer-servers|server-list)[^"']*["'][^>]*>(.*?)</(?:div|ul|nav)>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val SERVER_TAG_REGEX = Regex(
        """<(a|span|button|li)\b([^>]*)>(.*?)</\1>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val DATA_TARGET_ATTR_REGEX = Regex(
        """(?:data-url|data-src|data-link|data-iframe|data-embed|data-href|href)=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val ONCLICK_URL_REGEX = Regex(
        """(?:loadServer|changeServer|openServer|getServer|setIframe|window\.open|location\.href\s*=)\s*\(\s*['"]([^'"]+)['"]""",
        RegexOption.IGNORE_CASE
    )
    private val IFRAME_TAG_REGEX = Regex(
        """<iframe\b([^>]*)>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val IFRAME_SRC_ATTR_REGEX = Regex(
        """(?:src|data-src|data-lazy-src)=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val MEDIA_SRC_REGEX = Regex(
        """<(?:video|source)\b[^>]+?(?:src|data-src)=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val DIRECT_MEDIA_URL_REGEX = Regex(
        """(https?:\\?/\\?/[^\s"'<>\\)]+?\.(?:m3u8|mpd|mp4)(?:\?[^\s"'<>\\)]*)?)""",
        RegexOption.IGNORE_CASE
    )
    private val JS_PLAYER_CONFIG_REGEX = Regex(
        """(?:source|file|src|hlsUrl|streamUrl|playlistUrl|url)\s*[:=]\s*["'](https?:\\?/\\?/[^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val HLS_LOAD_SOURCE_REGEX = Regex(
        """loadSource\(\s*["']([^"']+)["']\s*\)""",
        RegexOption.IGNORE_CASE
    )
    private val ATOB_REGEX = Regex(
        """atob\(\s*["']([A-Za-z0-9+/=]{12,})["']\s*\)"""
    )
    private val SERV_TAB_LINK_REGEX = Regex(
        """<(a|button)\b([^>]*\b(?:href|data-src|data-url)=["'][^"']*(?:[?&]serv=|albaplayer)[^"']*["'][^>]*)>(.*?)</\1>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val SITEMAP_LOC_REGEX = Regex("""<loc>([^<]+)</loc>""", RegexOption.IGNORE_CASE)
    private val POST_ID_REGEX = Regex("""postid-(\d+)""")
    private val ADMIN_AJAX_REGEX = Regex("""(https?://[^"'\s<>]+/wp-admin/admin-ajax\.php|/wp-admin/admin-ajax\.php)""")
    private val AJAX_ACTION_REGEX = Regex("""action\s*[:=]\s*["']([A-Za-z0-9_\-]+)["']""")
    private val AJAX_NONCE_REGEX = Regex("""(?:nonce|_ajax_nonce|security)\s*[:=]\s*["']([A-Za-z0-9]+)["']""")

    private val AD_OR_SOCIAL_HOST_TOKENS = listOf(
        "googlesyndication", "doubleclick", "googletagmanager", "facebook.com/plugins",
        "platform.twitter.com", "instagram.com/embed", "yandex", "addtoany",
        "disqus", "youtube.com/subscribe", "google-analytics", "recaptcha"
    )

    internal data class HttpFetchResult(
        val finalUrl: String,
        val body: String
    )

    internal data class CandidateServerTarget(
        val name: String,
        val url: String
    )

    fun isKooraUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.startsWith("$LOOKUP_SCHEME://") ||
            lower.contains("kooralive.info") ||
            lower.contains("lkoora.net") ||
            lower.contains("koratna.net") ||
            lower.contains("live-koora.live")
    }

    suspend fun fetchTodayMatches(): Result<List<SportMatch>> = withContext(Dispatchers.IO) {
        runCatching {
            val override = rootUrlOverride
            if (!override.isNullOrBlank()) {
                val resp = fetchWithFinalUrl(override, override)
                val base = deriveOriginBaseUrl(resp.finalUrl)
                val parsed = parseTodayMatchesHtml(resp.body, base)
                if (parsed.isNotEmpty()) return@runCatching parsed
                val todayResp = fetchWithFinalUrl("${base}matches-today/", resp.finalUrl)
                return@runCatching parseTodayMatchesHtml(todayResp.body, deriveOriginBaseUrl(todayResp.finalUrl))
            }

            var lastError: Throwable? = null
            for (candidateUrl in FALLBACK_ROOT_URLS) {
                try {
                    val resp = fetchWithFinalUrl(candidateUrl, candidateUrl)
                    val base = deriveOriginBaseUrl(resp.finalUrl)
                    var parsed = parseTodayMatchesHtml(resp.body, base)
                    if (parsed.size <= 2 && !resp.finalUrl.contains("matches-today")) {
                        try {
                            val todayResp = fetchWithFinalUrl("${base}matches-today/", resp.finalUrl)
                            val todayParsed = parseTodayMatchesHtml(todayResp.body, deriveOriginBaseUrl(todayResp.finalUrl))
                            if (todayParsed.size > parsed.size) {
                                parsed = todayParsed
                            }
                        } catch (_: Throwable) {}
                    }
                    if (parsed.isNotEmpty()) {
                        return@runCatching TeamLogoMatcher.applyLogos(parsed)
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
        resolveMatchStreamsInternal(
            watchUrl = watchUrl,
            externalMatchId = externalMatchId,
            fetcher = ::fetchWithFinalUrl,
            postFetcher = ::postFormWithFinalUrl
        )
    }

    internal suspend fun resolveMatchStreamsInternal(
        watchUrl: String,
        externalMatchId: String = "",
        fetcher: suspend (url: String, referer: String) -> HttpFetchResult,
        postFetcher: suspend (url: String, referer: String, params: Map<String, String>) -> HttpFetchResult = { u, r, _ ->
            fetcher(u, r)
        }
    ): MatchStreamResult {
        if (watchUrl.isBlank()) {
            return MatchStreamResult(
                servers = emptyList(),
                watchUrl = watchUrl,
                errorMessage = "Match stream link is unavailable."
            )
        }

        return try {
            val resolvedMatchPageUrl = resolveMatchPageUrl(watchUrl, fetcher)
            if (resolvedMatchPageUrl.isNullOrBlank()) {
                return MatchStreamResult(
                    servers = emptyList(),
                    watchUrl = watchUrl,
                    errorMessage = "Streams are not published yet for this match. Try again near kickoff."
                )
            }

            val baseOrigin = deriveOriginBaseUrl(resolvedMatchPageUrl)
            val pageResp = fetcher(resolvedMatchPageUrl, baseOrigin)
            val canonicalMatchUrl = pageResp.finalUrl
            val pageHtml = pageResp.body

            // 1. Check if MatchStreamResolver's obfuscated config is directly present on this page
            if (pageHtml.contains("var _0x") && pageHtml.contains("var _e")) {
                val playerOrigin = baseOrigin.trimEnd('/')
                val playerReferer = "$playerOrigin/"
                val obfServers = MatchStreamResolver.extractServersFromPlayerHtml(pageHtml, playerReferer, playerOrigin)
                if (obfServers.isNotEmpty()) {
                    return MatchStreamResult(servers = obfServers, watchUrl = canonicalMatchUrl)
                }
            }

            // 2. Direct stream links directly on match page (rare, e.g. direct <video> / .m3u8)
            val directOnMatch = extractDirectPlayableServers(
                html = pageHtml,
                pageUrl = canonicalMatchUrl,
                defaultName = "Server 1"
            )

            // 3. Extract `.video-serv` buttons, `.server-body` / `#yalla-ajax-server` iframes, and admin-ajax triggers
            var targets = extractCandidateServerTargets(pageHtml, canonicalMatchUrl)
            if (targets.isEmpty() && pageHtml.contains("admin-ajax.php")) {
                val ajaxHtml = tryLoadAdminAjaxServers(pageHtml, canonicalMatchUrl, postFetcher)
                if (!ajaxHtml.isNullOrBlank()) {
                    targets = extractCandidateServerTargets(ajaxHtml, canonicalMatchUrl)
                    if (targets.isEmpty()) {
                        val ajaxDirect = extractDirectPlayableServers(ajaxHtml, canonicalMatchUrl, "Server 1")
                        if (ajaxDirect.isNotEmpty()) {
                            return MatchStreamResult(servers = ajaxDirect, watchUrl = canonicalMatchUrl)
                        }
                    }
                }
            }

            // Also support PLAYER_HOST / __playerSrc style redirects if encountered
            if (targets.isEmpty()) {
                val playerSrc = MatchStreamResolver.extractPlayerSrc(pageHtml, externalMatchId.ifBlank { null })
                if (!playerSrc.isNullOrBlank()) {
                    targets = listOf(CandidateServerTarget("Server 1", playerSrc))
                }
            }

            val visited = HashSet<String>(16)
            visited.add(canonicalMatchUrl)

            val resolvedServers = ArrayList<MatchServer>()
            if (targets.isNotEmpty()) {
                val perTargetResults = coroutineScope {
                    targets.take(10).mapIndexed { index, target ->
                        async {
                            resolveTargetToServers(
                                targetName = target.name.ifBlank { "Server ${index + 1}" },
                                targetUrl = target.url,
                                refererUrl = canonicalMatchUrl,
                                depth = 0,
                                visited = visited,
                                fetcher = fetcher
                            )
                        }
                    }.awaitAll()
                }
                for (list in perTargetResults) {
                    resolvedServers.addAll(list)
                }
            }

            if (resolvedServers.isEmpty()) {
                resolvedServers.addAll(directOnMatch)
            }

            val deduplicated = deduplicateServers(resolvedServers)
            if (deduplicated.isEmpty()) {
                val upcoming = pageHtml.contains("لم تبدأ بعد") ||
                    pageHtml.contains("not-started") ||
                    !pageHtml.contains("iframe", ignoreCase = true)
                MatchStreamResult(
                    servers = emptyList(),
                    watchUrl = canonicalMatchUrl,
                    errorMessage = if (upcoming) {
                        "This match has not started yet. Stream servers appear near kickoff."
                    } else {
                        "No live servers available for this match yet."
                    }
                )
            } else {
                MatchStreamResult(servers = deduplicated, watchUrl = canonicalMatchUrl)
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            MatchStreamResult(
                servers = emptyList(),
                watchUrl = watchUrl,
                errorMessage = t.localizedMessage ?: "Connection failed while resolving Koora streams."
            )
        }
    }

    private suspend fun resolveMatchPageUrl(
        watchUrl: String,
        fetcher: suspend (url: String, referer: String) -> HttpFetchResult
    ): String? {
        if (!watchUrl.startsWith("$LOOKUP_SCHEME://")) {
            val path = runCatching { Uri.parse(watchUrl).path.orEmpty() }.getOrDefault("")
            if (path.isNotBlank() && path != "/") {
                return watchUrl
            }
        }

        val uri = runCatching { Uri.parse(watchUrl) }.getOrNull()
        val origin = uri?.getQueryParameter("origin")?.takeIf { it.isNotBlank() }
            ?: deriveOriginBaseUrl(rootUrlOverride ?: ROOT_URL)
        val homeName = uri?.getQueryParameter("home").orEmpty()
        val awayName = uri?.getQueryParameter("away").orEmpty()
        if (homeName.isBlank() && awayName.isBlank()) {
            return if (watchUrl.startsWith("$LOOKUP_SCHEME://")) null else watchUrl
        }

        // 1. Re-fetch live root page to see if the card switched from "/" to a live "/matches/..." link
        val refreshedRoot = runCatching { fetcher(origin, origin) }.getOrNull()
        val liveOrigin = refreshedRoot?.let { deriveOriginBaseUrl(it.finalUrl) } ?: origin
        if (refreshedRoot != null) {
            val refreshedMatches = parseTodayMatchesHtml(refreshedRoot.body, liveOrigin)
            val matched = refreshedMatches.firstOrNull { cand ->
                !cand.watchUrl.startsWith("$LOOKUP_SCHEME://") &&
                    matchesTeamsLoose(cand.homeName, cand.awayName, homeName, awayName)
            }
            if (matched != null) return matched.watchUrl
        }

        // 2. Check alba-matches-sitemap.xml for exact match post slug
        val sitemapResp = runCatching { fetcher("${liveOrigin}alba-matches-sitemap.xml", liveOrigin) }.getOrNull()
        if (sitemapResp != null) {
            findMatchUrlInSitemap(sitemapResp.body, homeName, awayName)?.let { return it }
        }

        // 3. Fallback to /matches/ archive page
        val archiveResp = runCatching { fetcher("${liveOrigin}matches/", liveOrigin) }.getOrNull()
        if (archiveResp != null) {
            findMatchUrlInHtmlLinks(archiveResp.body, liveOrigin, homeName, awayName)?.let { return it }
        }

        return null
    }

    private suspend fun resolveTargetToServers(
        targetName: String,
        targetUrl: String,
        refererUrl: String,
        depth: Int,
        visited: MutableSet<String>,
        fetcher: suspend (url: String, referer: String) -> HttpFetchResult
    ): List<MatchServer> {
        if (depth > MAX_IFRAME_DEPTH || targetUrl.isBlank()) return emptyList()
        if (isDirectMediaUrl(targetUrl)) {
            val origin = deriveOriginHeader(refererUrl)
            return listOf(
                MatchServer(
                    name = targetName,
                    streamUrl = targetUrl,
                    referer = refererUrl,
                    origin = origin,
                    isHls = isHlsUrl(targetUrl)
                )
            )
        }

        synchronized(visited) {
            if (!visited.add(targetUrl)) return emptyList()
        }

        val resp = try {
            fetcher(targetUrl, refererUrl)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return emptyList()
        }

        val currentUrl = resp.finalUrl
        val html = resp.body
        val currentReferer = currentUrl
        val currentOrigin = deriveOriginHeader(currentUrl)

        // Check _0x obfuscated player config
        if (html.contains("var _0x") && html.contains("var _e")) {
            val obf = MatchStreamResolver.extractServersFromPlayerHtml(html, "$currentOrigin/", currentOrigin)
            if (obf.isNotEmpty()) return obf
        }

        // Expand sub-server tabs inside AlbaPlayer embed (?serv=0, ?serv=1, .video-serv) on first hop
        if (depth == 0) {
            val subServers = extractSubServerTabs(html, currentUrl)
            if (subServers.size > 1) {
                val out = ArrayList<MatchServer>()
                for ((idx, sub) in subServers.take(8).withIndex()) {
                    if (sub.url == currentUrl) {
                        out.addAll(
                            extractDirectPlayableServers(
                                html = html,
                                pageUrl = currentUrl,
                                defaultName = sub.name.ifBlank { targetName }
                            )
                        )
                    } else {
                        out.addAll(
                            resolveTargetToServers(
                                targetName = sub.name.ifBlank { "Server ${idx + 1}" },
                                targetUrl = sub.url,
                                refererUrl = currentReferer,
                                depth = depth + 1,
                                visited = visited,
                                fetcher = fetcher
                            )
                        )
                    }
                }
                if (out.isNotEmpty()) return out
            }
        }

        val direct = extractDirectPlayableServers(html, currentUrl, targetName)
        if (direct.isNotEmpty()) return direct

        // Recurse into nested iframes or decoded atob iframe URLs
        val nestedIframes = extractValidIframes(html, currentUrl)
        for (nestedUrl in nestedIframes) {
            val nested = resolveTargetToServers(
                targetName = targetName,
                targetUrl = nestedUrl,
                refererUrl = currentReferer,
                depth = depth + 1,
                visited = visited,
                fetcher = fetcher
            )
            if (nested.isNotEmpty()) return nested
        }

        return emptyList()
    }

    internal fun parseTodayMatchesHtml(
        html: String,
        originBaseUrl: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<SportMatch> {
        if (html.isBlank()) return emptyList()
        val parts = html.split("<div class=\"AY_Match")
        if (parts.size <= 1) return emptyList()

        val sourceTz = detectSourceTimeZone(html)
        val matches = ArrayList<SportMatch>(parts.size - 1)
        val seenIds = HashSet<String>(parts.size)

        for (i in 1 until parts.size) {
            val block = "<div class=\"AY_Match" + parts[i].substringBefore("<div class=\"AYa")
            val match = parseMatchCardBlock(block, i, originBaseUrl, sourceTz, nowMs) ?: continue
            if (seenIds.add(match.id)) {
                matches.add(match)
            }
        }
        return TeamLogoMatcher.applyLogos(matches)
    }

    private fun parseMatchCardBlock(
        block: String,
        indexFallback: Int,
        originBaseUrl: String,
        sourceTz: TimeZone,
        nowMs: Long
    ): SportMatch? {
        val headerMatch = MATCH_HEADER_REGEX.find(block)
        val classStr = headerMatch?.groupValues?.get(1).orEmpty().lowercase(Locale.US)
        val classes = classStr.trim()
            .split(WHITESPACE_REGEX)
            .filterTo(HashSet()) { it.isNotEmpty() }
        val attrStr = headerMatch?.groupValues?.get(2).orEmpty()

        val idAttr = ATTR_ID_REGEX.find(attrStr)?.groupValues?.get(1).orEmpty()
        val blockStartAttr = ATTR_DATA_START_REGEX.find(attrStr)?.groupValues?.get(1).orEmpty()

        val tm1Html = TM1_BLOCK_REGEX.find(block)?.groupValues?.get(1).orEmpty()
        val homeLogo = extractLogoUrl(tm1Html, originBaseUrl)
        val homeName = cleanHtmlText(TEAM_NAME_REGEX.find(tm1Html)?.groupValues?.get(1).orEmpty())

        val tm2Html = TM2_BLOCK_REGEX.find(block)?.groupValues?.get(1).orEmpty()
        val awayLogo = extractLogoUrl(tm2Html, originBaseUrl)
        val awayName = cleanHtmlText(TEAM_NAME_REGEX.find(tm2Html)?.groupValues?.get(1).orEmpty())

        if (homeLogo.isBlank() && awayLogo.isBlank() && homeName.isBlank() && awayName.isBlank()) {
            return null
        }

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

        val status = when {
            "finished" in classes || "ended" in classes ||
                rawStat.contains("انتهت") || rawStat.equals("FT", ignoreCase = true) ||
                rawStat.contains("ملغاة") -> MatchStatus.FINISHED
            "not-started" in classes || "not_started" in classes ||
                rawStat.contains("لم تبدأ") -> MatchStatus.NOT_STARTED
            "comming-soon" in classes || "coming-soon" in classes ||
                rawStat.contains("قريباً") || rawStat.contains("قريبا") ||
                rawStat.contains("بعد قليل") -> MatchStatus.COMING_SOON
            "live" in classes || "started" in classes ||
                rawStat.contains("جارية") || rawStat.contains("مباشر") ||
                rawStat.contains("الشوط") || rawStat.contains("استراحة") -> MatchStatus.LIVE
            else -> MatchStatus.NOT_STARTED
        }

        val infoHtml = MT_INFO_BLOCK_REGEX.find(block)?.groupValues?.get(1).orEmpty()
        val infoItems = LI_SPAN_REGEX.findAll(infoHtml)
            .map { cleanHtmlText(it.groupValues[1]) }
            .toList()
        val channelLabel = infoItems.getOrNull(0)
            ?.takeIf { it.isNotBlank() && !it.contains("غير معروف") }
            .orEmpty()
        val leagueName = infoItems.getOrNull(2)
            ?.takeIf { it.isNotBlank() && !it.contains("غير معروف") }
            .orEmpty()

        val anchorAttrs = WATCH_ANCHOR_REGEX.find(block)?.groupValues?.get(1).orEmpty()
        val rawHref = ATTR_HREF_REGEX.find(anchorAttrs)?.groupValues?.get(1).orEmpty().trim()
        val titleAttr = ATTR_TITLE_REGEX.find(anchorAttrs)?.groupValues?.get(1).orEmpty()

        val resolvedHref = resolveUrl(originBaseUrl, rawHref)
        val hrefPath = runCatching { Uri.parse(resolvedHref).path.orEmpty() }.getOrDefault("")
        val hasConcreteMatchPage = resolvedHref.isNotBlank() && hrefPath.isNotBlank() && hrefPath != "/"
        val watchUrl = if (hasConcreteMatchPage) {
            resolvedHref
        } else {
            buildLookupWatchUrl(originBaseUrl, homeName, awayName)
        }

        val dateOverride = DATE_IN_TITLE_REGEX.find(titleAttr)?.groupValues?.get(1)
        val startEpochMs = if (startIso.isNotBlank()) {
            MatchHtmlParser.parseIsoEpochMs(startIso)
        } else {
            parseSourceTimeToEpochMs(rawTimeText, sourceTz, dateOverride, nowMs)
        }
        val stopEpochMs = if (startEpochMs > 0L) startEpochMs + SportMatch.LIVE_WINDOW_MS else 0L

        val localTime = if (startEpochMs > 0L) {
            formatDeviceLocalTime(startEpochMs)
        } else {
            MatchHtmlParser.formatRawTime24Hour(normalizeDigits(rawTimeText)).ifBlank { "TBD" }
        }

        val externalId = MatchHtmlParser.extractExternalMatchId(watchUrl).orEmpty()
        val stableId = idAttr.ifBlank {
            externalId.ifBlank {
                "koora_${indexFallback}_${homeName.hashCode()}_${awayName.hashCode()}"
            }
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
            channelLabel = channelLabel,
            leagueName = leagueName
        )
    }

    internal fun detectSourceTimeZone(html: String): TimeZone {
        val tmzText = cleanHtmlText(TMZ_HEADER_REGEX.find(html)?.groupValues?.get(1).orEmpty())
        val lower = tmzText.lowercase(Locale.US)
        val tzId = when {
            lower.contains("مكة") || lower.contains("السعودية") || lower.contains("الرياض") -> "Asia/Riyadh"
            lower.contains("المغرب") || lower.contains("الدار البيضاء") -> "Africa/Casablanca"
            lower.contains("تونس") -> "Africa/Tunis"
            lower.contains("الجزائر") -> "Africa/Algiers"
            lower.contains("دبي") || lower.contains("الإمارات") || lower.contains("ابوظبي") || lower.contains("أبوظبي") -> "Asia/Dubai"
            lower.contains("غرينتش") || lower.contains("gmt") || lower.contains("utc") -> "UTC"
            else -> DEFAULT_SOURCE_TIMEZONE_ID
        }
        return TimeZone.getTimeZone(tzId)
    }

    internal fun parseSourceTimeToEpochMs(
        rawTime: String,
        sourceTz: TimeZone,
        explicitDateYmd: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val normalized = normalizeDigits(rawTime).trim()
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

        val cal = Calendar.getInstance(sourceTz, Locale.US)
        cal.timeInMillis = nowMs
        if (!explicitDateYmd.isNullOrBlank()) {
            val parts = explicitDateYmd.split("-")
            if (parts.size == 3) {
                val y = parts[0].toIntOrNull()
                val m = parts[1].toIntOrNull()
                val d = parts[2].toIntOrNull()
                if (y != null && m != null && d != null) {
                    cal.set(Calendar.YEAR, y)
                    cal.set(Calendar.MONTH, m - 1)
                    cal.set(Calendar.DAY_OF_MONTH, d)
                }
            }
        }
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

    internal fun extractCandidateServerTargets(html: String, baseUrl: String): List<CandidateServerTarget> {
        val out = ArrayList<CandidateServerTarget>()
        val seenUrls = HashSet<String>()

        fun addTarget(rawName: String, rawUrl: String) {
            val resolved = resolveUrl(baseUrl, rawUrl.replace("&amp;", "&").trim())
            if (resolved.isBlank() || resolved == "#" || isAdOrSocialUrl(resolved)) return
            if (!resolved.startsWith("http://", true) && !resolved.startsWith("https://", true)) return
            if (seenUrls.add(resolved)) {
                val cleanName = cleanHtmlText(rawName).ifBlank { "Server ${out.size + 1}" }
                out.add(CandidateServerTarget(cleanName, resolved))
            }
        }

        // 1. Parse `.video-serv` / `.servers-list` containers
        for (containerMatch in VIDEO_SERV_CONTAINER_REGEX.findAll(html)) {
            val inner = containerMatch.groupValues[1]
            for (tagMatch in SERVER_TAG_REGEX.findAll(inner)) {
                val attrs = tagMatch.groupValues[2]
                val label = tagMatch.groupValues[3]
                val attrUrl = DATA_TARGET_ATTR_REGEX.find(attrs)?.groupValues?.get(1)
                    ?: ONCLICK_URL_REGEX.find(attrs)?.groupValues?.get(1)
                if (!attrUrl.isNullOrBlank() && attrUrl != "#") {
                    addTarget(label, attrUrl)
                }
            }
        }

        // 2. Parse inline non-ad iframes (e.g. `.server-body iframe`, `#yalla-ajax-server iframe`, or embed)
        for (iframeUrl in extractValidIframes(html, baseUrl)) {
            addTarget("Server ${out.size + 1}", iframeUrl)
        }

        return out
    }

    private fun extractSubServerTabs(html: String, baseUrl: String): List<CandidateServerTarget> {
        val out = ArrayList<CandidateServerTarget>()
        val seen = HashSet<String>()
        for (containerMatch in VIDEO_SERV_CONTAINER_REGEX.findAll(html)) {
            val inner = containerMatch.groupValues[1]
            for (tagMatch in SERVER_TAG_REGEX.findAll(inner)) {
                val attrs = tagMatch.groupValues[2]
                val label = cleanHtmlText(tagMatch.groupValues[3])
                val url = DATA_TARGET_ATTR_REGEX.find(attrs)?.groupValues?.get(1)
                    ?: ONCLICK_URL_REGEX.find(attrs)?.groupValues?.get(1)
                    ?: continue
                val resolved = resolveUrl(baseUrl, url.replace("&amp;", "&"))
                if (resolved.startsWith("http", true) && !isAdOrSocialUrl(resolved) && seen.add(resolved)) {
                    out.add(CandidateServerTarget(label.ifBlank { "Server ${out.size + 1}" }, resolved))
                }
            }
        }
        if (out.isEmpty()) {
            for (tabMatch in SERV_TAB_LINK_REGEX.findAll(html)) {
                val attrs = tabMatch.groupValues[2]
                val label = cleanHtmlText(tabMatch.groupValues[3])
                val url = DATA_TARGET_ATTR_REGEX.find(attrs)?.groupValues?.get(1) ?: continue
                val resolved = resolveUrl(baseUrl, url.replace("&amp;", "&"))
                if (resolved.startsWith("http", true) && !isAdOrSocialUrl(resolved) && seen.add(resolved)) {
                    out.add(CandidateServerTarget(label.ifBlank { "Server ${out.size + 1}" }, resolved))
                }
            }
        }
        return out
    }

    private suspend fun tryLoadAdminAjaxServers(
        html: String,
        matchPageUrl: String,
        postFetcher: suspend (url: String, referer: String, params: Map<String, String>) -> HttpFetchResult
    ): String? {
        val ajaxUrlRaw = ADMIN_AJAX_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val ajaxUrl = resolveUrl(matchPageUrl, ajaxUrlRaw)
        val action = AJAX_ACTION_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val postId = POST_ID_REGEX.find(html)?.groupValues?.get(1).orEmpty()
        val nonce = AJAX_NONCE_REGEX.find(html)?.groupValues?.get(1).orEmpty()

        val params = LinkedHashMap<String, String>()
        params["action"] = action
        if (postId.isNotEmpty()) {
            params["post_id"] = postId
            params["id"] = postId
        }
        if (nonce.isNotEmpty()) {
            params["nonce"] = nonce
        }

        return runCatching {
            postFetcher(ajaxUrl, matchPageUrl, params).body
        }.getOrNull()
    }

    internal fun extractDirectPlayableServers(
        html: String,
        pageUrl: String,
        defaultName: String
    ): List<MatchServer> {
        val origin = deriveOriginHeader(pageUrl)
        val referer = pageUrl
        val candidates = LinkedHashSet<String>()

        fun collectFromSource(text: String) {
            // 1. Direct .m3u8 / .mpd / .mp4 URLs (including escaped slashes)
            for (m in DIRECT_MEDIA_URL_REGEX.findAll(text)) {
                val raw = m.groupValues[1].replace("\\/", "/").replace("&amp;", "&").trim()
                if (raw.startsWith("http", true)) candidates.add(raw)
            }
            // 2. HTML <video> / <source>
            for (m in MEDIA_SRC_REGEX.findAll(text)) {
                val resolved = resolveUrl(pageUrl, m.groupValues[1].replace("&amp;", "&"))
                if (resolved.startsWith("http", true) && !resolved.endsWith(".gif", true)) {
                    candidates.add(resolved)
                }
            }
            // 3. JS player config (`source:`, `file:`, `hlsUrl:`, `loadSource(...)`)
            for (m in JS_PLAYER_CONFIG_REGEX.findAll(text)) {
                val raw = m.groupValues[1].replace("\\/", "/").replace("&amp;", "&").trim()
                if (isDirectMediaUrl(raw)) candidates.add(raw)
            }
            for (m in HLS_LOAD_SOURCE_REGEX.findAll(text)) {
                val resolved = resolveUrl(pageUrl, m.groupValues[1].replace("\\/", "/"))
                if (resolved.startsWith("http", true)) candidates.add(resolved)
            }
            // 4. Base64-encoded atob(...) stream URLs
            for (m in ATOB_REGEX.findAll(text)) {
                val decoded = decodeBase64Safe(m.groupValues[1]) ?: continue
                if (isDirectMediaUrl(decoded)) {
                    candidates.add(decoded.trim())
                }
            }
        }

        collectFromSource(html)
        if (html.contains("eval(function(p,a,c,k,e,")) {
            val unpacked = unpackDeanEdwardsScripts(html)
            if (unpacked.isNotBlank()) {
                collectFromSource(unpacked)
            }
        }

        if (candidates.isEmpty()) return emptyList()

        val list = candidates.toList()
        val primary = list.first()
        return listOf(
            MatchServer(
                name = defaultName,
                streamUrl = primary,
                fallbackUrls = list.drop(1),
                referer = referer,
                origin = origin,
                isHls = isHlsUrl(primary)
            )
        )
    }

    internal fun extractValidIframes(html: String, baseUrl: String): List<String> {
        val out = LinkedHashSet<String>()

        fun scan(sourceText: String) {
            for (tagMatch in IFRAME_TAG_REGEX.findAll(sourceText)) {
                val attrs = tagMatch.groupValues[1]
                val rawSrc = IFRAME_SRC_ATTR_REGEX.find(attrs)?.groupValues?.get(1)?.trim() ?: continue
                val resolved = resolveUrl(baseUrl, rawSrc.replace("&amp;", "&"))
                if (resolved.startsWith("http", true) && !isAdOrSocialUrl(resolved)) {
                    out.add(resolved)
                }
            }
            for (m in ATOB_REGEX.findAll(sourceText)) {
                val decoded = decodeBase64Safe(m.groupValues[1]) ?: continue
                if (decoded.contains("<iframe", ignoreCase = true)) {
                    for (tagMatch in IFRAME_TAG_REGEX.findAll(decoded)) {
                        val attrs = tagMatch.groupValues[1]
                        val rawSrc = IFRAME_SRC_ATTR_REGEX.find(attrs)?.groupValues?.get(1)?.trim() ?: continue
                        val resolved = resolveUrl(baseUrl, rawSrc.replace("&amp;", "&"))
                        if (resolved.startsWith("http", true) && !isAdOrSocialUrl(resolved)) {
                            out.add(resolved)
                        }
                    }
                } else {
                    val trimmed = decoded.trim()
                    if (trimmed.startsWith("http", true) && !isDirectMediaUrl(trimmed) && !isAdOrSocialUrl(trimmed)) {
                        out.add(trimmed)
                    }
                }
            }
        }

        scan(html)
        if (html.contains("eval(function(p,a,c,k,e,")) {
            val unpacked = unpackDeanEdwardsScripts(html)
            if (unpacked.isNotBlank()) scan(unpacked)
        }
        return out.toList()
    }

    /**
     * Unpacks Dean Edwards `eval(function(p,a,c,k,e,d){...}('payload',radix,count,'words'.split('|'),0,{}))`
     * blocks used by many Arabic embed players (AlbaPlayer / Clappr wrappers).
     */
    internal fun unpackDeanEdwardsScripts(html: String): String {
        val packerRegex = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('((?:\\.|[^'\\])*)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'((?:\\.|[^'\\])*)'\.split\(['"]\|['"]\)""",
            RegexOption.DOT_MATCHES_ALL
        )
        val wordTokenRegex = Regex("""\b\w+\b""")
        val sb = StringBuilder()
        for (m in packerRegex.findAll(html)) {
            val payload = m.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
            val radix = m.groupValues[2].toIntOrNull()?.coerceIn(2, 62) ?: continue
            val count = m.groupValues[3].toIntOrNull() ?: continue
            val words = m.groupValues[4].split('|')
            if (words.isEmpty() || count <= 0) continue

            val unpacked = wordTokenRegex.replace(payload) { token ->
                val idx = decodeBaseN(token.value, radix)
                if (idx != null && idx in words.indices && words[idx].isNotEmpty()) {
                    words[idx]
                } else {
                    token.value
                }
            }
            sb.append(unpacked).append('\n')
        }
        return sb.toString()
    }

    private fun decodeBaseN(token: String, radix: Int): Int? {
        if (token.isEmpty()) return null
        var value = 0
        for (ch in token) {
            val digit = when (ch) {
                in '0'..'9' -> ch - '0'
                in 'a'..'z' -> 10 + (ch - 'a')
                in 'A'..'Z' -> 36 + (ch - 'A')
                else -> return null
            }
            if (digit >= radix) return null
            value = value * radix + digit
        }
        return value
    }

    internal fun findMatchUrlInSitemap(sitemapXml: String, homeName: String, awayName: String): String? {
        val hNorm = normalizeTeamForMatch(homeName)
        val aNorm = normalizeTeamForMatch(awayName)
        var bestUrl: String? = null
        var bestScore = 0

        for (m in SITEMAP_LOC_REGEX.findAll(sitemapXml)) {
            val url = m.groupValues[1].trim()
            if (!url.contains("/matches/", ignoreCase = true) || url.endsWith("/matches/", true)) continue
            val decoded = runCatching { URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
            val normSlug = normalizeTeamForMatch(decoded.replace('-', ' ').replace('/', ' '))
            var score = 0
            if (hNorm.isNotBlank() && normSlug.contains(hNorm)) score += 2
            if (aNorm.isNotBlank() && normSlug.contains(aNorm)) score += 2
            if (score == 4) return url
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
            }
        }
        return if (bestScore >= 2) bestUrl else null
    }

    private fun findMatchUrlInHtmlLinks(
        html: String,
        baseUrl: String,
        homeName: String,
        awayName: String
    ): String? {
        val hNorm = normalizeTeamForMatch(homeName)
        val aNorm = normalizeTeamForMatch(awayName)
        val linkRegex = Regex("""href=["']([^"']*matches/[^"']+)["']""", RegexOption.IGNORE_CASE)
        for (m in linkRegex.findAll(html)) {
            val resolved = resolveUrl(baseUrl, m.groupValues[1])
            val decoded = runCatching { URLDecoder.decode(resolved, "UTF-8") }.getOrDefault(resolved)
            val normSlug = normalizeTeamForMatch(decoded.replace('-', ' ').replace('/', ' '))
            if ((hNorm.isNotBlank() && normSlug.contains(hNorm)) &&
                (aNorm.isNotBlank() && normSlug.contains(aNorm))
            ) {
                return resolved
            }
        }
        return null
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

    private fun buildLookupWatchUrl(originBaseUrl: String, homeName: String, awayName: String): String {
        val encOrigin = URLEncoder.encode(originBaseUrl, "UTF-8")
        val encHome = URLEncoder.encode(homeName, "UTF-8")
        val encAway = URLEncoder.encode(awayName, "UTF-8")
        return "$LOOKUP_SCHEME://match?origin=$encOrigin&home=$encHome&away=$encAway"
    }

    private fun deduplicateServers(servers: List<MatchServer>): List<MatchServer> {
        if (servers.isEmpty()) return emptyList()
        val seen = HashSet<String>(servers.size)
        val out = ArrayList<MatchServer>(servers.size)
        for (s in servers) {
            if (seen.add(s.streamUrl)) {
                out.add(s)
            }
        }
        return out
    }

    private fun extractLogoUrl(teamHtml: String, originBaseUrl: String): String {
        if (teamHtml.isBlank()) return ""
        val dataSrc = IMG_DATA_SRC_ONLY_REGEX.find(teamHtml)?.groupValues?.get(1)?.trim().orEmpty()
        val src = IMG_SRC_ONLY_REGEX.find(teamHtml)?.groupValues?.get(1)?.trim().orEmpty()
        val raw = when {
            dataSrc.isNotBlank() && !dataSrc.startsWith("data:image/gif", ignoreCase = true) -> dataSrc
            src.isNotBlank() && !src.startsWith("data:image/gif", ignoreCase = true) -> src
            else -> ""
        }
        return resolveUrl(originBaseUrl, raw)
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

    private fun deriveOriginHeader(url: String): String = deriveOriginBaseUrl(url).trimEnd('/')

    private fun isDirectMediaUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US).substringBefore('?')
        return lower.endsWith(".m3u8") || lower.endsWith(".mpd") || lower.endsWith(".mp4") ||
            url.contains(".m3u8?", ignoreCase = true) || url.contains(".mpd?", ignoreCase = true)
    }

    private fun isHlsUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        if (lower.contains(".mpd") || lower.contains(".mp4")) return false
        return lower.contains(".m3u8") || true
    }

    private fun isAdOrSocialUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return AD_OR_SOCIAL_HOST_TOKENS.any { lower.contains(it) }
    }

    private fun decodeBase64Safe(b64: String): String? {
        return runCatching {
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            String(bytes, Charsets.UTF_8)
        }.getOrNull()
    }

    internal fun normalizeDigits(raw: String): String {
        if (raw.isEmpty()) return raw
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - 0x0660)).toChar())
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - 0x06F0)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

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

    private suspend fun fetchWithFinalUrl(url: String, referer: String): HttpFetchResult {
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

    private suspend fun postFormWithFinalUrl(
        url: String,
        referer: String,
        params: Map<String, String>
    ): HttpFetchResult {
        val form = FormBody.Builder().apply {
            for ((k, v) in params) add(k, v)
        }.build()
        val request = Request.Builder()
            .url(url)
            .post(form)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
            .header("Referer", referer)
            .header("Origin", deriveOriginHeader(referer))
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Accept", "*/*")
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
                                if (cont.isActive) {
                                    cont.resumeWithException(IOException("HTTP ${resp.code}"))
                                }
                                return
                            }
                            val finalUrl = resp.request.url.toString()
                            val text = resp.body?.string().orEmpty()
                            if (cont.isActive) {
                                cont.resume(HttpFetchResult(finalUrl, text))
                            }
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                }
            })
        }
}
