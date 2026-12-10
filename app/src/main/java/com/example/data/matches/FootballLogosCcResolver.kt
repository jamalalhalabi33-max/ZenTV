package com.example.data.matches

import android.content.Context
import android.content.SharedPreferences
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
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

/**
 * High-speed transparent PNG crest resolver backed by Football-Logos.cc (`julianYaman/football-logos`).
 *
 * Resolves 512x512 transparent PNG crests directly from:
 * - Bulk index: `https://football-logos.cc/image-sitemap.xml.gz` (single compressed download cached on disk)
 * - Fallback catalog JSONs: `https://cdn.jsdelivr.net/gh/julianYaman/football-logos@main/catalog/v1/{country}.json`
 *
 * Features:
 * - Accurate multilingual & Arabic-to-English club/national-team resolution.
 * - Competition (`leagueName`) + pairwise opponent country disambiguation for same-name clubs
 *   (e.g., Al-Ahly Egypt vs Al-Ahli Saudi, Liverpool England vs Uruguay, Arsenal England vs Argentina).
 * - Zero-latency memory & disk cache keyed by team + resolved context hints.
 */
object FootballLogosCcResolver {

    const val DEFAULT_SITEMAP_URL = "https://football-logos.cc/image-sitemap.xml.gz"
    const val DEFAULT_CATALOG_BASE_URL = "https://cdn.jsdelivr.net/gh/julianYaman/football-logos@main/catalog/v1"

    private const val PREFS_NAME = "zentv_football_logos_cc_v1"
    private const val KEY_INDEX_TS = "index_ts_ms"
    private const val KEY_INDEX_JSON = "index_entries_json"
    private const val KEY_TEAM_MAP_PREFIX = "team_"
    private const val INDEX_TTL_MS = 24L * 60L * 60_000L
    private const val NEGATIVE_RETRY_COOLDOWN_MS = 3L * 60_000L

    @Volatile
    internal var sitemapUrlOverride: String? = null

    @Volatile
    internal var catalogBaseUrlOverride: String? = null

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
    private val catalogCountriesFetched = ConcurrentHashMap.newKeySet<String>()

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
        catalogCountriesFetched.clear()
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
        val normTeam = normalizeName(teamRaw)
        val normLeague = normalizeName(leagueRaw)
        val normOpponent = normalizeName(opponentRaw)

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

        val isNational = leagueInfo.isNational ||
            normTeam.startsWith("منتخب ") ||
            normOpponent.startsWith("منتخب ") ||
            (NATIONAL_TEAM_ALIASES.containsKey(normTeam) && NATIONAL_TEAM_ALIASES.containsKey(normOpponent))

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
    ) {
        if (matches.isEmpty()) return

        ensureIndexLoaded(client, nowMs)

        // Pass 1: resolve everything against bulk sitemap/cached index immediately in memory
        var resolvedAny = false
        val missingCountries = LinkedHashSet<String>()
        val seenQueries = HashSet<String>()

        for (m in matches) {
            listOf(
                Triple(m.homeName, m.awayName, m.leagueName),
                Triple(m.awayName, m.homeName, m.leagueName)
            ).forEach { (team, opp, league) ->
                if (team.isBlank()) return@forEach
                val qCtx = buildMatchContext(team, opp, league)
                val cacheKey = buildCacheKey(team, qCtx)
                if (!seenQueries.add(cacheKey)) return@forEach

                val cached = getCachedLogoUrl(team, opp, league)
                if (cached.isNotEmpty()) {
                    resolvedAny = true
                } else {
                    val lastMiss = negativeAttemptMs[cacheKey] ?: 0L
                    if (nowMs - lastMiss > NEGATIVE_RETRY_COOLDOWN_MS) {
                        for (c in qCtx.preferredCountries.take(3)) {
                            if (!catalogCountriesFetched.contains(c)) {
                                missingCountries.add(c)
                            }
                        }
                    }
                }
            }
        }

        if (resolvedAny && onBatchProgress != null) {
            onBatchProgress.invoke()
        }

        // Pass 2: if specific clubs were missing from bulk sitemap, check targeted jsDelivr country catalogs
        if (missingCountries.isNotEmpty()) {
            var fetchedNewEntries = false
            for (country in missingCountries.take(8)) {
                catalogCountriesFetched.add(country)
                val extra = fetchCatalogCountryEntries(client, country)
                if (extra.isNotEmpty()) {
                    mergeEntries(extra)
                    fetchedNewEntries = true
                }
            }
            if (fetchedNewEntries) {
                for (m in matches) {
                    resolveMatchSide(client, m.homeName, m.awayName, m.leagueName, nowMs, skipNetwork = true)
                    resolveMatchSide(client, m.awayName, m.homeName, m.leagueName, nowMs, skipNetwork = true)
                }
                if (onBatchProgress != null) {
                    onBatchProgress.invoke()
                }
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

            for (country in qCtx.preferredCountries.take(3)) {
                if (catalogCountriesFetched.add(country)) {
                    val extra = fetchCatalogCountryEntries(client, country)
                    if (extra.isNotEmpty()) {
                        mergeEntries(extra)
                    }
                }
            }
            val retried = selectBestLogoEntry(teamRaw, qCtx, indexedEntries)
            if (retried != null) {
                cacheResolvedUrl(cacheKey, retried.imageUrl)
                return retried.imageUrl
            }
            negativeAttemptMs[cacheKey] = nowMs
        }
        return ""
    }

    private fun ensureIndexLoaded(client: OkHttpClient, nowMs: Long) {
        ensureIndexLoadedBlocking(client, nowMs)
    }

    private fun ensureIndexLoadedBlocking(client: OkHttpClient, nowMs: Long) {
        synchronized(indexLock) {
            if (indexedEntries.isNotEmpty() && nowMs - indexLoadedAtMs in 0L..INDEX_TTL_MS) {
                return
            }

            // Try disk cache first
            val sp = prefs()
            if (sp != null) {
                val savedTs = sp.getLong(KEY_INDEX_TS, 0L)
                val savedJson = sp.getString(KEY_INDEX_JSON, null)
                if (!savedJson.isNullOrBlank() && nowMs - savedTs in 0L..INDEX_TTL_MS) {
                    val parsedDisk = decodeIndexJson(savedJson)
                    if (parsedDisk.isNotEmpty()) {
                        indexedEntries = parsedDisk
                        indexLoadedAtMs = savedTs
                        return
                    }
                }
            }

            // Fetch single compressed sitemap (fast bulk catalog)
            val sitemapEntries = fetchSitemapEntries(client)
            if (sitemapEntries.isNotEmpty()) {
                indexedEntries = sitemapEntries
                indexLoadedAtMs = nowMs
                saveIndexDisk(nowMs, sitemapEntries)
                return
            }

            // Fallback: fetch jsDelivr catalog/v1/index.json + major countries
            val catalogFallback = fetchCoreCatalogCountriesFallback(client)
            if (catalogFallback.isNotEmpty()) {
                indexedEntries = catalogFallback
                indexLoadedAtMs = nowMs
                saveIndexDisk(nowMs, catalogFallback)
            }
        }
    }

    private fun mergeEntries(extra: List<LogoEntry>) {
        if (extra.isEmpty()) return
        synchronized(indexLock) {
            val byUrl = LinkedHashMap<String, LogoEntry>(indexedEntries.size + extra.size)
            for (e in indexedEntries) byUrl[e.imageUrl] = e
            for (e in extra) byUrl[e.imageUrl] = e
            indexedEntries = byUrl.values.toList()
        }
    }

    private fun fetchSitemapEntries(client: OkHttpClient): List<LogoEntry> {
        val url = sitemapUrlOverride?.takeIf { it.isNotBlank() } ?: DEFAULT_SITEMAP_URL
        val req = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
            .header("Accept", "application/xml,text/xml,application/gzip,*/*;q=0.8")
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val raw = resp.body?.byteStream() ?: return@use emptyList()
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
                    parseSitemapXml(s)
                }
            }
        }.getOrDefault(emptyList())
    }

    internal fun parseSitemapXmlText(xml: String): List<LogoEntry> {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }.newPullParser()
        parser.setInput(StringReader(xml))
        return parseSitemapFromParser(parser)
    }

    private fun parseSitemapXml(stream: InputStream): List<LogoEntry> {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }.newPullParser()
        parser.setInput(stream, "UTF-8")
        return parseSitemapFromParser(parser)
    }

    private fun parseSitemapFromParser(parser: XmlPullParser): List<LogoEntry> {
        val entries = ArrayList<LogoEntry>(1024)
        val seenUrls = HashSet<String>(1024)
        var inUrl = false
        var currentPageLoc = ""
        var currentImageLoc = ""
        var currentImageTitle = ""
        val textBuf = StringBuilder(128)

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name?.lowercase(Locale.US).orEmpty()
                    textBuf.setLength(0)
                    if (tag == "url") {
                        inUrl = true
                        currentPageLoc = ""
                        currentImageLoc = ""
                        currentImageTitle = ""
                    }
                }

                XmlPullParser.TEXT -> {
                    if (inUrl) textBuf.append(parser.text.orEmpty())
                }

                XmlPullParser.END_TAG -> {
                    if (inUrl) {
                        val tag = parser.name?.lowercase(Locale.US).orEmpty()
                        val text = textBuf.toString().trim()
                        when (tag) {
                            "loc" -> if (text.isNotEmpty()) currentPageLoc = text
                            "image:loc" -> if (text.isNotEmpty()) currentImageLoc = text
                            "image:title" -> if (text.isNotEmpty()) currentImageTitle = text
                            "url" -> {
                                inUrl = false
                                val img = currentImageLoc.takeIf { isValidLogosCcPng(it) }
                                    ?: currentPageLoc.takeIf { isValidLogosCcPng(it) }
                                if (!img.isNullOrEmpty() && seenUrls.add(img)) {
                                    buildLogoEntryFromUrl(img, currentPageLoc, currentImageTitle)?.let {
                                        entries.add(it)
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
        return entries
    }

    private fun fetchCoreCatalogCountriesFallback(client: OkHttpClient): List<LogoEntry> {
        val base = catalogBaseUrlOverride?.trimEnd('/') ?: DEFAULT_CATALOG_BASE_URL
        val indexCountries = fetchCatalogIndexCountries(client, base)
        val targetCountries = if (indexCountries.isNotEmpty()) {
            val priority = listOf(
                "england", "spain", "italy", "germany", "france", "saudi-arabia",
                "egypt", "qatar", "united-arab-emirates", "morocco", "tunisia",
                "algeria", "iraq", "portugal", "netherlands", "turkey", "scotland",
                "brazil", "argentina", "uruguay", "fifa", "national"
            )
            val ordered = LinkedHashSet<String>()
            priority.filter { indexCountries.contains(it) }.forEach { ordered.add(it) }
            indexCountries.forEach { ordered.add(it) }
            ordered.take(24)
        } else {
            listOf(
                "england", "spain", "italy", "germany", "france",
                "saudi-arabia", "egypt", "qatar", "morocco", "portugal",
                "netherlands", "turkey", "brazil", "argentina"
            )
        }

        val combined = ArrayList<LogoEntry>(512)
        for (c in targetCountries) {
            catalogCountriesFetched.add(c)
            combined.addAll(fetchCatalogCountryEntries(client, c))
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
            val rawUrl = obj.optString("png512")
                .ifBlank { obj.optString("logoUrl") }
                .ifBlank { obj.optString("image") }
                .ifBlank { obj.optString("url") }
                .ifBlank {
                    obj.optJSONObject("assets")?.let { a ->
                        a.optString("512").ifBlank { a.optString("png") }
                    }.orEmpty()
                }
                .ifBlank {
                    val path = obj.optString("path").ifBlank { obj.optString("file") }
                    if (path.startsWith("http")) path
                    else if (path.endsWith(".png")) "https://assets.football-logos.cc/${path.trimStart('/')}"
                    else ""
                }
            if (!isValidLogosCcPng(rawUrl) || !seen.add(rawUrl)) return
            val title = obj.optString("name")
                .ifBlank { obj.optString("title") }
                .ifBlank { obj.optString("slug") }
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
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        when (val v = obj.opt(k)) {
                            is JSONObject -> addJsonObj(v, k)
                            is String -> if (isValidLogosCcPng(v) && seen.add(v)) {
                                buildLogoEntryFromUrl(v, fallbackCountry, k)?.let { entries.add(it) }
                            }
                        }
                    }
                }
            }
        }
        return entries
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
        if (!isValidLogosCcPng(imageUrl)) return null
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
            slug.contains("-national") ||
            rawTitle.contains("national team", ignoreCase = true)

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

        var bestEntry: LogoEntry? = null
        var bestScore = Int.MIN_VALUE

        for (entry in entries) {
            if (entry.country in NON_TEAM_CATEGORIES) continue
            val score = scoreEntry(entry, targetQueries, context)
            if (score > bestScore) {
                bestScore = score
                bestEntry = entry
            }
        }
        return if (bestScore >= 120) bestEntry else null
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
                        containsWholePhrase(slugCompact, qCompact)
                    ) -> 125 + priorityBonus - ((slugCompact.length - qCompact.length).coerceIn(0, 20))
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
            // Neutral default weighting favors major top-flight associations over homonymous lower/obscure clubs
            val popBonus = POPULAR_COUNTRY_PRIORITY[country] ?: 0
            contextScore += popBonus
        }

        // Separate national team emblems from club badges accurately
        if (ctx.isNationalContext) {
            contextScore += if (entry.isNational) 45 else -35
        } else {
            contextScore += if (entry.isNational) -40 else 15
        }

        return textScore + contextScore
    }

    private fun expandTeamQueries(teamRaw: String): List<String> {
        val norm = normalizeName(teamRaw)
        if (norm.isEmpty()) return emptyList()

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

        // If team string contains Arabic, add word-level transliteration/alias fallbacks
        if (norm.any { it in '\u0600'..'\u06FF' }) {
            val translated = translateArabicWordsFallback(norm)
            if (translated.isNotEmpty()) out.add(translated)
        }

        out.add(norm)
        val noFc = stripClubAffixes(norm)
        if (noFc.isNotEmpty()) out.add(noFc)

        return out.toList()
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
        for (ch in clean) {
            when (ch) {
                'ا', 'أ', 'إ', 'آ' -> sb.append('a')
                'ب' -> sb.append('b')
                'ت', 'ط' -> sb.append('t')
                'ث' -> sb.append("th")
                'ج' -> sb.append('j')
                'ح', 'ه' -> sb.append('h')
                'خ' -> sb.append("kh")
                'د', 'ض' -> sb.append('d')
                'ذ', 'ز', 'ظ' -> sb.append('z')
                'ر' -> sb.append('r')
                'س', 'ص' -> sb.append('s')
                'ش' -> sb.append("sh")
                'ف' -> sb.append('f')
                'ڤ' -> sb.append('v')
                'ق', 'ك' -> sb.append('k')
                'ل' -> sb.append('l')
                'م' -> sb.append('m')
                'ن' -> sb.append('n')
                'و' -> sb.append('o')
                'ي', 'ى' -> sb.append('i')
                'پ' -> sb.append('p')
                'چ' -> sb.append("ch")
                'گ' -> sb.append('g')
                else -> if (ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
            }
        }
        return sb.toString()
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
        val norm = normalizeName(teamRaw)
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
                if (!isValidLogosCcPng(u)) continue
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
                'ى' -> 'ي'
                'ة' -> 'ه'
                'ؤ' -> 'و'
                'ئ' -> 'ي'
                'ø', 'Ø' -> 'o'
                'ł', 'Ł' -> 'l'
                'ß' -> 's'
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
        "ss", "us", "acf", "ogc", "osc", "cp", "sl", "sfc", "club", "team", "football"
    )

    private val NON_TEAM_CATEGORIES = setOf("tournaments", "confederations", "leagues", "cups")

    private val IGNORED_ARABIC_QUALIFIERS = setOf("نادي", "فريق", "منتخب")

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
        LeagueRule(listOf("الدوري الانجليزي", "البريميرليج", "premier league", "championship", "fa cup", "carabao", "efl cup"), listOf("england"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاسباني", "الليجا", "la liga", "laliga", "copa del rey"), listOf("spain"), strictDomestic = true),
        LeagueRule(listOf("الدوري الايطالي", "serie a", "coppa italia"), listOf("italy"), strictDomestic = true),
        LeagueRule(listOf("الدوري الالماني", "البوندسليجا", "bundesliga", "dfb pokal"), listOf("germany"), strictDomestic = true),
        LeagueRule(listOf("الدوري الفرنسي", "ligue 1", "coupe de france"), listOf("france"), strictDomestic = true),
        LeagueRule(listOf("الدوري البرتغالي", "primeira liga", "liga portugal"), listOf("portugal"), strictDomestic = true),
        LeagueRule(listOf("الدوري الهولندي", "eredivisie"), listOf("netherlands"), strictDomestic = true),
        LeagueRule(listOf("الدوري التركي", "super lig"), listOf("turkey"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاسكتلندي", "scottish premiership"), listOf("scotland"), strictDomestic = true),

        // Arab & regional domestic leagues
        LeagueRule(listOf("الدوري السعودي", "دوري روشن", "كاس الملك", "saudi pro league", "roshn saudi"), listOf("saudi-arabia"), strictDomestic = true),
        LeagueRule(listOf("الدوري المصري", "كاس مصر", "egyptian premier"), listOf("egypt"), strictDomestic = true),
        LeagueRule(listOf("الدوري القطري", "دوري نجوم قطر", "كاس الامير", "qatar stars"), listOf("qatar"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاماراتي", "دوري ادنوك", "uae pro league"), listOf("united-arab-emirates", "uae"), strictDomestic = true),
        LeagueRule(listOf("الدوري المغربي", "البطوله الاحترافيه", "botola"), listOf("morocco"), strictDomestic = true),
        LeagueRule(listOf("الدوري التونسي", "tunisian ligue"), listOf("tunisia"), strictDomestic = true),
        LeagueRule(listOf("الدوري الجزائري", "algerian ligue"), listOf("algeria"), strictDomestic = true),
        LeagueRule(listOf("الدوري العراقي", "iraq stars"), listOf("iraq"), strictDomestic = true),

        // Americas domestic
        LeagueRule(listOf("الدوري الارجنتيني", "argentina primera", "liga profesional"), listOf("argentina"), strictDomestic = true),
        LeagueRule(listOf("الدوري البرازيلي", "brasileirao"), listOf("brazil"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاوروجوياني", "uruguayan"), listOf("uruguay"), strictDomestic = true),
        LeagueRule(listOf("الدوري الاكوادوري", "liga pro ecuador"), listOf("ecuador"), strictDomestic = true),
        LeagueRule(listOf("الدوري الامريكي", "mls"), listOf("united-states", "usa"), strictDomestic = true),

        // Continental club competitions
        LeagueRule(
            listOf("ابطال اوروبا", "الدوري الاوروبي", "دوري المؤتمر", "السوبر الاوروبي", "champions league", "europa league", "conference league"),
            listOf("england", "spain", "italy", "germany", "france", "portugal", "netherlands", "turkey", "belgium", "scotland", "austria", "switzerland", "denmark", "norway", "greece", "ukraine", "croatia", "serbia", "czech-republic"),
            strictDomestic = false
        ),
        LeagueRule(
            listOf("ابطال افريقيا", "الكونفدراليه", "caf champions", "caf confederation"),
            listOf("egypt", "morocco", "tunisia", "algeria", "south-africa", "sudan", "tanzania", "dr-congo", "angola"),
            strictDomestic = false
        ),
        LeagueRule(
            listOf("ابطال اسيا", "نخبه اسيا", "afc champions"),
            listOf("saudi-arabia", "qatar", "united-arab-emirates", "iraq", "iran", "japan", "south-korea", "uzbekistan", "australia", "thailand", "malaysia"),
            strictDomestic = false
        ),
        LeagueRule(
            listOf("كوبا ليبرتادوريس", "سوداميريكانا", "libertadores", "sudamericana"),
            listOf("brazil", "argentina", "uruguay", "colombia", "ecuador", "chile", "paraguay", "peru"),
            strictDomestic = false
        ),

        // National team competitions
        LeagueRule(
            listOf("كاس العالم", "امم اوروبا", "اليورو", "امم افريقيا", "كاس اسيا", "كاس العرب", "كوبا امريكا", "دوري الامم", "التصفيات", "وديه", "world cup", "euro", "afcon", "asian cup", "copa america", "nations league", "qualifiers", "friendly"),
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
        "الاماراتي" to listOf("united-arab-emirates", "uae"),
        "القطري" to listOf("qatar"),
        "التونسي" to listOf("tunisia"),
        "المغربي" to listOf("morocco"),
        "الجزائري" to listOf("algeria"),
        "السوداني" to listOf("sudan"),
        "العراقي" to listOf("iraq"),
        "الاردني" to listOf("jordan"),
        "الكويتي" to listOf("kuwait"),
        "البحريني" to listOf("bahrain"),
        "العماني" to listOf("oman"),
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
        "الاتفاق", "الفتح", "الشعب", "العين", "الوصل"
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
        assign("england", "مانشستر سيتي", "مانشستر يونايتد", "تشيلسي", "تشلسي", "توتنهام", "أستون فيلا", "نيوكاسل", "برايتون", "بورنموث", "برينتفورد", "كريستال بالاس", "إيفرتون", "فولهام", "نوتينغهام فورست", "وست هام", "وولفرهامبتون", "ليستر سيتي", "ليدز يونايتد", "سندرلاند", "بيرنلي", "مان سيتي", "مان يونايتد")
        assign("spain", "ريال مدريد", "أتلتيكو مدريد", "أتلتيك بلباو", "ريال سوسيداد", "ريال بيتيس", "فياريال", "فالنسيا", "إشبيلية", "اشبيلية", "جيرونا", "سيلتا فيغو", "أوساسونا", "مايوركا", "خيتافي", "إسبانيول")
        assign("italy", "إنتر ميلان", "إنتر", "ميلان", "إي سي ميلان", "يوفنتوس", "نابولي", "روما", "لاتسيو", "أتالانتا", "فيورنتينا", "بولونيا", "تورينو", "أودينيزي", "كومو", "كالياري", "بارما", "جنوى")
        assign("germany", "بايرن ميونخ", "بايرن ميونيخ", "بروسيا دورتموند", "بوروسيا دورتموند", "باير ليفركوزن", "ليفركوزن", "لايبزيغ", "شتوتغارت", "فرانكفورت", "فولفسبورغ", "فرايبورغ", "مونشنغلادباخ", "فيردر بريمن", "يونيون برلين", "ماينز")
        assign("france", "باريس سان جيرمان", "مارسيليا", "موناكو", "ليون", "ليل", "نيس", "رين", "لانس", "ستراسبورغ", "نانت", "تولوز")
        assign("portugal", "بنفيكا", "بورتو", "سبورتينغ لشبونة", "سبورتنج لشبونة", "براغا")
        assign("netherlands", "أياكس", "أيندهوفن", "فينورد", "ألكمار", "تفينتي")
        assign("turkey", "غلطة سراي", "فنربخشة", "بشكتاش", "طرابزون سبور")
        assign("scotland", "سيلتك", "رينجرز")
        assign("saudi-arabia", "القادسية السعودي", "التعاون", "ضمك", "الفيحاء", "الرائد", "أبها", "الخلود", "الأخدود")
        assign("egypt", "الزمالك", "بيراميدز", "الإسماعيلي", "المصري البورسعيدي", "سموحة", "إنبي", "سيراميكا كليوباترا", "فيوتشر", "مودرن سبورت", "طلائع الجيش")
        assign("qatar", "السد", "الدحيل", "الغرافة", "الوكرة", "نادي قطر", "الشمال")
        assign("united-arab-emirates", "شباب الأهلي", "الشارقة", "العين الإماراتي", "الوصل الإماراتي")
        assign("morocco", "الوداد", "الرجاء", "الجيش الملكي", "نهضة بركان", "الفتح الرباطي")
        assign("tunisia", "الترجي", "النجم الساحلي", "الصفاقسي", "النادي الإفريقي", "الاتحاد المنستيري")
        assign("algeria", "مولودية الجزائر", "شباب بلوزداد", "شبيبة القبائل", "اتحاد الجزائر", "وفاق سطيف", "شباب قسنطينة")
        assign("iraq", "القوة الجوية", "الشرطة العراقي", "الزوراء")
        assign("argentina", "بوكا جونيورز", "ريفر بليت")
        assign("brazil", "فلامينغو", "بالميراس", "بوتافوغو")
        assign("united-states", "إنتر ميامي")
    }

    private val NATIONAL_COUNTRY_CATEGORIES = setOf(
        "fifa", "national", "national-teams", "international", "uefa-national", "caf-national", "afc-national"
    )

    private val NATIONAL_TEAM_ALIASES: Map<String, String> = buildMap {
        fun nat(en: String, vararg names: String) {
            for (n in names) {
                val norm = normalizeName(n)
                if (norm.isNotEmpty()) put(norm, en)
                val noAl = stripArabicDefiniteArticle(norm)
                if (noAl.isNotEmpty()) putIfAbsent(noAl, en)
            }
        }
        nat("france|france national", "فرنسا", "منتخب فرنسا", "france")
        nat("spain|spain national", "إسبانيا", "اسبانيا", "منتخب إسبانيا", "spain")
        nat("england|england national", "إنجلترا", "انجلترا", "منتخب إنجلترا", "england")
        nat("germany|germany national", "ألمانيا", "المانيا", "منتخب ألمانيا", "germany")
        nat("italy|italy national", "إيطاليا", "ايطاليا", "منتخب إيطاليا", "italy")
        nat("portugal|portugal national", "البرتغال", "منتخب البرتغال", "portugal")
        nat("netherlands|netherlands national", "هولندا", "منتخب هولندا", "netherlands")
        nat("belgium|belgium national", "بلجيكا", "منتخب بلجيكا", "belgium")
        nat("croatia|croatia national", "كرواتيا", "منتخب كرواتيا", "croatia")
        nat("switzerland|switzerland national", "سويسرا", "منتخب سويسرا", "switzerland")
        nat("turkey|turkey national", "تركيا", "منتخب تركيا", "turkey")
        nat("brazil|brazil national", "البرازيل", "منتخب البرازيل", "brazil")
        nat("argentina|argentina national", "الأرجنتين", "الارجنتين", "منتخب الأرجنتين", "argentina")
        nat("uruguay|uruguay national", "أوروغواي", "اوروغواي", "منتخب أوروغواي", "uruguay")
        nat("colombia|colombia national", "كولومبيا", "colombia")
        nat("united states|usa", "الولايات المتحدة", "أمريكا", "usa", "united states")
        nat("mexico|mexico national", "المكسيك", "mexico")
        nat("morocco|morocco national", "المغرب", "منتخب المغرب", "morocco")
        nat("egypt|egypt national", "مصر", "منتخب مصر", "egypt")
        nat("algeria|algeria national", "الجزائر", "منتخب الجزائر", "algeria")
        nat("tunisia|tunisia national", "تونس", "منتخب تونس", "tunisia")
        nat("saudi arabia|saudi arabia national", "السعودية", "السعوديه", "منتخب السعودية", "saudi arabia")
        nat("qatar|qatar national", "قطر", "منتخب قطر", "qatar")
        nat("iraq|iraq national", "العراق", "منتخب العراق", "iraq")
        nat("jordan|jordan national", "الأردن", "الاردن", "منتخب الأردن", "jordan")
        nat("united arab emirates|uae", "الإمارات", "الامارات", "uae", "united arab emirates")
        nat("bahrain|bahrain national", "البحرين", "bahrain")
        nat("oman|oman national", "عمان", "سلطنة عمان", "oman")
        nat("kuwait|kuwait national", "الكويت", "منتخب الكويت", "kuwait")
        nat("syria|syria national", "سوريا", "منتخب سوريا", "syria")
        nat("palestine|palestine national", "فلسطين", "منتخب فلسطين", "palestine")
        nat("ivory coast|cote d ivoire", "كوت ديفوار", "ساحل العاج", "ivory coast", "cote divoire")
        nat("senegal|senegal national", "السنغال", "senegal")
        nat("nigeria|nigeria national", "نيجيريا", "nigeria")
        nat("cameroon|cameroon national", "الكاميرون", "cameroon")
        nat("ghana|ghana national", "غانا", "منتخب غانا", "ghana")
        nat("japan|japan national", "اليابان", "japan")
        nat("south korea|korea republic", "كوريا الجنوبية", "south korea")
        nat("iran|iran national", "إيران", "ايران", "iran")
        nat("uzbekistan|uzbekistan national", "أوزبكستان", "اوزبكستان", "uzbekistan")
        nat("australia|australia national", "أستراليا", "استراليا", "australia")
    }

    private val ARABIC_TO_ENGLISH_ALIASES: Map<String, String> = buildMap {
        fun add(en: String, vararg names: String) {
            for (n in names) {
                val norm = normalizeName(n)
                if (norm.isNotEmpty()) put(norm, en)
                val noAl = stripArabicDefiniteArticle(norm)
                if (noAl.isNotEmpty()) putIfAbsent(noAl, en)
            }
        }

        // England
        add("arsenal", "أرسنال", "ارسنال", "آرسنال", "arsenal fc")
        add("aston villa", "أستون فيلا", "استون فيلا")
        add("afc bournemouth|bournemouth", "بورنموث")
        add("brentford", "برينتفورد", "برنتفورد")
        add("brighton hove albion|brighton", "برايتون", "برايتون هوف ألبيون")
        add("chelsea", "تشيلسي", "تشلسي")
        add("crystal palace", "كريستال بالاس")
        add("everton", "إيفرتون", "ايفرتون")
        add("fulham", "فولهام")
        add("liverpool", "ليفربول", "ليفرپول")
        add("manchester city", "مانشستر سيتي", "مان سيتي", "السيتي")
        add("manchester united", "مانشستر يونايتد", "مان يونايتد", "اليونايتد")
        add("newcastle united|newcastle", "نيوكاسل يونايتد", "نيوكاسل")
        add("nottingham forest", "نوتينغهام فورست", "نوتنجهام فورست", "نوتنغهام فورست")
        add("tottenham hotspur|tottenham", "توتنهام", "توتنهام هوتسبير", "توتنهام هوتسبر")
        add("west ham united|west ham", "وست هام", "وست هام يونايتد", "ويست هام")
        add("wolverhampton wanderers|wolves", "وولفرهامبتون", "ولفرهامبتون")
        add("ipswich town|ipswich", "إيبسويتش تاون", "ايبسويتش")
        add("leicester city|leicester", "ليستر سيتي", "ليستر")
        add("southampton", "ساوثهامبتون", "ساوثامبتون")
        add("leeds united|leeds", "ليدز يونايتد", "ليدز")
        add("sunderland", "سندرلاند")
        add("burnley", "بيرنلي", "برنلي")
        add("sheffield united", "شيفيلد يونايتد")
        add("luton town", "لوتون تاون")
        add("norwich city", "نورويتش سيتي", "نوريتش سيتي")
        add("west bromwich albion", "وست بروميتش", "وست بروميتش ألبيون")
        add("middlesbrough", "ميدلزبره")
        add("coventry city", "كوفنتري سيتي")

        // Spain
        add("real madrid", "ريال مدريد", "الريال")
        add("fc barcelona|barcelona", "برشلونة", "برشلونه", "البرسا")
        add("atletico madrid|atletico de madrid", "أتلتيكو مدريد", "أتليتكو مدريد", "اتلتيكو مدريد", "اتليتكو مدريد")
        add("athletic bilbao|athletic club", "أتلتيك بلباو", "أتليتك بلباو", "اتلتيك بلباو")
        add("real sociedad", "ريال سوسيداد")
        add("real betis|betis", "ريال بيتيس", "بيتيس")
        add("villarreal", "فياريال")
        add("valencia", "فالنسيا")
        add("sevilla", "إشبيلية", "اشبيلية")
        add("girona", "جيرونا")
        add("celta vigo|rc celta de vigo", "سيلتا فيغو", "سيلتا فيجو")
        add("ca osasuna|osasuna", "أوساسونا", "اوساسونا")
        add("rcd mallorca|mallorca", "مايوركا", "ريال مايوركا")
        add("rayo vallecano", "رايو فاليكانو")
        add("getafe", "خيتافي")
        add("rcd espanyol|espanyol", "إسبانيول", "اسبانيول")
        add("deportivo alaves|alaves", "ألافيس", "ديبورتيفو ألافيس", "الافيس")
        add("cd leganes|leganes", "ليغانيس", "ليجانيس")
        add("ud las palmas|las palmas", "لاس بالماس")
        add("real valladolid|valladolid", "بلد الوليد", "ريال بلد الوليد")
        add("malaga", "مالاجا", "مالقا")
        add("levante", "ليفانتي")
        add("cadiz", "قادش")
        add("granada", "غرناطة")
        add("almeria", "ألميريا", "الميريا")
        add("elche", "إلتشي", "التشي")
        add("real zaragoza|zaragoza", "سرقسطة", "ريال سرقسطة")
        add("real oviedo|oviedo", "ريال أوفييدو", "ريال اوفييدو")

        // Italy
        add("inter milan|internazionale|inter", "إنتر ميلان", "انتر ميلان", "انتر ميلانو", "إنتر ميلانو", "إنتر", "انتر")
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
        add("venezia", "فينيزيا")
        add("sassuolo", "ساسولو")
        add("hellas verona|verona", "هيلاس فيرونا", "فيرونا")
        add("lecce", "ليتشي")
        add("empoli", "إمبولي", "امبولي")

        // Germany
        add("bayern munich|fc bayern munich|bayern munchen", "بايرن ميونخ", "بايرن ميونيخ", "البايرن", "بايرن")
        add("borussia dortmund|dortmund", "بروسيا دورتموند", "بوروسيا دورتموند", "دورتموند")
        add("bayer leverkusen|bayer 04 leverkusen|leverkusen", "باير ليفركوزن", "بايرن ليفركوزن", "ليفركوزن")
        add("rb leipzig|leipzig", "لايبزيغ", "ار بي لايبزيج", "لايبزيج")
        add("vfb stuttgart|stuttgart", "شتوتغارت", "شتوتجارت")
        add("eintracht frankfurt|frankfurt", "آينتراخت فرانكفورت", "اينتراخت فرانكفورت", "فرانكفورت")
        add("vfl wolfsburg|wolfsburg", "فولفسبورغ", "فولفسبورج")
        add("sc freiburg|freiburg", "فرايبورغ", "فرايبورج")
        add("borussia monchengladbach|monchengladbach", "بوروسيا مونشنغلادباخ", "مونشنغلادباخ", "مونشنجلادباخ")
        add("tsg hoffenheim|hoffenheim", "هوفنهايم")
        add("werder bremen", "فيردر بريمن", "بريمن")
        add("union berlin", "يونيون برلين", "أونيون برلين")
        add("mainz 05|mainz", "ماينز", "ماينتس")
        add("augsburg", "أوغسبورغ", "اوغسبورج")
        add("st pauli|fc st pauli", "سانت باولي")
        add("hamburger sv|hsv", "هامبورغ", "هامبورج")
        add("fc koln|koln", "كولن")

        // France
        add("paris saint germain|psg", "باريس سان جيرمان", "باريس سانجيرمان", "باريس", "بي اس جي")
        add("olympique de marseille|marseille", "مارسيليا", "مرسيليا", "أولمبيك مارسيليا", "اولمبيك مارسيليا")
        add("as monaco|monaco", "موناكو")
        add("olympique lyonnais|lyon", "ليون", "أولمبيك ليون", "اولمبيك ليون")
        add("lille osc|lille|losc", "ليل")
        add("ogc nice|nice", "نيس")
        add("stade rennais|rennes", "رين", "ستاد رين")
        add("rc lens|lens", "لانس", "لنس")
        add("stade brestois 29|brest", "ستاد بريست", "بريست")
        add("rc strasbourg alsace|strasbourg", "ستراسبورغ", "ستراسبورج")
        add("fc nantes|nantes", "نانت")
        add("toulouse", "تولوز")

        // Rest of Europe & Americas
        add("afc ajax|ajax", "أياكس", "اياكس", "أياكس أمستردام")
        add("psv eindhoven|psv", "أيندهوفن", "ايندهوفن", "بي إس في")
        add("feyenoord", "فينورد", "فاينورد")
        add("az alkmaar|alkmaar", "ألكمار", "الكمار")
        add("fc twente|twente", "تفينتي")
        add("sl benfica|benfica", "بنفيكا")
        add("fc porto|porto", "بورتو")
        add("sporting cp|sporting lisbon", "سبورتينغ لشبونة", "سبورتنج لشبونة")
        add("sc braga|braga", "سبورتينغ براغا", "براغا", "سبورتنج براجا")
        add("galatasaray", "غلطة سراي", "جالطة سراي", "جالاطا سراي")
        add("fenerbahce", "فنربخشة", "فنربخشه", "فنار بخشه")
        add("besiktas", "بشكتاش", "بشيكتاش")
        add("trabzonspor", "طرابزون سبور", "ترابزون سبور")
        add("kasimpasa", "قاسم باشا")
        add("istanbul basaksehir|basaksehir", "باشاك شهير", "إسطنبول باشاك شهير")
        add("celtic", "سيلتك", "سلتيك")
        add("rangers", "رينجرز", "جلاسكو رينجرز")
        add("red bull salzburg|salzburg", "ريد بول سالزبورغ", "سالزبورغ", "سالزبورج")
        add("sturm graz", "شتورم غراتس")
        add("shakhtar donetsk", "شاختار دونيتسك", "شاختار")
        add("dynamo kyiv", "دينامو كييف")
        add("club brugge", "كلوب بروج")
        add("anderlecht", "أندرلخت", "اندرلخت")
        add("union saint gilloise|union sg", "يونيون سانت جيلواز", "سانت جيلواز")
        add("olympiacos", "أولمبياكوس", "اولمبياكوس")
        add("paok", "باوك")
        add("panathinaikos", "باناثينايكوس")
        add("crvena zvezda|red star belgrade", "النجم الأحمر", "النجم الاحمر")
        add("dinamo zagreb", "دينامو زغرب")
        add("sparta prague", "سبارتا براغ")
        add("slavia prague", "سلافيا براغ")
        add("young boys", "يانغ بويز", "يونغ بويز")
        add("fc copenhagen|copenhagen", "كوبنهاغن", "كوبنهاجن")
        add("bodo glimt", "بودو غليمت", "بودو جليمت")
        add("inter miami", "إنتر ميامي", "انتر ميامي")
        add("flamengo", "فلامينغو", "فلامنجو")
        add("palmeiras", "بالميراس")
        add("botafogo", "بوتافوغو", "بوتافوجو")
        add("river plate", "ريفر بليت")
        add("boca juniors", "بوكا جونيورز")

        // Middle East, North Africa & Asia (explicit + disambiguation-friendly generic names)
        add("al hilal", "الهلال", "الهلال السعودي", "الهلال السوداني")
        add("al nassr|al nasr", "النصر", "النصر السعودي", "النصر الإماراتي")
        add("al ittihad|ittihad", "الاتحاد", "الاتحاد السعودي", "اتحاد جدة", "الاتحاد السكندري")
        add("al ahli|al ahly", "الأهلي", "الأهلي المصري", "الأهلي السعودي", "أهلي جدة", "الأهلي القطري")
        add("al shabab", "الشباب", "الشباب السعودي")
        add("al ettifaq", "الاتفاق", "الاتفاق السعودي")
        add("al qadsiah|al qadisiya", "القادسية", "القادسية السعودي")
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
        add("zamalek", "الزمالك")
        add("pyramids", "بيراميدز")
        add("ismaily", "الإسماعيلي", "الاسماعيلي")
        add("al masry", "المصري", "المصري البورسعيدي")
        add("enppi", "إنبي", "انبي")
        add("smouha", "سموحة")
        add("ceramica cleopatra", "سيراميكا كليوباترا", "سيراميكا")
        add("zed", "زد")
        add("modern sport|modern future", "مودرن سبورت", "مودرن فيوتشر")
        add("talaea el gaish", "طلائع الجيش")
        add("wydad|wydad casablanca", "الوداد", "الوداد البيضاوي", "الوداد الرياضي")
        add("raja casablanca|raja", "الرجاء", "الرجاء البيضاوي", "الرجاء الرياضي")
        add("as far|far rabat", "الجيش الملكي")
        add("rs berkane|berkane", "نهضة بركان")
        add("fus rabat", "الفتح الرباطي")
        add("esperance de tunis|esperance tunis", "الترجي", "الترجي التونسي", "الترجي الرياضي")
        add("etoile du sahel", "النجم الساحلي")
        add("cs sfaxien|sfaxien", "الصفاقسي")
        add("club africain", "النادي الإفريقي", "النادي الافريقي", "الإفريقي")
        add("us monastir|monastir", "الاتحاد المنستيري")
        add("mc alger", "مولودية الجزائر")
        add("cr belouizdad|belouizdad", "شباب بلوزداد")
        add("js kabylie|kabylie", "شبيبة القبائل")
        add("usm alger", "اتحاد الجزائر", "اتحاد العاصمة")
        add("es setif|setif", "وفاق سطيف")
        add("cs constantine", "شباب قسنطينة")
        add("mamelodi sundowns|sundowns", "صن داونز", "ماميلودي صن داونز")
        add("orlando pirates", "أورلاندو بايرتس", "اورلاندو بايرتس")
        add("al merrikh", "المريخ", "المريخ السوداني")
        add("al ain", "العين", "العين الإماراتي", "العين الاماراتي")
        add("al wasl", "الوصل", "الوصل الإماراتي")
        add("shabab al ahli", "شباب الأهلي", "شباب اهلي دبي")
        add("sharjah", "الشارقة")
        add("al jazira", "الجزيرة الإماراتي")
        add("al quwa al jawiya", "القوة الجوية")
        add("al shorta", "الشرطة", "الشرطة العراقي")
        add("al zawraa", "الزوراء")
        add("al sadd", "السد", "السد القطري")
        add("al duhail", "الدحيل")
        add("al rayyan", "الريان", "الريان القطري")
        add("al gharafa", "الغرافة")
        add("al wakrah", "الوكرة")
        add("al shamal", "الشمال")
        add("al arabi", "العربي القطري", "العربي")
        add("qatar sc", "نادي قطر")
        add("al wehdat", "الوحدات")
        add("pakhtakor", "باختاكور")
        add("tractor", "تراكتور", "تراكتور سازي")
        add("esteghlal", "الاستقلال", "الإستقلال")
        add("persepolis", "برسبوليس", "بيرسبوليس")
        add("vissel kobe", "فيسيل كوبه")
        add("kawasaki frontale", "كاواساكي فرونتال", "كاواساكي فرونتالي")
        add("yokohama f marinos|yokohama marinos", "يوكوهاما إف مارينوس", "يوكوهاما")
        add("urawa red diamonds", "أوراوا رد دايموندز", "اوراوا")
        add("buriram united", "بوريرام يونايتد")
        add("johor darul tazim", "جوهور دار التعظيم")
    }

    private val ARABIC_WORD_DICTIONARY: Map<String, String> = mapOf(
        "ريال" to "Real",
        "سان" to "Saint",
        "سيتي" to "City",
        "يونايتد" to "United",
        "اولمبيك" to "Olympique",
        "سبورتينغ" to "Sporting",
        "سبورتنج" to "Sporting",
        "اتلتيك" to "Athletic",
        "اتلتيكو" to "Atletico",
        "بروسيا" to "Borussia",
        "بوروسيا" to "Borussia",
        "بايرن" to "Bayern",
        "انتر" to "Inter",
        "كلوب" to "Club",
        "ستاد" to "Stade",
        "دينامو" to "Dinamo",
        "سلافيا" to "Slavia",
        "سبارتا" to "Sparta",
        "جوان" to "Juventude"
    )
}
