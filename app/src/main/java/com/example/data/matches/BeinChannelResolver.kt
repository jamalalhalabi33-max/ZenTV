package com.example.data.matches

import com.example.data.db.ZenDatabaseHelper
import com.example.data.model.Channel
import com.example.data.model.FavoriteCategory
import com.example.data.stalker.StalkerFavorite
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Represents a selectable Live TV Favorites category for auto-mapping beIN SPORTS channels 1..9.
 */
data class BeinFavoriteCategoryOption(
    val id: String,
    val displayTitle: String,
    val subtitle: String,
    val channelCount: Int
)

sealed class BeinChannelTarget {
    data class M3uChannelTarget(val channel: Channel) : BeinChannelTarget()
    data class StalkerChannelTarget(
        val portal: StalkerPortal,
        val item: StalkerMediaItem
    ) : BeinChannelTarget()
}

data class ResolvedBeinServer(
    val target: BeinChannelTarget,
    val displayName: String,
    val categoryTitle: String,
    val stableKey: String
)

/**
 * Safely maps beIN SPORTS channel numbers (1..9) across one or more user-selected
 * Favorites categories, returning ALL matching servers (e.g., S1/S2/S3 across 4K & 8K
 * categories) while skipping non-match variants such as NEWS, GLOBAL, MAX, XTRA, AFC, and NBA.
 */
object BeinChannelResolver {

    const val PREFIX_M3U = "m3u:"
    const val PREFIX_STALKER = "stalker:"

    private val NOISE_TOKEN_REGEX = Regex(
        """\b(?:4k|8k|uhd|fhd|hd|sd|hevc|h264|h265|x264|x265|60fps|50fps|30fps|1080p|720p|2160p|raw|low)\b""",
        RegexOption.IGNORE_CASE
    )
    private val SERVER_SUFFIX_REGEX = Regex(
        """(?:\bserver\s*[-#:]?\s*[1-9][0-9]?|\bs[1-9][0-9]?|\bbackup\s*[1-9][0-9]?|\bbkp\s*[1-9][0-9]?|\blink\s*[1-9][0-9]?)\b""",
        RegexOption.IGNORE_CASE
    )
    private val BEIN_ANCHORED_NUMBER_REGEX = Regex(
        """(?:bein|بي\s*ان|بين|sports?|سبورت)\s*(?:sports?|سبورت)?\s*[-–:|#]*\s*([1-9][0-9]?)(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    private val EXPLICIT_NUMBER_REGEX = Regex("""(?<!\d)([1-9][0-9]?)(?!\d)""")
    private val EXCLUDED_LANG_WORD_REGEX = Regex(
        """(?:^|[^a-zA-Z])(?:en|eng|english|fr|fra|fre|france|french|tr|turk|turkish)\d*(?:$|[^a-zA-Z])""",
        RegexOption.IGNORE_CASE
    )

    private class CachedCategoryServers(
        val signature: String,
        val byChannelNumber: Map<Int, List<ResolvedBeinServer>>
    )

    private val categoryServersCache = java.util.concurrent.ConcurrentHashMap<String, CachedCategoryServers>()

    private fun <T> buildListSignature(items: List<T>, idProvider: (T) -> String): String {
        if (items.isEmpty()) return "0"
        return "${items.size}|${idProvider(items.first())}|${idProvider(items.last())}"
    }

    fun clearCache() {
        categoryServersCache.clear()
    }

    private val URL_LIKE_SUBTITLE_REGEX = Regex(
        """(?i)(?:https?://|www\.|\b\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?(?:/\S*)?|[a-z0-9-]+(?:\.[a-z0-9-]+)+:\d{2,5}(?:/\S*)?|[a-z0-9-]+(?:\.[a-z0-9-]+)+/\S*)"""
    )

    internal fun sanitizeCategorySubtitle(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.contains("://") || URL_LIKE_SUBTITLE_REGEX.containsMatchIn(trimmed)) {
            return ""
        }
        return trimmed
    }

    private val DISPLAY_SEPARATOR_REGEX = Regex("""[\u2013\u2014\u2015\u2212|¦_\u00B7\u2022/\\\[\]{}()]+""")
    private val DISPLAY_EDGE_PUNCT_REGEX = Regex("""^[\-:.,;!?'`~*#]+|[\-:.,;!?'`~*#]+$""")
    private val DISPLAY_MULTI_SPACE_REGEX = Regex("""\s+""")
    private val DISPLAY_STANDALONE_DASH_REGEX = Regex("""(?<!\S)-+(?!\S)""")
    private val DISPLAY_SEP_TAG_REGEX = Regex(
        """(?<=^|[\s\u2013\u2014\u2015\u2212|¦_\u00B7\u2022/\\\[\]{}():\-])([A-Za-z]{2,3})(?=$|[\s\u2013\u2014\u2015\u2212|¦_\u00B7\u2022/\\\[\]{}():\-])"""
    )

    // Always stripped as standalone tokens in frontend display (case-insensitive)
    private val ALWAYS_STRIP_DISPLAY_TOKENS: Set<String> = hashSetOf(
        "tv", "ucl", "uel", "uecl",
        "ar", "ara", "tr", "tur", "fr", "fra", "fre", "en", "eng", "de", "deu", "ger",
        "es", "spa", "it", "ita", "pt", "por", "nl", "nld", "dut", "ru", "rus", "pl", "pol",
        "gr", "ell", "gre", "uk", "gb", "us", "sa", "ae", "eg", "qa", "ma", "dz", "tn",
        "kw", "om", "bh", "jo", "lb", "iq", "sy", "ye", "sd", "ly", "ps", "ca", "au",
        "br", "mx", "jp", "kr", "cn", "se", "dk", "fi", "ch", "cz", "sk", "hu", "ro",
        "bg", "hr", "rs", "si", "ua", "kz", "il", "ir", "pk", "eu", "int", "ww", "fa",
        "hi", "ur", "ku", "sw", "af", "az", "ka", "hy", "sr", "bs", "sq", "mk", "sl"
    )

    // Full ISO 3166-1 alpha-2 & ISO 639-1 2-letter code set (stripped when uppercase or adjacent to separator)
    private val ALL_ISO_TWO_LETTER_CODES: Set<String> = hashSetOf(
        "aa", "ab", "ad", "ae", "af", "ag", "ai", "ak", "al", "am", "an", "ao", "aq", "ar", "as", "at", "au", "av", "aw", "ax", "ay", "az",
        "ba", "bb", "bd", "be", "bf", "bg", "bh", "bi", "bj", "bl", "bm", "bn", "bo", "bq", "br", "bs", "bt", "bv", "bw", "by", "bz",
        "ca", "cc", "cd", "ce", "cf", "cg", "ch", "ci", "ck", "cl", "cm", "cn", "co", "cr", "cs", "cu", "cv", "cw", "cx", "cy", "cz",
        "da", "de", "dj", "dk", "dm", "do", "dv", "dz",
        "ec", "ee", "eg", "eh", "el", "en", "eo", "er", "es", "et", "eu",
        "fa", "ff", "fi", "fj", "fk", "fm", "fo", "fr", "fy",
        "ga", "gb", "gd", "ge", "gf", "gg", "gh", "gi", "gl", "gm", "gn", "gp", "gq", "gr", "gs", "gt", "gu", "gw", "gy",
        "ha", "he", "hi", "hk", "hm", "hn", "ho", "hr", "ht", "hu", "hy", "hz",
        "ia", "id", "ie", "ig", "ii", "ik", "il", "im", "in", "io", "iq", "ir", "is", "it", "iu",
        "ja", "je", "jm", "jo", "jp", "jv",
        "ka", "ke", "kg", "kh", "ki", "kj", "kk", "kl", "km", "kn", "ko", "kp", "kr", "ks", "ku", "kv", "kw", "ky", "kz",
        "la", "lb", "lc", "lg", "li", "lk", "ln", "lo", "lr", "ls", "lt", "lu", "lv", "ly",
        "ma", "mc", "md", "me", "mf", "mg", "mh", "mi", "mk", "ml", "mm", "mn", "mo", "mp", "mq", "mr", "ms", "mt", "mu", "mv", "mw", "mx", "my", "mz",
        "na", "nb", "nc", "nd", "ne", "nf", "ng", "ni", "nl", "nn", "no", "np", "nr", "nu", "nv", "ny", "nz",
        "oc", "oj", "om", "or", "os",
        "pa", "pe", "pf", "pg", "ph", "pi", "pk", "pl", "pm", "pn", "pr", "ps", "pt", "pw", "py",
        "qa", "qu",
        "re", "rm", "rn", "ro", "rs", "ru", "rw",
        "sa", "sb", "sc", "sd", "se", "sg", "sh", "si", "sj", "sk", "sl", "sm", "sn", "so", "sr", "ss", "st", "su", "sv", "sw", "sx", "sy", "sz",
        "ta", "tc", "td", "te", "tf", "tg", "th", "ti", "tj", "tk", "tl", "tm", "tn", "to", "tr", "ts", "tt", "tv", "tw", "ty", "tz",
        "ua", "ug", "uk", "um", "ur", "us", "uy", "uz",
        "va", "vc", "ve", "vg", "vi", "vn", "vo", "vu",
        "wa", "wf", "wo", "ws", "ww",
        "xh",
        "ye", "yi", "yo", "yt",
        "za", "zh", "zm", "zu", "zw"
    )

    /**
     * Produces a cleaner label strictly for frontend UI display (Match Source picker and
     * in-player server list). Never alters stored category/channel titles or backend matching keys.
     */
    fun formatDisplayNameForUi(raw: String): String {
        val original = raw.trim()
        if (original.isEmpty()) return ""

        // Track 2-letter tokens that were directly bordered by separator glyphs (e.g. "NO |", "— IT —", "IS_")
        val sepChars = "\u2013\u2014\u2015\u2212|¦_\u00B7\u2022/\\:-"
        val borderedTokens = HashSet<String>()
        for (match in DISPLAY_SEP_TAG_REGEX.findAll(original)) {
            val tok = match.groupValues[1]
            if (tok.length == 2) {
                val start = match.range.first
                val end = match.range.last + 1
                val leftChar = if (start > 0) original[start - 1] else ' '
                val rightChar = if (end < original.length) original[end] else ' '
                val leftSep = start == 0 || leftChar in sepChars
                val rightSep = end == original.length || rightChar in sepChars
                if (leftSep || rightSep) {
                    borderedTokens.add(tok.lowercase(java.util.Locale.US))
                }
            }
        }

        // Replace decorative/delimiter glyphs with spaces so words cleanly separate
        val replaced = DISPLAY_SEPARATOR_REGEX.replace(original, " ")
            .replace(DISPLAY_STANDALONE_DASH_REGEX, " ")
            .replace(':', ' ')
        val cleanedNoSeparators = DISPLAY_MULTI_SPACE_REGEX.replace(replaced, " ")
            .replace(DISPLAY_EDGE_PUNCT_REGEX, "")
            .trim()

        if (cleanedNoSeparators.isEmpty()) return original

        val rawTokens = cleanedNoSeparators.split(' ').filter { it.isNotBlank() }
        val kept = ArrayList<String>(rawTokens.size)
        for (token in rawTokens) {
            val stripped = DISPLAY_EDGE_PUNCT_REGEX.replace(token, "")
            if (stripped.isEmpty()) continue
            val lower = stripped.lowercase(java.util.Locale.US)
            val isUpperAscii = stripped.length == 2 && stripped.all { it in 'A'..'Z' }
            val shouldDrop = when {
                lower in ALWAYS_STRIP_DISPLAY_TOKENS -> true
                lower.length == 2 && lower in ALL_ISO_TWO_LETTER_CODES && (isUpperAscii || lower in borderedTokens) -> true
                else -> false
            }
            if (!shouldDrop) {
                kept.add(stripped)
            }
        }

        val result = kept.joinToString(" ")
            .let { DISPLAY_MULTI_SPACE_REGEX.replace(it, " ") }
            .replace(DISPLAY_EDGE_PUNCT_REGEX, "")
            .trim()

        return result.ifEmpty { cleanedNoSeparators.ifEmpty { original } }
    }

    fun loadFavoriteCategoryOptions(db: ZenDatabaseHelper): List<BeinFavoriteCategoryOption> {
        val options = ArrayList<BeinFavoriteCategoryOption>()
        val m3uCats: List<FavoriteCategory> = db.getFavoriteCategories()
        for (cat in m3uCats) {
            val count = if (cat.channelCount > 0) {
                cat.channelCount
            } else {
                db.getCachedFavoriteCategoryM3uChannels(cat.id).size
            }
            options.add(
                BeinFavoriteCategoryOption(
                    id = "$PREFIX_M3U${cat.id}",
                    displayTitle = cat.effectiveName("All Channels"),
                    subtitle = sanitizeCategorySubtitle(cat.playlistName),
                    channelCount = count
                )
            )
        }

        val stalkerCats: List<StalkerFavorite> = db.getStalkerFavorites()
            .filter { it.mediaType == StalkerMediaType.ITV && it.itemKind == StalkerItemKind.CATEGORY }
        for (fav in stalkerCats) {
            val cachedCount = db.getCachedFavoriteCategoryStalkerItems(fav.id).size
            options.add(
                BeinFavoriteCategoryOption(
                    id = "$PREFIX_STALKER${fav.id}",
                    displayTitle = fav.name,
                    subtitle = sanitizeCategorySubtitle(fav.portalName),
                    channelCount = cachedCount
                )
            )
        }
        return options.sortedWith { a, b ->
            com.example.data.model.FavoriteCategorySort.compareTitles(a.displayTitle, b.displayTitle)
        }
    }

    /**
     * Resolves ALL matching servers for `beIN SPORTS [channelNumber]` across all selected
     * categories, preserving the user's selected category order and channel order inside each
     * category, and deduplicating identical stream/channel targets.
     */
    suspend fun resolveChannelsForMatch(
        db: ZenDatabaseHelper,
        selectedCategoryIds: List<String>,
        channelNumber: Int
    ): List<ResolvedBeinServer> = withContext(Dispatchers.IO) {
        if (selectedCategoryIds.isEmpty() || channelNumber !in 1..9) return@withContext emptyList()
        val combined = ArrayList<ResolvedBeinServer>()
        val seenKeys = HashSet<String>()
        var anyExplicitAcrossAll = false

        val perCategoryLists = ArrayList<List<ResolvedBeinServer>>(selectedCategoryIds.size)
        for (catId in selectedCategoryIds) {
            val cleanCatId = catId.trim()
            if (cleanCatId.isEmpty()) continue
            val servers = resolveCategoryServersForNumber(db, cleanCatId, channelNumber)
            if (servers.isNotEmpty()) {
                if (servers.any { extractExplicitChannelNumber(it.displayName) == channelNumber }) {
                    anyExplicitAcrossAll = true
                }
                perCategoryLists.add(servers)
            }
        }

        for (list in perCategoryLists) {
            for (srv in list) {
                if (isExcludedLanguage(srv.displayName) || isExcludedLanguage(srv.categoryTitle)) {
                    continue
                }
                if (anyExplicitAcrossAll && extractExplicitChannelNumber(srv.displayName) != channelNumber) {
                    continue
                }
                if (seenKeys.add(srv.stableKey)) {
                    combined.add(srv)
                }
            }
        }
        combined
    }

    suspend fun resolveChannelForMatch(
        db: ZenDatabaseHelper,
        selectedCategoryId: String,
        channelNumber: Int
    ): BeinChannelTarget? = resolveChannelsForMatch(db, listOf(selectedCategoryId), channelNumber)
        .firstOrNull()?.target

    private fun resolveCategoryServersForNumber(
        db: ZenDatabaseHelper,
        selectedCategoryId: String,
        channelNumber: Int
    ): List<ResolvedBeinServer> {
        val isM3u = selectedCategoryId.startsWith(PREFIX_M3U)
        val isStalker = selectedCategoryId.startsWith(PREFIX_STALKER)
        val rawId = when {
            isM3u -> selectedCategoryId.removePrefix(PREFIX_M3U)
            isStalker -> selectedCategoryId.removePrefix(PREFIX_STALKER)
            else -> selectedCategoryId
        }

        if (isM3u || !isStalker) {
            val favCat = db.getFavoriteCategories().firstOrNull { it.id == rawId }
            if (favCat != null) {
                val catTitle = favCat.effectiveName("All Channels")
                val catFilter = if (favCat.isAllChannels) null else favCat.categoryName
                var channels = db.getCachedFavoriteCategoryM3uChannels(favCat.id)
                if (channels.isEmpty()) {
                    val candidates = db.playlistCache.getBeinCandidateChannels(favCat.playlistId, catFilter)
                    channels = if (candidates.isNotEmpty()) candidates else db.getChannels(favCat.playlistId, catFilter, null)
                } else if (channels.size >= 2000) {
                    val candidates = db.playlistCache.getBeinCandidateChannels(favCat.playlistId, catFilter)
                    if (candidates.isNotEmpty()) {
                        val seenIds = HashSet<String>(channels.size + candidates.size)
                        val merged = ArrayList<com.example.data.model.Channel>(channels.size + candidates.size)
                        for (ch in channels) {
                            if (seenIds.add(ch.id)) merged.add(ch)
                        }
                        for (ch in candidates) {
                            if (seenIds.add(ch.id)) merged.add(ch)
                        }
                        channels = merged
                    }
                }
                val sig = "m3u_v4:$catTitle:${buildListSignature(channels) { "${it.id}:${it.name}" }}"
                val cached = categoryServersCache[selectedCategoryId]
                val resolvedMap = if (cached != null && cached.signature == sig) {
                    cached.byChannelNumber
                } else if (isExcludedLanguage(catTitle)) {
                    categoryServersCache[selectedCategoryId] = CachedCategoryServers(sig, emptyMap())
                    emptyMap()
                } else {
                    val built = HashMap<Int, List<ResolvedBeinServer>>(9)
                    for (n in 1..9) {
                        val picks = pickAllChannelsForNumber(channels, n) { it.name }
                        if (picks.isEmpty()) continue
                        val servers = ArrayList<ResolvedBeinServer>(picks.size)
                        for (picked in picks) {
                            val server = if (picked.id.startsWith(ZenDatabaseHelper.ENC_STK_ROW_PREFIX)) {
                                val resolvedStalker = db.getCachedFavoriteCategoryStalkerItemByRowId(picked.id)
                                resolvedStalker?.let { (portalId, stkItem) ->
                                    db.getStalkerPortalById(portalId)?.let { stkPortal ->
                                        ResolvedBeinServer(
                                            target = BeinChannelTarget.StalkerChannelTarget(stkPortal, stkItem),
                                            displayName = stkItem.name.ifBlank { picked.name },
                                            categoryTitle = catTitle,
                                            stableKey = "stk:${stkPortal.id}:${stkItem.id}:${stkItem.cmd}"
                                        )
                                    }
                                }
                            } else {
                                ResolvedBeinServer(
                                    target = BeinChannelTarget.M3uChannelTarget(picked),
                                    displayName = picked.name,
                                    categoryTitle = catTitle,
                                    stableKey = "m3u:${picked.id}:${picked.streamUrl}"
                                )
                            }
                            if (server != null) servers.add(server)
                        }
                        if (servers.isNotEmpty()) built[n] = servers
                    }
                    categoryServersCache[selectedCategoryId] = CachedCategoryServers(sig, built)
                    built
                }
                resolvedMap[channelNumber]?.let { return it }
            }
        }

        if (isStalker || !isM3u) {
            val stalkerFav = db.getStalkerFavorites().firstOrNull {
                it.id == rawId && it.mediaType == StalkerMediaType.ITV && it.itemKind == StalkerItemKind.CATEGORY
            }
            if (stalkerFav != null) {
                val catTitle = stalkerFav.name
                val defaultPortal = db.getStalkerPortalById(stalkerFav.portalId)
                var items = db.getCachedFavoriteCategoryStalkerItems(stalkerFav.id)
                    .filter { it.kind == StalkerItemKind.CHANNEL }
                if (items.isEmpty() && defaultPortal != null) {
                    val fetched = fetchAndCacheStalkerCategory(db, defaultPortal, stalkerFav)
                    items = fetched.filter { it.kind == StalkerItemKind.CHANNEL }
                }
                val sig = "stk_v3:$catTitle:${buildListSignature(items) { "${it.id}:${it.name}" }}"
                val cached = categoryServersCache[selectedCategoryId]
                val resolvedMap = if (cached != null && cached.signature == sig) {
                    cached.byChannelNumber
                } else if (isExcludedLanguage(catTitle)) {
                    categoryServersCache[selectedCategoryId] = CachedCategoryServers(sig, emptyMap())
                    emptyMap()
                } else {
                    val built = HashMap<Int, List<ResolvedBeinServer>>(9)
                    for (n in 1..9) {
                        val picks = pickAllChannelsForNumber(items, n) { it.name }
                        if (picks.isEmpty()) continue
                        val servers = ArrayList<ResolvedBeinServer>(picks.size)
                        for (picked in picks) {
                            val server: ResolvedBeinServer? = if (picked.portalId.startsWith(ZenDatabaseHelper.ENC_M3U_PORTAL_PREFIX)) {
                                val playlistId = picked.portalId.removePrefix(ZenDatabaseHelper.ENC_M3U_PORTAL_PREFIX)
                                ResolvedBeinServer(
                                    target = BeinChannelTarget.M3uChannelTarget(
                                        Channel(
                                            id = picked.id,
                                            playlistId = playlistId,
                                            playlistName = "",
                                            name = picked.name,
                                            logoUrl = picked.logoUrl,
                                            groupTitle = picked.categoryId,
                                            streamUrl = picked.cmd,
                                            isFavorite = true
                                        )
                                    ),
                                    displayName = picked.name,
                                    categoryTitle = catTitle,
                                    stableKey = "m3u:${picked.id}:${picked.cmd}"
                                )
                            } else {
                                (db.getStalkerPortalById(picked.portalId) ?: defaultPortal)?.let { targetPortal ->
                                    ResolvedBeinServer(
                                        target = BeinChannelTarget.StalkerChannelTarget(targetPortal, picked),
                                        displayName = picked.name,
                                        categoryTitle = catTitle,
                                        stableKey = "stk:${targetPortal.id}:${picked.id}:${picked.cmd}"
                                    )
                                }
                            }
                            if (server != null) servers.add(server)
                        }
                        if (servers.isNotEmpty()) built[n] = servers
                    }
                    categoryServersCache[selectedCategoryId] = CachedCategoryServers(sig, built)
                    built
                }
                resolvedMap[channelNumber]?.let { return it }
            }
        }

        return emptyList()
    }

    private fun fetchAndCacheStalkerCategory(
        db: ZenDatabaseHelper,
        portal: StalkerPortal,
        fav: StalkerFavorite
    ): List<StalkerMediaItem> {
        return runCatching {
            val client = StalkerPortalClient()
            val collected = ArrayList<StalkerMediaItem>()
            val seenIds = HashSet<String>()
            var currentPortal = portal
            var pageNum = 1
            val maxPages = 5
            while (pageNum <= maxPages && collected.size < 400) {
                val (updatedPortal, rawJson) = client.fetchOrderedListRaw(
                    portal = currentPortal,
                    mediaType = fav.mediaType,
                    categoryId = fav.categoryId.ifBlank { "*" },
                    page = pageNum,
                    onSessionUpdated = { hs ->
                        db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                    }
                )
                currentPortal = updatedPortal
                val origin = StalkerPortalClient.extractPortalOrigin(
                    updatedPortal.endpointUrl ?: updatedPortal.portalUrl
                )
                val parsed = StalkerPortalClient.parseOrderedListJson(
                    jsonText = rawJson,
                    portalId = updatedPortal.id,
                    portalOrigin = origin,
                    mediaType = fav.mediaType,
                    categoryId = fav.categoryId.ifBlank { "*" },
                    requestedPage = pageNum
                )
                if (parsed.items.isEmpty()) break
                var added = 0
                for (item in parsed.items) {
                    if (seenIds.add("${item.kind.name}:${item.id}:${item.seriesNumber}")) {
                        collected.add(item)
                        added++
                    }
                }
                if (!parsed.hasMore || added == 0) break
                pageNum++
            }
            if (collected.isNotEmpty()) {
                db.saveCachedFavoriteCategoryStalkerItems(fav.id, currentPortal, collected)
            }
            collected
        }.getOrDefault(emptyList())
    }

    /**
     * Picks ALL channels/servers corresponding to `beIN SPORTS [channelNumber]` (`1..9`),
     * preserving original list order inside the best matching tier:
     * 1. Explicit beIN brand match excluding variants (NEWS, GLOBAL, MAX, XTRA, EXTRA, AFC, NBA)
     *    and non-Arabic language variants (EN, FR, TR, English, French, Turkish).
     * 2. Explicit beIN brand match excluding non-match variants (allowing lang fallback if none above).
     * 3. Any explicit match excluding non-match variants.
     * 4. Positional fallback ONLY when no explicit match exists anywhere in `items`.
     */
    internal fun <T> pickAllChannelsForNumber(
        items: List<T>,
        channelNumber: Int,
        nameProvider: (T) -> String
    ): List<T> {
        if (items.isEmpty() || channelNumber !in 1..9) return emptyList()

        val explicitMatches = items.filter { item ->
            val rawName = nameProvider(item)
            !isVariantOrNonMatch(rawName.lowercase(), includeLangCheck = true) &&
                extractExplicitChannelNumber(rawName) == channelNumber
        }
        if (explicitMatches.isNotEmpty()) {
            val tier1 = explicitMatches.filter { item ->
                isBeinBrand(nameProvider(item).lowercase())
            }
            if (tier1.isNotEmpty()) return tier1
            return explicitMatches
        }

        // Only allow positional fallback when NO channel in the category has an explicit number
        // matching `channelNumber` (and never pick a variant or EN/FR/TR channel positionally).
        val targetIdx = channelNumber - 1
        if (targetIdx in items.indices) {
            val positional = items[targetIdx]
            val rawName = nameProvider(positional)
            val explicit = extractExplicitChannelNumber(rawName)
            if (explicit == null && !isVariantOrNonMatch(rawName.lowercase(), includeLangCheck = true)) {
                return listOf(positional)
            }
        }
        return emptyList()
    }

    internal fun <T> pickChannelForNumber(
        items: List<T>,
        channelNumber: Int,
        nameProvider: (T) -> String
    ): T? = pickAllChannelsForNumber(items, channelNumber, nameProvider).firstOrNull()

    private fun isBeinBrand(lower: String): Boolean {
        return lower.contains("bein") || lower.contains("بي ان") || lower.contains("بين")
    }

    internal fun isExcludedLanguage(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase()
        return lower.contains("english") ||
            lower.contains("french") ||
            lower.contains("france") ||
            lower.contains("turk") ||
            EXCLUDED_LANG_WORD_REGEX.containsMatchIn(lower)
    }

    internal fun isVariantOrNonMatch(lower: String, includeLangCheck: Boolean): Boolean {
        if (lower.contains("max") || lower.contains("xtra") || lower.contains("extra") ||
            lower.contains("news") || lower.contains("global") || lower.contains("afc") ||
            lower.contains("nba")
        ) {
            return true
        }
        if (includeLangCheck && isExcludedLanguage(lower)) {
            return true
        }
        return false
    }

    internal fun extractExplicitChannelNumber(rawName: String): Int? {
        if (rawName.isBlank()) return null
        val normalized = BeinArabicEpgRepository.normalizeArabicDigits(rawName)
        val withoutNoise = NOISE_TOKEN_REGEX.replace(normalized, " ")
        // Strip trailing/inline server tags (S1, S2, S3, Server 1, Backup 2, Link 3) so they
        // never masquerade as a beIN SPORTS channel number.
        val cleaned = SERVER_SUFFIX_REGEX.replace(withoutNoise, " ")

        val anchored = BEIN_ANCHORED_NUMBER_REGEX.find(cleaned)
            ?.groupValues?.get(1)?.toIntOrNull()
        if (anchored != null && anchored in 1..25) {
            return anchored
        }

        val nums = EXPLICIT_NUMBER_REGEX.findAll(cleaned)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .filter { it in 1..25 }
            .toList()
        if (nums.isEmpty()) return null
        return nums.last()
    }
}
