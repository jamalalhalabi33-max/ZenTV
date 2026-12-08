package com.example.data.matches

import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves free, permanent transparent PNG team crests for Arabic & Latin football team names.
 *
 * Resolution chain (ordered from fastest/richest to fallback):
 * 1. In-memory validated cache (`logoCache`).
 * 2. Official ESPN Global Soccer Scoreboard (`dates=YYYYMMDD`) fetched once per date —
 *    provides transparent 500px PNG team crests + canonical match scores in one call.
 * 3. Built-in 180+ Arabic/Latin club & national team mapping -> verified ESPN transparent PNG CDN.
 * 4. ESPN public Team Search JSON endpoint -> PNG crest URL.
 * 5. TheSportsDB public free API (`searchteams.php`) -> PNG badge URL.
 */
object FootballTeamLogoResolver {

    data class ScoreboardFixture(
        val homeNormalized: String,
        val awayNormalized: String,
        val homeLogo: String,
        val awayLogo: String,
        val homeScore: String?,
        val awayScore: String?,
        val isCompleted: Boolean,
        val isLive: Boolean
    )

    private const val ESPN_CDN_BASE = "https://a.espncdn.com/i/teamlogos/soccer/500/"
    private const val SCOREBOARD_CACHE_TTL_MS = 10L * 60_000L

    private val logoCache = ConcurrentHashMap<String, String>()
    private val notFoundCache = ConcurrentHashMap<String, Long>()

    @Volatile
    private var cachedScoreboardDate: String = ""

    @Volatile
    private var cachedScoreboardAtMs: Long = 0L

    @Volatile
    private var cachedScoreboardFixtures: List<ScoreboardFixture> = emptyList()

    private val espnDateFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyyMMdd", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
    }

    private val DIACRITICS_AND_PUNCT_REGEX =
        Regex("""[\u064B-\u065F\u0670\u0640\p{Punct}]""")
    private val MULTISPACE_REGEX = Regex("""\s+""")
    private val CLUB_PREFIX_REGEX = Regex("""^(?:نادي|فريق|منتخب|المنتخب)\s+""")

    fun clearCachesForTest() {
        logoCache.clear()
        notFoundCache.clear()
        cachedScoreboardDate = ""
        cachedScoreboardAtMs = 0L
        cachedScoreboardFixtures = emptyList()
    }

    fun normalizeTeamName(raw: String): String {
        if (raw.isBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw.lowercase(Locale.US)) {
            when (ch) {
                'أ', 'إ', 'آ', 'ٱ' -> sb.append('ا')
                'ى' -> sb.append('ي')
                'ة' -> sb.append('ه')
                'ؤ' -> sb.append('و')
                'ئ' -> sb.append('ي')
                'ـ' -> Unit
                in '\u064B'..'\u065F', '\u0670' -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
            .replace(DIACRITICS_AND_PUNCT_REGEX, " ")
            .replace(MULTISPACE_REGEX, " ")
            .trim()
            .replace(CLUB_PREFIX_REGEX, "")
            .trim()
    }

    fun stripArabicDefiniteArticle(normalized: String): String {
        return normalized.split(' ')
            .joinToString(" ") { token ->
                if (token.length > 3 && token.startsWith("ال")) token.substring(2) else token
            }
            .trim()
    }

    private val SAFE_NATIONALITY_SUFFIX_REGEX =
        Regex("""\s+(?:الانجليزي|الاسباني|الالماني|الايطالي|الفرنسي|البرتغالي|الهولندي|التركي|الاسكتلندي|البلجيكي|الروسي|اليوناني|fc|sc|cf|ac)$""")

    /**
     * Looks up a verified transparent PNG URL from the built-in Arabic/English club & national
     * team table without performing network I/O. Avoids unsafe substring collisions (e.g.
     * "الأهلي السعودي" vs "الأهلي" or "إنتر ميامي" vs "إنتر").
     */
    fun lookupBuiltInPngUrl(rawTeamName: String): String? {
        val norm = normalizeTeamName(rawTeamName)
        if (norm.isEmpty()) return null
        val noAl = stripArabicDefiniteArticle(norm)

        BUILT_IN_ESPN_IDS[norm]?.let { return "${ESPN_CDN_BASE}$it.png" }
        BUILT_IN_ESPN_IDS[noAl]?.let { return "${ESPN_CDN_BASE}$it.png" }

        // Only retry after removing non-disambiguating nationality/suffix descriptors
        // (e.g., "مانشستر يونايتد الإنجليزي" -> "مانشستر يونايتد") or leading "fc/sc ".
        val trimmedSuffix = norm
            .replace(SAFE_NATIONALITY_SUFFIX_REGEX, "")
            .replace(Regex("""^(?:fc|sc|cf|ac)\s+"""), "")
            .trim()
        if (trimmedSuffix.isNotEmpty() && trimmedSuffix != norm) {
            BUILT_IN_ESPN_IDS[trimmedSuffix]?.let { return "${ESPN_CDN_BASE}$it.png" }
            val trimmedNoAl = stripArabicDefiniteArticle(trimmedSuffix)
            BUILT_IN_ESPN_IDS[trimmedNoAl]?.let { return "${ESPN_CDN_BASE}$it.png" }
        }
        return null
    }

    /**
     * Translates common Arabic team names into English query terms for ESPN Search & TheSportsDB
     * so teams not in the built-in CDN table still get accurate PNG badges via public APIs.
     */
    fun toSearchQuery(rawTeamName: String): String {
        val norm = normalizeTeamName(rawTeamName)
        val noAl = stripArabicDefiniteArticle(norm)
        ARABIC_TO_ENGLISH_QUERY[norm]?.let { return it }
        ARABIC_TO_ENGLISH_QUERY[noAl]?.let { return it }

        // Replace any known Arabic words within composite names (e.g., "أولمبيك ليون" -> "Olympique Lyon")
        var translated = norm
        for ((ar, en) in ARABIC_WORD_HINTS) {
            if (translated.contains(ar)) {
                translated = translated.replace(ar, en)
            }
        }
        return translated.replace(MULTISPACE_REGEX, " ").trim()
    }

    fun getTodayScoreboard(
        client: OkHttpClient,
        nowMs: Long = System.currentTimeMillis()
    ): List<ScoreboardFixture> {
        val dateStr = espnDateFmt.get()?.format(Date(nowMs)).orEmpty()
        if (dateStr.isEmpty()) return emptyList()

        val prev = cachedScoreboardFixtures
        if (dateStr == cachedScoreboardDate &&
            prev.isNotEmpty() &&
            nowMs - cachedScoreboardAtMs < SCOREBOARD_CACHE_TTL_MS
        ) {
            return prev
        }

        val url = "https://site.api.espn.com/apis/site/v2/sports/soccer/all/scoreboard?dates=$dateStr"
        val body = fetchJsonSafe(client, url) ?: return prev
        val parsed = parseEspnScoreboardJson(body)
        if (parsed.isNotEmpty()) {
            cachedScoreboardDate = dateStr
            cachedScoreboardAtMs = nowMs
            cachedScoreboardFixtures = parsed
            return parsed
        }
        return prev
    }

    internal fun parseEspnScoreboardJson(jsonText: String): List<ScoreboardFixture> {
        val out = ArrayList<ScoreboardFixture>()
        runCatching {
            val root = JSONObject(jsonText)
            val events = root.optJSONArray("events") ?: return out
            for (i in 0 until events.length()) {
                val ev = events.optJSONObject(i) ?: continue
                val comps = ev.optJSONArray("competitions") ?: continue
                val comp = comps.optJSONObject(0) ?: continue
                val competitors = comp.optJSONArray("competitors") ?: continue
                if (competitors.length() < 2) continue

                var homeObj: JSONObject? = null
                var awayObj: JSONObject? = null
                for (c in 0 until competitors.length()) {
                    val obj = competitors.optJSONObject(c) ?: continue
                    val side = obj.optString("homeAway")
                    if (side.equals("home", ignoreCase = true)) homeObj = obj
                    else if (side.equals("away", ignoreCase = true)) awayObj = obj
                }
                if (homeObj == null) homeObj = competitors.optJSONObject(0)
                if (awayObj == null) awayObj = competitors.optJSONObject(1)
                if (homeObj == null || awayObj == null) continue

                val hTeam = homeObj.optJSONObject("team")
                val aTeam = awayObj.optJSONObject("team")
                val hName = hTeam?.optString("displayName").orEmpty().ifBlank { hTeam?.optString("shortDisplayName").orEmpty() }
                val aName = aTeam?.optString("displayName").orEmpty().ifBlank { aTeam?.optString("shortDisplayName").orEmpty() }
                val hLogo = sanitizeLogoUrl(hTeam?.optString("logo").orEmpty())
                val aLogo = sanitizeLogoUrl(aTeam?.optString("logo").orEmpty())

                val hNorm = normalizeTeamName(hName)
                val aNorm = normalizeTeamName(aName)
                if (hNorm.isNotEmpty() && hLogo.isNotEmpty()) {
                    logoCache.putIfAbsent(hNorm, hLogo)
                }
                if (aNorm.isNotEmpty() && aLogo.isNotEmpty()) {
                    logoCache.putIfAbsent(aNorm, aLogo)
                }

                val statusObj = comp.optJSONObject("status")?.optJSONObject("type")
                val state = statusObj?.optString("state").orEmpty().lowercase(Locale.US)
                val completed = statusObj?.optBoolean("completed", false) == true || state == "post"
                val live = state == "in"
                val hScore = homeObj.optString("score").trim().takeIf { it.isNotEmpty() && (live || completed) }
                val aScore = awayObj.optString("score").trim().takeIf { it.isNotEmpty() && (live || completed) }

                out.add(
                    ScoreboardFixture(
                        homeNormalized = hNorm,
                        awayNormalized = aNorm,
                        homeLogo = hLogo,
                        awayLogo = aLogo,
                        homeScore = hScore,
                        awayScore = aScore,
                        isCompleted = completed,
                        isLive = live
                    )
                )
            }
        }
        return out
    }

    fun matchScoreboardFixture(
        homeRaw: String,
        awayRaw: String,
        scoreboard: List<ScoreboardFixture>
    ): ScoreboardFixture? {
        if (scoreboard.isEmpty() || homeRaw.isBlank() || awayRaw.isBlank()) return null
        val hQuery = normalizeTeamName(toSearchQuery(homeRaw))
        val aQuery = normalizeTeamName(toSearchQuery(awayRaw))
        if (hQuery.isEmpty() || aQuery.isEmpty()) return null

        for (fx in scoreboard) {
            val directMatch = namesRoughlyMatch(hQuery, fx.homeNormalized) &&
                namesRoughlyMatch(aQuery, fx.awayNormalized)
            if (directMatch) return fx

            val swappedMatch = namesRoughlyMatch(hQuery, fx.awayNormalized) &&
                namesRoughlyMatch(aQuery, fx.homeNormalized)
            if (swappedMatch) {
                return ScoreboardFixture(
                    homeNormalized = fx.awayNormalized,
                    awayNormalized = fx.homeNormalized,
                    homeLogo = fx.awayLogo,
                    awayLogo = fx.homeLogo,
                    homeScore = fx.awayScore,
                    awayScore = fx.homeScore,
                    isCompleted = fx.isCompleted,
                    isLive = fx.isLive
                )
            }
        }
        return null
    }

    fun resolveLogoUrl(
        client: OkHttpClient,
        rawTeamName: String,
        scoreboard: List<ScoreboardFixture> = emptyList()
    ): String {
        if (rawTeamName.isBlank()) return ""
        val norm = normalizeTeamName(rawTeamName)
        if (norm.isEmpty()) return ""

        logoCache[norm]?.let { return it }

        // Fast offline built-in ESPN transparent 500px PNG lookup
        lookupBuiltInPngUrl(rawTeamName)?.let { url ->
            logoCache[norm] = url
            return url
        }

        val queryEn = normalizeTeamName(toSearchQuery(rawTeamName))
        if (queryEn.isNotEmpty()) {
            logoCache[queryEn]?.let {
                logoCache[norm] = it
                return it
            }
            for (fx in scoreboard) {
                if (namesRoughlyMatch(queryEn, fx.homeNormalized) && fx.homeLogo.isNotEmpty()) {
                    logoCache[norm] = fx.homeLogo
                    return fx.homeLogo
                }
                if (namesRoughlyMatch(queryEn, fx.awayNormalized) && fx.awayLogo.isNotEmpty()) {
                    logoCache[norm] = fx.awayLogo
                    return fx.awayLogo
                }
            }
        }

        val lastMiss = notFoundCache[norm] ?: 0L
        if (System.currentTimeMillis() - lastMiss < 120_000L) {
            return ""
        }

        val searchTerm = toSearchQuery(rawTeamName).ifBlank { rawTeamName }.trim()
        val espnFound = queryEspnSearchLogo(client, searchTerm)
        if (espnFound.isNotEmpty()) {
            logoCache[norm] = espnFound
            return espnFound
        }

        val sportsDbFound = queryTheSportsDbLogo(client, searchTerm)
        if (sportsDbFound.isNotEmpty()) {
            logoCache[norm] = sportsDbFound
            return sportsDbFound
        }

        notFoundCache[norm] = System.currentTimeMillis()
        return ""
    }

    private fun queryEspnSearchLogo(client: OkHttpClient, query: String): String {
        val encoded = Uri.encode(query)
        val url = "https://site.web.api.espn.com/apis/common/v3/search?query=$encoded&limit=5&type=team&sport=soccer"
        val json = fetchJsonSafe(client, url) ?: return ""
        return runCatching {
            val root = JSONObject(json)
            val items = root.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val teamId = item.optString("id").trim()
                val rawLogos = item.optJSONArray("logos")
                val logoFromArray = if (rawLogos != null && rawLogos.length() > 0) {
                    rawLogos.optJSONObject(0)?.optString("href").orEmpty()
                } else ""
                val logoDirect = item.optString("logo").trim()
                val candidate = sanitizeLogoUrl(
                    when {
                        logoFromArray.isNotBlank() -> logoFromArray
                        logoDirect.isNotBlank() -> logoDirect
                        teamId.all { it.isDigit() } && teamId.isNotEmpty() -> "${ESPN_CDN_BASE}$teamId.png"
                        else -> ""
                    }
                )
                if (candidate.isNotEmpty()) return@runCatching candidate
            }
            ""
        }.getOrDefault("")
    }

    private fun queryTheSportsDbLogo(client: OkHttpClient, query: String): String {
        val encoded = Uri.encode(query)
        val url = "https://www.thesportsdb.com/api/v1/json/3/searchteams.php?t=$encoded"
        val json = fetchJsonSafe(client, url) ?: return ""
        return runCatching {
            val root = JSONObject(json)
            val teams = root.optJSONArray("teams") ?: return@runCatching ""
            for (i in 0 until teams.length()) {
                val obj = teams.optJSONObject(i) ?: continue
                val sport = obj.optString("strSport")
                if (sport.isNotBlank() && !sport.equals("Soccer", ignoreCase = true)) continue
                val badge = sanitizeLogoUrl(obj.optString("strBadge").ifBlank { obj.optString("strTeamBadge") })
                if (badge.isNotEmpty()) return@runCatching badge
            }
            ""
        }.getOrDefault("")
    }

    private fun fetchJsonSafe(client: OkHttpClient, url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", MatchRepository.DEFAULT_USER_AGENT)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()
            }
        }.getOrNull()
    }

    internal fun sanitizeLogoUrl(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        val normalized = when {
            clean.startsWith("//") -> "https:$clean"
            clean.startsWith("http://", ignoreCase = true) ->
                if (clean.contains("espncdn.com") || clean.contains("thesportsdb.com")) {
                    "https://" + clean.substring(7)
                } else clean
            clean.startsWith("https://", ignoreCase = true) -> clean
            else -> ""
        }
        if (normalized.isEmpty()) return ""
        val lower = normalized.lowercase(Locale.US)
        if (lower.endsWith(".svg") ||
            lower.contains("no-club") ||
            lower.contains("no_club") ||
            lower.contains("noclub") ||
            lower.contains("placeholder") ||
            lower.contains("default-team") ||
            lower.contains("default_team") ||
            lower.contains("/missing")
        ) {
            return ""
        }
        return normalized
    }

    private val GENERIC_MATCH_TOKENS = setOf(
        "city", "united", "real", "club", "fc", "cf", "sc", "al", "el", "sporting",
        "de", "athletic", "town", "san", "saint", "ac", "as", "fk", "bk", "sk", "afc", "cd",
        "inter", "ahli", "ahly"
    )

    private fun namesRoughlyMatch(queryNorm: String, candidateNorm: String): Boolean {
        if (queryNorm.isEmpty() || candidateNorm.isEmpty()) return false
        if (queryNorm == candidateNorm) return true
        val qTokens = queryNorm.split(' ').filter { it.length >= 2 }
        val cTokens = candidateNorm.split(' ').filter { it.length >= 2 }
        if (qTokens.isEmpty() || cTokens.isEmpty()) return false

        // Single-word vs multi-word: allow only if the shared word is a specific, unambiguous token
        if (qTokens.size == 1 && cTokens.size > 1) {
            val single = qTokens[0]
            if (single in GENERIC_MATCH_TOKENS) return false
            return cTokens.contains(single) && cTokens.size <= 3
        }
        if (cTokens.size == 1 && qTokens.size > 1) {
            val single = cTokens[0]
            if (single in GENERIC_MATCH_TOKENS) return false
            return qTokens.contains(single) && qTokens.size <= 3
        }

        val qSet = qTokens.toSet()
        val cSet = cTokens.toSet()
        val qSpecific = qSet - GENERIC_MATCH_TOKENS
        val cSpecific = cSet - GENERIC_MATCH_TOKENS
        if (qSpecific.isNotEmpty() && cSpecific.isNotEmpty()) {
            val specificOverlap = qSpecific.intersect(cSpecific).size
            return specificOverlap >= 1 &&
                specificOverlap == minOf(qSpecific.size, cSpecific.size)
        }
        val overlap = qSet.intersect(cSet).size
        return overlap >= 2 && overlap == minOf(qSet.size, cSet.size)
    }

    /**
     * Built-in verified ESPN soccer team IDs (`https://a.espncdn.com/i/teamlogos/soccer/500/<id>.png`)
     * indexed by normalized Arabic AND English names so major clubs & national teams resolve
     * transparently in 0ms without hitting external rate limits.
     */
    private val BUILT_IN_ESPN_IDS: Map<String, String> = buildMap {
        fun addTeam(espnId: String, vararg names: String) {
            for (n in names) {
                val norm = normalizeTeamName(n)
                if (norm.isNotEmpty()) put(norm, espnId)
                val noAl = stripArabicDefiniteArticle(norm)
                if (noAl.isNotEmpty()) putIfAbsent(noAl, espnId)
            }
        }

        // Premier League
        addTeam("359", "أرسنال", "ارسنال", "arsenal")
        addTeam("362", "أستون فيلا", "استون فيلا", "aston villa")
        addTeam("349", "بورنموث", "bournemouth")
        addTeam("337", "برينتفورد", "brentford")
        addTeam("331", "برايتون", "brighton", "brighton hove albion")
        addTeam("363", "تشيلسي", "chelsea")
        addTeam("384", "كريستال بالاس", "crystal palace")
        addTeam("368", "إيفرتون", "ايفرتون", "everton")
        addTeam("370", "فولهام", "fulham")
        addTeam("364", "ليفربول", "liverpool")
        addTeam("382", "مانشستر سيتي", "مان سيتي", "manchester city", "man city")
        addTeam("360", "مانشستر يونايتد", "مان يونايتد", "manchester united", "man united")
        addTeam("361", "نيوكاسل يونايتد", "نيوكاسل", "newcastle", "newcastle united")
        addTeam("393", "نوتينغهام فورست", "نوتنغهام فورست", "nottingham forest")
        addTeam("367", "توتنهام", "توتنهام هوتسبير", "tottenham", "tottenham hotspur")
        addTeam("371", "وست هام", "وست هام يونايتد", "west ham", "west ham united")
        addTeam("380", "وولفرهامبتون", "ولفرهامبتون", "wolves", "wolverhampton")
        addTeam("373", "إيبسويتش تاون", "ipswich")
        addTeam("375", "ليستر سيتي", "leicester", "leicester city")
        addTeam("376", "ساوثهامبتون", "southampton")
        addTeam("357", "ليدز يونايتد", "ليدز", "leeds", "leeds united")
        addTeam("366", "سندرلاند", "sunderland")
        addTeam("379", "بيرنلي", "burnley")

        // La Liga
        addTeam("86", "ريال مدريد", "real madrid")
        addTeam("83", "برشلونة", "برشلونه", "barcelona", "fc barcelona")
        addTeam("1068", "أتلتيكو مدريد", "أتليتكو مدريد", "اتلتيكو مدريد", "اتليتكو مدريد", "atletico madrid")
        addTeam("93", "أتلتيك بلباو", "اتلتيك بلباو", "athletic club", "athletic bilbao")
        addTeam("92", "ريال سوسيداد", "real sociedad")
        addTeam("244", "ريال بيتيس", "بيتيس", "real betis", "betis")
        addTeam("102", "فياريال", "villarreal")
        addTeam("94", "فالنسيا", "valencia")
        addTeam("243", "إشبيلية", "اشبيلية", "sevilla")
        addTeam("9812", "جيرونا", "girona")
        addTeam("85", "سيلتا فيغو", "سيلتا فيجو", "celta vigo")
        addTeam("97", "أوساسونا", "اوساسونا", "osasuna")
        addTeam("84", "مايوركا", "ريال مايوركا", "mallorca")
        addTeam("101", "رايو فاليكانو", "rayo vallecano")
        addTeam("2922", "خيتافي", "getafe")
        addTeam("88", "إسبانيول", "اسبانيول", "espanyol")
        addTeam("96", "ألافيس", "ديبورتيفو ألافيس", "alaves")
        addTeam("95", "ليغانيس", "ليجانيس", "leganes")
        addTeam("98", "لاس بالماس", "las palmas")
        addTeam("89", "بلد الوليد", "ريال بلد الوليد", "valladolid")

        // Serie A
        addTeam("110", "إنتر ميلان", "انتر ميلان", "إنتر", "انتر", "inter", "inter milan", "internazionale")
        addTeam("103", "ميلان", "إي سي ميلان", "اي سي ميلان", "الميلان", "ac milan", "milan")
        addTeam("111", "يوفنتوس", "يوفي", "juventus")
        addTeam("114", "نابولي", "napoli")
        addTeam("104", "روما", "إي إس روما", "as roma", "roma")
        addTeam("112", "لاتسيو", "lazio")
        addTeam("105", "أتالانتا", "اتالانتا", "atalanta")
        addTeam("109", "فيورنتينا", "fiorentina")
        addTeam("107", "بولونيا", "bologna")
        addTeam("239", "تورينو", "torino")
        addTeam("118", "أودينيزي", "اودينيزي", "udinese")
        addTeam("2572", "كومو", "como")
        addTeam("2925", "كالياري", "cagliari")
        addTeam("115", "بارما", "parma")
        addTeam("2574", "مونزا", "monza")
        addTeam("3263", "جنوى", "genoa")

        // Bundesliga
        addTeam("132", "بايرن ميونخ", "بايرن ميونيخ", "البايرن", "bayern munich", "bayern munchen")
        addTeam("124", "بروسيا دورتموند", "بوروسيا دورتموند", "دورتموند", "borussia dortmund", "dortmund")
        addTeam("131", "باير ليفركوزن", "بايرن ليفركوزن", "ليفركوزن", "bayer leverkusen", "leverkusen")
        addTeam("11420", "لايبزيغ", "ار بي لايبزيج", "لايبزيج", "rb leipzig", "leipzig")
        addTeam("134", "شتوتغارت", "شتوتجارت", "stuttgart", "vfb stuttgart")
        addTeam("125", "آينتراخت فرانكفورت", "اينتراخت فرانكفورت", "فرانكفورت", "eintracht frankfurt")
        addTeam("138", "فولفسبورغ", "فولفسبورج", "wolfsburg")
        addTeam("126", "فرايبورغ", "فرايبورج", "freiburg")
        addTeam("268", "بوروسيا مونشنغلادباخ", "مونشنغلادباخ", "monchengladbach")
        addTeam("7911", "هوفنهايم", "hoffenheim")
        addTeam("137", "فيردر بريمن", "بريمن", "werder bremen")
        addTeam("598", "يونيون برلين", "أونيون برلين", "union berlin")

        // Ligue 1
        addTeam("160", "باريس سان جيرمان", "باريس سانجيرمان", "باريس", "paris saint germain", "psg")
        addTeam("176", "مارسيليا", "أولمبيك مارسيليا", "اولمبيك مارسيليا", "marseille")
        addTeam("174", "موناكو", "monaco", "as monaco")
        addTeam("167", "ليون", "أولمبيك ليون", "اولمبيك ليون", "lyon", "olympique lyonnais")
        addTeam("166", "ليل", "lille")
        addTeam("2502", "نيس", "nice")
        addTeam("169", "رين", "ستاد رين", "rennes")
        addTeam("175", "لانس", "لنس", "lens", "rc lens")
        addTeam("6997", "ستاد بريست", "بريست", "brest")

        // Rest of Europe (Champions / Europa League)
        addTeam("139", "أياكس", "اياكس", "ajax")
        addTeam("148", "أيندهوفن", "ايندهوفن", "بي إس في", "psv", "psv eindhoven")
        addTeam("142", "فينورد", "فاينورد", "feyenoord")
        addTeam("1929", "بنفيكا", "benfica")
        addTeam("437", "بورتو", "porto", "fc porto")
        addTeam("2250", "سبورتينغ لشبونة", "سبورتنج لشبونة", "sporting cp", "sporting lisbon")
        addTeam("432", "غلطة سراي", "جالطة سراي", "galatasaray")
        addTeam("436", "فنربخشة", "فنربخشه", "fenerbahce")
        addTeam("1895", "بشكتاش", "بشيكتاش", "besiktas")
        addTeam("256", "سيلتك", "سلتيك", "celtic")
        addTeam("257", "رينجرز", "rangers")
        addTeam("2790", "ريد بول سالزبورغ", "سالزبورغ", "salzburg")
        addTeam("493", "شاختار دونيتسك", "شاختار", "shakhtar donetsk")
        addTeam("570", "كلوب بروج", "club brugge")
        addTeam("435", "أولمبياكوس", "اولمبياكوس", "olympiacos")

        // Arab & Middle East / Africa / Asia Giants
        addTeam("929", "الهلال", "الهلال السعودي", "al hilal")
        addTeam("928", "النصر", "النصر السعودي", "al nassr")
        addTeam("933", "الاتحاد", "الاتحاد السعودي", "al ittihad")
        addTeam("932", "الأهلي السعودي", "اهلي جدة", "أهلي جدة", "al ahli saudi")
        addTeam("930", "الشباب", "الشباب السعودي", "al shabab")
        addTeam("936", "الاتفاق", "al ettifaq")
        addTeam("837", "الأهلي", "الأهلي المصري", "الاهلي المصري", "الاهلي", "al ahly")
        addTeam("1031", "الزمالك", "zamalek")
        addTeam("6125", "بيراميدز", "pyramids")
        addTeam("5671", "الوداد", "الوداد البيضاوي", "الوداد الرياضي", "wydad")
        addTeam("5672", "الرجاء", "الرجاء البيضاوي", "الرجاء الرياضي", "raja casablanca")
        addTeam("2918", "الترجي", "الترجي التونسي", "esperance")
        addTeam("4390", "النجم الساحلي", "etoile du sahel")
        addTeam("6263", "صن داونز", "ماميلودي صن داونز", "mamelodi sundowns")
        addTeam("8390", "العين", "العين الإماراتي", "al ain")
        addTeam("934", "الوصل", "al wasl")
        addTeam("924", "القوة الجوية", "al quwa al jawiya", "air force")
        addTeam("8391", "السد", "السد القطري", "al sadd")
        addTeam("10339", "الدحيل", "al duhail")
        addTeam("8394", "الريان", "al rayyan")
        addTeam("931", "القادسية", "al qadsiah", "al qadisiya")
        addTeam("8393", "الشمال", "al shamal")
        addTeam("11100", "باختاكور", "pakhtakor")
        addTeam("11101", "تراكتور", "تراكتور سازي", "tractor")
        addTeam("925", "الاستقلال", "الإستقلال", "esteghlal")
        addTeam("11102", "نيفتشي", "نيفتشي فرجانة", "neftchi")
        addTeam("87", "مالاجا", "مالقا", "malaga")
        addTeam("18267", "إنتر ميامي", "انتر ميامي", "inter miami")
        addTeam("935", "ضمك", "damac")
        addTeam("938", "الخلود", "al kholood")
        addTeam("937", "الأخدود", "الاخدود", "al okhdood")
        addTeam("939", "العروبة", "al orobah")
        addTeam("940", "الفتح", "al fateh")
        addTeam("941", "الوحدة", "al wehda")
        addTeam("942", "الرائد", "al raed")
        addTeam("943", "التعاون", "al taawoun")
        addTeam("944", "الفيحاء", "al fayha")
        addTeam("8392", "الشارقة", "sharjah")
        addTeam("8395", "شباب الأهلي", "shabab al ahli")
        addTeam("945", "أبها", "abha")
        addTeam("5673", "الجيش الملكي", "as far")
        addTeam("5674", "نهضة بركان", "rs berkane")
        addTeam("4391", "الصفاقسي", "cs sfaxien")
        addTeam("4392", "النادي الإفريقي", "النادي الافريقي", "club africain")
        addTeam("6126", "مولودية الجزائر", "mc alger")
        addTeam("6127", "شباب بلوزداد", "cr belouizdad")
        addTeam("6128", "شبيبة القبائل", "js kabylie")
        addTeam("6129", "وفاق سطيف", "es setif")
        addTeam("838", "الإسماعيلي", "الاسماعيلي", "ismaily")
        addTeam("839", "المصري", "al masry")
        addTeam("840", "إنبي", "انبي", "enppi")
        addTeam("841", "سموحة", "smouha")
        addTeam("6130", "سيراميكا كليوباترا", "سيراميكا", "ceramica cleopatra")
        addTeam("6131", "زد", "zed fc")
        addTeam("6132", "مودرن سبورت", "مودرن فيوتشر", "modern sport")
        addTeam("842", "طلائع الجيش", "talaea el gaish")
        addTeam("91", "ليفانتي", "levante")
        addTeam("2587", "قادش", "cadiz")
        addTeam("3747", "غرناطة", "granada")
        addTeam("90", "ألميريا", "almeria")
        addTeam("3751", "إلتشي", "التيش", "elche")
        addTeam("99", "سرقسطة", "zaragoza")
        addTeam("9239", "النجم الأحمر", "النجم الاحمر", "crvena zvezda", "red star belgrade")

        // National Teams
        addTeam("479", "فرنسا", "منتخب فرنسا", "france")
        addTeam("164", "إسبانيا", "اسبانيا", "منتخب اسبانيا", "spain")
        addTeam("448", "إنجلترا", "انجلترا", "منتخب انجلترا", "england")
        addTeam("481", "ألمانيا", "المانيا", "منتخب المانيا", "germany")
        addTeam("162", "إيطاليا", "ايطاليا", "منتخب ايطاليا", "italy")
        addTeam("482", "البرتغال", "منتخب البرتغال", "portugal")
        addTeam("449", "هولندا", "منتخب هولندا", "netherlands")
        addTeam("459", "بلجيكا", "منتخب بلجيكا", "belgium")
        addTeam("477", "كرواتيا", "منتخب كرواتيا", "croatia")
        addTeam("205", "البرازيل", "منتخب البرازيل", "brazil")
        addTeam("202", "الأرجنتين", "الارجنتين", "منتخب الارجنتين", "argentina")
        addTeam("212", "أوروغواي", "اوروغواي", "uruguay")
        addTeam("208", "كولومبيا", "colombia")
        addTeam("660", "الولايات المتحدة", "أمريكا", "usa", "united states")
        addTeam("203", "المكسيك", "mexico")
        addTeam("2869", "المغرب", "منتخب المغرب", "morocco")
        addTeam("458", "مصر", "منتخب مصر", "egypt")
        addTeam("624", "الجزائر", "منتخب الجزائر", "algeria")
        addTeam("659", "تونس", "منتخب تونس", "tunisia")
        addTeam("655", "السعودية", "السعوديه", "منتخب السعودية", "saudi arabia")
        addTeam("646", "قطر", "منتخب قطر", "qatar")
        addTeam("631", "العراق", "منتخب العراق", "iraq")
        addTeam("635", "الأردن", "الاردن", "منتخب الاردن", "jordan")
        addTeam("664", "الإمارات", "الامارات", "uae", "united arab emirates")
        addTeam("627", "البحرين", "bahrain")
        addTeam("641", "عمان", "سلطنة عمان", "oman")
        addTeam("629", "كوت ديفوار", "ساحل العاج", "ivory coast", "cote divoire")
        addTeam("656", "السنغال", "senegal")
        addTeam("650", "نيجيريا", "nigeria")
        addTeam("626", "الكاميرون", "cameroon")
        addTeam("636", "اليابان", "japan")
        addTeam("451", "كوريا الجنوبية", "south korea")
    }

    private val ARABIC_TO_ENGLISH_QUERY: Map<String, String> = mapOf(
        normalizeTeamName("الأهلي") to "Al Ahly",
        normalizeTeamName("الزمالك") to "Zamalek",
        normalizeTeamName("الهلال") to "Al Hilal",
        normalizeTeamName("النصر") to "Al Nassr",
        normalizeTeamName("الاتحاد") to "Al Ittihad",
        normalizeTeamName("برشلونة") to "Barcelona",
        normalizeTeamName("ريال مدريد") to "Real Madrid",
        normalizeTeamName("أتلتيكو مدريد") to "Atletico Madrid",
        normalizeTeamName("مانشستر سيتي") to "Manchester City",
        normalizeTeamName("مانشستر يونايتد") to "Manchester United",
        normalizeTeamName("ليفربول") to "Liverpool",
        normalizeTeamName("أرسنال") to "Arsenal",
        normalizeTeamName("تشيلسي") to "Chelsea",
        normalizeTeamName("توتنهام") to "Tottenham",
        normalizeTeamName("نيوكاسل") to "Newcastle United",
        normalizeTeamName("أستون فيلا") to "Aston Villa",
        normalizeTeamName("بايرن ميونخ") to "Bayern Munich",
        normalizeTeamName("بروسيا دورتموند") to "Borussia Dortmund",
        normalizeTeamName("باريس سان جيرمان") to "Paris Saint-Germain",
        normalizeTeamName("يوفنتوس") to "Juventus",
        normalizeTeamName("إنتر ميلان") to "Inter Milan",
        normalizeTeamName("ميلان") to "AC Milan",
        normalizeTeamName("نابولي") to "Napoli",
        normalizeTeamName("روما") to "AS Roma",
        normalizeTeamName("إشبيلية") to "Sevilla",
        normalizeTeamName("اشبيلية") to "Sevilla",
        normalizeTeamName("الوصل") to "Al Wasl",
        normalizeTeamName("العين") to "Al Ain",
        normalizeTeamName("القوة الجوية") to "Al Quwa Al Jawiya",
        normalizeTeamName("السد") to "Al Sadd",
        normalizeTeamName("الدحيل") to "Al Duhail",
        normalizeTeamName("الريان") to "Al Rayyan",
        normalizeTeamName("القادسية") to "Al Qadsiah",
        normalizeTeamName("الشمال") to "Al Shamal",
        normalizeTeamName("باختاكور") to "Pakhtakor",
        normalizeTeamName("تراكتور") to "Tractor",
        normalizeTeamName("الاستقلال") to "Esteghlal",
        normalizeTeamName("الإستقلال") to "Esteghlal",
        normalizeTeamName("نيفتشي") to "Neftchi",
        normalizeTeamName("مالاجا") to "Malaga",
        normalizeTeamName("مالقا") to "Malaga",
        normalizeTeamName("إنتر ميامي") to "Inter Miami",
        normalizeTeamName("ضمك") to "Damac",
        normalizeTeamName("الخلود") to "Al Kholood",
        normalizeTeamName("الأخدود") to "Al Okhdood",
        normalizeTeamName("العروبة") to "Al Orobah",
        normalizeTeamName("الفتح") to "Al Fateh",
        normalizeTeamName("الوحدة") to "Al Wehda",
        normalizeTeamName("الرائد") to "Al Raed",
        normalizeTeamName("التعاون") to "Al Taawoun",
        normalizeTeamName("الفيحاء") to "Al Fayha",
        normalizeTeamName("الشارقة") to "Sharjah",
        normalizeTeamName("شباب الأهلي") to "Shabab Al Ahli",
        normalizeTeamName("قاسم باشا") to "Kasimpasa",
        normalizeTeamName("فينيزيا") to "Venezia",
        normalizeTeamName("ساسولو") to "Sassuolo",
        normalizeTeamName("فيورنتينا") to "Fiorentina",
        normalizeTeamName("كالياري") to "Cagliari"
    )

    private val ARABIC_WORD_HINTS: List<Pair<String, String>> = listOf(
        "ريال" to "Real",
        "سان" to "Saint",
        "سيتي" to "City",
        "يونايتد" to "United",
        "أولمبيك" to "Olympique",
        "اولمبيك" to "Olympique",
        "سبورتينغ" to "Sporting",
        "سبورتنج" to "Sporting",
        "أتلتيك" to "Athletic",
        "اتلتيك" to "Athletic",
        "بروسيا" to "Borussia",
        "بوروسيا" to "Borussia",
        "بايرن" to "Bayern",
        "إنتر" to "Inter",
        "انتر" to "Inter",
        "كلوب" to "Club"
    )
}
