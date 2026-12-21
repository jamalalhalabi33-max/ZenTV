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

/**
 * Safely maps beIN SPORTS channel numbers (1..9) from a user-selected Favorites category,
 * including channels manually added or moved into that favorite category from other
 * M3U playlists, categories, or Stalker portals.
 */
object BeinChannelResolver {

    const val PREFIX_M3U = "m3u:"
    const val PREFIX_STALKER = "stalker:"

    private val NOISE_TOKEN_REGEX = Regex(
        """\b(?:4k|8k|uhd|fhd|hd|sd|hevc|h264|h265|x264|x265|60fps|50fps|30fps|1080p|720p|2160p|raw|low)\b""",
        RegexOption.IGNORE_CASE
    )
    private val BEIN_ANCHORED_NUMBER_REGEX = Regex(
        """(?:bein|بي\s*ان|بين|sports?|سبورت)\s*(?:sports?|سبورت)?\s*[-–:|#]*\s*([1-9][0-9]?)(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    private val EXPLICIT_NUMBER_REGEX = Regex("""(?<!\d)([1-9][0-9]?)(?!\d)""")
    private val EXCLUDED_LANG_WORD_REGEX = Regex("""\b(?:en|fr|tr)\b""")

    private class CachedCategoryTargets(
        val signature: String,
        val byChannelNumber: Map<Int, BeinChannelTarget>
    )

    private val categoryTargetCache = java.util.concurrent.ConcurrentHashMap<String, CachedCategoryTargets>()

    private fun <T> buildListSignature(items: List<T>, idProvider: (T) -> String): String {
        if (items.isEmpty()) return "0"
        return "${items.size}|${idProvider(items.first())}|${idProvider(items.last())}"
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
                    subtitle = cat.playlistName,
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
                    subtitle = fav.portalName,
                    channelCount = cachedCount
                )
            )
        }
        return options.sortedWith { a, b ->
            com.example.data.model.FavoriteCategorySort.compareTitles(a.displayTitle, b.displayTitle)
        }
    }

    suspend fun resolveChannelForMatch(
        db: ZenDatabaseHelper,
        selectedCategoryId: String,
        channelNumber: Int
    ): BeinChannelTarget? = withContext(Dispatchers.IO) {
        if (selectedCategoryId.isBlank() || channelNumber !in 1..9) return@withContext null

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
                var channels = db.getCachedFavoriteCategoryM3uChannels(favCat.id)
                if (channels.isEmpty()) {
                    val catFilter = if (favCat.isAllChannels) null else favCat.categoryName
                    channels = db.getChannels(favCat.playlistId, catFilter, null)
                }
                val sig = "m3u:${buildListSignature(channels) { "${it.id}:${it.name}" }}"
                val cached = categoryTargetCache[selectedCategoryId]
                val resolvedMap = if (cached != null && cached.signature == sig) {
                    cached.byChannelNumber
                } else {
                    val built = HashMap<Int, BeinChannelTarget>(9)
                    for (n in 1..9) {
                        val picked = pickChannelForNumber(channels, n) { it.name } ?: continue
                        val target = if (picked.id.startsWith(ZenDatabaseHelper.ENC_STK_ROW_PREFIX)) {
                            val resolvedStalker = db.getCachedFavoriteCategoryStalkerItemByRowId(picked.id)
                            resolvedStalker?.let { (portalId, stkItem) ->
                                db.getStalkerPortalById(portalId)?.let { stkPortal ->
                                    BeinChannelTarget.StalkerChannelTarget(stkPortal, stkItem)
                                }
                            }
                        } else {
                            BeinChannelTarget.M3uChannelTarget(picked)
                        }
                        if (target != null) built[n] = target
                    }
                    categoryTargetCache[selectedCategoryId] = CachedCategoryTargets(sig, built)
                    built
                }
                resolvedMap[channelNumber]?.let { return@withContext it }
            }
        }

        if (isStalker || !isM3u) {
            val stalkerFav = db.getStalkerFavorites().firstOrNull {
                it.id == rawId && it.mediaType == StalkerMediaType.ITV && it.itemKind == StalkerItemKind.CATEGORY
            }
            if (stalkerFav != null) {
                val defaultPortal = db.getStalkerPortalById(stalkerFav.portalId)
                var items = db.getCachedFavoriteCategoryStalkerItems(stalkerFav.id)
                    .filter { it.kind == StalkerItemKind.CHANNEL }
                if (items.isEmpty() && defaultPortal != null) {
                    val fetched = fetchAndCacheStalkerCategory(db, defaultPortal, stalkerFav)
                    items = fetched.filter { it.kind == StalkerItemKind.CHANNEL }
                }
                val sig = "stk:${buildListSignature(items) { "${it.id}:${it.name}" }}"
                val cached = categoryTargetCache[selectedCategoryId]
                val resolvedMap = if (cached != null && cached.signature == sig) {
                    cached.byChannelNumber
                } else {
                    val built = HashMap<Int, BeinChannelTarget>(9)
                    for (n in 1..9) {
                        val picked = pickChannelForNumber(items, n) { it.name } ?: continue
                        val target: BeinChannelTarget? = if (picked.portalId.startsWith(ZenDatabaseHelper.ENC_M3U_PORTAL_PREFIX)) {
                            val playlistId = picked.portalId.removePrefix(ZenDatabaseHelper.ENC_M3U_PORTAL_PREFIX)
                            BeinChannelTarget.M3uChannelTarget(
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
                            )
                        } else {
                            (db.getStalkerPortalById(picked.portalId) ?: defaultPortal)?.let { targetPortal ->
                                BeinChannelTarget.StalkerChannelTarget(targetPortal, picked)
                            }
                        }
                        if (target != null) built[n] = target
                    }
                    categoryTargetCache[selectedCategoryId] = CachedCategoryTargets(sig, built)
                    built
                }
                resolvedMap[channelNumber]?.let { return@withContext it }
            }
        }

        null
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
     * Picks the exact channel corresponding to `beIN SPORTS N` (`1..9`).
     *
     * Priority:
     * 1. Scan ALL channels (including appended cross-category channels) for an explicit match
     *    to `channelNumber` — preferring clean Arabic beIN SPORTS channels over Max/Xtra/News/other sports.
     * 2. Only when no explicit match exists anywhere in the list, fall back to sequential position
     *    `items[channelNumber - 1]` if that slot does not explicitly specify a different number.
     */
    internal fun <T> pickChannelForNumber(
        items: List<T>,
        channelNumber: Int,
        nameProvider: (T) -> String
    ): T? {
        if (items.isEmpty() || channelNumber !in 1..9) return null

        val explicitMatches = items.filter { item ->
            extractExplicitChannelNumber(nameProvider(item)) == channelNumber
        }
        if (explicitMatches.isNotEmpty()) {
            return explicitMatches.firstOrNull { item ->
                val lower = nameProvider(item).lowercase()
                isBeinBrand(lower) && !isVariantOrNonMatch(lower, includeLangCheck = true)
            } ?: explicitMatches.firstOrNull { item ->
                val lower = nameProvider(item).lowercase()
                isBeinBrand(lower) && !isVariantOrNonMatch(lower, includeLangCheck = false)
            } ?: explicitMatches.firstOrNull { item ->
                val lower = nameProvider(item).lowercase()
                !isVariantOrNonMatch(lower, includeLangCheck = false)
            } ?: explicitMatches.first()
        }

        val targetIdx = channelNumber - 1
        if (targetIdx in items.indices) {
            val positional = items[targetIdx]
            val explicit = extractExplicitChannelNumber(nameProvider(positional))
            if (explicit == null) {
                return positional
            }
        }
        return null
    }

    private fun isBeinBrand(lower: String): Boolean {
        return lower.contains("bein") || lower.contains("بي ان") || lower.contains("بين")
    }

    private fun isVariantOrNonMatch(lower: String, includeLangCheck: Boolean): Boolean {
        if (lower.contains("max") || lower.contains("xtra") || lower.contains("extra") ||
            lower.contains("news") || lower.contains("afc") || lower.contains("nba")
        ) {
            return true
        }
        if (includeLangCheck) {
            if (lower.contains("english") || lower.contains("french") || lower.contains("turk") ||
                EXCLUDED_LANG_WORD_REGEX.containsMatchIn(lower)
            ) {
                return true
            }
        }
        return false
    }

    internal fun extractExplicitChannelNumber(rawName: String): Int? {
        if (rawName.isBlank()) return null
        val normalized = BeinArabicEpgRepository.normalizeArabicDigits(rawName)
        val cleaned = NOISE_TOKEN_REGEX.replace(normalized, " ")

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
