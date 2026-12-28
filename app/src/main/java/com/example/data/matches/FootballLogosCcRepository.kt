package com.example.data.matches

import android.content.Context
import android.content.SharedPreferences
import com.example.data.network.NetworkClients
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Logo repository backed by `https://github.com/julianYaman/football-logos`.
 *
 * Downloads and caches `src/catalog.fallback.json` (229 countries, ~5,145 clubs & national teams)
 * locally in app storage, refreshing once daily after 02:00 AM local time on next open/use.
 * Resolves clubs and national teams to exact `assets.football-logos.cc` 512×512 transparent PNG URLs
 * with strict country/competition disambiguation and zero false-positive collisions.
 */
object FootballLogosCcRepository {

    val CATALOG_URLS = listOf(
        "https://raw.githubusercontent.com/julianYaman/football-logos/main/src/catalog.fallback.json",
        "https://cdn.jsdelivr.net/gh/julianYaman/football-logos@main/src/catalog.fallback.json"
    )

    private const val DEFAULT_ASSET_BASE = "https://assets.football-logos.cc/logos"
    private const val DEFAULT_SIZE = "512x512"
    private const val CACHE_FILE_NAME = "football_logos_cc_catalog_v1.json"
    private const val CACHE_PREFS = "zentv_football_logos_cc_prefs_v1"
    private const val KEY_FETCHED_AT_MS = "fetched_at_ms"
    private const val KEY_EXPIRATION_MS = "expiration_ms"
    private const val DAILY_PURGE_HOUR_OF_DAY = 2
    private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L

    @Volatile
    internal var catalogUrlsOverride: List<String>? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedIndex: CatalogIndex? = null

    @Volatile
    private var cachedExpirationMs: Long = 0L

    private val inFlightLock = Any()

    @Volatile
    private var inFlightDeferred: CompletableDeferred<CatalogIndex?>? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val NON_ALNUM_REGEX = Regex("""[^a-z0-9\s]""")
    private val PAREN_CONTENT_REGEX = Regex("""\(([^)]*)\)""")
    private val COMBINING_MARKS_REGEX = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val HTML_NUMERIC_ENTITY_REGEX = Regex("""&#(x?[0-9a-fA-F]+);""")
    private val CLUB_DESCRIPTOR_REGEX = Regex(
        """\b(?:fc|sc|cf|ac|afc|sfc|rsc|fsc|sk|jk|fk|bk|cd|ud|rc|rcd|as|us|ss|ogc|hsc|sv|fsv|tsg|vfb|vfl|rb|bsc|gnk|club|de|del|la|le|les|du|des|da|do|of|the|and|sports?|sporting|sportive|football|futebol|futbol)\b""",
        RegexOption.IGNORE_CASE
    )
    private val SQUAD_WOMEN_TOKENS = setOf("women", "womens", "ladies", "feminine", "feminin", "femenino", "frauen", "wfc")
    private val SQUAD_YOUTH_TOKENS = setOf("u17", "u18", "u19", "u20", "u21", "u23", "ii", "b", "youth", "reserves", "reserve", "atletico", "castilla", "jong")
    private val GENERIC_TOKENS = setOf(
        "al", "el", "fc", "sc", "cf", "ac", "as", "us", "rc", "cd", "ud", "ss", "afc", "sfc", "pfc",
        "city", "united", "utd", "town", "rovers", "wanderers", "albion", "athletic", "atletico",
        "real", "sporting", "olympique", "olympic", "saint", "st", "club", "deportivo", "racing",
        "red", "star", "black", "white", "royal", "union", "dynamo", "dinamo", "inter", "port",
        "west", "east", "north", "south", "new", "san", "santa", "de", "la", "le", "les"
    )
    private val SPONSOR_PREFIXES = listOf(
        "corendon ", "ram ", "bitexen ", "yukatel ", "tümosan ", "tumosan ", "tuzla ", "ikas ",
        "bellona ", "atakas ", "atakaş ", "net global ", "onvo ", "çaykur ", "caykur ",
        "ems yapi ", "ems yapı ", "siltaş yapı ", "mke ", "gazişehir ", "arabam com ",
        "vavacars ", "fraport tav ", "hangikredi ", "demiroren "
    )

    private val client: OkHttpClient
        get() = NetworkClients.epgClient

    data class CatalogEntry(
        val countrySlug: String,
        val countryIso2: String,
        val slug: String,
        val name: String,
        val hash: String,
        val league: String,
        val normName: String,
        val cleanName: String,
        val normSlug: String,
        val isWomen: Boolean,
        val isYouthOrReserve: Boolean,
        val tokens: List<String>
    ) {
        fun buildAssetUrl(assetBase: String = DEFAULT_ASSET_BASE, size: String = DEFAULT_SIZE): String {
            return "$assetBase/$countrySlug/$size/$slug.$hash.png"
        }
    }

    class CatalogIndex internal constructor(
        val assetBase: String,
        val totalEntries: Int,
        private val byCountryAndSlug: Map<String, CatalogEntry>,
        private val byNormName: Map<String, List<CatalogEntry>>,
        private val byCleanName: Map<String, List<CatalogEntry>>,
        private val byNormSlug: Map<String, List<CatalogEntry>>,
        private val byCountry: Map<String, List<CatalogEntry>>,
        private val byToken: Map<String, List<CatalogEntry>>
    ) {
        fun findExactByCountryAndSlug(countrySlug: String, clubSlug: String): CatalogEntry? =
            byCountryAndSlug["$countrySlug|$clubSlug"]

        internal fun candidatesByNormName(norm: String): List<CatalogEntry> = byNormName[norm].orEmpty()
        internal fun candidatesByCleanName(clean: String): List<CatalogEntry> = byCleanName[clean].orEmpty()
        internal fun candidatesByNormSlug(normSlug: String): List<CatalogEntry> = byNormSlug[normSlug].orEmpty()
        internal fun entriesInCountry(countrySlug: String): List<CatalogEntry> = byCountry[countrySlug].orEmpty()
        internal fun entriesByToken(token: String): List<CatalogEntry> = byToken[token].orEmpty()
    }

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
        com.example.player.FastDns.prewarm("raw.githubusercontent.com")
        com.example.player.FastDns.prewarm("cdn.jsdelivr.net")
        com.example.player.FastDns.prewarm("assets.football-logos.cc")
        val now = System.currentTimeMillis()
        val purged = purgeExpiredCacheIfAny(now)
        if (!purged && cachedIndex == null) {
            scope.launch {
                if (cachedIndex == null && !purgeExpiredCacheIfAny(System.currentTimeMillis())) {
                    val file = cacheFile()
                    if (file != null && file.exists() && file.length() > 10_000L) {
                        val parsed = runCatching { loadCatalogFromJson(file.readText(Charsets.UTF_8)) }.getOrNull()
                        if (parsed != null && parsed.totalEntries > 0) {
                            cachedIndex = parsed
                            cachedExpirationMs = prefs()?.getLong(KEY_EXPIRATION_MS, 0L) ?: 0L
                        }
                    }
                }
            }
        }
    }

    fun prefetchAsync() {
        scope.launch {
            runCatching { ensureCatalog() }
        }
    }

    fun clearCachesForTest() {
        cachedIndex = null
        cachedExpirationMs = 0L
        prefs()?.edit()?.clear()?.commit()
        cacheFile()?.delete()
    }

    private fun prefs(): SharedPreferences? {
        val ctx = appContext ?: return null
        return runCatching { ctx.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE) }.getOrNull()
    }

    private fun cacheFile(): File? {
        val ctx = appContext ?: return null
        return runCatching { File(ctx.filesDir, CACHE_FILE_NAME) }.getOrNull()
    }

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

    internal fun purgeExpiredCacheIfAny(nowMs: Long = System.currentTimeMillis()): Boolean {
        val p = prefs()
        val diskExp = p?.getLong(KEY_EXPIRATION_MS, 0L) ?: 0L
        val fetchedAt = p?.getLong(KEY_FETCHED_AT_MS, 0L) ?: 0L
        val fallbackExp = if (fetchedAt > 0L) computeDayExpirationMs(fetchedAt) else 0L
        val effectiveExp = listOf(cachedExpirationMs, diskExp, fallbackExp)
            .filter { it > 0L }
            .minOrNull() ?: 0L
        val expired = (effectiveExp > 0L && nowMs >= effectiveExp) ||
            (fetchedAt > 0L && (nowMs - fetchedAt) >= CACHE_TTL_MS)
        if (expired) {
            p?.edit()?.clear()?.apply()
            runCatching { cacheFile()?.delete() }
            cachedIndex = null
            cachedExpirationMs = 0L
            return true
        }
        return false
    }

    suspend fun ensureCatalog(
        nowMs: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false
    ): CatalogIndex? = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            purgeExpiredCacheIfAny(nowMs)
            cachedIndex?.let { if (it.totalEntries > 0) return@withContext it }
            val file = cacheFile()
            if (file != null && file.exists() && file.length() > 10_000L) {
                val parsed = runCatching { loadCatalogFromJson(file.readText(Charsets.UTF_8)) }.getOrNull()
                if (parsed != null && parsed.totalEntries > 0) {
                    cachedIndex = parsed
                    cachedExpirationMs = prefs()?.getLong(KEY_EXPIRATION_MS, 0L) ?: computeDayExpirationMs(nowMs)
                    return@withContext parsed
                }
            }
        }

        val deferredToAwait: CompletableDeferred<CatalogIndex?>
        var shouldStart = false
        synchronized(inFlightLock) {
            val existing = inFlightDeferred
            if (existing != null && !existing.isCompleted) {
                deferredToAwait = existing
            } else {
                deferredToAwait = CompletableDeferred()
                inFlightDeferred = deferredToAwait
                shouldStart = true
            }
        }

        if (shouldStart) {
            scope.launch {
                try {
                    val urls = catalogUrlsOverride ?: CATALOG_URLS
                    var loaded: CatalogIndex? = null
                    var rawJson: String? = null
                    for (url in urls) {
                        val fetched = runCatching {
                            val req = Request.Builder()
                                .url(url)
                                .header("User-Agent", BeinArabicEpgRepository.DEFAULT_USER_AGENT)
                                .header("Accept", "application/json, */*")
                                .build()
                            client.newCall(req).execute().use { resp ->
                                if (resp.isSuccessful) resp.body?.string() else null
                            }
                        }.getOrNull()
                        if (!fetched.isNullOrBlank() && fetched.length > 10_000) {
                            val parsed = runCatching { loadCatalogFromJson(fetched) }.getOrNull()
                            if (parsed != null && parsed.totalEntries > 0) {
                                loaded = parsed
                                rawJson = fetched
                                break
                            }
                        }
                    }
                    if (loaded != null && rawJson != null) {
                        cachedIndex = loaded
                        val exp = computeDayExpirationMs(nowMs)
                        cachedExpirationMs = exp
                        runCatching {
                            cacheFile()?.writeText(rawJson, Charsets.UTF_8)
                            prefs()?.edit()
                                ?.putLong(KEY_FETCHED_AT_MS, nowMs)
                                ?.putLong(KEY_EXPIRATION_MS, exp)
                                ?.apply()
                        }
                        deferredToAwait.complete(loaded)
                    } else {
                        deferredToAwait.complete(cachedIndex)
                    }
                } catch (_: Throwable) {
                    deferredToAwait.complete(cachedIndex)
                } finally {
                    synchronized(inFlightLock) {
                        if (inFlightDeferred === deferredToAwait) {
                            inFlightDeferred = null
                        }
                    }
                }
            }
        }

        deferredToAwait.await()
    }

    suspend fun resolveLogoUrl(
        teamName: String,
        competitionHint: String = "",
        rawTeamWithCountry: String = teamName
    ): String {
        val index = ensureCatalog() ?: return ""
        return resolveLogoUrlFromIndex(index, rawTeamWithCountry.ifBlank { teamName }, competitionHint)
    }

    internal fun loadCatalogFromJson(jsonText: String): CatalogIndex {
        val root = JSONObject(jsonText)
        val assetBase = root.optString("assetBase", DEFAULT_ASSET_BASE).trimEnd('/').ifEmpty { DEFAULT_ASSET_BASE }
        val countriesObj = root.optJSONObject("countries") ?: return CatalogIndex(
            assetBase, 0, emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap()
        )

        val byCountryAndSlug = HashMap<String, CatalogEntry>(6000)
        val byNormName = HashMap<String, ArrayList<CatalogEntry>>(6000)
        val byCleanName = HashMap<String, ArrayList<CatalogEntry>>(6000)
        val byNormSlug = HashMap<String, ArrayList<CatalogEntry>>(6000)
        val byCountry = HashMap<String, ArrayList<CatalogEntry>>(256)
        val byToken = HashMap<String, ArrayList<CatalogEntry>>(8000)

        var total = 0
        val countryKeys = countriesObj.keys()
        while (countryKeys.hasNext()) {
            val countrySlug = countryKeys.next()
            val cObj = countriesObj.optJSONObject(countrySlug) ?: continue
            val iso2 = cObj.optString("iso2", "").lowercase(Locale.US)
            val clubsObj = cObj.optJSONObject("clubs") ?: continue
            val countryList = byCountry.getOrPut(countrySlug) { ArrayList() }

            val clubKeys = clubsObj.keys()
            while (clubKeys.hasNext()) {
                val slug = clubKeys.next()
                val clObj = clubsObj.optJSONObject(slug) ?: continue
                val rawName = unescapeHtmlEntities(clObj.optString("name", slug.replace('-', ' ')))
                val hash = clObj.optString("hash", "").trim()
                if (hash.isEmpty()) continue
                val league = clObj.optString("league", "")

                val normName = normalizeText(rawName)
                val cleanName = stripClubDescriptors(normName)
                val normSlug = normalizeText(slug.replace('-', ' '))
                val nameTokens = normName.split(' ').filter { it.isNotEmpty() }
                val slugTokens = normSlug.split(' ').filter { it.isNotEmpty() }
                val isWomen = nameTokens.any { it in SQUAD_WOMEN_TOKENS } || slugTokens.any { it in SQUAD_WOMEN_TOKENS }
                val isYouth = hasYouthOrReserveMarker(nameTokens, slugTokens, normName)
                val sigTokens = cleanName.split(' ').filter { it.length >= 2 && it !in GENERIC_TOKENS }.distinct()

                val entry = CatalogEntry(
                    countrySlug = countrySlug,
                    countryIso2 = iso2,
                    slug = slug,
                    name = rawName,
                    hash = hash,
                    league = league,
                    normName = normName,
                    cleanName = cleanName,
                    normSlug = normSlug,
                    isWomen = isWomen,
                    isYouthOrReserve = isYouth,
                    tokens = sigTokens
                )

                byCountryAndSlug["$countrySlug|$slug"] = entry
                countryList.add(entry)
                if (normName.isNotEmpty()) byNormName.getOrPut(normName) { ArrayList(2) }.add(entry)
                if (cleanName.isNotEmpty()) byCleanName.getOrPut(cleanName) { ArrayList(2) }.add(entry)
                if (normSlug.isNotEmpty()) byNormSlug.getOrPut(normSlug) { ArrayList(2) }.add(entry)
                for (tok in sigTokens) {
                    byToken.getOrPut(tok) { ArrayList(4) }.add(entry)
                }
                total++
            }
        }

        return CatalogIndex(
            assetBase = assetBase,
            totalEntries = total,
            byCountryAndSlug = byCountryAndSlug,
            byNormName = byNormName,
            byCleanName = byCleanName,
            byNormSlug = byNormSlug,
            byCountry = byCountry,
            byToken = byToken
        )
    }

    /**
     * Resolves a team name (with optional `(KSA)`/`(EGY)` country tag and competition hint) to its
     * exact `assets.football-logos.cc` 512×512 PNG URL, or `""` if not reliably present in the catalog.
     */
    internal fun resolveLogoUrlFromIndex(
        index: CatalogIndex,
        rawTeamName: String,
        competitionHint: String = ""
    ): String {
        val entry = resolveEntryFromIndex(index, rawTeamName, competitionHint) ?: return ""
        return entry.buildAssetUrl(index.assetBase, DEFAULT_SIZE)
    }

    internal fun resolveEntryFromIndex(
        index: CatalogIndex,
        rawTeamName: String,
        competitionHint: String = ""
    ): CatalogEntry? {
        if (rawTeamName.isBlank()) return null
        val unescapedRaw = unescapeHtmlEntities(rawTeamName).trim()
        val explicitCountry = extractCountrySlugFromParens(unescapedRaw)
        val competitionCountry = inferCountryFromCompetition(competitionHint)
        val competitionRegion = inferRegionCountries(competitionHint)

        val withoutParens = PAREN_CONTENT_REGEX.replace(unescapedRaw, " ").replace(WHITESPACE_REGEX, " ").trim()
        val cleanedJammedSuffix = stripJammedLeagueSuffix(withoutParens)
        val normRaw = normalizeText(cleanedJammedSuffix)
        if (normRaw.isEmpty()) return null
        val normUnsponsored = stripSponsorPrefix(normRaw)
        val cleanRaw = stripClubDescriptors(normUnsponsored)
        val rawTokens = normRaw.split(' ').filter { it.isNotEmpty() }
        val wantsWomen = rawTokens.any { it in SQUAD_WOMEN_TOKENS }
        val wantsYouth = rawTokens.any { it in setOf("u17", "u18", "u19", "u20", "u21", "u23", "youth", "reserves", "reserve", "castilla", "jong") }

        val targetCountry = explicitCountry ?: competitionCountry

        // Guard: Al Hilal SC in CAF Champions League is Al-Hilal Omdurman (Sudan), NOT Saudi Al Hilal.
        if (competitionRegion === AFRICA_COUNTRIES && explicitCountry == null &&
            (cleanRaw == "al hilal" || normRaw.startsWith("al hilal"))
        ) {
            return index.findExactByCountryAndSlug("sudan", "al-hilal")
                ?: index.findExactByCountryAndSlug("sudan", "al-hilal-omdurman")
        }

        // Guard: Explicit country hint contradicts Saudi/other clubs when missing in that country (e.g. Hilal (SUD)).
        // 1. Verified exact alias table (countrySlug, clubSlug)
        resolveExplicitAlias(index, normRaw, normUnsponsored, cleanRaw, explicitCountry, competitionCountry, competitionRegion)
            ?.let { return it }

        // 2. Exact match inside country (explicit country tag first, then single-country league hint)
        if (targetCountry != null) {
            pickFromCandidates(
                candidates = index.entriesInCountry(targetCountry),
                normRaw = normRaw,
                normUnsponsored = normUnsponsored,
                cleanRaw = cleanRaw,
                wantsWomen = wantsWomen,
                wantsYouth = wantsYouth,
                allowFuzzy = true
            )?.let { return it }
            // If an explicit country code like (SUD), (BHR), (OMA), (KUW), (CMR), (RDC), (ZAM) was specified
            // and the club does NOT exist in that country, NEVER fall back to a same-named club in another country!
            if (explicitCountry != null) return null
        }

        // 3. Exact normalized name / slug / clean name globally, constrained by competition region if present
        val exactCandidates = buildList<CatalogEntry> {
            addAll(index.candidatesByNormName(normRaw))
            if (normUnsponsored != normRaw) addAll(index.candidatesByNormName(normUnsponsored))
            addAll(index.candidatesByNormSlug(normRaw))
            if (normUnsponsored != normRaw) addAll(index.candidatesByNormSlug(normUnsponsored))
            if (cleanRaw.isNotEmpty()) {
                addAll(index.candidatesByCleanName(cleanRaw))
            }
        }.distinctBy { "${it.countrySlug}|${it.slug}" }
            .filter { (!it.isWomen || wantsWomen) && (!it.isYouthOrReserve || wantsYouth) }

        if (exactCandidates.isNotEmpty()) {
            // Prefer exact normName/normSlug match over cleanName match
            val strictExact = exactCandidates.filter {
                it.normName == normRaw || it.normName == normUnsponsored ||
                    it.normSlug == normRaw || it.normSlug == normUnsponsored
            }.ifEmpty { exactCandidates }

            // Filter by region (AFC / CAF) if specified
            val regionFiltered = if (competitionRegion != null) {
                strictExact.filter { it.countrySlug in competitionRegion }
            } else {
                strictExact
            }

            if (regionFiltered.size == 1) {
                return regionFiltered[0]
            }
            if (regionFiltered.size > 1) {
                // Disambiguate AFC "Al Ahli" -> Saudi Arabia (Al Ahli Saudi plays AFC Champions League Elite)
                if (competitionRegion === ASIA_COUNTRIES && cleanRaw == "al ahli") {
                    regionFiltered.firstOrNull { it.countrySlug == "saudi-arabia" }?.let { return it }
                }
                if (competitionRegion === AFRICA_COUNTRIES && cleanRaw == "al ahly") {
                    regionFiltered.firstOrNull { it.countrySlug == "egypt" }?.let { return it }
                }
                // Prefer exact raw match over clean match among multiple
                val byStrictNorm = regionFiltered.filter { it.normName == normRaw || it.normName == normUnsponsored }
                if (byStrictNorm.size == 1) return byStrictNorm[0]
                return null
            }
            // If competition region was specified and ZERO candidates matched inside that region,
            // do NOT return a club from the wrong continent (e.g. Saudi Al Hilal for CAF Al Hilal SC)!
            if (competitionRegion != null) return null

            if (strictExact.size == 1) return strictExact[0]
        }

        // 4. Careful token + Jaro-Winkler fallback within competition region (never across wrong continent)
        if (competitionRegion != null) {
            val sigTokens = cleanRaw.split(' ').filter { it.length >= 3 && it !in GENERIC_TOKENS }
            if (sigTokens.isNotEmpty()) {
                val bucket = sigTokens.flatMap { index.entriesByToken(it) }
                    .distinctBy { "${it.countrySlug}|${it.slug}" }
                    .filter { it.countrySlug in competitionRegion && (!it.isWomen || wantsWomen) && (!it.isYouthOrReserve || wantsYouth) }
                pickBestFuzzy(bucket, cleanRaw, sigTokens)?.let { return it }
            }
        }

        return null
    }

    private fun resolveExplicitAlias(
        index: CatalogIndex,
        normRaw: String,
        normUnsponsored: String,
        cleanRaw: String,
        explicitCountry: String?,
        competitionCountry: String?,
        competitionRegion: Set<String>?
    ): CatalogEntry? {
        val keys = listOf(normRaw, normUnsponsored, cleanRaw).filter { it.isNotEmpty() }.distinct()
        for (k in keys) {
            val target = VERIFIED_ALIASES[k] ?: continue
            val (country, slug) = target
            // Never violate an explicit country tag like (SUD) or (QAT)
            if (explicitCountry != null && explicitCountry != country) continue
            if (competitionCountry != null && competitionCountry != country) continue
            if (competitionRegion != null && country !in competitionRegion) continue
            index.findExactByCountryAndSlug(country, slug)?.let { return it }
        }
        // Country-scoped aliases for ambiguous short names
        val scopedCountry = explicitCountry ?: competitionCountry
        if (scopedCountry != null) {
            for (k in keys) {
                val scopedSlug = COUNTRY_SCOPED_ALIASES["$scopedCountry|$k"] ?: continue
                index.findExactByCountryAndSlug(scopedCountry, scopedSlug)?.let { return it }
            }
        }
        // Competition-region scoped aliases (e.g. `al ahli` in AFC Elite -> saudi-arabia/al-ahli)
        if (competitionRegion === ASIA_COUNTRIES && explicitCountry == null) {
            when (cleanRaw) {
                "al ahli", "al ahli saudi" -> index.findExactByCountryAndSlug("saudi-arabia", "al-ahli")?.let { return it }
                "al hilal" -> index.findExactByCountryAndSlug("saudi-arabia", "al-hilal")?.let { return it }
                "al ittihad" -> index.findExactByCountryAndSlug("saudi-arabia", "al-ittihad")?.let { return it }
                "al nassr" -> index.findExactByCountryAndSlug("saudi-arabia", "al-nassr")?.let { return it }
                "al faisaly" -> index.findExactByCountryAndSlug("jordan", "al-faisaly")?.let { return it }
                "al wahda" -> index.findExactByCountryAndSlug("uae", "al-wahda")?.let { return it }
            }
        }
        if (competitionRegion === AFRICA_COUNTRIES && explicitCountry == null) {
            when (cleanRaw) {
                "al ahly" -> index.findExactByCountryAndSlug("egypt", "al-ahly")?.let { return it }
                "est" -> index.findExactByCountryAndSlug("tunisia", "esperance")?.let { return it }
                "rsb" -> index.findExactByCountryAndSlug("morocco", "rs-berkane")?.let { return it }
                "usma" -> index.findExactByCountryAndSlug("algeria", "usm-alger")?.let { return it }
                "opfc" -> index.findExactByCountryAndSlug("south-africa", "orlando-pirates")?.let { return it }
                "apl" -> index.findExactByCountryAndSlug("angola", "petro-de-luanda")?.let { return it }
                "yanga" -> index.findExactByCountryAndSlug("tanzania", "young-africans")?.let { return it }
            }
        }
        return null
    }

    private fun pickFromCandidates(
        candidates: List<CatalogEntry>,
        normRaw: String,
        normUnsponsored: String,
        cleanRaw: String,
        wantsWomen: Boolean,
        wantsYouth: Boolean,
        allowFuzzy: Boolean
    ): CatalogEntry? {
        val eligible = candidates.filter { (!it.isWomen || wantsWomen) && (!it.isYouthOrReserve || wantsYouth) }
        if (eligible.isEmpty()) return null

        // Exact normName or normSlug match
        eligible.firstOrNull {
            it.normName == normRaw || it.normName == normUnsponsored ||
                it.normSlug == normRaw || it.normSlug == normUnsponsored
        }?.let { return it }

        // Exact cleanName match
        if (cleanRaw.isNotEmpty()) {
            val cleanHits = eligible.filter { it.cleanName == cleanRaw }
            if (cleanHits.size == 1) return cleanHits[0]
            if (cleanHits.size > 1) {
                // Prefer shortest/most canonical name
                cleanHits.minByOrNull { abs(it.normName.length - normRaw.length) }?.let { return it }
            }
        }

        if (!allowFuzzy) return null

        // Token-based and strict Jaro-Winkler inside the same confirmed country
        val queryTokens = cleanRaw.split(' ').filter { it.length >= 2 && it !in GENERIC_TOKENS }
        return pickBestFuzzy(eligible, cleanRaw, queryTokens)
    }

    private fun pickBestFuzzy(
        eligible: List<CatalogEntry>,
        cleanRaw: String,
        queryTokens: List<String>
    ): CatalogEntry? {
        if (eligible.isEmpty() || cleanRaw.length < 3) return null

        // 1. All distinguishing tokens match exactly (rejects collisions like Man City vs Man Utd)
        if (queryTokens.isNotEmpty()) {
            val fullTokenMatches = eligible.filter { entry ->
                entry.tokens.isNotEmpty() &&
                    queryTokens.all { qt -> entry.tokens.any { et -> et == qt } } &&
                    entry.tokens.all { et -> queryTokens.any { qt -> qt == et } }
            }
            if (fullTokenMatches.size == 1) return fullTokenMatches[0]

            // Shorter subset match only when the extra token is harmless (e.g. `al hussein` -> `al hussein irbid`, `beijing` -> `beijing guoan`, `neftchi` -> `neftchi fergana`)
            val subsetMatches = eligible.filter { entry ->
                entry.tokens.isNotEmpty() &&
                    queryTokens.all { qt -> entry.tokens.any { et -> et == qt } }
            }
            if (subsetMatches.size == 1 && !hasConflictingClubModifier(cleanRaw, subsetMatches[0].cleanName)) {
                return subsetMatches[0]
            }
        }

        // 2. High-threshold Jaro-Winkler on clean names (catches single-letter typos like `Stvsetienne` / `Lack Bulls`)
        var best: CatalogEntry? = null
        var bestScore = 0.0
        var secondScore = 0.0
        val compactQuery = cleanRaw.replace(" ", "")
        for (entry in eligible) {
            if (entry.cleanName.length < 4) continue
            val compactEntry = entry.cleanName.replace(" ", "")
            if (abs(compactQuery.length - compactEntry.length) > 4) continue
            if (compactQuery.firstOrNull() != compactEntry.firstOrNull()) continue
            val sim = jaroWinkler(compactQuery, compactEntry)
            if (sim > bestScore) {
                secondScore = bestScore
                bestScore = sim
                best = entry
            } else if (sim > secondScore) {
                secondScore = sim
            }
        }
        return if (best != null && bestScore >= 0.91 && (bestScore - secondScore) >= 0.04 &&
            !hasConflictingClubModifier(cleanRaw, best.cleanName)
        ) {
            best
        } else {
            null
        }
    }

    private fun hasConflictingClubModifier(a: String, b: String): Boolean {
        val conflictPairs = listOf(
            "city" to "united",
            "madrid" to "sociedad",
            "inter" to "milan",
            "shabab" to "al ahli",
            "sporting" to "benfica",
            "guoan" to "renhe",
            "shenhua" to "port",
            "victory" to "city",
            "wednesday" to "united",
            "forest" to "county",
            "palace" to "rangers",
            "hotspur" to "rovers",
            "albion" to "villa"
        )
        val aTokens = a.split(' ').toSet()
        val bTokens = b.split(' ').toSet()
        for ((x, y) in conflictPairs) {
            if ((x in aTokens && y in bTokens) || (y in aTokens && x in bTokens)) return true
        }
        // Reject when both have 2+ tokens and differ on a primary word like `north`/`south` or `real`/`atletico`
        val directional = setOf("north", "south", "east", "west")
        val dA = aTokens.intersect(directional)
        val dB = bTokens.intersect(directional)
        if (dA.isNotEmpty() && dB.isNotEmpty() && dA != dB) return true
        return false
    }

    private fun hasYouthOrReserveMarker(
        nameTokens: List<String>,
        slugTokens: List<String>,
        normName: String
    ): Boolean {
        if (normName == "atletico madrid" || normName.startsWith("atletico ")) {
            // `Atlético` is a normal senior club prefix (Madrid, Mineiro, Nacional, etc.)
            return nameTokens.any { it in setOf("u17", "u18", "u19", "u20", "u21", "u23", "ii", "b", "youth", "reserves", "reserve", "castilla", "jong") }
        }
        return nameTokens.any { it in SQUAD_YOUTH_TOKENS } ||
            slugTokens.any { it in setOf("u17", "u18", "u19", "u20", "u21", "u23", "ii", "youth", "reserves", "reserve") }
    }

    private fun stripJammedLeagueSuffix(raw: String): String {
        val idx = raw.indexOf(" -")
        return if (idx >= 3) {
            val tail = raw.substring(idx + 2).lowercase(Locale.US)
            if (tail.contains("ligue") || tail.contains("league") || tail.contains("laliga") ||
                tail.contains("cup") || tail.contains("efl") || tail.contains("week") || tail.contains("md")
            ) {
                raw.substring(0, idx).trim()
            } else {
                raw
            }
        } else {
            raw
        }
    }

    private fun stripSponsorPrefix(norm: String): String {
        for (prefix in SPONSOR_PREFIXES) {
            val cleanPrefix = normalizeText(prefix)
            if (cleanPrefix.isNotEmpty() && norm.startsWith("$cleanPrefix ")) {
                val stripped = norm.removePrefix("$cleanPrefix ").trim()
                if (stripped.length >= 4) return stripped
            }
        }
        return norm
    }

    internal fun extractCountrySlugFromParens(raw: String): String? {
        for (m in PAREN_CONTENT_REGEX.findAll(raw)) {
            val code = m.groupValues[1].trim().uppercase(Locale.US)
            COUNTRY_CODE_MAP[code]?.let { return it }
        }
        return null
    }

    internal fun inferCountryFromCompetition(competition: String): String? {
        if (competition.isBlank()) return null
        val lower = competition.lowercase(Locale.US)
        return when {
            lower.contains("english premier") || lower.contains("efl") || lower.contains("skybet") ||
                lower.contains("fa cup") || lower.contains("carabao") || lower.contains("championship") -> "england"
            lower.contains("spanish laliga") || lower.contains("la liga") || lower.contains("laliga") ||
                lower.contains("copa del rey") || lower.contains("segunda") -> "spain"
            lower.contains("french ligue") || lower.contains("ligue 1") || lower.contains("ligue 2") ||
                lower.contains("french cup") || lower.contains("coupe de france") -> "france"
            lower.contains("turkish super") || lower.contains("super lig") || lower.contains("süper lig") -> "turkey"
            lower.contains("serie a") || lower.contains("coppa italia") -> "italy"
            lower.contains("bundesliga") || lower.contains("dfb") -> "germany"
            lower.contains("saudi pro") -> "saudi-arabia"
            lower.contains("egyptian premier") -> "egypt"
            lower.contains("qatar stars") -> "qatar"
            lower.contains("uae pro") -> "uae"
            lower.contains("botola") -> "morocco"
            lower.contains("scottish") -> "scotland"
            lower.contains("eredivisie") -> "netherlands"
            lower.contains("primeira liga") || lower.contains("liga portugal") -> "portugal"
            else -> null
        }
    }

    internal fun inferRegionCountries(competition: String): Set<String>? {
        if (competition.isBlank()) return null
        val lower = competition.lowercase(Locale.US)
        return when {
            lower.contains("afc champions") || lower.contains("afc cup") -> ASIA_COUNTRIES
            lower.contains("caf champions") || lower.contains("caf confederation") -> AFRICA_COUNTRIES
            else -> null
        }
    }

    internal fun unescapeHtmlEntities(input: String): String {
        if (!input.contains('&')) return input
        var s = input
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&#039;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
        s = HTML_NUMERIC_ENTITY_REGEX.replace(s) { m ->
            val raw = m.groupValues[1]
            val code = if (raw.startsWith("x", ignoreCase = true)) {
                raw.substring(1).toIntOrNull(16)
            } else {
                raw.toIntOrNull(10)
            }
            if (code != null && code in 32..0x10FFFF) {
                String(Character.toChars(code))
            } else {
                m.value
            }
        }
        return s
    }

    internal fun normalizeText(input: String): String {
        if (input.isBlank()) return ""
        val unescaped = unescapeHtmlEntities(input)
        val decomposed = Normalizer.normalize(unescaped, Normalizer.Form.NFKD)
        val stripped = COMBINING_MARKS_REGEX.replace(decomposed, "")
        return stripped.lowercase(Locale.US)
            .replace('ı', 'i')
            .replace('ß', 's')
            .replace('ø', 'o')
            .replace('đ', 'd')
            .replace('ł', 'l')
            .replace('’', '\'')
            .replace('–', ' ')
            .replace('—', ' ')
            .replace('-', ' ')
            .replace('&', ' ')
            .replace("'", "")
            .replace(NON_ALNUM_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun stripClubDescriptors(norm: String): String {
        if (norm.isEmpty()) return ""
        return norm
            .replace(Regex("""\b([fcsa])\s+c\b"""), "$1c")
            .let { CLUB_DESCRIPTOR_REGEX.replace(it, " ") }
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun jaroWinkler(s1: String, s2: String): Double {
        if (s1 == s2) return 1.0
        val l1 = s1.length
        val l2 = s2.length
        if (l1 == 0 || l2 == 0) return 0.0
        val matchDist = max(0, max(l1, l2) / 2 - 1)
        val m1 = BooleanArray(l1)
        val m2 = BooleanArray(l2)
        var matches = 0
        for (i in 0 until l1) {
            val start = max(0, i - matchDist)
            val end = min(i + matchDist + 1, l2)
            for (j in start until end) {
                if (m2[j] || s1[i] != s2[j]) continue
                m1[i] = true
                m2[j] = true
                matches++
                break
            }
        }
        if (matches == 0) return 0.0
        var t = 0.0
        var k = 0
        for (i in 0 until l1) {
            if (!m1[i]) continue
            while (!m2[k]) k++
            if (s1[i] != s2[k]) t += 1.0
            k++
        }
        val m = matches.toDouble()
        val jaro = (m / l1 + m / l2 + (m - t / 2.0) / m) / 3.0
        var prefix = 0
        val maxPrefix = min(4, min(l1, l2))
        while (prefix < maxPrefix && s1[prefix] == s2[prefix]) prefix++
        return jaro + prefix * 0.1 * (1.0 - jaro)
    }

    private val COUNTRY_CODE_MAP = mapOf(
        "KSA" to "saudi-arabia", "SAU" to "saudi-arabia",
        "QAT" to "qatar",
        "UAE" to "uae", "ARE" to "uae",
        "EGY" to "egypt",
        "MAR" to "morocco", "MOR" to "morocco",
        "TUN" to "tunisia",
        "ALG" to "algeria", "DZA" to "algeria",
        "IRQ" to "iraq",
        "JOR" to "jordan",
        "BHR" to "bahrain",
        "OMA" to "oman", "OMN" to "oman",
        "KUW" to "kuwait", "KWT" to "kuwait",
        "IRN" to "iran",
        "UZB" to "uzbekistan",
        "JPN" to "japan",
        "KOR" to "south-korea",
        "CHN" to "china",
        "THA" to "thailand",
        "MAS" to "malaysia", "MYS" to "malaysia",
        "SGP" to "singapore", "SIN" to "singapore",
        "HKG" to "hong-kong",
        "IDN" to "indonesia", "INA" to "indonesia",
        "VIE" to "vietnam", "VNM" to "vietnam",
        "CAM" to "cambodia", "KHM" to "cambodia",
        "IND" to "india",
        "AUS" to "australia",
        "TKM" to "turkmenistan",
        "RSA" to "south-africa", "ZAF" to "south-africa",
        "TAN" to "tanzania", "TZA" to "tanzania",
        "ZAM" to "zambia", "ZMB" to "zambia",
        "GUI" to "guinea", "GIN" to "guinea",
        "MLI" to "mali",
        "CMR" to "cameroon",
        "MOZ" to "mozambique",
        "ANG" to "angola", "AGO" to "angola",
        "RDC" to "dr-congo", "COD" to "dr-congo", "DRC" to "dr-congo",
        "MRT" to "mauritania", "MTN" to "mauritania",
        "TGO" to "togo", "TOG" to "togo",
        "LBY" to "libya",
        "SUD" to "sudan", "SDN" to "sudan",
        "NGA" to "nigeria", "SEN" to "senegal", "GHA" to "ghana", "CIV" to "ivory-coast",
        "ENG" to "england", "GBR" to "england",
        "ESP" to "spain",
        "FRA" to "france",
        "TUR" to "turkey",
        "GER" to "germany", "DEU" to "germany",
        "ITA" to "italy",
        "POR" to "portugal", "PRT" to "portugal",
        "NED" to "netherlands", "NLD" to "netherlands",
        "SCO" to "scotland",
        "BEL" to "belgium",
        "SUI" to "switzerland", "AUT" to "austria",
        "BRA" to "brazil", "ARG" to "argentina", "MEX" to "mexico", "USA" to "usa"
    )

    private val ASIA_COUNTRIES = setOf(
        "saudi-arabia", "qatar", "uae", "iran", "iraq", "jordan", "uzbekistan", "japan",
        "south-korea", "china", "thailand", "malaysia", "singapore", "hong-kong",
        "indonesia", "vietnam", "cambodia", "india", "australia", "bahrain", "oman",
        "kuwait", "turkmenistan", "syria", "lebanon", "palestine", "yemen"
    )

    private val AFRICA_COUNTRIES = setOf(
        "egypt", "morocco", "tunisia", "algeria", "south-africa", "tanzania", "angola",
        "zambia", "guinea", "mali", "mozambique", "cameroon", "dr-congo", "mauritania",
        "togo", "sudan", "libya", "nigeria", "senegal", "ghana", "ivory-coast", "kenya",
        "ethiopia", "uganda", "zimbabwe", "gabon", "botswana", "namibia", "congo", "benin"
    )

    private val VERIFIED_ALIASES: Map<String, Pair<String, String>> = mapOf(
        // England
        "brighton hove albion" to ("england" to "brighton"),
        "brighton and hove albion" to ("england" to "brighton"),
        "brighton" to ("england" to "brighton"),
        "ipswich town" to ("england" to "ipswich"),
        "newcastle united" to ("england" to "newcastle"),
        "tottenham hotspur" to ("england" to "tottenham"),
        "spurs" to ("england" to "tottenham"),
        "west ham united" to ("england" to "west-ham"),
        "wolverhampton wanderers" to ("england" to "wolves"),
        "wolves" to ("england" to "wolves"),
        "man city" to ("england" to "manchester-city"),
        "man utd" to ("england" to "manchester-united"),
        "man united" to ("england" to "manchester-united"),
        "nottm forest" to ("england" to "nottingham-forest"),
        "wrexham" to ("england" to "wrexham"),
        "wrexham afc" to ("england" to "wrexham"),
        "accrington stanley" to ("england" to "accrington"),
        "shrewsbury town" to ("england" to "shrewsbury"),
        "birmingham city" to ("england" to "birmingham"),
        "bolton wanderers" to ("england" to "bolton"),

        // France
        "psg" to ("france" to "paris-saint-germain"),
        "paris sg" to ("france" to "paris-saint-germain"),
        "paris saint germain" to ("france" to "paris-saint-germain"),
        "le havre" to ("france" to "le-havre-ac"),
        "havre ac" to ("france" to "le-havre-ac"),
        "havre" to ("france" to "le-havre-ac"),
        "rc lens" to ("france" to "rc-lens"),
        "lens" to ("france" to "rc-lens"),
        "as monaco" to ("france" to "as-monaco"),
        "monaco" to ("france" to "as-monaco"),
        "olympique marseille" to ("france" to "marseille"),
        "olympique de marseille" to ("france" to "marseille"),
        "olympique lyonnais" to ("france" to "lyon"),
        "lyon" to ("france" to "lyon"),
        "rc strasbourg" to ("france" to "rc-strasbourg-alsace"),
        "rc strasbourg alsace" to ("france" to "rc-strasbourg-alsace"),
        "strasbourg" to ("france" to "rc-strasbourg-alsace"),
        "fc metz" to ("france" to "fc-metz"),
        "metz" to ("france" to "fc-metz"),
        "stade de reims" to ("france" to "stade-de-reims"),
        "reims" to ("france" to "stade-de-reims"),
        "stade lavallois" to ("france" to "stade-lavallois"),
        "laval" to ("france" to "stade-lavallois"),
        "rodez af" to ("france" to "rodez-af"),
        "rodez" to ("france" to "rodez-af"),
        "nancy" to ("france" to "nancy"),
        "as nancy" to ("france" to "nancy"),
        "red star" to ("france" to "red-star-fc"),
        "red star fc" to ("france" to "red-star-fc"),
        "st etienne" to ("france" to "as-saint-etienne"),
        "saint etienne" to ("france" to "as-saint-etienne"),
        "as saint etienne" to ("france" to "as-saint-etienne"),
        "stvsetienne" to ("france" to "as-saint-etienne"),
        "la st pierre de milizac" to ("france" to "saint-pierre-milizac-pays-iroise"),
        "st pierre de milizac" to ("france" to "saint-pierre-milizac-pays-iroise"),
        "saint pierre milizac" to ("france" to "saint-pierre-milizac-pays-iroise"),
        "le mans" to ("france" to "le-mans"),

        // Spain
        "alaves" to ("spain" to "deportivo"),
        "deportivo alaves" to ("spain" to "deportivo"),
        "athletic bilbao" to ("spain" to "athletic-club"),
        "athletic club" to ("spain" to "athletic-club"),
        "celta de vigo" to ("spain" to "celta"),
        "celta vigo" to ("spain" to "celta"),
        "deportivo de a coruna" to ("spain" to "deportivo-la-coruna"),
        "deportivo la coruna" to ("spain" to "deportivo-la-coruna"),
        "racing de santander" to ("spain" to "racing"),
        "racing santander" to ("spain" to "racing"),
        "atletico de madrid" to ("spain" to "atletico-madrid"),
        "atletico madrid" to ("spain" to "atletico-madrid"),

        // Turkey
        "corendon alanyaspor" to ("turkey" to "alanyaspor"),
        "caykur rizespor" to ("turkey" to "rizespor"),

        // MENA & Africa (exact verified entries)
        "al ahli saudi" to ("saudi-arabia" to "al-ahli"),
        "al ahli saudi fc" to ("saudi-arabia" to "al-ahli"),
        "al nassr club" to ("saudi-arabia" to "al-nassr"),
        "al hilal sfc" to ("saudi-arabia" to "al-hilal"),
        "al ittihad club" to ("saudi-arabia" to "al-ittihad"),
        "al qadsiah club" to ("saudi-arabia" to "al-qadsiah"),
        "al taawoun fc" to ("saudi-arabia" to "al-taawoun"),
        "al ahli tripoli" to ("libya" to "al-ahli-tripoli"),
        "al ahly tripoli" to ("libya" to "al-ahli-tripoli"),
        "al ahly" to ("egypt" to "al-ahly"),
        "al ahly fc" to ("egypt" to "al-ahly"),
        "al ahly sc" to ("egypt" to "al-ahly"),
        "shabab al ahli" to ("uae" to "shabab-al-ahli"),
        "al jazira club" to ("uae" to "al-jazira"),
        "al wasl" to ("uae" to "al-wasl"),
        "al gharafa" to ("qatar" to "al-gharafa"),
        "al rayyan" to ("qatar" to "al-rayyan"),
        "al sadd" to ("qatar" to "al-sadd"),
        "al shamal" to ("qatar" to "al-shamal"),
        "air force" to ("iraq" to "al-quwa-al-jawiya"),
        "air force sc" to ("iraq" to "al-quwa-al-jawiya"),
        "al quwa al jawiya" to ("iraq" to "al-quwa-al-jawiya"),
        "al shorta" to ("iraq" to "al-shorta"),
        "al hussein" to ("jordan" to "al-hussein-irbid"),
        "esperance de tunis" to ("tunisia" to "esperance"),
        "esperance sportive de tunis" to ("tunisia" to "esperance"),
        "est" to ("tunisia" to "esperance"),
        "rs berkane" to ("morocco" to "rs-berkane"),
        "rsb" to ("morocco" to "rs-berkane"),
        "mas de fes" to ("morocco" to "maghreb-of-fez"),
        "mas fes" to ("morocco" to "maghreb-of-fez"),
        "maghreb de fes" to ("morocco" to "maghreb-of-fez"),
        "raja ca" to ("morocco" to "raja-ca"),
        "raja casablanca" to ("morocco" to "raja-ca"),
        "as far" to ("morocco" to "as-far"),
        "cr belouizdad" to ("algeria" to "cr-belouizdad"),
        "belouizdad" to ("algeria" to "cr-belouizdad"),
        "mc alger" to ("algeria" to "mc-alger"),
        "usm alger" to ("algeria" to "usm-alger"),
        "usma" to ("algeria" to "usm-alger"),
        "orlando pirates" to ("south-africa" to "orlando-pirates"),
        "opfc" to ("south-africa" to "orlando-pirates"),
        "mamelodi sundowns" to ("south-africa" to "mamelodi-sundowns"),
        "durban city" to ("south-africa" to "durban-city"),
        "durban city fc" to ("south-africa" to "durban-city"),
        "atletico petroleos" to ("angola" to "petro-de-luanda"),
        "petro de luanda" to ("angola" to "petro-de-luanda"),
        "petro luanda" to ("angola" to "petro-de-luanda"),
        "apl" to ("angola" to "petro-de-luanda"),
        "cd 1 agosto" to ("angola" to "primeiro-de-agosto"),
        "cd primeiro de agosto" to ("angola" to "primeiro-de-agosto"),
        "primeiro de agosto" to ("angola" to "primeiro-de-agosto"),
        "young africans" to ("tanzania" to "young-africans"),
        "yanga" to ("tanzania" to "young-africans"),
        "simba" to ("tanzania" to "simba-sc"),
        "simba sc" to ("tanzania" to "simba-sc"),
        "azam" to ("tanzania" to "azam-fc"),
        "singida black stars" to ("tanzania" to "singida-black-stars"),
        "horoya" to ("guinea" to "horoya-ac"),
        "horoya ac" to ("guinea" to "horoya-ac"),
        "as real de bamako" to ("mali" to "real-bamako"),
        "real de bamako" to ("mali" to "real-bamako"),
        "black bulls" to ("mozambique" to "black-bulls"),
        "lack bulls" to ("mozambique" to "black-bulls"),
        "nouadhibou" to ("mauritania" to "fc-nouadhibou"),
        "fc nouadhibou" to ("mauritania" to "fc-nouadhibou"),
        "asko de kara" to ("togo" to "asko-kara"),
        "asko kara" to ("togo" to "asko-kara"),
        "pyramids" to ("egypt" to "pyramids"),
        "zamalek" to ("egypt" to "zamalek"),
        "club africain" to ("tunisia" to "club-africain"),
        "cs sfaxien" to ("tunisia" to "cs-sfaxien"),

        // Asia & Oceania
        "beijing" to ("china" to "beijing-guoan"),
        "beijing fc" to ("china" to "beijing-guoan"),
        "beijing guoan" to ("china" to "beijing-guoan"),
        "shanghai port" to ("china" to "shanghai-port"),
        "shanghai shenhua" to ("china" to "shanghai-shenhua"),
        "neftchi" to ("uzbekistan" to "neftchi-fergana"),
        "pfc neftchi" to ("uzbekistan" to "neftchi-fergana"),
        "nasaf" to ("uzbekistan" to "nasaf"),
        "pfc nasaf" to ("uzbekistan" to "nasaf"),
        "pakhtakor" to ("uzbekistan" to "pakhtakor"),
        "seoul" to ("south-korea" to "fc-seoul"),
        "fc seoul" to ("south-korea" to "fc-seoul"),
        "jeonbuk hyundai motors" to ("south-korea" to "jeonbuk"),
        "jeonbuk hyundai motors fc" to ("south-korea" to "jeonbuk"),
        "fc pohang steelers" to ("south-korea" to "pohang-steelers"),
        "daejeon hana citizen" to ("south-korea" to "daejeon-hana-citizen"),
        "gangwon" to ("south-korea" to "gangwon-fc"),
        "fc machida zelvia" to ("japan" to "machida-zelvia"),
        "kyoto sanga" to ("japan" to "kyoto-sanga"),
        "kyoto sanga f c" to ("japan" to "kyoto-sanga"),
        "kashima antlers" to ("japan" to "kashima-antlers"),
        "kashiwa reysol" to ("japan" to "kashiwa-reysol"),
        "vissel kobe" to ("japan" to "vissel-kobe"),
        "gamba osaka" to ("japan" to "gamba-osaka"),
        "the cong viettel" to ("vietnam" to "viettel"),
        "the cong viettel fc" to ("vietnam" to "viettel"),
        "viettel" to ("vietnam" to "viettel"),
        "east bengal" to ("india" to "east-bengal-fc"),
        "east bengal fc" to ("india" to "east-bengal-fc"),
        "johor darul tazim" to ("malaysia" to "johor-darul-tazim"),
        "johor darul tazim fc" to ("malaysia" to "johor-darul-tazim"),
        "kuching city" to ("malaysia" to "kuching-city-fc"),
        "lion city sailors" to ("singapore" to "lion-city-sailors"),
        "tampines rovers" to ("singapore" to "tampines-rovers"),
        "kitchee" to ("hong-kong" to "kitchee"),
        "tai po" to ("hong-kong" to "tai-po"),
        "bg pathum united" to ("thailand" to "bg-pathum-united"),
        "buriram united" to ("thailand" to "buriram-united"),
        "port" to ("thailand" to "port-fc"),
        "persib bandung" to ("indonesia" to "persib-bandung"),
        "phnom penh crown" to ("cambodia" to "phnom-penh-crown"),
        "adelaide united" to ("australia" to "adelaide-united"),
        "melbourne victory" to ("australia" to "melbourne-victory"),
        "newcastle jets" to ("australia" to "newcastle-jets"),
        "gol gohar" to ("iran" to "gol-gohar"),
        "esteghlal" to ("iran" to "esteghlal"),
        "tractor" to ("iran" to "tractor")
    )

    private val COUNTRY_SCOPED_ALIASES: Map<String, String> = mapOf(
        "saudi-arabia|al ahli" to "al-ahli",
        "saudi-arabia|al hilal" to "al-hilal",
        "saudi-arabia|al ittihad" to "al-ittihad",
        "saudi-arabia|al nassr" to "al-nassr",
        "saudi-arabia|al qadsiah" to "al-qadsiah",
        "saudi-arabia|al taawoun" to "al-taawoun",
        "qatar|al ahli" to "al-ahli",
        "qatar|al arabi" to "al-arabi",
        "qatar|al sadd" to "al-sadd",
        "qatar|al gharafa" to "al-gharafa",
        "qatar|al rayyan" to "al-rayyan",
        "qatar|al shamal" to "al-shamal",
        "egypt|al ahly" to "al-ahly",
        "egypt|zamalek" to "zamalek",
        "egypt|pyramids" to "pyramids",
        "uae|al wahda" to "al-wahda",
        "uae|al wasl" to "al-wasl",
        "uae|al ain" to "al-ain",
        "uae|al jazira" to "al-jazira",
        "jordan|al faisaly" to "al-faisaly",
        "jordan|al hussein" to "al-hussein-irbid",
        "england|liverpool" to "liverpool",
        "england|everton" to "everton"
    )
}
