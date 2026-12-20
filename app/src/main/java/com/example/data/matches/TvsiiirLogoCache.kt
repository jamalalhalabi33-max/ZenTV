package com.example.data.matches

import android.content.Context
import android.content.SharedPreferences
import com.example.data.image.TvImageLoader
import com.example.data.network.NetworkClients
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Lightweight single-fetch daily cache for crisp transparent WebP team crests from `https://tvsiiir.co/`.
 *
 * - Keeps the existing match schedule & stream source (`siretv.net`) completely unchanged.
 * - Fetches `https://tvsiiir.co/` **once** per cycle and caches the parsed team-logo index in
 *   SharedPreferences until **02:00 AM local time**.
 * - Deletes the cached index on the next app open after 02:00 AM (coordinated with
 *   [TvImageLoader.purgeMatchTeamLogosIfDue]) so logos refetch cleanly once per day.
 * - Uses strict match-pair + exact normalized/canonical club matching (never loose substrings)
 *   with ambiguity guards so a crest can never land on the wrong team or match.
 */
object TvsiiirLogoCache {

    const val SOURCE_URL = "https://tvsiiir.co/"
    private const val SOURCE_HOST_SUFFIX = "tvsiiir.co"
    private const val PREFS_NAME = "zentv_tvsiiir_logo_cache_v1"
    private const val KEY_INDEX_JSON = "index_json"
    private const val KEY_NEXT_PURGE_MS = "next_purge_ms"
    private const val FAILURE_RETRY_BACKOFF_MS = 60_000L
    private const val MAX_HTML_BYTES = 512 * 1024
    private const val AMBIGUOUS = "__AMBIGUOUS__"

    data class MatchLogoEntry(
        val homeName: String,
        val awayName: String,
        val homeSlug: String,
        val awaySlug: String,
        val homeLogo: String,
        val awayLogo: String
    )

    class LogoIndex internal constructor(val entries: List<MatchLogoEntry>) {
        private val uniqueByExactKey = HashMap<String, String>(entries.size * 4)
        private val uniqueByHint = HashMap<String, String>(entries.size * 4)
        private val pairByNormKey = HashMap<String, Pair<String, String>>(entries.size * 4)
        private val teamQualifierByLogo = HashMap<String, Set<String>>(entries.size * 2)

        init {
            fun recordUnique(map: HashMap<String, String>, key: String, url: String) {
                if (key.length < 2 || url.isBlank()) return
                val existing = map[key]
                when {
                    existing == null -> map[key] = url
                    existing != url -> map[key] = AMBIGUOUS
                }
            }

            fun indexTeam(name: String, slug: String, logo: String) {
                if (logo.isBlank()) return
                val normName = FootballTeamLogoResolver.normalizeTeamName(name)
                if (normName.isNotEmpty()) {
                    recordUnique(uniqueByExactKey, normName, logo)
                }
                val normSlug = normalizeSlugKey(slug)
                if (normSlug.isNotEmpty()) {
                    recordUnique(uniqueByExactKey, normSlug, logo)
                }
                val hintFromName = FootballTeamLogoResolver.lookupWikipediaTitleHint(name)
                val hintFromSlug = if (normSlug.isNotEmpty()) {
                    FootballTeamLogoResolver.lookupWikipediaTitleHint(normSlug)
                } else null
                val canonicalHint = hintFromName ?: hintFromSlug
                if (canonicalHint != null) {
                    val normHint = FootballTeamLogoResolver.normalizeTeamName(canonicalHint)
                    if (normHint.isNotEmpty()) {
                        recordUnique(uniqueByHint, normHint, logo)
                    }
                }
                val qualifiers = extractQualifiers(name, slug)
                if (qualifiers.isNotEmpty()) {
                    teamQualifierByLogo[logo] = qualifiers
                }
            }

            for (entry in entries) {
                indexTeam(entry.homeName, entry.homeSlug, entry.homeLogo)
                indexTeam(entry.awayName, entry.awaySlug, entry.awayLogo)

                val hKeys = teamKeys(entry.homeName, entry.homeSlug)
                val aKeys = teamKeys(entry.awayName, entry.awaySlug)
                for (hk in hKeys) {
                    for (ak in aKeys) {
                        pairByNormKey["$hk||$ak"] = entry.homeLogo to entry.awayLogo
                        pairByNormKey["$ak||$hk"] = entry.awayLogo to entry.homeLogo
                    }
                }
            }
        }

        fun isEmpty(): Boolean = entries.isEmpty()

        fun resolvePair(homeName: String, awayName: String): Pair<String?, String?> {
            if (entries.isEmpty()) return null to null

            // 1. Highest-confidence: exact match-pair lookup (immune to namesake clubs like Al Ahly Egypt vs Al-Ahli Saudi)
            val hKeys = teamKeys(homeName, "")
            val aKeys = teamKeys(awayName, "")
            for (hk in hKeys) {
                for (ak in aKeys) {
                    val hit = pairByNormKey["$hk||$ak"]
                    if (hit != null) {
                        return hit.first.takeIf { it.isNotBlank() } to hit.second.takeIf { it.isNotBlank() }
                    }
                }
            }

            // 2. Strict unique single-team lookup (exact normalized name/slug or exact canonical Wikipedia club identity)
            return resolveSingleTeam(homeName) to resolveSingleTeam(awayName)
        }

        fun resolveSingleTeam(teamName: String): String? {
            if (entries.isEmpty() || teamName.isBlank()) return null
            val norm = FootballTeamLogoResolver.normalizeTeamName(teamName)
            val normSlug = normalizeSlugKey(teamName)
            val targetQualifiers = extractQualifiers(teamName, "")

            fun accept(candidate: String?): String? {
                if (candidate.isNullOrBlank() || candidate == AMBIGUOUS) return null
                if (targetQualifiers.isNotEmpty()) {
                    val candidateQualifiers = teamQualifierByLogo[candidate]
                    // If the target explicitly specifies a country/qualifier (e.g. "السعودي" vs "المصري")
                    // and the cached logo belongs to a different qualifier, reject to prevent wrong crests.
                    if (!candidateQualifiers.isNullOrEmpty() && candidateQualifiers.intersect(targetQualifiers).isEmpty()) {
                        return null
                    }
                    // Also guard specific Arabic namesake clubs when target has a qualifier but cached entry had none
                    if (candidateQualifiers.isNullOrEmpty() && isAmbiguousClubStem(norm)) {
                        return null
                    }
                }
                return candidate
            }

            if (norm.isNotEmpty()) {
                accept(uniqueByExactKey[norm])?.let { return it }
            }
            if (normSlug.isNotEmpty()) {
                accept(uniqueByExactKey[normSlug])?.let { return it }
            }
            val hint = FootballTeamLogoResolver.lookupWikipediaTitleHint(teamName)
            if (hint != null) {
                val normHint = FootballTeamLogoResolver.normalizeTeamName(hint)
                if (normHint.isNotEmpty()) {
                    accept(uniqueByHint[normHint])?.let { return it }
                }
            }
            return null
        }

        companion object {
            val EMPTY = LogoIndex(emptyList())

            private fun teamKeys(name: String, slug: String): Set<String> {
                val out = LinkedHashSet<String>(4)
                val normName = FootballTeamLogoResolver.normalizeTeamName(name)
                if (normName.isNotEmpty()) out.add(normName)
                val normSlug = normalizeSlugKey(slug)
                if (normSlug.isNotEmpty()) out.add(normSlug)
                val hint = FootballTeamLogoResolver.lookupWikipediaTitleHint(name)
                    ?: if (normSlug.isNotEmpty()) FootballTeamLogoResolver.lookupWikipediaTitleHint(normSlug) else null
                if (hint != null) {
                    val nh = FootballTeamLogoResolver.normalizeTeamName(hint)
                    if (nh.isNotEmpty()) out.add(nh)
                }
                return out
            }

            private fun isAmbiguousClubStem(norm: String): Boolean {
                val noAl = FootballTeamLogoResolver.stripArabicDefiniteArticle(norm)
                return noAl.startsWith("اهلي") ||
                    noAl.startsWith("اتحاد") ||
                    noAl.startsWith("شباب") ||
                    noAl.startsWith("نصر") ||
                    noAl.startsWith("هلال") ||
                    noAl.startsWith("وحده") ||
                    noAl.startsWith("فيصلي") ||
                    noAl.startsWith("جيش") ||
                    noAl.startsWith("شرطه")
            }
        }
    }

    private val fetchMutex = Mutex()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedIndex: LogoIndex = LogoIndex.EMPTY

    @Volatile
    private var cacheCycleEndMs: Long = 0L

    @Volatile
    private var cacheLoaded: Boolean = false

    @Volatile
    private var lastFailureAtMs: Long = 0L

    @Volatile
    internal var sourceUrlOverride: String? = null

    private val MATCH_BLOCK_SPLIT = "<div class=\"AY_Match"
    private val TM1_REGEX =
        Regex("""<div[^>]*class=["'][^"']*\bMT_Team\s+TM1\b[^"']*["'][^>]*>(.*?)(?=<div[^>]*class=["'][^"']*\bMT_Data\b|<div[^>]*class=["'][^"']*\bMT_Team\s+TM2\b)""", RegexOption.DOT_MATCHES_ALL)
    private val TM2_REGEX =
        Regex("""<div[^>]*class=["'][^"']*\bMT_Team\s+TM2\b[^"']*["'][^>]*>(.*?)(?=<div[^>]*class=["'][^"']*\bMT_Info\b|<a\s+href=|</div>\s*</div>\s*</div>)""", RegexOption.DOT_MATCHES_ALL)
    private val TM_NAME_REGEX =
        Regex("""<div[^>]*class=["'][^"']*\bTM_Name\b[^"']*["'][^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
    private val IMG_TAG_REGEX = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ATTR_DATA_SRC_REGEX = Regex("""\bdata-(?:lazy-)?src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ATTR_SRC_REGEX = Regex("""\bsrc=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ATTR_ALT_REGEX = Regex("""\balt=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    private val MATCH_HREF_REGEX =
        Regex("""<a\s+[^>]*href=["'](https?://[^"']*/matches/([^"'/?#]+)[^"']*)["']""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""<[^>]*>""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val SLUG_TRAILING_STOP_REGEX = Regex("""-(?:fc|sc|cf|ac|afc|fk|sk|bk)$""")
    private val SLUG_LEADING_STOP_REGEX = Regex("""^(?:fc|sc|cf|ac|afc|fk|sk|bk)-""")
    private val SLUG_CUTOFF_REGEX = Regex("""-(?:%d9%81%d9%8a|في|20\d{2})-.*$""", RegexOption.IGNORE_CASE)

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    private fun prefs(): SharedPreferences? {
        val ctx = appContext ?: return null
        return runCatching { ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }.getOrNull()
    }

    /**
     * Deletes the cached `tvsiiir.co` logo URL index when the local 02:00 AM purge deadline has passed.
     * Safe to invoke from background threads on every app open.
     */
    fun purgeIfDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        val sp = prefs() ?: run {
            if (cacheCycleEndMs in 1L..nowMs) {
                cachedIndex = LogoIndex.EMPTY
                cacheCycleEndMs = 0L
                cacheLoaded = false
                lastFailureAtMs = 0L
                return true
            }
            return false
        }
        val nextPurgeMs = sp.getLong(KEY_NEXT_PURGE_MS, 0L)
        if (nextPurgeMs <= 0L) {
            sp.edit().putLong(KEY_NEXT_PURGE_MS, TvImageLoader.computeNextLocal02AmMs(nowMs)).apply()
            return false
        }
        if (nowMs < nextPurgeMs) return false

        cachedIndex = LogoIndex.EMPTY
        cacheCycleEndMs = 0L
        cacheLoaded = false
        lastFailureAtMs = 0L
        sp.edit()
            .remove(KEY_INDEX_JSON)
            .putLong(KEY_NEXT_PURGE_MS, TvImageLoader.computeNextLocal02AmMs(nowMs))
            .apply()
        return true
    }

    /**
     * Returns the current day-cycle [LogoIndex], performing at most **one** HTTP GET to
     * `https://tvsiiir.co/` per cycle (cached in memory + SharedPreferences until local 02:00 AM).
     */
    suspend fun ensureIndex(
        client: OkHttpClient = NetworkClients.matchClient,
        nowMs: Long = System.currentTimeMillis()
    ): LogoIndex = withContext(Dispatchers.IO) {
        // Fast path: already loaded and valid until next 02:00 AM
        if (cacheLoaded && cacheCycleEndMs > nowMs) {
            return@withContext cachedIndex
        }

        fetchMutex.withLock {
            val checkNow = System.currentTimeMillis().takeIf { nowMs <= 0L } ?: nowMs
            purgeIfDue(checkNow)

            if (cacheLoaded && cacheCycleEndMs > checkNow) {
                return@withLock cachedIndex
            }

            // Try disk cache first (zero network across app restarts until 02:00 AM)
            val diskLoaded = readDiskCache(checkNow)
            if (diskLoaded != null) {
                cachedIndex = diskLoaded.first
                cacheCycleEndMs = diskLoaded.second
                cacheLoaded = true
                return@withLock cachedIndex
            }

            // Short retry backoff on transient network outage (never poisons cache until 02:00 AM)
            if (lastFailureAtMs > 0L && checkNow - lastFailureAtMs < FAILURE_RETRY_BACKOFF_MS) {
                return@withLock cachedIndex
            }

            val url = sourceUrlOverride ?: SOURCE_URL
            val fetched = runCatching { fetchAndParse(client, url) }.getOrNull()
            if (fetched != null && !fetched.isEmpty()) {
                val nextPurge = TvImageLoader.computeNextLocal02AmMs(checkNow)
                cachedIndex = fetched
                cacheCycleEndMs = nextPurge
                cacheLoaded = true
                lastFailureAtMs = 0L
                writeDiskCache(fetched, nextPurge)
            } else {
                lastFailureAtMs = checkNow
            }
            cachedIndex
        }
    }

    /**
     * Applies crisp `tvsiiir.co` team logos onto matches fetched from the primary source (`siretv.net`)
     * without changing match schedules, IDs, scores, statuses, or stream links.
     */
    fun applyLogosToMatches(matches: List<SportMatch>, index: LogoIndex = cachedIndex): List<SportMatch> {
        if (matches.isEmpty() || index.isEmpty()) return matches
        return matches.map { match ->
            val (newHome, newAway) = index.resolvePair(match.homeName, match.awayName)
            val hLogo = newHome?.takeIf { it.isNotBlank() } ?: match.homeLogo
            val aLogo = newAway?.takeIf { it.isNotBlank() } ?: match.awayLogo
            if (hLogo != match.homeLogo || aLogo != match.awayLogo) {
                match.copy(homeLogo = hLogo, awayLogo = aLogo)
            } else {
                match
            }
        }
    }

    internal fun clearForTest() {
        cachedIndex = LogoIndex.EMPTY
        cacheCycleEndMs = 0L
        cacheLoaded = false
        lastFailureAtMs = 0L
        sourceUrlOverride = null
        prefs()?.edit()?.clear()?.commit()
    }

    internal fun parseIndexFromHtml(html: String): LogoIndex {
        if (html.isBlank()) return LogoIndex.EMPTY
        val parts = html.split(MATCH_BLOCK_SPLIT)
        if (parts.size <= 1) return LogoIndex.EMPTY

        val entries = ArrayList<MatchLogoEntry>(parts.size - 1)
        val seenKeys = HashSet<String>(parts.size)

        for (i in 1 until parts.size) {
            val rawBlock = MATCH_BLOCK_SPLIT + parts[i].substringBefore("<div class=\"AYa")
            val tm1 = TM1_REGEX.find(rawBlock)?.groupValues?.get(1) ?: continue
            val tm2 = TM2_REGEX.find(rawBlock)?.groupValues?.get(1) ?: continue

            val (homeName, homeLogo) = extractTeamNameAndLogo(tm1)
            val (awayName, awayLogo) = extractTeamNameAndLogo(tm2)
            if ((homeName.isBlank() || homeLogo.isBlank()) && (awayName.isBlank() || awayLogo.isBlank())) {
                continue
            }

            val slugSegment = MATCH_HREF_REGEX.find(rawBlock)?.groupValues?.get(2).orEmpty()
            val (homeSlug, awaySlug) = extractTeamSlugsFromMatchSlug(slugSegment)

            val dedupeKey = "$homeName|$awayName|$homeLogo|$awayLogo"
            if (seenKeys.add(dedupeKey)) {
                entries.add(
                    MatchLogoEntry(
                        homeName = homeName,
                        awayName = awayName,
                        homeSlug = homeSlug,
                        awaySlug = awaySlug,
                        homeLogo = homeLogo,
                        awayLogo = awayLogo
                    )
                )
            }
        }
        return if (entries.isEmpty()) LogoIndex.EMPTY else LogoIndex(entries)
    }

    private fun extractTeamNameAndLogo(teamBlock: String): Pair<String, String> {
        val rawName = TM_NAME_REGEX.find(teamBlock)?.groupValues?.get(1).orEmpty()
        var name = cleanText(rawName)
        val imgTag = IMG_TAG_REGEX.find(teamBlock)?.value.orEmpty()
        val rawUrl = ATTR_DATA_SRC_REGEX.find(imgTag)?.groupValues?.get(1)
            ?: ATTR_SRC_REGEX.find(imgTag)?.groupValues?.get(1)
            ?: ""
        if (name.isBlank()) {
            name = cleanText(ATTR_ALT_REGEX.find(imgTag)?.groupValues?.get(1).orEmpty())
        }
        val logoUrl = sanitizeLogoUrl(rawUrl)
        return name to logoUrl
    }

    private fun sanitizeLogoUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val normalized = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> return ""
        }
        val lowerPath = normalized.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        if (!lowerPath.contains(SOURCE_HOST_SUFFIX)) return ""
        if (lowerPath.endsWith(".svg") || lowerPath.endsWith(".svgz")) return ""
        return normalized
    }

    internal fun extractTeamSlugsFromMatchSlug(rawSlug: String): Pair<String, String> {
        if (rawSlug.isBlank()) return "" to ""
        val decoded = runCatching { URLDecoder.decode(rawSlug, "UTF-8") }.getOrDefault(rawSlug)
        val vsIdx = decoded.indexOf("-vs-")
        if (vsIdx <= 0) return "" to ""
        val homePart = decoded.substring(0, vsIdx).trim('-')
        val rightRaw = decoded.substring(vsIdx + 4)
        val awayPart = rightRaw.replace(SLUG_CUTOFF_REGEX, "").trim('-')
        return homePart to awayPart
    }

    private fun normalizeSlugKey(slug: String): String {
        if (slug.isBlank()) return ""
        var s = slug.lowercase(Locale.US)
            .replace(SLUG_LEADING_STOP_REGEX, "")
            .replace(SLUG_TRAILING_STOP_REGEX, "")
            .replace('-', ' ')
            .replace('_', ' ')
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        if (s.endsWith(" fc") || s.endsWith(" sc") || s.endsWith(" cf") || s.endsWith(" ac")) {
            s = s.dropLast(3).trim()
        }
        return s
    }

    private fun extractQualifiers(name: String, slug: String): Set<String> {
        val combined = "${FootballTeamLogoResolver.normalizeTeamName(name)} ${slug.lowercase(Locale.US)}"
        val out = HashSet<String>(2)
        if (combined.contains("السعودي") || combined.contains("saudi") || combined.contains("jeddah") || combined.contains("riyadh")) {
            out.add("saudi")
        }
        if (combined.contains("المصري") || combined.contains("egypt") || combined.contains("cairo") || combined.contains("al ahly sc") || combined.contains("al-ahly-sc")) {
            out.add("egypt")
        }
        if (combined.contains("الاماراتي") || combined.contains("uae") || combined.contains("dubai") || combined.contains("abudhabi")) {
            out.add("uae")
        }
        if (combined.contains("القطري") || combined.contains("qatar") || combined.contains("doha")) {
            out.add("qatar")
        }
        if (combined.contains("البحريني") || combined.contains("bahrain")) {
            out.add("bahrain")
        }
        if (combined.contains("الاردني") || combined.contains("jordan")) {
            out.add("jordan")
        }
        if (combined.contains("السوري") || combined.contains("syria")) {
            out.add("syria")
        }
        if (combined.contains("التونسي") || combined.contains("tunisia")) {
            out.add("tunisia")
        }
        if (combined.contains("المغربي") || combined.contains("morocco")) {
            out.add("morocco")
        }
        if (combined.contains("الجزائري") || combined.contains("algeria")) {
            out.add("algeria")
        }
        return out
    }

    private fun cleanText(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw
            .replace(HTML_TAG_REGEX, " ")
            .replace("&amp;", "&")
            .replace("&nbsp;", " ")
            .replace("&#039;", "'")
            .replace("&quot;", "\"")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun fetchAndParse(client: OkHttpClient, url: String): LogoIndex? {
        val fastClient = client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
            .header("Referer", SOURCE_URL)
            .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
            .build()
        fastClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body ?: return null
            val len = body.contentLength()
            if (len > MAX_HTML_BYTES * 2) return null
            val text = body.string()
            if (text.isBlank()) return null
            return parseIndexFromHtml(text)
        }
    }

    private fun readDiskCache(nowMs: Long): Pair<LogoIndex, Long>? {
        val sp = prefs() ?: return null
        val nextPurgeMs = sp.getLong(KEY_NEXT_PURGE_MS, 0L)
        if (nextPurgeMs <= nowMs) return null
        val jsonStr = sp.getString(KEY_INDEX_JSON, null) ?: return null
        if (jsonStr.isBlank()) return null
        val index = deserializeIndex(jsonStr) ?: return null
        if (index.isEmpty()) return null
        return index to nextPurgeMs
    }

    private fun writeDiskCache(index: LogoIndex, nextPurgeMs: Long) {
        val sp = prefs() ?: return
        val json = serializeIndex(index)
        sp.edit()
            .putString(KEY_INDEX_JSON, json)
            .putLong(KEY_NEXT_PURGE_MS, nextPurgeMs)
            .apply()
    }

    internal fun serializeIndex(index: LogoIndex): String {
        val arr = JSONArray()
        for (e in index.entries) {
            arr.put(
                JSONObject().apply {
                    put("h", e.homeName)
                    put("a", e.awayName)
                    put("hs", e.homeSlug)
                    put("as", e.awaySlug)
                    put("hl", e.homeLogo)
                    put("al", e.awayLogo)
                }
            )
        }
        return arr.toString()
    }

    internal fun deserializeIndex(jsonStr: String): LogoIndex? {
        return runCatching {
            val arr = JSONArray(jsonStr)
            val entries = ArrayList<MatchLogoEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                entries.add(
                    MatchLogoEntry(
                        homeName = o.optString("h"),
                        awayName = o.optString("a"),
                        homeSlug = o.optString("hs"),
                        awaySlug = o.optString("as"),
                        homeLogo = o.optString("hl"),
                        awayLogo = o.optString("al")
                    )
                )
            }
            if (entries.isEmpty()) LogoIndex.EMPTY else LogoIndex(entries)
        }.getOrNull()
    }
}
