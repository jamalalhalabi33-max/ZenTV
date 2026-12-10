package com.example.data.matches

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.StringReader
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import kotlin.math.max
import kotlin.math.min

/**
 * High-speed transparent PNG crest resolver backed by Football-Logos.cc (`julianYaman/football-logos`).
 *
 * Resolves clean transparent PNG crests directly from:
 * - Bulk index: `https://football-logos.cc/image-sitemap.xml.gz` (multi-image & sitemapindex aware, wallpaper/variant filtered)
 * - Fast CDN catalogs: `https://cdn.jsdelivr.net/gh/julianYaman/football-logos@main/catalog/v1/{country}.json`
 * - Parallel country HTML pages & site search fallback on `https://football-logos.cc/`
 *
 * Guarantees high match coverage and fast load times via:
 * - Concurrent per-country & sitemap fetching so visible matches populate immediately
 * - Comprehensive Arabic/multilingual club & 140+ national team mappings + qualifier stripping (`تحت 23`, `سيدات`, `U21`, etc.)
 * - Phonetic consonant-skeleton + bigram similarity fallback for unmapped clubs scoped by league & opponent country
 */
object FootballLogosCcResolver {

    const val DEFAULT_SITEMAP_URL = "https://football-logos.cc/image-sitemap.xml.gz"
    const val DEFAULT_CATALOG_BASE_URL = "https://cdn.jsdelivr.net/gh/julianYaman/football-logos@main/catalog/v1"
    const val DEFAULT_SITE_BASE_URL = "https://football-logos.cc"

    private const val PREFS_NAME = "zentv_football_logos_cc_v2"
    private const val KEY_INDEX_TS = "index_ts_ms"
    private const val KEY_INDEX_JSON = "index_entries_json"
    private const val KEY_TEAM_MAP_PREFIX = "team_"
    private const val INDEX_TTL_MS = 24L * 60L * 60_000L
    private const val NEGATIVE_RETRY_COOLDOWN_MS = 45_000L

    @Volatile
    internal var sitemapUrlOverride: String? = null

    @Volatile
    internal var catalogBaseUrlOverride: String? = null

    @Volatile
    internal var siteBaseUrlOverride: String? = null

    @Volatile
    private var appContext: Context? = null

    data class LogoEntry(
        val country: String,
        val slug: String,
        val normTitle: String,
        val imageUrl: String,
        val isNational: Boolean
    )

    internal data class MatchQueryContext(
        val preferredCountries: List<String>,
        val strictCountry: Boolean,
        val isNationalContext: Boolean
    )

    private val memoryResolvedCache = ConcurrentHashMap<String, String>()
    private val negativeAttemptMs = ConcurrentHashMap<String, Long>()
    private val fetchedCountryKeys = ConcurrentHashMap.newKeySet<String>()
    private val searchedQueries = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var indexedEntries: List<LogoEntry> = emptyList()

    @Volatile
    private var indexLoadedAtMs: Long = 0L

    private val indexLock = Any()

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    fun clearCachesForTest() {
        memoryResolvedCache.clear()
        negativeAttemptMs.clear()
        fetchedCountryKeys.clear()
        searchedQueries.clear()
        synchronized(indexLock) {
            indexedEntries = emptyList()
            indexLoadedAtMs = 0L
        }
        prefs()?.edit()?.clear()?.commit()
    }

    private fun prefs(): SharedPreferences? {
        val ctx = appContext ?: return null
        return runCatching { ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }.getOrNull()
    }

    internal fun buildMatchContext(
        teamRaw: String,
        opponentRaw: String,
        leagueRaw: String
    ): MatchQueryContext {
        val normTeam = stripMatchQualifiers(normalizeName(teamRaw))
        val normLeague = normalizeName(leagueRaw)
        val normOpponent = stripMatchQualifiers(normalizeName(opponentRaw))

        val explicitCountries = LinkedHashSet<String>()
        inferExplicitCountriesFromTeamName(normTeam).forEach { explicitCountries.add(it) }

        val leagueInfo = inferCountriesFromLeague(normLeague)
        val opponentCountry = inferUnambiguousTeamCountries(normOpponent)

        val preferred = LinkedHashSet<String>()
        preferred.addAll(explicitCountries)
        if (leagueInfo.countries.isNotEmpty()) {
            preferred.addAll(leagueInfo.countries)
        }
        preferred.addAll(opponentCountry)

        val teamIsNationalAlias = NATIONAL_TEAM_ALIASES.containsKey(normTeam) ||
            NATIONAL_TEAM_ALIASES.containsKey(stripArabicDefiniteArticle(normTeam))
        val oppIsNationalAlias = NATIONAL_TEAM_ALIASES.containsKey(normOpponent) ||
            NATIONAL_TEAM_ALIASES.containsKey(stripArabicDefiniteArticle(normOpponent))

        val isNational = leagueInfo.isNational ||
            normalizeName(teamRaw).startsWith("منتخب ") ||
            normalizeName(opponentRaw).startsWith("منتخب ") ||
            (teamIsNationalAlias && oppIsNationalAlias)

        if (isNational) {
            COUNTRY_SLUG_FOR_NATIONAL_ALIAS[normTeam]?.let { preferred.add(it) }
            COUNTRY_SLUG_FOR_NATIONAL_ALIAS[stripArabicDefiniteArticle(normTeam)]?.let { preferred.add(it) }
        }

        val strict = explicitCountries.isNotEmpty() || leagueInfo.strictDomestic

        return MatchQueryContext(
            preferredCountries = preferred.toList(),
            strictCountry = strict,
            isNationalContext = isNational
        )
    }

    fun getCachedLogoUrl(
        teamRaw: String,
        opponentRaw: String = "",
        leagueRaw: String = ""
    ): String {
        if (teamRaw.isBlank()) return ""
        val ctx = buildMatchContext(teamRaw, opponentRaw, leagueRaw)
        val key = buildCacheKey(teamRaw, ctx)
        memoryResolvedCache[key]?.let { return it }

        val disk = prefs()?.getString(KEY_TEAM_MAP_PREFIX + key, null).orEmpty()
        if (disk.isNotEmpty() && isValidLogosCcPng(disk)) {
            memoryResolvedCache[key] = disk
            return disk
        }

        // Fast zero-network match if catalog index is already in memory
        val entries = indexedEntries
        if (entries.isNotEmpty()) {
            val matched = selectBestLogoEntry(teamRaw, ctx, entries)
            if (matched != null) {
                cacheResolvedUrl(key, matched.imageUrl)
                return matched.imageUrl
            }
        }
        return ""
    }

    suspend fun prefetchLogosForMatches(
        client: OkHttpClient,
        matches: List<SportMatch>,
        nowMs: Long = System.currentTimeMillis(),
        onBatchProgress: (suspend () -> Unit)? = null
    ) = coroutineScope {
        if (matches.isEmpty()) return@coroutineScope

        // 0. Hydrate fast from disk cache if valid
        tryLoadIndexFromDisk(nowMs)

        // Launch global sitemap fetch asynchronously ONLY if index cache is empty or expired
        val needGlobalSitemap = indexedEntries.isEmpty() || (nowMs - indexLoadedAtMs !in 0L..INDEX_TTL_MS)
        val sitemapDeferred = if (needGlobalSitemap) {
            async(Dispatchers.IO) {
                val entries = fetchSitemapEntries(client)
                if (entries.isNotEmpty()) {
                    mergeEntries(entries, markGlobalTimestamp = nowMs)
                }
                entries
            }
        } else null

        // Collect all unique query descriptors & likely countries needed by today's matches
        val sideQueries = ArrayList<Triple<String, String, String>>(matches.size * 2)
        val neededCountries = LinkedHashSet<String>()
        val seenKeys = HashSet<String>()

        for (m in matches) {
            val sides = listOf(
                Triple(m.homeName, m.awayName, m.leagueName),
                Triple(m.awayName, m.homeName, m.leagueName)
            )
            for ((team, opp, league) in sides) {
                if (team.isBlank()) continue
                val qCtx = buildMatchContext(team, opp, league)
                val cacheKey = buildCacheKey(team, qCtx)
                if (seenKeys.add(cacheKey)) {
                    sideQueries.add(Triple(team, opp, league))
                }
                qCtx.preferredCountries.forEach { neededCountries.add(it) }
            }
        }

        // Fast Pass 1: if index isn't loaded yet, fetch ONLY today's needed countries in parallel (~150-350ms)
        // concurrently while global sitemap downloads in background, so visible logos appear ASAP!
        if (needGlobalSitemap && neededCountries.isNotEmpty()) {
            val parallelCap = Semaphore(10)
            val countryJobs = neededCountries.take(16).map { country ->
                async(Dispatchers.IO) {
                    if (!fetchedCountryKeys.add(country)) return@async emptyList<LogoEntry>()
                    parallelCap.withPermit {
                        fetchCountryBundle(client, country)
                    }
                }
            }
            val fastCountryEntries = countryJobs.awaitAll().flatten()
            if (fastCountryEntries.isNotEmpty()) {
                mergeEntries(fastCountryEntries, markGlobalTimestamp = 0L)
                var resolvedFromFastCountries = false
                for ((team, opp, league) in sideQueries) {
                    if (getCachedLogoUrl(team, opp, league).isNotEmpty()) {
                        resolvedFromFastCountries = true
                    }
                }
                if (resolvedFromFastCountries && onBatchProgress != null) {
                    onBatchProgress.invoke()
                }
            }
        }

        // Wait for global sitemap (if still running)
        if (sitemapDeferred != null) {
            val sitemapEntries = sitemapDeferred.await()
            if (sitemapEntries.isEmpty() && indexedEntries.isEmpty()) {
                // Emergency parallel top-leagues catalog load if sitemap couldn't be reached
                fetchPriorityCatalogCountriesParallel(client, nowMs)
            }
        }

        // Pass 2: resolve everything available against full index
        var resolvedInPass2 = false
        val unresolvedSides = ArrayList<Triple<String, String, String>>()
        val missingCountries = LinkedHashSet<String>()

        for ((team, opp, league) in sideQueries) {
            val url = getCachedLogoUrl(team, opp, league)
            if (url.isNotEmpty()) {
                resolvedInPass2 = true
            } else {
                val qCtx = buildMatchContext(team, opp, league)
                val cacheKey = buildCacheKey(team, qCtx)
                val lastMiss = negativeAttemptMs[cacheKey] ?: 0L
                if (nowMs - lastMiss > NEGATIVE_RETRY_COOLDOWN_MS) {
                    unresolvedSides.add(Triple(team, opp, league))
                    qCtx.preferredCountries.take(4).forEach { c ->
                        if (!fetchedCountryKeys.contains(c)) missingCountries.add(c)
                    }
                }
            }
        }

        if (resolvedInPass2 && onBatchProgress != null) {
            onBatchProgress.invoke()
        }

        // Pass 3: Fetch any still-missing countries in parallel
        if (missingCountries.isNotEmpty()) {
            val cap = Semaphore(8)
            val extraEntries = missingCountries.take(12).map { country ->
                async(Dispatchers.IO) {
                    if (!fetchedCountryKeys.add(country)) return@async emptyList<LogoEntry>()
                    cap.withPermit {
                        fetchCountryBundle(client, country)
                    }
                }
            }.awaitAll().flatten()
            if (extraEntries.isNotEmpty()) {
                mergeEntries(extraEntries, markGlobalTimestamp = 0L)
                var anyResolved = false
                val stillMissing = ArrayList<Triple<String, String, String>>()
                for (side in unresolvedSides) {
                    val resolved = resolveMatchSide(
                        client = client,
                        teamRaw = side.first,
                        opponentRaw = side.second,
                        leagueRaw = side.third,
                        nowMs = nowMs,
                        skipNetwork = true
                    )
                    if (resolved.isNotEmpty()) {
                        anyResolved = true
                    } else {
                        stillMissing.add(side)
                    }
                }
                unresolvedSides.clear()
                unresolvedSides.addAll(stillMissing)
                if (anyResolved && onBatchProgress != null) {
                    onBatchProgress.invoke()
                }
            }
        }

        // Pass 4: Parallel direct site search on football-logos.cc for any still-unmatched teams
        if (unresolvedSides.isNotEmpty()) {
            val cap = Semaphore(8)
            val searchEntries = unresolvedSides.take(24).map { (team, _, _) ->
                async(Dispatchers.IO) {
                    cap.withPermit {
                        searchTeamOnSite(client, team)
                    }
                }
            }.awaitAll().flatten()

            if (searchEntries.isNotEmpty()) {
                mergeEntries(searchEntries, markGlobalTimestamp = 0L)
            }

            var resolvedInPass4 = false
            for ((team, opp, league) in unresolvedSides) {
                val qCtx = buildMatchContext(team, opp, league)
                val cacheKey = buildCacheKey(team, qCtx)
                val hit = selectBestLogoEntry(team, qCtx, indexedEntries)
                if (hit != null) {
                    cacheResolvedUrl(cacheKey, hit.imageUrl)
                    resolvedInPass4 = true
                } else {
                    negativeAttemptMs[cacheKey] = nowMs
                }
            }
            if (resolvedInPass4 && onBatchProgress != null) {
                onBatchProgress.invoke()
            }
        }
    }

    fun resolveLogoUrlSync(
        client: OkHttpClient,
        teamRaw: String,
        opponentRaw: String = "",
        leagueRaw: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): String {
        return resolveMatchSide(client, teamRaw, opponentRaw, leagueRaw, nowMs, skipNetwork = false)
    }

    private fun resolveMatchSide(
        client: OkHttpClient,
        teamRaw: String,
        opponentRaw: String,
        leagueRaw: String,
        nowMs: Long,
        skipNetwork: Boolean
    ): String {
        if (teamRaw.isBlank()) return ""
        val qCtx = buildMatchContext(teamRaw, opponentRaw, leagueRaw)
        val cacheKey = buildCacheKey(teamRaw, qCtx)

        memoryResolvedCache[cacheKey]?.let { return it }
        prefs()?.getString(KEY_TEAM_MAP_PREFIX + cacheKey, null)?.takeIf { isValidLogosCcPng(it) }?.let {
            memoryResolvedCache[cacheKey] = it
            return it
        }

        if (!skipNetwork && indexedEntries.isEmpty()) {
            ensureIndexLoadedBlocking(client, nowMs)
        }

        val currentEntries = indexedEntries
        val hit = if (currentEntries.isNotEmpty()) {
            selectBestLogoEntry(teamRaw, qCtx, currentEntries)
        } else null
        if (hit != null) {
            cacheResolvedUrl(cacheKey, hit.imageUrl)
            return hit.imageUrl
        }

        if (!skipNetwork) {
            val lastMiss = negativeAttemptMs[cacheKey] ?: 0L
            if (nowMs - lastMiss <= NEGATIVE_RETRY_COOLDOWN_MS) return ""

            for (country in qCtx.preferredCountries.take(4)) {
                if (fetchedCountryKeys.add(country)) {
                    val extra = fetchCountryBundle(client, country)
                    if (extra.isNotEmpty()) {
                        mergeEntries(extra, markGlobalTimestamp = 0L)
                    }
                }
            }
            var retried = selectBestLogoEntry(teamRaw, qCtx, indexedEntries)
            if (retried == null) {
                val searchFound = searchTeamOnSite(client, teamRaw)
                if (searchFound.isNotEmpty()) {
                    mergeEntries(searchFound, markGlobalTimestamp = 0L)
                    retried = selectBestLogoEntry(teamRaw, qCtx, indexedEntries)
                }
            }
            if (retried != null) {
                cacheResolvedUrl(cacheKey, retried.imageUrl)
                return retried.imageUrl
            }
            negativeAttemptMs[cacheKey] = nowMs
        }
        return ""
    }

    private fun tryLoadIndexFromDisk(nowMs: Long): Boolean {
        synchronized(indexLock) {
            if (indexedEntries.isNotEmpty() && nowMs - indexLoadedAtMs in 0L..INDEX_TTL_MS) {
                return true
            }
            val sp = prefs() ?: return false
            val savedTs = sp.getLong(KEY_INDEX_TS, 0L)
            val savedJson = sp.getString(KEY_INDEX_JSON, null)
            if (!savedJson.isNullOrBlank() && nowMs - savedTs in 0L..INDEX_TTL_MS) {
                val parsedDisk = decodeIndexJson(savedJson)
                if (parsedDisk.isNotEmpty()) {
                    indexedEntries = parsedDisk
                    indexLoadedAtMs = savedTs
                    return true
                }
            }
            return false
        }
    }

    private fun ensureIndexLoadedBlocking(client: OkHttpClient, nowMs: Long) {
        if (tryLoadIndexFromDisk(nowMs)) return
        synchronized(indexLock) {
            if (indexedEntries.isNotEmpty() && nowMs - indexLoadedAtMs in 0L..INDEX_TTL_MS) {
                return
            }
            val sitemapEntries = fetchSitemapEntries(client)
            if (sitemapEntries.isNotEmpty()) {
                indexedEntries = sitemapEntries
                indexLoadedAtMs = nowMs
                saveIndexDisk(nowMs, sitemapEntries)
                return
            }
            val fallbackEntries = fetchCoreCatalogCountriesFallback(client)
            if (fallbackEntries.isNotEmpty()) {
                indexedEntries = fallbackEntries
                indexLoadedAtMs = nowMs
                saveIndexDisk(nowMs, fallbackEntries)
            }
        }
    }

    private suspend fun fetchPriorityCatalogCountriesParallel(client: OkHttpClient, nowMs: Long) = coroutineScope {
        val base = catalogBaseUrlOverride?.trimEnd('/') ?: DEFAULT_CATALOG_BASE_URL
        val indexCountries = runCatching { fetchCatalogIndexCountries(client, base) }.getOrDefault(emptyList())
        val priority = listOf(
            "england", "spain", "italy", "germany", "france", "saudi-arabia",
            "egypt", "qatar", "united-arab-emirates", "morocco", "tunisia",
            "algeria", "portugal", "netherlands", "turkey", "scotland",
            "belgium", "brazil", "argentina", "iraq", "uruguay", "usa"
        )
        val targets = if (indexCountries.isNotEmpty()) {
            val ordered = LinkedHashSet<String>()
            priority.filter { indexCountries.contains(it) }.forEach { ordered.add(it) }
            indexCountries.forEach { ordered.add(it) }
            ordered.take(24)
        } else {
            priority
        }
        val cap = Semaphore(10)
        val all = targets.map { country ->
            async(Dispatchers.IO) {
                if (!fetchedCountryKeys.add(country)) return@async emptyList<LogoEntry>()
                cap.withPermit {
                    fetchCountryBundle(client, country)
                }
            }
        }.awaitAll().flatten()
        if (all.isNotEmpty()) {
            mergeEntries(all, markGlobalTimestamp = nowMs)
        }
    }

    private fun fetchCountryBundle(client: OkHttpClient, country: String): List<LogoEntry> {
        val fromJson = fetchCatalogCountryEntries(client, country)
        if (fromJson.isNotEmpty()) return fromJson
        return fetchCountryHtmlEntries(client, country)
    }

    private fun mergeEntries(extra: List<LogoEntry>, markGlobalTimestamp: Long) {
        if (extra.isEmpty()) return
        synchronized(indexLock) {
            val byKey = LinkedHashMap<String, LogoEntry>(indexedEntries.size + extra.size)
            for (e in indexedEntries) {
                byKey["${e.country}|${e.slug}"] = e
            }
            for (e in extra) {
                val k = "${e.country}|${e.slug}"
                val prev = byKey[k]
                if (prev == null || scoreAssetUrlPreference(e.imageUrl) > scoreAssetUrlPreference(prev.imageUrl)) {
                    byKey[k] = e
                }
            }
            val merged = byKey.values.toList()
            indexedEntries = merged
            if (markGlobalTimestamp > 0L) {
                indexLoadedAtMs = markGlobalTimestamp
                saveIndexDisk(markGlobalTimestamp, merged)
            }
        }
    }

    private fun fetchSitemapEntries(client: OkHttpClient): List<LogoEntry> {
        val url = sitemapUrlOverride?.takeIf { it.isNotBlank() } ?: DEFAULT_SITEMAP_URL
        val parsed = fetchSingleSitemapXml(client, url)
        if (parsed.entries.isNotEmpty()) {
            return parsed.entries
        }
        if (parsed.childSitemapUrls.isEmpty()) {
            return emptyList()
        }
        val collected = ArrayList<LogoEntry>(1024)
        for (childUrl in parsed.childSitemapUrls.take(12)) {
            collected.addAll(fetchSingleSitemapXml(client, childUrl).entries)
        }
        return collected
    }

    private data class SitemapParseResult(
        val entries: List<LogoEntry>,
        val childSitemapUrls: List<String>
    )

    private fun fetchSingleSitemapXml(client: OkHttpClient, url: String): SitemapParseResult {
        val req = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
            .header("Accept", "application/xml,text/xml,application/gzip,*/*;q=0.8")
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use SitemapParseResult(emptyList(), emptyList())
                val raw = resp.body?.byteStream() ?: return@use SitemapParseResult(emptyList(), emptyList())
                val buffered = BufferedInputStream(raw, 32 * 1024)
                buffered.mark(4)
                val b0 = buffered.read()
                val b1 = buffered.read()
                buffered.reset()
                val isGzip = (b0 == 0x1F && b1 == 0x8B)
                val stream: InputStream = if (isGzip) {
                    GZIPInputStream(buffered, 32 * 1024)
                } else {
                    buffered
                }
                stream.use { s ->
                    parseSitemapXmlWithChildren(s)
                }
            }
        }.getOrDefault(SitemapParseResult(emptyList(), emptyList()))
    }

    internal fun parseSitemapXmlText(xml: String): List<LogoEntry> {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }.newPullParser()
        parser.setInput(StringReader(xml))
        return parseSitemapFromParser(parser).entries
    }

    private fun parseSitemapXmlWithChildren(stream: InputStream): SitemapParseResult {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }.newPullParser()
        parser.setInput(stream, "UTF-8")
        return parseSitemapFromParser(parser)
    }

    private fun parseSitemapFromParser(parser: XmlPullParser): SitemapParseResult {
        val entriesBySlug = LinkedHashMap<String, LogoEntry>(1024)
        val childSitemaps = ArrayList<String>(8)
        var inUrl = false
        var inSitemap = false
        var currentPageLoc = ""
        var currentImgLoc = ""
        var currentImgTitle = ""
        var bestEntryInUrl: LogoEntry? = null
        var bestScoreInUrl = Int.MIN_VALUE
        val textBuf = StringBuilder(128)

        fun considerCandidateImage(imgLoc: String, imgTitle: String) {
            if (!isValidLogosCcPng(imgLoc) || isDisqualifiedVariantUrl(imgLoc, imgTitle)) return
            val candidate = buildLogoEntryFromUrl(imgLoc, currentPageLoc, imgTitle) ?: return
            val pref = scoreAssetUrlPreference(imgLoc)
            if (pref > bestScoreInUrl) {
                bestScoreInUrl = pref
                bestEntryInUrl = candidate
            }
        }

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name?.lowercase(Locale.US).orEmpty()
                    textBuf.setLength(0)
                    when (tag) {
                        "url" -> {
                            inUrl = true
                            currentPageLoc = ""
                            currentImgLoc = ""
                            currentImgTitle = ""
                            bestEntryInUrl = null
                            bestScoreInUrl = Int.MIN_VALUE
                        }
                        "sitemap" -> {
                            inSitemap = true
                        }
                        "image:image", "image" -> {
                            currentImgLoc = ""
                            currentImgTitle = ""
                        }
                    }
                }

                XmlPullParser.TEXT -> {
                    if (inUrl || inSitemap) textBuf.append(parser.text.orEmpty())
                }

                XmlPullParser.END_TAG -> {
                    val tag = parser.name?.lowercase(Locale.US).orEmpty()
                    val text = textBuf.toString().trim()
                    if (inSitemap) {
                        when (tag) {
                            "loc" -> if (text.startsWith("http", ignoreCase = true)) childSitemaps.add(text)
                            "sitemap" -> inSitemap = false
                        }
                    } else if (inUrl) {
                        when (tag) {
                            "loc" -> if (text.isNotEmpty()) currentPageLoc = text
                            "image:loc" -> if (text.isNotEmpty()) currentImgLoc = text
                            "image:title", "image:caption" -> if (text.isNotEmpty() && currentImgTitle.isEmpty()) currentImgTitle = text
                            "image:image", "image" -> {
                                if (currentImgLoc.isNotEmpty()) {
                                    considerCandidateImage(currentImgLoc, currentImgTitle)
                                }
                                currentImgLoc = ""
                                currentImgTitle = ""
                            }
                            "url" -> {
                                inUrl = false
                                if (currentImgLoc.isNotEmpty()) {
                                    considerCandidateImage(currentImgLoc, currentImgTitle)
                                }
                                if (bestEntryInUrl == null && isValidLogosCcPng(currentPageLoc)) {
                                    considerCandidateImage(currentPageLoc, currentImgTitle)
                                }
                                bestEntryInUrl?.let { picked ->
                                    val key = "${picked.country}|${picked.slug}"
                                    val prev = entriesBySlug[key]
                                    if (prev == null || scoreAssetUrlPreference(picked.imageUrl) > scoreAssetUrlPreference(prev.imageUrl)) {
                                        entriesBySlug[key] = picked
                                    }
                                }
                            }
                        }
                    }
                    textBuf.setLength(0)
                }
            }
            eventType = parser.next()
        }
        return SitemapParseResult(entriesBySlug.values.toList(), childSitemaps)
    }

    private fun isDisqualifiedVariantUrl(url: String, title: String = ""): Boolean {
        val lower = "${url.lowercase(Locale.US)} ${title.lowercase(Locale.US)}"
        return lower.contains("wallpaper") ||
            lower.contains("/wallpapers/") ||
            lower.contains("monochrome") ||
            lower.contains("black-and-white") ||
            lower.contains("-bw.") ||
            lower.contains("-gold.") ||
            lower.contains("-neon.") ||
            lower.contains("-outline.") ||
            lower.contains("/kits/") ||
            lower.contains("/dls-kits/")
    }

    private fun scoreAssetUrlPreference(url: String): Int {
        val lower = url.lowercase(Locale.US)
        var score = 0
        if (lower.contains("/logos/")) score += 50
        when {
            lower.contains("/256x256/") -> score += 45
            lower.contains("/512x512/") -> score += 42
            lower.contains("/128x128/") -> score += 28
            lower.contains("/1024x1024/") -> score += 18
            lower.contains("/3000x3000/") -> score += 5
            lower.contains("/64x64/") -> score += 10
            else -> score += 20
        }
        if (isDisqualifiedVariantUrl(url)) score -= 200
        return score
    }

    private fun fetchCoreCatalogCountriesFallback(client: OkHttpClient): List<LogoEntry> {
        val base = catalogBaseUrlOverride?.trimEnd('/') ?: DEFAULT_CATALOG_BASE_URL
        val indexCountries = fetchCatalogIndexCountries(client, base)
        val priority = listOf(
            "england", "spain", "italy", "germany", "france", "saudi-arabia",
            "egypt", "qatar", "united-arab-emirates", "morocco", "tunisia",
            "algeria", "iraq", "portugal", "netherlands", "turkey", "scotland",
            "belgium", "brazil", "argentina", "uruguay", "usa"
        )
        val targetCountries = if (indexCountries.isNotEmpty()) {
            val ordered = LinkedHashSet<String>()
            priority.filter { indexCountries.contains(it) }.forEach { ordered.add(it) }
            indexCountries.forEach { ordered.add(it) }
            ordered.take(24)
        } else {
            priority
        }

        val combined = ArrayList<LogoEntry>(512)
        for (c in targetCountries) {
            fetchedCountryKeys.add(c)
            combined.addAll(fetchCountryBundle(client, c))
        }
        return combined
    }

    private fun fetchCatalogIndexCountries(client: OkHttpClient, base: String): List<String> {
        val body = fetchString(client, "$base/index.json") ?: return emptyList()
        return runCatching {
            val countries = LinkedHashSet<String>()
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    val item = arr.opt(i)
                    when (item) {
                        is String -> countries.add(item.trim().lowercase(Locale.US))
                        is JSONObject -> {
                            val slug = item.optString("country")
                                .ifBlank { item.optString("slug") }
                                .ifBlank { item.optString("id") }
                                .trim().lowercase(Locale.US)
                            if (slug.isNotEmpty()) countries.add(slug)
                        }
                    }
                }
            } else if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                val arr = obj.optJSONArray("countries") ?: obj.optJSONArray("categories") ?: obj.optJSONArray("items")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.opt(i)
                        when (item) {
                            is String -> countries.add(item.trim().lowercase(Locale.US))
                            is JSONObject -> {
                                val slug = item.optString("country")
                                    .ifBlank { item.optString("slug") }
                                    .ifBlank { item.optString("id") }
                                    .trim().lowercase(Locale.US)
                                if (slug.isNotEmpty()) countries.add(slug)
                            }
                        }
                    }
                } else {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next().trim().lowercase(Locale.US)
                        if (k.isNotEmpty() && k != "version" && k != "updated") countries.add(k)
                    }
                }
            }
            countries.toList()
        }.getOrDefault(emptyList())
    }

    internal fun fetchCatalogCountryEntries(client: OkHttpClient, countrySlug: String): List<LogoEntry> {
        val base = catalogBaseUrlOverride?.trimEnd('/') ?: DEFAULT_CATALOG_BASE_URL
        val cleanCountry = countrySlug.trim().lowercase(Locale.US)
        if (cleanCountry.isEmpty()) return emptyList()
        val body = fetchString(client, "$base/$cleanCountry.json") ?: return emptyList()
        return parseCatalogCountryJson(body, cleanCountry)
    }

    internal fun parseCatalogCountryJson(jsonText: String, fallbackCountry: String): List<LogoEntry> {
        if (jsonText.isBlank()) return emptyList()
        val entries = ArrayList<LogoEntry>(48)
        val seen = HashSet<String>()

        fun addJsonObj(obj: JSONObject, keyHint: String = "") {
            val slug = obj.optString("slug")
                .ifBlank { obj.optString("id") }
                .ifBlank { keyHint }
                .trim()
                .lowercase(Locale.US)
            val hash = obj.optString("hash")
                .ifBlank { obj.optString("h") }
                .ifBlank { obj.optString("contentHash") }
                .trim()

            val rawUrl = obj.optString("png256")
                .ifBlank { obj.optString("png512") }
                .ifBlank { obj.optString("logoUrl") }
                .ifBlank { obj.optString("image") }
                .ifBlank { obj.optString("url") }
                .ifBlank {
                    obj.optJSONObject("assets")?.let { a ->
                        a.optString("256")
                            .ifBlank { a.optString("512") }
                            .ifBlank { a.optString("png") }
                    }.orEmpty()
                }
                .ifBlank {
                    val path = obj.optString("path").ifBlank { obj.optString("file") }
                    when {
                        path.startsWith("http") -> path
                        path.endsWith(".png", ignoreCase = true) -> "https://assets.football-logos.cc/${path.trimStart('/')}"
                        slug.isNotEmpty() && hash.isNotEmpty() ->
                            "https://assets.football-logos.cc/logos/$fallbackCountry/512x512/$slug.$hash.png"
                        else -> ""
                    }
                }
            if (!isValidLogosCcPng(rawUrl) || isDisqualifiedVariantUrl(rawUrl) || !seen.add(rawUrl)) return
            val title = obj.optString("name")
                .ifBlank { obj.optString("title") }
                .ifBlank { slug }
                .ifBlank { keyHint }
            buildLogoEntryFromUrl(rawUrl, fallbackCountry, title)?.let { entries.add(it) }
        }

        runCatching {
            val trimmed = jsonText.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { addJsonObj(it) }
                }
            } else if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                val arr = obj.optJSONArray("logos")
                    ?: obj.optJSONArray("clubs")
                    ?: obj.optJSONArray("teams")
                    ?: obj.optJSONArray("items")
                    ?: obj.optJSONArray("entries")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { addJsonObj(it) }
                    }
                } else {
                    val mapContainer = obj.optJSONObject("items")
                        ?: obj.optJSONObject("clubs")
                        ?: obj.optJSONObject("logos")
                        ?: obj
                    val keys = mapContainer.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k == "version" || k == "updated" || k == "country") continue
                        when (val v = mapContainer.opt(k)) {
                            is JSONObject -> addJsonObj(v, k)
                            is String -> {
                                val resolvedUrl = when {
                                    isValidLogosCcPng(v) -> v
                                    v.matches(Regex("""^[a-fA-F0-9]{6,32}$""")) && k.isNotBlank() ->
                                        "https://assets.football-logos.cc/logos/$fallbackCountry/512x512/${k.lowercase(Locale.US)}.$v.png"
                                    else -> ""
                                }
                                if (resolvedUrl.isNotEmpty() && seen.add(resolvedUrl)) {
                                    buildLogoEntryFromUrl(resolvedUrl, fallbackCountry, k)?.let { entries.add(it) }
                                }
                            }
                        }
                    }
                }
            }
        }
        return entries
    }

    internal fun fetchCountryHtmlEntries(client: OkHttpClient, countrySlug: String): List<LogoEntry> {
        val base = siteBaseUrlOverride?.trimEnd('/') ?: DEFAULT_SITE_BASE_URL
        val clean = countrySlug.trim().lowercase(Locale.US)
        if (clean.isEmpty()) return emptyList()
        val html = fetchString(client, "$base/$clean/") ?: return emptyList()
        return parseFootballLogosHtml(html, clean)
    }

    internal fun searchTeamOnSite(client: OkHttpClient, teamRaw: String): List<LogoEntry> {
        val queries = expandTeamQueries(teamRaw)
            .filter { q -> q.any { it in 'a'..'z' } }
            .distinct()
            .take(2)
        if (queries.isEmpty()) return emptyList()

        val base = siteBaseUrlOverride?.trimEnd('/') ?: DEFAULT_SITE_BASE_URL
        val results = ArrayList<LogoEntry>(16)
        for (q in queries) {
            if (!searchedQueries.add(q)) continue
            val encoded = runCatching { URLEncoder.encode(q, "UTF-8") }.getOrDefault(q.replace(' ', '+'))
            val html = fetchString(client, "$base/?s=$encoded") ?: continue
            results.addAll(parseFootballLogosHtml(html, fallbackCountry = ""))
        }
        return results
    }

    private val HTML_CARD_REGEX = Regex(
        """<a[^>]*href="(?:https?://[^"/]+)?/([a-z0-9-]+)/([a-z0-9-]+)/?"[^>]*>.*?<img[^>]*(?:data-src|src)="([^"]+)"[^>]*(?:alt="([^"]*)")?""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val HTML_ASSETS_IMG_REGEX = Regex(
        """https?://assets\.football-logos\.cc/logos/([a-z0-9-]+)/(?:[^/"'\s>]+/)?([a-z0-9-]+(?:\.[a-z0-9]+)?\.png)""",
        RegexOption.IGNORE_CASE
    )

    internal fun parseFootballLogosHtml(html: String, fallbackCountry: String = ""): List<LogoEntry> {
        if (html.isBlank()) return emptyList()
        val entriesByKey = LinkedHashMap<String, LogoEntry>(64)

        fun register(imageUrl: String, pageLocOrCountry: String, rawTitle: String) {
            if (!isValidLogosCcPng(imageUrl) || isDisqualifiedVariantUrl(imageUrl, rawTitle)) return
            val entry = buildLogoEntryFromUrl(imageUrl, pageLocOrCountry, rawTitle) ?: return
            val k = "${entry.country}|${entry.slug}"
            val prev = entriesByKey[k]
            if (prev == null || scoreAssetUrlPreference(entry.imageUrl) > scoreAssetUrlPreference(prev.imageUrl)) {
                entriesByKey[k] = entry
            }
        }

        for (m in HTML_CARD_REGEX.findAll(html)) {
            val c = m.groupValues[1].lowercase(Locale.US)
            val s = m.groupValues[2].lowercase(Locale.US)
            val img = m.groupValues[3].trim()
            val alt = m.groupValues[4].trim()
            if (c in NON_TEAM_CATEGORIES || s.isEmpty()) continue
            val candidateUrl = normalizeCandidateAssetSize(img)
            register(candidateUrl, c, alt.ifBlank { s.replace('-', ' ') })
        }

        for (m in HTML_ASSETS_IMG_REGEX.findAll(html)) {
            val full = m.value
            val c = m.groupValues[1].lowercase(Locale.US)
            if (c in NON_TEAM_CATEGORIES) continue
            register(full, fallbackCountry.ifBlank { c }, "")
        }

        return entriesByKey.values.toList()
    }

    private fun normalizeCandidateAssetSize(url: String): String {
        val clean = url.trim()
        // If HTML thumbnail shows tiny 64x64 or 128x128 alongside standard hashed filenames, keep valid asset as-is
        // (never mutate hash since hashes are exact content digests on assets.football-logos.cc)
        return clean
    }

    private fun fetchString(client: OkHttpClient, url: String): String? {
        val req = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        }.getOrNull()
    }

    internal fun buildLogoEntryFromUrl(
        imageUrl: String,
        pageLocOrCountry: String,
        rawTitle: String
    ): LogoEntry? {
        if (!isValidLogosCcPng(imageUrl) || isDisqualifiedVariantUrl(imageUrl, rawTitle)) return null
        val pathSegs = runCatching {
            java.net.URI(imageUrl).path.orEmpty().trim('/').split('/')
        }.getOrDefault(emptyList())

        // Expected shape: logos/{country}/512x512/{slug}.{hash}.png (or /{country}/{slug}.{hash}.png)
        val logosIdx = pathSegs.indexOf("logos")
        val countryFromImg = when {
            logosIdx >= 0 && logosIdx + 1 < pathSegs.size -> pathSegs[logosIdx + 1]
            pathSegs.size >= 2 -> pathSegs[0]
            else -> ""
        }.lowercase(Locale.US)

        val countryFromLoc = if (pageLocOrCountry.startsWith("http", ignoreCase = true)) {
            runCatching {
                java.net.URI(pageLocOrCountry).path.orEmpty().trim('/').split('/').firstOrNull().orEmpty()
            }.getOrDefault("").lowercase(Locale.US)
        } else {
            pageLocOrCountry.lowercase(Locale.US)
        }

        val country = countryFromImg.ifBlank { countryFromLoc }.ifBlank { "international" }
        val fileName = pathSegs.lastOrNull().orEmpty()
        val slug = extractClubSlugFromFileName(fileName)
        if (slug.isEmpty()) return null

        val isNat = country in NATIONAL_COUNTRY_CATEGORIES ||
            slug.endsWith("-national-team") ||
            slug.contains("-national") ||
            slug.contains("national-football-team") ||
            rawTitle.contains("national team", ignoreCase = true) ||
            rawTitle.contains("national football team", ignoreCase = true)

        val cleanTitle = rawTitle
            .replace(Regex("""\s+(?:logo|crest|badge|png|svg)$""", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { slug.replace('-', ' ') }

        return LogoEntry(
            country = country,
            slug = slug,
            normTitle = normalizeName(cleanTitle),
            imageUrl = imageUrl,
            isNational = isNat
        )
    }

    internal fun extractClubSlugFromFileName(fileName: String): String {
        val noPng = fileName.removeSuffix(".png").removeSuffix(".PNG")
        if (noPng.isEmpty()) return ""
        val lastDot = noPng.lastIndexOf('.')
        val base = if (lastDot > 0) noPng.substring(0, lastDot) else noPng
        return base.lowercase(Locale.US).replace('_', '-').trim('-')
    }

    internal fun selectBestLogoEntry(
        teamRaw: String,
        context: MatchQueryContext,
        entries: List<LogoEntry>
    ): LogoEntry? {
        if (teamRaw.isBlank() || entries.isEmpty()) return null

        val targetQueries = expandTeamQueries(teamRaw)
        if (targetQueries.isEmpty()) return null

        var bestExactEntry: LogoEntry? = null
        var bestExactScore = Int.MIN_VALUE

        for (entry in entries) {
            if (entry.country in NON_TEAM_CATEGORIES) continue
            val score = scoreEntry(entry, targetQueries, context)
            if (score > bestExactScore) {
                bestExactScore = score
                bestExactEntry = entry
            }
        }
        if (bestExactScore >= 120) return bestExactEntry

        // High-precision fuzzy + consonant-skeleton fallback ONLY when exact/whole-phrase matching missed
        var bestFuzzyEntry: LogoEntry? = null
        var bestFuzzyScore = 0.0

        val qMetas = targetQueries.mapNotNull { q ->
            val clean = stripClubAffixes(q)
            if (clean.length < 3) null
            else Triple(q, clean, phoneticSkeleton(clean))
        }
        if (qMetas.isEmpty()) return null

        for (entry in entries) {
            if (entry.country in NON_TEAM_CATEGORIES) continue
            if (context.strictCountry && context.preferredCountries.isNotEmpty() &&
                context.preferredCountries.none { hint -> entry.country == hint || isAliasCountry(entry.country, hint) }
            ) {
                continue
            }

            val slugSpaced = entry.slug.replace('-', ' ').trim()
            val slugCompact = stripClubAffixes(slugSpaced)
            val titleCompact = stripClubAffixes(entry.normTitle)
            if (slugCompact.length < 3 && titleCompact.length < 3) continue

            val slugSkel = phoneticSkeleton(slugCompact)
            val titleSkel = phoneticSkeleton(titleCompact)

            val countryMatchesHint = context.preferredCountries.any { hint ->
                entry.country == hint || isAliasCountry(entry.country, hint)
            }
            val countryBonus = when {
                countryMatchesHint -> 0.14
                context.preferredCountries.isNotEmpty() -> -0.18
                else -> (POPULAR_COUNTRY_PRIORITY[entry.country] ?: 0) * 0.0015
            }
            val natDelta = if (context.isNationalContext) {
                if (entry.isNational) 0.12 else -0.25
            } else {
                if (entry.isNational) -0.25 else 0.05
            }

            var bestSim = 0.0
            for ((_, qClean, qSkel) in qMetas) {
                val simRaw = max(
                    jaroWinkler(qClean, slugCompact),
                    jaroWinkler(qClean, titleCompact)
                )
                val simSkel = if (qSkel.length >= 3) {
                    max(
                        jaroWinkler(qSkel, slugSkel),
                        jaroWinkler(qSkel, titleSkel)
                    )
                } else 0.0
                val sim = max(simRaw, simSkel * 0.96)
                if (sim > bestSim) bestSim = sim
            }

            val threshold = if (countryMatchesHint) 0.83 else 0.89
            if (bestSim >= threshold) {
                val combined = bestSim + countryBonus + natDelta
                if (combined > bestFuzzyScore) {
                    bestFuzzyScore = combined
                    bestFuzzyEntry = entry
                }
            }
        }
        return if (bestFuzzyScore >= 0.78) bestFuzzyEntry else null
    }

    private fun scoreEntry(
        entry: LogoEntry,
        targetQueries: List<String>,
        ctx: MatchQueryContext
    ): Int {
        val slugSpaced = entry.slug.replace('-', ' ').trim()
        val slugCompact = stripClubAffixes(slugSpaced)
        val titleCompact = stripClubAffixes(entry.normTitle)

        var textScore = 0
        for ((idx, q) in targetQueries.withIndex()) {
            val qSlug = q.replace(' ', '-')
            val qCompact = stripClubAffixes(q)
            val priorityBonus = if (idx == 0) 8 else 0

            val candidateScore = when {
                entry.slug == qSlug || entry.normTitle == q -> 165 + priorityBonus
                slugSpaced == q -> 160 + priorityBonus
                qCompact.isNotEmpty() && (slugCompact == qCompact || titleCompact == qCompact) -> 148 + priorityBonus
                qCompact.length >= 4 && (
                    containsWholePhrase(slugSpaced, q) ||
                        containsWholePhrase(entry.normTitle, q) ||
                        containsWholePhrase(slugCompact, qCompact) ||
                        containsWholePhrase(titleCompact, qCompact)
                    ) -> 126 + priorityBonus - ((slugCompact.length - qCompact.length).coerceIn(0, 20))
                else -> 0
            }
            if (candidateScore > textScore) textScore = candidateScore
        }
        if (textScore <= 0) return Int.MIN_VALUE

        var contextScore = 0
        val country = entry.country
        val countryMatchesHint = ctx.preferredCountries.any { hint ->
            country == hint || isAliasCountry(country, hint)
        }
        val preferredIdx = ctx.preferredCountries.indexOfFirst { hint ->
            country == hint || isAliasCountry(country, hint)
        }

        if (countryMatchesHint) {
            contextScore += (95 - preferredIdx * 6).coerceAtLeast(50)
        } else if (ctx.preferredCountries.isNotEmpty()) {
            contextScore -= if (ctx.strictCountry) 140 else 55
        } else {
            val popBonus = POPULAR_COUNTRY_PRIORITY[country] ?: 0
            contextScore += popBonus
        }

        if (ctx.isNationalContext) {
            contextScore += if (entry.isNational) 45 else -35
        } else {
            contextScore += if (entry.isNational) -40 else 15
        }

        return textScore + contextScore
    }

    private fun expandTeamQueries(teamRaw: String): List<String> {
        val rawNorm = normalizeName(teamRaw)
        if (rawNorm.isEmpty()) return emptyList()
        val norm = stripMatchQualifiers(rawNorm).ifEmpty { rawNorm }

        val out = LinkedHashSet<String>()
        fun addMapped(mapped: String?) {
            if (mapped.isNullOrBlank()) return
            for (part in mapped.split('|')) {
                val clean = normalizeName(part)
                if (clean.isNotEmpty()) out.add(clean)
            }
        }

        addMapped(ARABIC_TO_ENGLISH_ALIASES[norm])
        val noAl = stripArabicDefiniteArticle(norm)
        if (noAl.isNotEmpty()) {
            addMapped(ARABIC_TO_ENGLISH_ALIASES[noAl])
        }
        addMapped(NATIONAL_TEAM_ALIASES[norm])
        if (noAl.isNotEmpty()) addMapped(NATIONAL_TEAM_ALIASES[noAl])

        // If Latin abbreviation / alternative name exists
        addMapped(LATIN_SYNONYM_ALIASES[norm])
        val compact = stripClubAffixes(norm)
        if (compact.isNotEmpty()) addMapped(LATIN_SYNONYM_ALIASES[compact])

        // If team string contains Arabic, add word-level translation + phonetic transliteration
        if (norm.any { it in '\u0600'..'\u06FF' }) {
            val translated = translateArabicWordsFallback(norm)
            if (translated.isNotEmpty()) out.add(translated)
            val withoutArticleWords = norm.split(' ')
                .joinToString(" ") { stripArabicDefiniteArticle(it) }
            if (withoutArticleWords != norm) {
                addMapped(ARABIC_TO_ENGLISH_ALIASES[withoutArticleWords])
                val t2 = translateArabicWordsFallback(withoutArticleWords)
                if (t2.isNotEmpty()) out.add(t2)
            }
        }

        out.add(norm)
        if (compact.isNotEmpty()) out.add(compact)

        return out.toList()
    }

    internal fun stripMatchQualifiers(norm: String): String {
        if (norm.isEmpty()) return ""
        var s = norm
            // Strip Arabic/English age, women, and reserve markers cleanly (avoid \b which fails on Arabic chars)
            .replace(Regex("""(?<=^|\s)(?:تحت|u)\s*\d{2}(?:\s*سنه|\s*سنة)?(?=$|\s)"""), " ")
            .replace(Regex("""(?<=^|\s)(?:للسيدات|سيدات|النسائي|النسائيه|الاولمبي|الأولمبي|الرديف|للشباب|للناشئين|شباب)(?=$|\s)"""), " ")
            .replace(Regex("""^(?:نادي|فريق|منتخب|أكاديمية|اكاديميه|اكاديمية)\s+"""), "")
            .replace(Regex("""(?<=^|\s)(?:women|ladies|femeni|femenino|reserves|youth|olympic)(?=$|\s)"""), " ")
            .replace(Regex("""\s+(?:ب|ii|b|w)$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (s.length < 2) s = norm
        return s
    }

    private fun translateArabicWordsFallback(normArabic: String): String {
        val words = normArabic.split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return ""
        val sb = StringBuilder()
        for (w in words) {
            if (w in IGNORED_ARABIC_QUALIFIERS) continue
            val direct = ARABIC_WORD_DICTIONARY[w] ?: ARABIC_WORD_DICTIONARY[stripArabicDefiniteArticle(w)]
            if (direct != null) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(direct.lowercase(Locale.US))
            } else {
                val translit = transliterateArabicWord(w)
                if (translit.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(translit)
                }
            }
        }
        return sb.toString().trim()
    }

    private fun transliterateArabicWord(word: String): String {
        val clean = stripArabicDefiniteArticle(word)
        val sb = StringBuilder(clean.length * 2)
        var i = 0
        while (i < clean.length) {
            val ch = clean[i]
            val next = if (i + 1 < clean.length) clean[i + 1] else '\u0000'
            when {
                // Handle common Arabic digraph "تش" -> "ch" (e.g. تشيلسي, ليتشي)
                ch == 'ت' && next == 'ش' -> {
                    sb.append("ch")
                    i += 2
                    continue
                }
                // Trailing 'ة' or 'ه' after consonant -> 'a' in club/city names (برشلونة -> barcelona, روما)
                (ch == 'ة' || (ch == 'ه' && i == clean.lastIndex && clean.length >= 4)) -> sb.append('a')
                ch == 'ا' || ch == 'أ' || ch == 'إ' || ch == 'آ' -> sb.append('a')
                ch == 'ب' -> sb.append('b')
                ch == 'ت' || ch == 'ط' -> sb.append('t')
                ch == 'ث' -> sb.append("th")
                ch == 'ج' -> sb.append('g')
                ch == 'ح' || ch == 'ه' -> sb.append('h')
                ch == 'خ' -> sb.append("kh")
                ch == 'د' || ch == 'ض' -> sb.append('d')
                ch == 'ذ' || ch == 'ز' || ch == 'ظ' -> sb.append('z')
                ch == 'ر' -> sb.append('r')
                ch == 'س' || ch == 'ص' -> sb.append('s')
                ch == 'ش' -> sb.append("sh")
                ch == 'غ' -> sb.append("gh")
                ch == 'ف' -> sb.append('f')
                ch == 'ڤ' -> sb.append('v')
                ch == 'ق' || ch == 'ك' -> sb.append('c')
                ch == 'ل' -> sb.append('l')
                ch == 'م' -> sb.append('m')
                ch == 'ن' -> sb.append('n')
                ch == 'و' -> sb.append('o')
                ch == 'ي' || ch == 'ى' -> sb.append('i')
                ch == 'پ' -> sb.append('p')
                ch == 'چ' -> sb.append("ch")
                ch == 'گ' -> sb.append('g')
                ch.isLetterOrDigit() -> sb.append(ch.lowercaseChar())
            }
            i++
        }
        return sb.toString()
    }

    private fun phoneticSkeleton(norm: String): String {
        if (norm.isEmpty()) return ""
        val sb = StringBuilder(norm.length)
        var prev = '\u0000'
        for (ch in norm) {
            if (ch == ' ') continue
            val mapped = when (ch) {
                'p' -> 'b'
                'v' -> 'f'
                'q', 'k' -> 'c'
                'g', 'j' -> 'j'
                'z' -> 's'
                'y' -> 'i'
                'w' -> 'o'
                'a', 'e', 'i', 'o', 'u' -> {
                    // Preserve leading vowel to avoid false collisions; collapse interior short vowels
                    if (sb.isEmpty()) ch else '\u0000'
                }
                else -> ch
            }
            if (mapped != '\u0000' && mapped != prev) {
                sb.append(mapped)
                prev = mapped
            }
        }
        return sb.toString()
    }

    private fun jaroWinkler(s1: String, s2: String): Double {
        if (s1 == s2) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0
        val matchDist = max(s1.length, s2.length) / 2 - 1
        val s1Matches = BooleanArray(s1.length)
        val s2Matches = BooleanArray(s2.length)
        var matches = 0
        for (i in s1.indices) {
            val start = max(0, i - matchDist)
            val end = min(i + matchDist + 1, s2.length)
            for (j in start until end) {
                if (s2Matches[j] || s1[i] != s2[j]) continue
                s1Matches[i] = true
                s2Matches[j] = true
                matches++
                break
            }
        }
        if (matches == 0) return 0.0
        var t = 0
        var k = 0
        for (i in s1.indices) {
            if (!s1Matches[i]) continue
            while (!s2Matches[k]) k++
            if (s1[i] != s2[k]) t++
            k++
        }
        val m = matches.toDouble()
        val jaro = (m / s1.length + m / s2.length + (m - t / 2.0) / m) / 3.0
        var prefix = 0
        for (i in 0 until min(4, min(s1.length, s2.length))) {
            if (s1[i] == s2[i]) prefix++ else break
        }
        return jaro + prefix * 0.1 * (1.0 - jaro)
    }

    private fun inferExplicitCountriesFromTeamName(normTeam: String): List<String> {
        if (normTeam.isEmpty()) return emptyList()
        val out = ArrayList<String>(2)
        TEAM_EXPLICIT_COUNTRY_RULES.forEach { (marker, countries) ->
            if (normTeam.contains(marker)) out.addAll(countries)
        }
        if (out.isEmpty()) {
            TEAM_NAME_PRIMARY_COUNTRY[normTeam]?.let { out.add(it) }
            val noAl = stripArabicDefiniteArticle(normTeam)
            if (out.isEmpty() && noAl.isNotEmpty()) {
                TEAM_NAME_PRIMARY_COUNTRY[noAl]?.let { out.add(it) }
            }
        }
        return out
    }

    private fun inferUnambiguousTeamCountries(normTeam: String): List<String> {
        if (normTeam.isEmpty()) return emptyList()
        if (AMBIGUOUS_TEAM_NAMES.contains(normTeam) ||
            AMBIGUOUS_TEAM_NAMES.contains(stripArabicDefiniteArticle(normTeam))
        ) {
            return emptyList()
        }
        val explicit = inferExplicitCountriesFromTeamName(normTeam)
        if (explicit.isNotEmpty()) return explicit
        UNAMBIGUOUS_TEAM_COUNTRY[normTeam]?.let { return listOf(it) }
        val noAl = stripArabicDefiniteArticle(normTeam)
        UNAMBIGUOUS_TEAM_COUNTRY[noAl]?.let { return listOf(it) }
        return emptyList()
    }

    private data class LeagueCountryHint(
        val countries: List<String>,
        val strictDomestic: Boolean,
        val isNational: Boolean
    )

    private fun inferCountriesFromLeague(normLeague: String): LeagueCountryHint {
        if (normLeague.isEmpty()) return LeagueCountryHint(emptyList(), strictDomestic = false, isNational = false)
        for (rule in LEAGUE_COUNTRY_RULES) {
            if (rule.keywords.any { normLeague.contains(it) }) {
                return LeagueCountryHint(
                    countries = rule.countries,
                    strictDomestic = rule.strictDomestic,
                    isNational = rule.isNational
                )
            }
        }
        return LeagueCountryHint(emptyList(), strictDomestic = false, isNational = false)
    }

    private fun buildCacheKey(teamRaw: String, ctx: MatchQueryContext): String {
        val norm = stripMatchQualifiers(normalizeName(teamRaw)).ifEmpty { normalizeName(teamRaw) }
        val cKey = if (ctx.preferredCountries.isNotEmpty()) {
            ctx.preferredCountries.take(2).joinToString(",")
        } else {
            "any"
        }
        return "$norm|$cKey|${if (ctx.isNationalContext) "nat" else "club"}"
    }

    private fun cacheResolvedUrl(key: String, url: String) {
        if (url.isEmpty()) return
        memoryResolvedCache[key] = url
        negativeAttemptMs.remove(key)
        prefs()?.edit()?.putString(KEY_TEAM_MAP_PREFIX + key, url)?.apply()
    }

    private fun saveIndexDisk(nowMs: Long, entries: List<LogoEntry>) {
        val sp = prefs() ?: return
        runCatching {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(
                    JSONObject().apply {
                        put("c", e.country)
                        put("s", e.slug)
                        put("t", e.normTitle)
                        put("u", e.imageUrl)
                        put("n", e.isNational)
                    }
                )
            }
            sp.edit()
                .putLong(KEY_INDEX_TS, nowMs)
                .putString(KEY_INDEX_JSON, arr.toString())
                .apply()
        }
    }

    private fun decodeIndexJson(raw: String): List<LogoEntry> {
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<LogoEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val u = obj.optString("u")
                if (!isValidLogosCcPng(u) || isDisqualifiedVariantUrl(u)) continue
                list.add(
                    LogoEntry(
                        country = obj.optString("c"),
                        slug = obj.optString("s"),
                        normTitle = obj.optString("t"),
                        imageUrl = u,
                        isNational = obj.optBoolean("n", false)
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    internal fun isValidLogosCcPng(url: String): Boolean {
        val clean = url.trim().lowercase(Locale.US)
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) return false
        val base = clean.substringBefore('?').substringBefore('#')
        return base.endsWith(".png")
    }

    private fun containsWholePhrase(haystack: String, needle: String): Boolean {
        if (needle.isEmpty() || haystack.isEmpty()) return false
        if (haystack == needle) return true
        return (" $haystack ").contains(" $needle ")
    }

    private fun isAliasCountry(actual: String, hint: String): Boolean {
        if (actual == hint) return true
        return when (hint) {
            "united-arab-emirates", "uae" -> actual == "united-arab-emirates" || actual == "uae"
            "united-states", "usa" -> actual == "united-states" || actual == "usa"
            "england", "uk" -> actual == "england" || actual == "uk"
            "south-korea", "korea-republic" -> actual == "south-korea" || actual == "korea-republic"
            else -> false
        }
    }

    internal fun normalizeName(raw: String): String {
        if (raw.isBlank()) return ""
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        val noDiacritics = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            val type = Character.getType(ch)
            if (type == Character.NON_SPACING_MARK.toInt() || type == Character.FORMAT.toInt()) {
                continue
            }
            val mapped = when (ch) {
                'أ', 'إ', 'آ', 'ٱ' -> 'ا'
                'ى', 'ی' -> 'ي'
                'ة', 'ۃ', 'ھ' -> 'ه'
                'ؤ' -> 'و'
                'ئ' -> 'ي'
                'ک' -> 'ك'
                'ø', 'Ø' -> 'o'
                'ł', 'Ł' -> 'l'
                'ß' -> 's'
                'đ', 'Đ' -> 'd'
                'ş', 'Ş' -> 's'
                'ğ', 'Ğ' -> 'g'
                'ı', 'İ' -> 'i'
                else -> ch.lowercaseChar()
            }
            noDiacritics.append(if (mapped.isLetterOrDigit()) mapped else ' ')
        }
        return noDiacritics.toString().replace(Regex("""\s+"""), " ").trim()
    }

    internal fun stripArabicDefiniteArticle(norm: String): String {
        if (norm.startsWith("ال") && norm.length > 3) {
            return norm.removePrefix("ال").trim()
        }
        return norm
    }

    private fun stripClubAffixes(norm: String): String {
        if (norm.isEmpty()) return ""
        val tokens = norm.split(' ').filter { it.isNotBlank() && it !in CLUB_STOP_WORDS }
        return if (tokens.isNotEmpty()) tokens.joinToString(" ") else norm
    }

    private val CLUB_STOP_WORDS = setOf(
        "fc", "cf", "sc", "ac", "afc", "sk", "jk", "fk", "bk", "kv", "bc", "ssc",
        "rcd", "rc", "ud", "ca", "cd", "sd", "sv", "vfb", "vfl", "tsg", "rb", "as",
        "ss", "us", "acf", "ogc", "osc", "cp", "sl", "sfc", "club", "team", "football",
        "de", "del", "la", "di", "da", "do", "dos", "das", "e", "and", "of",
        "fsv", "tsv", "bsc", "ksc", "krc", "rsc", "04", "05", "08", "09", "19", "29",
        "1860", "1899", "1907", "1909", "1910", "1913", "1", "calcio", "sad"
    )

    private val NON_TEAM_CATEGORIES = setOf(
        "tournaments", "confederations", "leagues", "cups", "kit-brands", "wallpapers", "collections"
    )

    private val IGNORED_ARABIC_QUALIFIERS = setOf("نادي", "فريق", "منتخب", "شباب", "رديف", "اولمبي")

    private val POPULAR_COUNTRY_PRIORITY = mapOf(
        "england" to 38,
        "spain" to 36,
        "italy" to 34,
        "germany" to 32,
        "france" to 30,
        "saudi-arabia" to 28,
        "egypt" to 27,
        "portugal" to 24,
        "netherlands" to 22,
        "turkey" to 20,
        "brazil" to 18,
        "argentina" to 16,
        "qatar" to 15,
        "united-arab-emirates" to 14,
        "morocco" to 14,
        "tunisia" to 12,
        "algeria" to 12,
        "scotland" to 12,
        "belgium" to 12
    )

    private data class LeagueRule(
        val keywords: List<String>,
        val countries: List<String>,
        val strictDomestic: Boolean,
        val isNational: Boolean = false
    )

    private val LEAGUE_COUNTRY_RULES: List<LeagueRule> = listOf(
        // Major European domestic leagues
        LeagueRule(listOf("الدوري الانجليزي", "البريميرليج", "كاس الاتحاد الانجليزي", "كاس الرابطه", "دوري البطوله الانجليزيه", "premier league", "championship", "fa cup", "carabao", "efl cup"), listOf("england"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاسباني", "الليجا", "كاس ملك اسبانيا", "la liga", "laliga", "copa del rey"), listOf("spain"), strictDomestic = true),
        LeagueRule(listOf("الدوري الايطالي", "كاس ايطاليا", "serie a", "coppa italia"), listOf("italy"), strictDomestic = true),
        LeagueRule(listOf("الدوري الالماني", "البوندسليجا", "كاس المانيا", "bundesliga", "dfb pokal"), listOf("germany"), strictDomestic = true),
        LeagueRule(listOf("الدوري الفرنسي", "كاس فرنسا", "ligue 1", "ligue 2", "coupe de france"), listOf("france"), strictDomestic = true),
        LeagueRule(listOf("الدوري البرتغالي", "primeira liga", "liga portugal"), listOf("portugal"), strictDomestic = true),
        LeagueRule(listOf("الدوري الهولندي", "eredivisie"), listOf("netherlands"), strictDomestic = true),
        LeagueRule(listOf("الدوري التركي", "super lig"), listOf("turkey"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاسكتلندي", "scottish premiership"), listOf("scotland"), strictDomestic = true),
        LeagueRule(listOf("الدوري البلجيكي", "belgian pro league"), listOf("belgium"), strictDomestic = true),

        // Arab & regional domestic leagues
        LeagueRule(listOf("الدوري السعودي", "دوري روشن", "كاس الملك", "دوري يلو", "saudi pro league", "roshn saudi"), listOf("saudi-arabia"), strictDomestic = true),
        LeagueRule(listOf("الدوري المصري", "كاس مصر", "كاس الرابطه المصريه", "دوري نايل", "egyptian premier"), listOf("egypt"), strictDomestic = true),
        LeagueRule(listOf("الدوري القطري", "دوري نجوم", "كاس الامير", "qatar stars"), listOf("qatar"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاماراتي", "دوري ادنوك", "كاس رئيس الدوله", "uae pro league"), listOf("united-arab-emirates", "uae"), strictDomestic = true),
        LeagueRule(listOf("الدوري المغربي", "البطوله الاحترافيه", "كاس العرش", "botola"), listOf("morocco"), strictDomestic = true),
        LeagueRule(listOf("الدوري التونسي", "الرابطه المحترفه", "tunisian ligue"), listOf("tunisia"), strictDomestic = true),
        LeagueRule(listOf("الدوري الجزائري", "algerian ligue"), listOf("algeria"), strictDomestic = true),
        LeagueRule(listOf("الدوري العراقي", "دوري نجوم العراق", "iraq stars"), listOf("iraq"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاردني", "الدوري الكويتي", "الدوري البحريني", "الدوري العماني"), listOf("jordan", "kuwait", "bahrain", "oman"), strictDomestic = false),

        // Americas domestic
        LeagueRule(listOf("الدوري الارجنتيني", "argentina primera", "liga profesional"), listOf("argentina"), strictDomestic = true),
        LeagueRule(listOf("الدوري البرازيلي", "brasileirao"), listOf("brazil"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاوروجوياني", "uruguayan"), listOf("uruguay"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاكوادوري", "liga pro ecuador"), listOf("ecuador"), strictDomestic = true),
        LeagueRule(listOf("الدوري الامريكي", "mls"), listOf("united-states", "usa"), strictDomestic = true),

        // Continental club competitions
        LeagueRule(
            listOf("ابطال اوروبا", "الدوري الاوروبي", "دوري المؤتمر", "السوبر الاوروبي", "champions league", "europa league", "conference league"),
            listOf("england", "spain", "italy", "germany", "france", "portugal", "netherlands", "turkey", "belgium", "scotland", "austria", "switzerland", "denmark", "norway", "sweden", "poland", "greece", "ukraine", "croatia", "serbia", "czech-republic", "romania", "bulgaria", "hungary", "slovakia", "azerbaijan", "cyprus"),
            strictDomestic = false
        ),
        LeagueRule(
            listOf("ابطال افريقيا", "الكونفدراليه", "كاس السوبر الافريقي", "caf champions", "caf confederation"),
            listOf("egypt", "morocco", "tunisia", "algeria", "south-africa", "sudan", "tanzania", "dr-congo", "angola", "ivory-coast", "mali", "ghana", "nigeria", "senegal"),
            strictDomestic = false
        ),
        LeagueRule(
            listOf("ابطال اسيا", "نخبه اسيا", "كاس الاتحاد الاسيوي", "afc champions"),
            listOf("saudi-arabia", "qatar", "united-arab-emirates", "iraq", "iran", "japan", "south-korea", "uzbekistan", "australia", "thailand", "malaysia", "china", "jordan"),
            strictDomestic = false
        ),
        LeagueRule(
            listOf("كوبا ليبرتادوريس", "سوداميريكانا", "libertadores", "sudamericana"),
            listOf("brazil", "argentina", "uruguay", "colombia", "ecuador", "chile", "paraguay", "peru"),
            strictDomestic = false
        ),

        // National team competitions
        LeagueRule(
            listOf("كاس العالم", "امم اوروبا", "اليورو", "امم افريقيا", "كاس اسيا", "كاس العرب", "كوبا امريكا", "دوري الامم", "التصفيات", "تصفيات", "وديه", "مباراه دوليه", "world cup", "euro", "afcon", "asian cup", "copa america", "nations league", "qualifiers", "friendly"),
            emptyList(),
            strictDomestic = false,
            isNational = true
        )
    )

    private val TEAM_EXPLICIT_COUNTRY_RULES: List<Pair<String, List<String>>> = listOf(
        "السعودي" to listOf("saudi-arabia"),
        "جده" to listOf("saudi-arabia"),
        "الرياض" to listOf("saudi-arabia"),
        "saudi" to listOf("saudi-arabia"),
        "المصري" to listOf("egypt"),
        "السكندري" to listOf("egypt"),
        "البورسعيدي" to listOf("egypt"),
        "الاماراتي" to listOf("united-arab-emirates", "uae"),
        "القطري" to listOf("qatar"),
        "التونسي" to listOf("tunisia"),
        "المغربي" to listOf("morocco"),
        "البيضاوي" to listOf("morocco"),
        "الجزائري" to listOf("algeria"),
        "السوداني" to listOf("sudan"),
        "العراقي" to listOf("iraq"),
        "الاردني" to listOf("jordan"),
        "الكويتي" to listOf("kuwait"),
        "البحريني" to listOf("bahrain"),
        "العماني" to listOf("oman"),
        "الليبي" to listOf("libya"),
        "اوروجواي" to listOf("uruguay"),
        "مونتيفيديو" to listOf("uruguay"),
        "montevideo" to listOf("uruguay"),
        "sarandi" to listOf("argentina"),
        "guayaquil" to listOf("ecuador")
    )

    private val AMBIGUOUS_TEAM_NAMES: Set<String> = setOf(
        "الاهلي", "اهلي", "al ahly", "al ahli",
        "الاتحاد", "اتحاد", "al ittihad", "ittihad",
        "الهلال", "هلال", "al hilal", "hilal",
        "النصر", "نصر", "al nassr", "al nasr",
        "الشباب", "شباب", "al shabab",
        "الوحده", "وحده", "al wahda", "al wehda",
        "العربي", "عربي", "al arabi",
        "الريان", "al rayyan",
        "الجزيره", "al jazira",
        "ليفربول", "liverpool",
        "ارسنال", "arsenal",
        "برشلونه", "barcelona",
        "الاتفاق", "الفتح", "الشعب", "العين", "الوصل", "السد", "الشارقه"
    )

    private val TEAM_NAME_PRIMARY_COUNTRY: Map<String, String> = buildMap {
        put(normalizeName("الأهلي السعودي"), "saudi-arabia")
        put(normalizeName("أهلي جدة"), "saudi-arabia")
        put(normalizeName("al ahli saudi"), "saudi-arabia")
        put(normalizeName("الأهلي المصري"), "egypt")
        put(normalizeName("al ahly cairo"), "egypt")
        put(normalizeName("الاتحاد السعودي"), "saudi-arabia")
        put(normalizeName("اتحاد جدة"), "saudi-arabia")
        put(normalizeName("الاتحاد السكندري"), "egypt")
        put(normalizeName("الهلال السعودي"), "saudi-arabia")
        put(normalizeName("الهلال السوداني"), "sudan")
        put(normalizeName("النصر السعودي"), "saudi-arabia")
        put(normalizeName("النصر الإماراتي"), "united-arab-emirates")
        put(normalizeName("العربي القطري"), "qatar")
        put(normalizeName("العربي الكويتي"), "kuwait")
        put(normalizeName("القادسية الكويتي"), "kuwait")
        put(normalizeName("القادسية السعودي"), "saudi-arabia")
    }

    private val UNAMBIGUOUS_TEAM_COUNTRY: Map<String, String> = buildMap {
        fun assign(country: String, vararg names: String) {
            for (n in names) {
                val norm = normalizeName(n)
                if (norm.isNotEmpty()) put(norm, country)
                val noAl = stripArabicDefiniteArticle(norm)
                if (noAl.isNotEmpty()) putIfAbsent(noAl, country)
            }
        }
        assign("england", "مانشستر سيتي", "مانشستر يونايتد", "تشيلسي", "تشلسي", "توتنهام", "أستون فيلا", "نيوكاسل", "برايتون", "بورنموث", "برينتفورد", "كريستال بالاس", "إيفرتون", "فولهام", "نوتينغهام فورست", "وست هام", "وولفرهامبتون", "إيبسويتش تاون", "ليستر سيتي", "ساوثهامبتون", "ليدز يونايتد", "سندرلاند", "بيرنلي", "شيفيلد يونايتد", "مان سيتي", "مان يونايتد", "ميدلزبره", "كوفنتري سيتي", "هال سيتي", "نورويتش سيتي", "بلاكبيرن", "ستوك سيتي", "ريكسهام", "برمنغهام")
        assign("spain", "ريال مدريد", "أتلتيكو مدريد", "أتلتيك بلباو", "ريال سوسيداد", "ريال بيتيس", "فياريال", "فالنسيا", "إشبيلية", "اشبيلية", "جيرونا", "سيلتا فيغو", "أوساسونا", "مايوركا", "خيتافي", "إسبانيول", "رايو فاليكانو", "ديبورتيفو ألافيس", "ألافيس", "ليغانيس", "لاس بالماس", "بلد الوليد", "إلتشي", "ليفانتي", "ريال أوفييدو")
        assign("italy", "إنتر ميلان", "إنتر", "ميلان", "إي سي ميلان", "يوفنتوس", "نابولي", "روما", "لاتسيو", "أتالانتا", "فيورنتينا", "بولونيا", "تورينو", "أودينيزي", "كومو", "كالياري", "بارما", "جنوى", "ليتشي", "مونزا", "فينيزيا", "ساسولو", "هيلاس فيرونا", "بيزا", "كريمونيزي", "باليرمو", "سامبدوريا")
        assign("germany", "بايرن ميونخ", "بايرن ميونيخ", "بروسيا دورتموند", "بوروسيا دورتموند", "باير ليفركوزن", "ليفركوزن", "لايبزيغ", "شتوتغارت", "فرانكفورت", "آينتراخت فرانكفورت", "فولفسبورغ", "فرايبورغ", "مونشنغلادباخ", "فيردر بريمن", "يونيون برلين", "ماينز", "هوفنهايم", "أوغسبورغ", "هايدنهايم", "سانت باولي", "هولشتاين كيل", "بوخوم", "هامبورغ", "كولن", "شالكه", "هيرتا برلين")
        assign("france", "باريس سان جيرمان", "مارسيليا", "موناكو", "ليون", "ليل", "نيس", "رين", "لانس", "ستراسبورغ", "نانت", "تولوز", "بريست", "أوكسير", "أنجيه", "لوهافر", "سانت إتيان", "مونبلييه", "ريمس", "لوريان", "ميتز")
        assign("portugal", "بنفيكا", "بورتو", "سبورتينغ لشبونة", "سبورتنج لشبونة", "براغا", "فيتوريا غيماريش", "فاماليكاو", "بوافيستا")
        assign("netherlands", "أياكس", "أيندهوفن", "فينورد", "ألكمار", "تفينتي", "أوتريخت", "غو أهيد إيغلز")
        assign("turkey", "غلطة سراي", "فنربخشة", "بشكتاش", "طرابزون سبور", "باشاك شهير", "قاسم باشا", "سامسون سبور")
        assign("scotland", "سيلتك", "رينجرز", "هارتس", "هيبرنيان", "أبردين")
        assign("belgium", "كلوب بروج", "أندرلخت", "سانت جيلواز", "جينك", "رويال أنتويرب", "غينت", "ستاندارد لييج")
        assign("greece", "أولمبياكوس", "باوك", "باناثينايكوس", "آيك أثينا")
        assign("saudi-arabia", "القادسية السعودي", "التعاون", "ضمك", "الفيحاء", "الرائد", "أبها", "الخلود", "الأخدود", "العروبة", "الخليج", "نيوم", "الحزم", "الرياض")
        assign("egypt", "الزمالك", "بيراميدز", "الإسماعيلي", "المصري البورسعيدي", "سموحة", "إنبي", "سيراميكا كليوباترا", "مودرن سبورت", "طلائع الجيش", "البنك الأهلي", "فاركو", "الجونة", "غزل المحلة", "بتروجيت", "حرس الحدود", "المقاولون العرب", "وادي دجلة", "زد")
        assign("qatar", "السد", "الدحيل", "الغرافة", "الوكرة", "نادي قطر", "الشمال", "أم صلال", "الخور", "الشحانية")
        assign("united-arab-emirates", "شباب الأهلي", "الشارقة", "العين الإماراتي", "الوصل الإماراتي", "بني ياس", "عجمان", "خورفكان", "كلباء")
        assign("morocco", "الوداد", "الرجاء", "الجيش الملكي", "نهضة بركان", "الفتح الرباطي", "المغرب الفاسي", "أولمبيك آسفي", "حسنية أكادير")
        assign("tunisia", "الترجي", "النجم الساحلي", "الصفاقسي", "النادي الإفريقي", "الاتحاد المنستيري", "الملعب التونسي")
        assign("algeria", "مولودية الجزائر", "شباب بلوزداد", "شبيبة القبائل", "اتحاد الجزائر", "وفاق سطيف", "شباب قسنطينة")
        assign("iraq", "القوة الجوية", "الشرطة العراقي", "الزوراء", "الطلبة")
        assign("argentina", "بوكا جونيورز", "ريفر بليت", "راسينغ كلوب", "إنديبندينتي", "سان لورينزو")
        assign("brazil", "فلامينغو", "بالميراس", "بوتافوغو", "ساو باولو", "كورنثيانز", "فلومينينسي", "أتلتيكو مينيرو", "إنترناسيونال", "غريميو", "كروزيرو")
        assign("united-states", "إنتر ميامي", "لوس أنجلوس إف سي", "لوس أنجلوس غالاكسي", "كولومبوس كرو")
    }

    private val NATIONAL_COUNTRY_CATEGORIES = setOf(
        "fifa", "national", "national-teams", "international", "uefa-national", "caf-national", "afc-national"
    )

    private val COUNTRY_SLUG_FOR_NATIONAL_ALIAS: HashMap<String, String> = HashMap()

    private val NATIONAL_TEAM_ALIASES: Map<String, String> = buildMap {
        fun nat(countrySlug: String, enBase: String, vararg names: String) {
            val mapped = "$enBase|$enBase national team|$enBase national|$enBase national football team"
            for (n in names) {
                val norm = normalizeName(n)
                if (norm.isNotEmpty()) {
                    put(norm, mapped)
                    COUNTRY_SLUG_FOR_NATIONAL_ALIAS[norm] = countrySlug
                }
                val noAl = stripArabicDefiniteArticle(norm)
                if (noAl.isNotEmpty()) {
                    putIfAbsent(noAl, mapped)
                    COUNTRY_SLUG_FOR_NATIONAL_ALIAS.putIfAbsent(noAl, countrySlug)
                }
            }
        }
        // Europe
        nat("france", "france", "فرنسا", "منتخب فرنسا", "france")
        nat("spain", "spain", "إسبانيا", "اسبانيا", "منتخب إسبانيا", "spain")
        nat("england", "england", "إنجلترا", "انجلترا", "منتخب إنجلترا", "england")
        nat("germany", "germany", "ألمانيا", "المانيا", "منتخب ألمانيا", "germany")
        nat("italy", "italy", "إيطاليا", "ايطاليا", "منتخب إيطاليا", "italy")
        nat("portugal", "portugal", "البرتغال", "منتخب البرتغال", "portugal")
        nat("netherlands", "netherlands", "هولندا", "منتخب هولندا", "netherlands")
        nat("belgium", "belgium", "بلجيكا", "منتخب بلجيكا", "belgium")
        nat("croatia", "croatia", "كرواتيا", "منتخب كرواتيا", "croatia")
        nat("switzerland", "switzerland", "سويسرا", "منتخب سويسرا", "switzerland")
        nat("turkey", "turkey|turkiye", "تركيا", "منتخب تركيا", "turkey")
        nat("poland", "poland", "بولندا", "منتخب بولندا", "poland")
        nat("denmark", "denmark", "الدنمارك", "دنمارك", "منتخب الدنمارك", "denmark")
        nat("sweden", "sweden", "السويد", "منتخب السويد", "sweden")
        nat("norway", "norway", "النرويج", "منتخب النرويج", "norway")
        nat("austria", "austria", "النمسا", "منتخب النمسا", "austria")
        nat("czech-republic", "czech republic|czechia", "التشيك", "جمهورية التشيك", "czech republic", "czechia")
        nat("hungary", "hungary", "المجر", "هنغاريا", "hungary")
        nat("romania", "romania", "رومانيا", "منتخب رومانيا", "romania")
        nat("serbia", "serbia", "صربيا", "منتخب صربيا", "serbia")
        nat("ukraine", "ukraine", "أوكرانيا", "اوكرانيا", "منتخب أوكرانيا", "ukraine")
        nat("scotland", "scotland", "اسكتلندا", "إسكتلندا", "scotland")
        nat("wales", "wales", "ويلز", "منتخب ويلز", "wales")
        nat("ireland", "republic of ireland|ireland", "أيرلندا", "ايرلندا", "ireland")
        nat("northern-ireland", "northern ireland", "أيرلندا الشمالية", "ايرلندا الشمالية")
        nat("greece", "greece", "اليونان", "منتخب اليونان", "greece")
        nat("russia", "russia", "روسيا", "منتخب روسيا", "russia")
        nat("georgia", "georgia", "جورجيا", "georgia")
        nat("slovakia", "slovakia", "سلوفاكيا", "slovakia")
        nat("slovenia", "slovenia", "سلوفينيا", "slovenia")
        nat("albania", "albania", "ألبانيا", "البانيا", "albania")
        nat("iceland", "iceland", "أيسلندا", "ايسلندا", "iceland")
        nat("finland", "finland", "فنلندا", "finland")
        nat("bulgaria", "bulgaria", "بلغاريا", "bulgaria")
        nat("bosnia-and-herzegovina", "bosnia herzegovina|bosnia", "البوسنة والهرسك", "البوسنة", "bosnia")
        nat("north-macedonia", "north macedonia", "مقدونيا الشمالية", "مقدونيا")
        nat("israel", "israel", "إسرائيل", "اسرائيل")

        // Americas
        nat("brazil", "brazil", "البرازيل", "منتخب البرازيل", "brazil")
        nat("argentina", "argentina", "الأرجنتين", "الارجنتين", "منتخب الأرجنتين", "argentina")
        nat("uruguay", "uruguay", "أوروغواي", "اوروغواي", "منتخب أوروغواي", "uruguay")
        nat("colombia", "colombia", "كولومبيا", "colombia")
        nat("chile", "chile", "تشيلي", "chile")
        nat("ecuador", "ecuador", "الإكوادور", "الاكوادور", "ecuador")
        nat("paraguay", "paraguay", "باراغواي", "باراجواي", "paraguay")
        nat("peru", "peru", "بيرو", "peru")
        nat("venezuela", "venezuela", "فنزويلا", "venezuela")
        nat("bolivia", "bolivia", "بوليفيا", "bolivia")
        nat("united-states", "united states|usa", "الولايات المتحدة", "أمريكا", "امريكا", "usa", "united states")
        nat("mexico", "mexico", "المكسيك", "mexico")
        nat("canada", "canada", "كندا", "canada")
        nat("costa-rica", "costa rica", "كوستاريكا", "costa rica")
        nat("panama", "panama", "بنما", "panama")
        nat("jamaica", "jamaica", "جامايكا", "jamaica")

        // Arab & Africa
        nat("morocco", "morocco", "المغرب", "منتخب المغرب", "morocco")
        nat("egypt", "egypt", "مصر", "منتخب مصر", "egypt")
        nat("algeria", "algeria", "الجزائر", "منتخب الجزائر", "algeria")
        nat("tunisia", "tunisia", "تونس", "منتخب تونس", "tunisia")
        nat("libya", "libya", "ليبيا", "منتخب ليبيا", "libya")
        nat("sudan", "sudan", "السودان", "منتخب السودان", "sudan")
        nat("mauritania", "mauritania", "موريتانيا", "mauritania")
        nat("comoros", "comoros", "جزر القمر", "comoros")
        nat("ivory-coast", "ivory coast|cote d ivoire", "كوت ديفوار", "ساحل العاج", "ivory coast", "cote divoire")
        nat("senegal", "senegal", "السنغال", "senegal")
        nat("nigeria", "nigeria", "نيجيريا", "nigeria")
        nat("cameroon", "cameroon", "الكاميرون", "cameroon")
        nat("ghana", "ghana", "غانا", "منتخب غانا", "ghana")
        nat("south-africa", "south africa", "جنوب أفريقيا", "جنوب افريقيا", "south africa")
        nat("mali", "mali", "مالي", "منتخب مالي", "mali")
        nat("burkina-faso", "burkina faso", "بوركينا فاسو", "burkina faso")
        nat("guinea", "guinea", "غينيا", "guinea")
        nat("equatorial-guinea", "equatorial guinea", "غينيا الاستوائية")
        nat("dr-congo", "dr congo|congo dr", "الكونغو الديمقراطية", "الكونغو")
        nat("gabon", "gabon", "الغابون", "الجابون", "gabon")
        nat("angola", "angola", "أنغولا", "انغولا", "angola")
        nat("zambia", "zambia", "زامبيا", "zambia")
        nat("zimbabwe", "zimbabwe", "زيمبابوي", "zimbabwe")
        nat("mozambique", "mozambique", "موزمبيق", "mozambique")
        nat("cape-verde", "cape verde|cabo verde", "الرأس الأخضر", "كاب فيردي")
        nat("tanzania", "tanzania", "تنزانيا", "tanzania")
        nat("uganda", "uganda", "أوغندا", "اوغندا", "uganda")
        nat("kenya", "kenya", "كينيا", "kenya")
        nat("benin", "benin", "بنين", "benin")
        nat("togo", "togo", "توغو", "togo")
        nat("botswana", "botswana", "بوتسوانا", "botswana")

        // Asia & Oceania
        nat("saudi-arabia", "saudi arabia", "السعودية", "السعوديه", "منتخب السعودية", "saudi arabia")
        nat("qatar", "qatar", "قطر", "منتخب قطر", "qatar")
        nat("iraq", "iraq", "العراق", "منتخب العراق", "iraq")
        nat("jordan", "jordan", "الأردن", "الاردن", "منتخب الأردن", "jordan")
        nat("united-arab-emirates", "united arab emirates|uae", "الإمارات", "الامارات", "منتخب الإمارات", "uae", "united arab emirates")
        nat("bahrain", "bahrain", "البحرين", "منتخب البحرين", "bahrain")
        nat("oman", "oman", "عمان", "سلطنة عمان", "منتخب عمان", "oman")
        nat("kuwait", "kuwait", "الكويت", "منتخب الكويت", "kuwait")
        nat("syria", "syria", "سوريا", "منتخب سوريا", "syria")
        nat("palestine", "palestine", "فلسطين", "منتخب فلسطين", "palestine")
        nat("lebanon", "lebanon", "لبنان", "منتخب لبنان", "lebanon")
        nat("yemen", "yemen", "اليمن", "منتخب اليمن", "yemen")
        nat("japan", "japan", "اليابان", "منتخب اليابان", "japan")
        nat("south-korea", "south korea|korea republic", "كوريا الجنوبية", "south korea")
        nat("north-korea", "north korea|korea dpr", "كوريا الشمالية")
        nat("iran", "iran", "إيران", "ايران", "منتخب إيران", "iran")
        nat("uzbekistan", "uzbekistan", "أوزبكستان", "اوزبكستان", "uzbekistan")
        nat("china", "china|china pr", "الصين", "منتخب الصين", "china")
        nat("indonesia", "indonesia", "إندونيسيا", "اندونيسيا", "indonesia")
        nat("thailand", "thailand", "تايلاند", "thailand")
        nat("vietnam", "vietnam", "فيتنام", "vietnam")
        nat("malaysia", "malaysia", "ماليزيا", "malaysia")
        nat("india", "india", "الهند", "india")
        nat("kyrgyzstan", "kyrgyzstan", "قيرغيزستان", "قرغيزستان")
        nat("australia", "australia", "أستراليا", "استراليا", "australia")
        nat("new-zealand", "new zealand", "نيوزيلندا", "new zealand")
    }

    private val LATIN_SYNONYM_ALIASES: Map<String, String> = mapOf(
        "psg" to "paris saint germain",
        "paris sg" to "paris saint germain",
        "man utd" to "manchester united",
        "man united" to "manchester united",
        "man city" to "manchester city",
        "spurs" to "tottenham hotspur|tottenham",
        "wolves" to "wolverhampton wanderers|wolverhampton",
        "brighton" to "brighton and hove albion|brighton hove albion",
        "inter" to "inter milan|internazionale|inter milano",
        "inter milan" to "internazionale|inter milano|fc internazionale milano",
        "bayern munich" to "fc bayern munchen|bayern munchen|bayern munich",
        "atletico madrid" to "atletico de madrid|club atletico de madrid",
        "athletic bilbao" to "athletic club|athletic club bilbao",
        "celta vigo" to "rc celta de vigo|celta de vigo",
        "sporting lisbon" to "sporting cp|sporting clube de portugal",
        "koln" to "1 fc koln|fc koln",
        "mainz" to "1 fsv mainz 05|mainz 05",
        "hoffenheim" to "tsg hoffenheim|tsg 1899 hoffenheim",
        "leverkusen" to "bayer 04 leverkusen|bayer leverkusen",
        "monchengladbach" to "borussia monchengladbach|borussia vfl monchengladbach",
        "red star belgrade" to "crvena zvezda|fk crvena zvezda",
        "crvena zvezda" to "red star belgrade",
        "qarabag" to "qarabag fk|fk qarabag",
        "fcsb" to "steaua bucharest|fcsb",
        "bodo glimt" to "fk bodo glimt|bodo glimt",
        "sparta prague" to "ac sparta praha|sparta praha",
        "slavia prague" to "sk slavia praha|slavia praha",
        "plzen" to "viktoria plzen|fc viktoria plzen",
        "paok" to "paok fc|paok thessaloniki",
        "olympiacos" to "olympiacos fc|olympiakos"
    )

    private val ARABIC_TO_ENGLISH_ALIASES: Map<String, String> = buildMap {
        fun add(en: String, vararg names: String) {
            for (n in names) {
                val norm = normalizeName(n)
                if (norm.isNotEmpty()) put(norm, en)
                val noAl = stripArabicDefiniteArticle(norm)
                if (noAl.isNotEmpty()) putIfAbsent(noAl, en)
            }
        }

        // England (Premier League + Championship + Cups)
        add("arsenal", "أرسنال", "ارسنال", "آرسنال", "arsenal fc")
        add("aston villa", "أستون فيلا", "استون فيلا")
        add("afc bournemouth|bournemouth", "بورنموث")
        add("brentford", "برينتفورد", "برنتفورد")
        add("brighton hove albion|brighton and hove albion|brighton", "برايتون", "برايتون هوف ألبيون")
        add("chelsea", "تشيلسي", "تشلسي")
        add("crystal palace", "كريستال بالاس")
        add("everton", "إيفرتون", "ايفرتون")
        add("fulham", "فولهام")
        add("liverpool", "ليفربول", "ليفرپول")
        add("manchester city", "مانشستر سيتي", "مانشيستر سيتي", "مان سيتي", "السيتي")
        add("manchester united", "مانشستر يونايتد", "مانشيستر يونايتد", "مان يونايتد", "اليونايتد")
        add("newcastle united|newcastle", "نيوكاسل يونايتد", "نيوكاسل")
        add("nottingham forest", "نوتينغهام فورست", "نوتنجهام فورست", "نوتنغهام فورست")
        add("tottenham hotspur|tottenham", "توتنهام", "توتينهام", "توتنهام هوتسبير", "توتنهام هوتسبر")
        add("west ham united|west ham", "وست هام", "وست هام يونايتد", "ويست هام")
        add("wolverhampton wanderers|wolves", "وولفرهامبتون", "ولفرهامبتون", "وولفرهامبتون واندررز")
        add("ipswich town|ipswich", "إيبسويتش تاون", "ايبسويتش تاون", "ايبسويتش")
        add("leicester city|leicester", "ليستر سيتي", "ليستر")
        add("southampton", "ساوثهامبتون", "ساوثامبتون")
        add("leeds united|leeds", "ليدز يونايتد", "ليدز")
        add("sunderland", "سندرلاند", "ساندرلاند")
        add("burnley", "بيرنلي", "برنلي")
        add("sheffield united", "شيفيلد يونايتد")
        add("sheffield wednesday", "شيفيلد وينزداي")
        add("luton town", "لوتون تاون", "لوتون")
        add("norwich city", "نورويتش سيتي", "نوريتش سيتي", "نورويتش")
        add("west bromwich albion|west brom", "وست بروميتش", "وست بروميتش ألبيون", "ويست بروميتش")
        add("middlesbrough", "ميدلزبره", "ميدلسبره")
        add("coventry city", "كوفنتري سيتي", "كوفنتري")
        add("blackburn rovers|blackburn", "بلاكبيرن", "بلاكبيرن روفرز")
        add("hull city", "هال سيتي")
        add("stoke city", "ستوك سيتي")
        add("watford", "واتفورد")
        add("millwall", "ميلوول")
        add("swansea city", "سوانزي سيتي", "سوانزي")
        add("cardiff city", "كارديف سيتي", "كارديف")
        add("bristol city", "بريستول سيتي")
        add("preston north end", "بريستون", "بريستون نورث إند")
        add("queens park rangers|qpr", "كوينز بارك رينجرز")
        add("portsmouth", "بورتسموث")
        add("derby county", "ديربي كاونتي")
        add("wrexham", "ريكسهام", "وريكسهام")
        add("birmingham city", "برمنغهام", "برمنجهام سيتي", "برمنغهام سيتي")
        add("plymouth argyle", "بليموث", "بليموث أرجايل")
        add("oxford united", "أكسفورد يونايتد")

        // Spain (La Liga + Segunda)
        add("real madrid", "ريال مدريد", "الريال")
        add("fc barcelona|barcelona", "برشلونة", "برشلونه", "البرسا")
        add("atletico madrid|atletico de madrid|club atletico de madrid", "أتلتيكو مدريد", "أتليتكو مدريد", "اتلتيكو مدريد", "اتليتكو مدريد")
        add("athletic bilbao|athletic club", "أتلتيك بلباو", "أتليتك بلباو", "اتلتيك بلباو", "اتليتك بلباو")
        add("real sociedad", "ريال سوسيداد", "سوسيداد")
        add("real betis|betis", "ريال بيتيس", "بيتيس")
        add("villarreal", "فياريال")
        add("valencia", "فالنسيا")
        add("sevilla", "إشبيلية", "اشبيلية", "إشبيليه")
        add("girona", "جيرونا", "خيرونا")
        add("celta vigo|rc celta de vigo|celta de vigo", "سيلتا فيغو", "سيلتا فيجو")
        add("ca osasuna|osasuna", "أوساسونا", "اوساسونا")
        add("rcd mallorca|mallorca", "مايوركا", "ريال مايوركا")
        add("rayo vallecano", "رايو فاليكانو", "رايو فاييكانو")
        add("getafe", "خيتافي")
        add("rcd espanyol|espanyol", "إسبانيول", "اسبانيول")
        add("deportivo alaves|alaves", "ألافيس", "ديبورتيفو ألافيس", "الافيس")
        add("cd leganes|leganes", "ليغانيس", "ليجانيس")
        add("ud las palmas|las palmas", "لاس بالماس")
        add("real valladolid|valladolid", "بلد الوليد", "ريال بلد الوليد")
        add("malaga", "مالاجا", "مالقا")
        add("levante", "ليفانتي")
        add("cadiz", "قادش")
        add("granada", "غرناطة", "غرناطه")
        add("almeria", "ألميريا", "الميريا")
        add("elche", "إلتشي", "التشي")
        add("real zaragoza|zaragoza", "سرقسطة", "ريال سرقسطة")
        add("real oviedo|oviedo", "ريال أوفييدو", "ريال اوفييدو", "أوفييدو")
        add("racing santander", "راسينغ سانتاندير", "سانتاندير")
        add("sporting gijon", "سبورتينغ خيخون", "سبورتنج خيخون")
        add("deportivo la coruna", "ديبورتيفو لاكورونيا", "لاكورونيا")
        add("eibar", "إيبار", "ايبار")

        // Italy (Serie A + B)
        add("inter milan|internazionale|inter milano|inter", "إنتر ميلان", "انتر ميلان", "انتر ميلانو", "إنتر ميلانو", "إنتر", "انتر", "إنترناسيونالي")
        add("ac milan|milan", "ميلان", "إي سي ميلان", "اي سي ميلان", "الميلان")
        add("juventus", "يوفنتوس", "يوفي")
        add("ssc napoli|napoli", "نابولي")
        add("as roma|roma", "روما", "إي إس روما", "اي اس روما")
        add("ss lazio|lazio", "لاتسيو")
        add("atalanta", "أتالانتا", "اتالانتا")
        add("fiorentina", "فيورنتينا")
        add("bologna", "بولونيا")
        add("torino", "تورينو")
        add("udinese", "أودينيزي", "اودينيزي")
        add("como|como 1907", "كومو")
        add("cagliari", "كالياري")
        add("parma", "بارما")
        add("monza", "مونزا")
        add("genoa", "جنوى", "جنوة")
        add("venezia", "فينيزيا", "فينيسيا")
        add("sassuolo", "ساسولو")
        add("hellas verona|verona", "هيلاس فيرونا", "فيرونا")
        add("lecce", "ليتشي")
        add("empoli", "إمبولي", "امبولي")
        add("pisa", "بيزا")
        add("cremonese", "كريمونيزي")
        add("spezia", "سبيزيا")
        add("palermo", "باليرمو")
        add("sampdoria", "سامبدوريا")
        add("bari", "باري")

        // Germany (Bundesliga + 2. Bundesliga)
        add("bayern munich|fc bayern munchen|bayern munchen", "بايرن ميونخ", "بايرن ميونيخ", "البايرن", "بايرن")
        add("borussia dortmund|dortmund", "بروسيا دورتموند", "بوروسيا دورتموند", "دورتموند")
        add("bayer leverkusen|bayer 04 leverkusen|leverkusen", "باير ليفركوزن", "بايرن ليفركوزن", "ليفركوزن")
        add("rb leipzig|leipzig", "لايبزيغ", "ار بي لايبزيج", "لايبزيج")
        add("vfb stuttgart|stuttgart", "شتوتغارت", "شتوتجارت")
        add("eintracht frankfurt|frankfurt", "آينتراخت فرانكفورت", "اينتراخت فرانكفورت", "انتراخت فرانكفورت", "فرانكفورت")
        add("vfl wolfsburg|wolfsburg", "فولفسبورغ", "فولفسبورج")
        add("sc freiburg|freiburg", "فرايبورغ", "فرايبورج")
        add("borussia monchengladbach|monchengladbach", "بوروسيا مونشنغلادباخ", "بروسيا مونشنغلادباخ", "مونشنغلادباخ", "مونشنجلادباخ")
        add("tsg hoffenheim|hoffenheim", "هوفنهايم")
        add("werder bremen", "فيردر بريمن", "بريمن")
        add("union berlin", "يونيون برلين", "أونيون برلين")
        add("mainz 05|1 fsv mainz 05|mainz", "ماينز", "ماينتس")
        add("augsburg|fc augsburg", "أوغسبورغ", "اوغسبورج", "أوجسبورج")
        add("heidenheim|1 fc heidenheim", "هايدنهايم")
        add("holstein kiel", "هولشتاين كيل")
        add("vfl bochum|bochum", "بوخوم")
        add("st pauli|fc st pauli", "سانت باولي")
        add("hamburger sv|hsv", "هامبورغ", "هامبورج")
        add("fc koln|1 fc koln|koln", "كولن")
        add("schalke 04|schalke", "شالكه", "شالكه 04")
        add("hertha bsc|hertha berlin", "هيرتا برلين")
        add("fortuna dusseldorf", "فورتونا دوسلدورف", "دوسلدورف")
        add("hannover 96", "هانوفر", "هانوفر 96")

        // France (Ligue 1 + Ligue 2)
        add("paris saint germain|psg", "باريس سان جيرمان", "باريس سانجيرمان", "باريس", "بي اس جي")
        add("olympique de marseille|marseille", "مارسيليا", "مرسيليا", "أولمبيك مارسيليا", "اولمبيك مارسيليا")
        add("as monaco|monaco", "موناكو")
        add("olympique lyonnais|lyon", "ليون", "أولمبيك ليون", "اولمبيك ليون")
        add("lille osc|lille|losc", "ليل")
        add("ogc nice|nice", "نيس")
        add("stade rennais|rennes", "رين", "ستاد رين")
        add("rc lens|lens", "لانس", "لنس")
        add("stade brestois 29|stade brestois|brest", "ستاد بريست", "بريست")
        add("rc strasbourg alsace|strasbourg", "ستراسبورغ", "ستراسبورج")
        add("fc nantes|nantes", "نانت")
        add("toulouse", "تولوز")
        add("aj auxerre|auxerre", "أوكسير", "اوكسير")
        add("angers sco|angers", "أنجيه", "انجيه")
        add("le havre ac|le havre", "لوهافر", "لو هافر")
        add("as saint etienne|saint etienne", "سانت إتيان", "سانت اتيان")
        add("montpellier", "مونبلييه", "مونبيلييه")
        add("stade de reims|reims", "ريمس", "ستاد ريمس")
        add("fc lorient|lorient", "لوريان")
        add("fc metz|metz", "ميتز")
        add("paris fc", "باريس إف سي")

        // Portugal, Netherlands, Belgium, Turkey, Scotland, Greece & Rest of Europe
        add("afc ajax|ajax", "أياكس", "اياكس", "أياكس أمستردام")
        add("psv eindhoven|psv", "أيندهوفن", "ايندهوفن", "بي إس في")
        add("feyenoord", "فينورد", "فاينورد")
        add("az alkmaar|alkmaar", "ألكمار", "الكمار")
        add("fc twente|twente", "تفينتي")
        add("fc utrecht|utrecht", "أوتريخت", "اوتريخت")
        add("go ahead eagles", "غو أهيد إيغلز")
        add("sl benfica|benfica", "بنفيكا")
        add("fc porto|porto", "بورتو")
        add("sporting cp|sporting lisbon", "سبورتينغ لشبونة", "سبورتنج لشبونة")
        add("sc braga|braga", "سبورتينغ براغا", "براغا", "سبورتنج براجا")
        add("vitoria de guimaraes|vitoria guimaraes", "فيتوريا غيماريش", "غيماريش")
        add("famalicao", "فاماليكاو")
        add("galatasaray", "غلطة سراي", "جالطة سراي", "جالاطا سراي")
        add("fenerbahce", "فنربخشة", "فنربخشه", "فنار بخشه")
        add("besiktas", "بشكتاش", "بشيكتاش")
        add("trabzonspor", "طرابزون سبور", "ترابزون سبور")
        add("kasimpasa", "قاسم باشا")
        add("istanbul basaksehir|basaksehir", "باشاك شهير", "إسطنبول باشاك شهير")
        add("samsunspor", "سامسون سبور")
        add("eyupspor", "أيوب سبور")
        add("celtic", "سيلتك", "سلتيك")
        add("rangers", "رينجرز", "جلاسكو رينجرز")
        add("heart of midlothian|hearts", "هارتس")
        add("red bull salzburg|salzburg", "ريد بول سالزبورغ", "سالزبورغ", "سالزبورج")
        add("sturm graz", "شتورم غراتس")
        add("rapid wien|rapid vienna", "رابيد فيينا")
        add("lask", "لاسك لينتس", "لاسك")
        add("shakhtar donetsk", "شاختار دونيتسك", "شاختار")
        add("dynamo kyiv", "دينامو كييف")
        add("club brugge", "كلوب بروج")
        add("anderlecht|rsc anderlecht", "أندرلخت", "اندرلخت")
        add("union saint gilloise|union sg", "يونيون سانت جيلواز", "سانت جيلواز")
        add("krc genk|genk", "جينك")
        add("royal antwerp|antwerp", "أنتويرب", "رويال أنتويرب")
        add("kaa gent|gent", "غينت", "جنت")
        add("olympiacos", "أولمبياكوس", "اولمبياكوس", "اوليمبياكوس")
        add("paok", "باوك", "باوك سالونيكا")
        add("panathinaikos", "باناثينايكوس")
        add("aek athens", "آيك أثينا", "ايك اثينا")
        add("crvena zvezda|red star belgrade", "النجم الأحمر", "النجم الاحمر", "سرفينا زفيزدا")
        add("dinamo zagreb", "دينامو زغرب")
        add("sparta prague|ac sparta praha", "سبارتا براغ")
        add("slavia prague|sk slavia praha", "سلافيا براغ")
        add("viktoria plzen", "فيكتوريا بلزن")
        add("young boys|bsc young boys", "يانغ بويز", "يونغ بويز")
        add("fc basel|basel", "بازل")
        add("lugano|fc lugano", "لوغانو")
        add("fc copenhagen|copenhagen", "كوبنهاغن", "كوبنهاجن")
        add("fc midtjylland|midtjylland", "ميدتييلاند", "ميتييلاند")
        add("bodo glimt", "بودو غليمت", "بودو جليمت")
        add("malmo ff|malmo", "مالمو")
        add("if elfsborg|elfsborg", "إلفسبورغ", "ايلفسبورج")
        add("molde fk|molde", "مولده")
        add("qarabag", "كاراباغ", "قره باغ", "كاراباج")
        add("ferencvaros", "فيرينكفاروش", "فرينكفاروزي")
        add("fcsb|steaua bucharest", "ستيوا بوخارست")
        add("ludogorets", "لودوغوريتس", "لودوجوريتس")
        add("slovan bratislava", "سلوفان براتيسلافا")
        add("apoel|apoel nicosia", "أبويل", "ابويل")
        add("legia warsaw", "ليغيا وارسو")
        add("jagiellonia bialystok", "ياغيلونيا")

        // Americas & MLS
        add("inter miami", "إنتر ميامي", "انتر ميامي")
        add("lafc|los angeles fc", "لوس أنجلوس إف سي")
        add("la galaxy", "لوس أنجلوس غالاكسي")
        add("columbus crew", "كولومبوس كرو")
        add("flamengo", "فلامينغو", "فلامنجو")
        add("palmeiras", "بالميراس")
        add("botafogo", "بوتافوغو", "بوتافوجو")
        add("sao paulo", "ساو باولو")
        add("corinthians", "كورنثيانز")
        add("fluminense", "فلومينينسي")
        add("atletico mineiro", "أتلتيكو مينيرو")
        add("river plate", "ريفر بليت")
        add("boca juniors", "بوكا جونيورز")
        add("racing club", "راسينغ كلوب")

        // Saudi Arabia (Pro League + Div 1)
        add("al hilal", "الهلال", "الهلال السعودي", "الهلال السوداني")
        add("al nassr|al nasr", "النصر", "النصر السعودي", "النصر الإماراتي")
        add("al ittihad|ittihad", "الاتحاد", "الاتحاد السعودي", "اتحاد جدة", "الاتحاد السكندري")
        add("al ahli|al ahly", "الأهلي", "الأهلي المصري", "الأهلي السعودي", "أهلي جدة", "الأهلي القطري")
        add("al shabab", "الشباب", "الشباب السعودي")
        add("al ettifaq", "الاتفاق", "الاتفاق السعودي")
        add("al qadsiah|al qadisiya", "القادسية", "القادسية السعودي", "القادسية الكويتي")
        add("al taawoun", "التعاون")
        add("al fateh", "الفتح")
        add("al fayha", "الفيحاء")
        add("damac", "ضمك")
        add("al raed", "الرائد")
        add("al wehda|al wahda", "الوحدة", "الوحدة السعودي", "الوحدة الإماراتي")
        add("al kholood", "الخلود")
        add("al okhdood", "الأخدود", "الاخدود")
        add("al orobah", "العروبة")
        add("abha", "أبها", "ابها")
        add("neom", "نيوم")
        add("al riyadh", "الرياض")
        add("al khaleej", "الخليج")
        add("al hazem", "الحزم")
        add("al tai", "الطائي")

        // Egypt (Egyptian Premier League)
        add("zamalek", "الزمالك")
        add("pyramids", "بيراميدز")
        add("ismaily", "الإسماعيلي", "الاسماعيلي")
        add("al masry", "المصري", "المصري البورسعيدي")
        add("enppi", "إنبي", "انبي")
        add("smouha", "سموحة")
        add("ceramica cleopatra", "سيراميكا كليوباترا", "سيراميكا")
        add("zed|zed fc", "زد")
        add("modern sport|modern future", "مودرن سبورت", "مودرن فيوتشر", "فيوتشر")
        add("talaea el gaish", "طلائع الجيش")
        add("national bank of egypt|bank el ahly", "البنك الأهلي", "البنك الاهلي")
        add("pharco", "فاركو")
        add("el gouna|gouna", "الجونة")
        add("ghazl el mahalla", "غزل المحلة")
        add("petrojet", "بتروجيت")
        add("haras el hodoud", "حرس الحدود")
        add("arab contractors|el mokawloon", "المقاولون العرب")
        add("wadi degla", "وادي دجلة")

        // Morocco, Tunisia, Algeria, Africa (CAF)
        add("wydad|wydad casablanca", "الوداد", "الوداد البيضاوي", "الوداد الرياضي")
        add("raja casablanca|raja", "الرجاء", "الرجاء البيضاوي", "الرجاء الرياضي")
        add("as far|far rabat", "الجيش الملكي")
        add("rs berkane|berkane", "نهضة بركان")
        add("fus rabat", "الفتح الرباطي")
        add("maghreb fez|mas fes", "المغرب الفاسي")
        add("olympic safi", "أولمبيك آسفي")
        add("hassania agadir", "حسنية أكادير")
        add("esperance de tunis|esperance tunis", "الترجي", "الترجي التونسي", "الترجي الرياضي")
        add("etoile du sahel", "النجم الساحلي")
        add("cs sfaxien|sfaxien", "الصفاقسي")
        add("club africain", "النادي الإفريقي", "النادي الافريقي", "الإفريقي")
        add("us monastir|monastir", "الاتحاد المنستيري")
        add("stade tunisien", "الملعب التونسي")
        add("mc alger", "مولودية الجزائر")
        add("cr belouizdad|belouizdad", "شباب بلوزداد")
        add("js kabylie|kabylie", "شبيبة القبائل")
        add("usm alger", "اتحاد الجزائر", "اتحاد العاصمة")
        add("es setif|setif", "وفاق سطيف")
        add("cs constantine", "شباب قسنطينة")
        add("mamelodi sundowns|sundowns", "صن داونز", "ماميلودي صن داونز")
        add("orlando pirates", "أورلاندو بايرتس", "اورلاندو بايرتس")
        add("tp mazembe|mazembe", "مازيمبي", "تي بي مازيمبي")
        add("petro de luanda", "بترو أتلتيكو", "بيترو أتلتيكو")
        add("young africans", "يانغ أفريكانز", "يانج أفريكانز")
        add("simba", "سيمبا")
        add("asec mimosas", "أسيك ميموزا")
        add("al merrikh", "المريخ", "المريخ السوداني")

        // UAE, Qatar, Iraq, Jordan, Kuwait & Asia (AFC)
        add("al ain", "العين", "العين الإماراتي", "العين الاماراتي")
        add("al wasl", "الوصل", "الوصل الإماراتي")
        add("shabab al ahli", "شباب الأهلي", "شباب اهلي دبي", "شباب الأهلي دبي")
        add("sharjah", "الشارقة")
        add("al jazira", "الجزيرة", "الجزيرة الإماراتي")
        add("baniyas", "بني ياس")
        add("ajman", "عجمان")
        add("khorfakkan", "خورفكان")
        add("kalba|ittihad kalba", "كلباء", "اتحاد كلباء")
        add("al bataeh", "البطائح")
        add("al quwa al jawiya", "القوة الجوية")
        add("al shorta", "الشرطة", "الشرطة العراقي")
        add("al zawraa", "الزوراء")
        add("al sadd", "السد", "السد القطري")
        add("al duhail", "الدحيل")
        add("al rayyan", "الريان", "الريان القطري")
        add("al gharafa", "الغرافة")
        add("al wakrah", "الوكرة")
        add("al shamal", "الشمال")
        add("umm salal", "أم صلال", "ام صلال")
        add("al khor", "الخور")
        add("al shahania", "الشحانية")
        add("al arabi", "العربي القطري", "العربي الكويتي", "العربي")
        add("qatar sc", "نادي قطر")
        add("al wehdat", "الوحدات")
        add("al hussein irbid|al hussein", "الحسين إربد", "الحسين")
        add("al faisaly", "الفيصلي")
        add("kuwait sc|al kuwait", "الكويت", "نادي الكويت")
        add("pakhtakor", "باختاكور")
        add("nasaf", "ناساف")
        add("tractor", "تراكتور", "تراكتور سازي")
        add("esteghlal", "الاستقلال", "الإستقلال")
        add("persepolis", "برسبوليس", "بيرسبوليس")
        add("sepahan", "سباهان")
        add("vissel kobe", "فيسيل كوبه", "فيسيل كوبي")
        add("kawasaki frontale", "كاواساكي فرونتال", "كاواساكي فرونتالي")
        add("yokohama f marinos|yokohama marinos", "يوكوهاما إف مارينوس", "يوكوهاما")
        add("urawa red diamonds", "أوراوا رد دايموندز", "اوراوا")
        add("ulsan hd|ulsan hyundai", "أولسان", "أولسان هيونداي")
        add("pohang steelers", "بوهانغ ستيلرز")
        add("gwangju", "غوانغجو")
        add("shanghai port", "شنغهاي بورت")
        add("shanghai shenhua", "شنغهاي شينهوا")
        add("buriram united", "بوريرام يونايتد")
        add("johor darul tazim", "جوهور دار التعظيم")
        add("central coast mariners", "سنترال كوست مارينرز")
        add("melbourne city", "ملبورن سيتي")
    }

    private val ARABIC_WORD_DICTIONARY: Map<String, String> = mapOf(
        "ريال" to "Real",
        "سان" to "Saint",
        "سانت" to "Saint",
        "سيتي" to "City",
        "يونايتد" to "United",
        "تاون" to "Town",
        "روفرز" to "Rovers",
        "واندررز" to "Wanderers",
        "بالاس" to "Palace",
        "فورست" to "Forest",
        "فيلا" to "Villa",
        "اولمبيك" to "Olympique",
        "سبورتينغ" to "Sporting",
        "سبورتنج" to "Sporting",
        "اتلتيك" to "Athletic",
        "اتلتيكو" to "Atletico",
        "بروسيا" to "Borussia",
        "بوروسيا" to "Borussia",
        "بايرن" to "Bayern",
        "باير" to "Bayer",
        "انتر" to "Inter",
        "كلوب" to "Club",
        "ستاد" to "Stade",
        "دينامو" to "Dinamo",
        "سلافيا" to "Slavia",
        "سبارتا" to "Sparta",
        "فيكتوريا" to "Viktoria",
        "فيورنتينا" to "Fiorentina",
        "ديبورتيفو" to "Deportivo",
        "راسينغ" to "Racing",
        "يونيون" to "Union",
        "رويال" to "Royal",
        "النجم" to "Red Star",
        "الاحمر" to "Red",
        "الجيش" to "Army",
        "الملكي" to "Royal",
        "الفتح" to "Al Fateh",
        "الاتحاد" to "Al Ittihad",
        "الهلال" to "Al Hilal",
        "النصر" to "Al Nassr",
        "الشباب" to "Al Shabab",
        "الاهلي" to "Al Ahly",
        "الوحدة" to "Al Wahda",
        "العربي" to "Al Arabi"
    )
}
