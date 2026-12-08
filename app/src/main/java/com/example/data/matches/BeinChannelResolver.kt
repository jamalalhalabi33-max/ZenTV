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
 * Safely maps beIN SPORTS channel numbers (1..9) from a user-selected Favorites category.
 *
 * The user's selected category already orders channels 1 to 9 sequentially:
 * - Fast path uses index `(channelNumber - 1)`.
 * - Safety guard verifies the item at that index does not explicitly carry a different channel
 *   number (e.g. if an extra channel shifted indices). If a conflict exists, falls back cleanly
 *   to the unique channel explicitly matching `channelNumber` — preventing wrong-channel launches.
 */
object BeinChannelResolver {

    const val PREFIX_M3U = "m3u:"
    const val PREFIX_STALKER = "stalker:"

    private val NOISE_TOKEN_REGEX = Regex(
        """\b(?:4k|8k|uhd|fhd|hd|sd|hevc|h264|h265|x264|x265|60fps|50fps|30fps|1080p|720p|2160p|raw|low)\b""",
        RegexOption.IGNORE_CASE
    )
    private val EXPLICIT_NUMBER_REGEX = Regex("""(?<!\d)([1-9][0-9]?)(?!\d)""")

    fun loadFavoriteCategoryOptions(db: ZenDatabaseHelper): List<BeinFavoriteCategoryOption> {
        val options = ArrayList<BeinFavoriteCategoryOption>()
        val m3uCats: List<FavoriteCategory> = db.getFavoriteCategories()
        for (cat in m3uCats) {
            options.add(
                BeinFavoriteCategoryOption(
                    id = "$PREFIX_M3U${cat.id}",
                    displayTitle = cat.effectiveName("All Channels"),
                    subtitle = cat.playlistName,
                    channelCount = cat.channelCount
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
                val picked = pickChannelForNumber(channels, channelNumber) { it.name }
                if (picked != null) {
                    return@withContext BeinChannelTarget.M3uChannelTarget(picked)
                }
            }
        }

        if (isStalker || !isM3u) {
            val stalkerFav = db.getStalkerFavorites().firstOrNull {
                it.id == rawId && it.mediaType == StalkerMediaType.ITV && it.itemKind == StalkerItemKind.CATEGORY
            }
            if (stalkerFav != null) {
                val portal = db.getStalkerPortalById(stalkerFav.portalId) ?: return@withContext null
                var items = db.getCachedFavoriteCategoryStalkerItems(stalkerFav.id)
                    .filter { it.kind == StalkerItemKind.CHANNEL }
                if (items.isEmpty()) {
                    val fetched = fetchAndCacheStalkerCategory(db, portal, stalkerFav)
                    items = fetched.filter { it.kind == StalkerItemKind.CHANNEL }
                }
                val picked = pickChannelForNumber(items, channelNumber) { it.name }
                if (picked != null) {
                    return@withContext BeinChannelTarget.StalkerChannelTarget(portal, picked)
                }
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
            val (updatedPortal, rawJson) = client.fetchOrderedListRaw(
                portal = portal,
                mediaType = fav.mediaType,
                categoryId = fav.categoryId.ifBlank { "*" },
                page = 1,
                onSessionUpdated = { hs ->
                    db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                }
            )
            val origin = StalkerPortalClient.extractPortalOrigin(
                updatedPortal.endpointUrl ?: updatedPortal.portalUrl
            )
            val page = StalkerPortalClient.parseOrderedListJson(
                jsonText = rawJson,
                portalId = updatedPortal.id,
                portalOrigin = origin,
                mediaType = fav.mediaType,
                categoryId = fav.categoryId.ifBlank { "*" }
            )
            if (page.items.isNotEmpty()) {
                db.saveCachedFavoriteCategoryStalkerItems(fav.id, updatedPortal, page.items)
            }
            page.items
        }.getOrDefault(emptyList())
    }

    /**
     * Picks the exact channel corresponding to `beIN SPORTS N` (`1..9`).
     *
     * Primary rule: assumes the user's category already stores beIN channels 1..9 in order
     * (`items[channelNumber - 1]`). Verifies that candidate doesn't explicitly contradict
     * `channelNumber` (for instance, having `beIN Sports 3` where `2` should be). If it does
     * contradict or is out of bounds, searches for an explicit match to `channelNumber`.
     */
    internal fun <T> pickChannelForNumber(
        items: List<T>,
        channelNumber: Int,
        nameProvider: (T) -> String
    ): T? {
        if (items.isEmpty() || channelNumber !in 1..9) return null

        val targetIdx = channelNumber - 1
        if (targetIdx in items.indices) {
            val positional = items[targetIdx]
            val explicit = extractExplicitChannelNumber(nameProvider(positional))
            if (explicit == null || explicit == channelNumber) {
                return positional
            }
        }

        // Fallback if list indices shifted (e.g. News/4K header entry): find explicit N match
        val explicitMatches = items.filter { item ->
            extractExplicitChannelNumber(nameProvider(item)) == channelNumber
        }
        if (explicitMatches.isEmpty()) {
            return null
        }
        return explicitMatches.firstOrNull { item ->
            val lower = nameProvider(item).lowercase()
            !lower.contains("max") && !lower.contains("xtra") && !lower.contains("extra")
        } ?: explicitMatches.first()
    }

    internal fun extractExplicitChannelNumber(rawName: String): Int? {
        if (rawName.isBlank()) return null
        val normalized = BeinArabicEpgRepository.normalizeArabicDigits(rawName)
        val cleaned = NOISE_TOKEN_REGEX.replace(normalized, " ")
        val nums = EXPLICIT_NUMBER_REGEX.findAll(cleaned)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .filter { it in 1..25 }
            .toList()
        if (nums.isEmpty()) return null
        // When a single clear channel number exists (e.g. "beIN SPORTS 1 HD" -> [1]), return it.
        // If multiple numbers exist, prioritize trailing channel index near "sports"/"bein".
        return nums.last()
    }
}
