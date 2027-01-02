package com.example.ui.stalker

import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import android.util.LruCache
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.db.ZenDatabaseHelper
import com.example.data.image.TvImageLoader
import com.example.data.search.SearchMatcher
import com.example.data.stalker.StalkerCategory
import com.example.data.stalker.StalkerFavorite
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import com.example.data.stalker.StalkerPageResult
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.ui.adapter.StalkerBrowseAdapter
import com.example.ui.adapter.StalkerListItem
import com.example.ui.dialog.AddStalkerPortalDialog
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.TvGridLayoutManager
import com.example.ui.util.ZenMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class StalkerController(
    private val activity: FragmentActivity,
    private val db: ZenDatabaseHelper,
    private val stalkerClient: StalkerPortalClient,
    private val rvStalker: RecyclerView,
    private val layoutEmpty: View,
    private val progressLoading: ProgressBar,
    private val sidebarProvider: () -> View?,
    private val topBarTargetProvider: (() -> View?)? = null,
    private val onTopBarUpdate: () -> Unit,
    private val onBadgeUpdate: (String?) -> Unit,
    private val onOpenFromFavorites: () -> Unit,
    private val onContentFocusLockStart: (() -> Unit)? = null,
    private val onContentFocusReady: (() -> Unit)? = null,
    private val onBeforeTargetFocusRequest: (() -> Unit)? = null,
    private val onReturnToFavorites: () -> Unit,
    private val onFavoritesDirty: () -> Unit,
    private val onStateChanged: (() -> Unit)? = null,
    private val unifiedHomeMode: Boolean = false,
    private val onExitPortalToRoot: ((portalId: String?) -> Unit)? = null,
    private val onPortalsChanged: ((addedPortalId: String?) -> Unit)? = null,
    private val onClearSearchForNavigation: (() -> Unit)? = null,
    private val onLaunchPlayback: (
        streamUrl: String,
        headers: Map<String, String>,
        title: String,
        itemId: String,
        pos: Int,
        fromFavorites: Boolean,
        isVod: Boolean,
        subtitleUrl: String?,
        stalkerContext: com.example.data.stalker.StalkerPlaybackContext?,
        channelOpenDeadlineElapsedMs: Long
    ) -> Unit
) {

    var level: Int = 0
        private set
    var activePortal: StalkerPortal? = null
        private set
    var activeMediaType: StalkerMediaType = StalkerMediaType.ITV
        private set
    var activeCategory: StalkerCategory? = null
        private set
    var activeShow: StalkerMediaItem? = null
        private set
    var activeSeason: StalkerMediaItem? = null
        private set
    var returnToFavoritesOnBack: Boolean = false
        private set

    private val isLowRamDevice: Boolean = run {
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(memInfo) }
        am?.isLowRamDevice == true ||
            (am?.memoryClass ?: 128) <= 128 ||
            (memInfo.totalMem in 1L..(1536L * 1024L * 1024L))
    }
    @Volatile
    private var cachedPortals: List<StalkerPortal>? = null
    private val cachedPortalsById = ConcurrentHashMap<String, StalkerPortal>(4)
    private val cachedSectionCategories = LruCache<String, List<StalkerCategory>>(if (isLowRamDevice) 6 else 18)
    private val cachedStalkerFavItems = LruCache<String, List<StalkerMediaItem>>(if (isLowRamDevice) 4 else 16)
    private var unfilteredPortals: List<StalkerPortal> = emptyList()
    private var unfilteredSections: List<StalkerListItem.SectionRow> = emptyList()
    private var unfilteredCategories: List<StalkerCategory> = emptyList()
    private val loadedItems = ArrayList<StalkerMediaItem>()
    private val loadedItemKeys = HashSet<String>()
    private val unfilteredLevel3Items = ArrayList<StalkerMediaItem>()
    private var unfilteredLevel3HasMore = false
    private var unfilteredLevel3TotalItems = 0
    private var unfilteredLevel3ContextKey = ""
    private val unfilteredContainerItems = ArrayList<StalkerMediaItem>()
    private var unfilteredContainerHasMore = false
    private var unfilteredContainerTotalItems = 0
    private var unfilteredContainerContextKey = ""
    private val portalFavoriteIdsCache = ConcurrentHashMap<String, MutableSet<String>>(4)
    private val inFlightFavKeys = HashSet<String>()
    private val categoryCacheJobs = HashMap<String, Job>()
    private var showingCachedFavCategoryId: String? = null

    fun invalidateMemoryCaches(portalId: String? = null, favCatId: String? = null) {
        if (portalId == null && favCatId == null) {
            cachedPortals = null
            cachedPortalsById.clear()
            cachedSectionCategories.evictAll()
            cachedStalkerFavItems.evictAll()
            portalFavoriteIdsCache.clear()
            return
        }
        if (portalId != null) {
            cachedPortals = null
            cachedPortalsById.remove(portalId)
            portalFavoriteIdsCache.remove(portalId)
            val prefix = "cat_v2:$portalId:"
            cachedSectionCategories.snapshot().keys.forEach { key ->
                if (key.startsWith(prefix)) cachedSectionCategories.remove(key)
            }
        }
        if (favCatId != null) {
            cachedStalkerFavItems.remove(favCatId)
        }
    }

    /**
     * Warms up all saved Stalker portals' root section category lists (Live TV, Movies, Shows ONLY —
     * never enters categories inside them) and all cached Stalker favorite categories during splash.
     * Completely side-effect-free on active UI navigation state and safely bounded by timeouts.
     */
    suspend fun warmUpForSplash(
        portals: List<StalkerPortal>,
        stalkerFavorites: List<StalkerFavorite>,
        perRequestTimeoutMs: Long = 4_000L
    ) = coroutineScope {
        cachedPortals = portals
        cachedPortalsById.clear()
        for (p in portals) {
            cachedPortalsById[p.id] = p
        }

        val favSem = Semaphore(if (isLowRamDevice) 2 else 4)
        val favCatJobs = stalkerFavorites
            .filter { it.itemKind == StalkerItemKind.CATEGORY }
            .map { fav ->
                async(Dispatchers.IO) {
                    favSem.withPermit {
                        runCatching {
                            val items = db.getCachedFavoriteCategoryStalkerItems(fav.id, null)
                            if (items.isNotEmpty()) {
                                withContext(Dispatchers.Main) {
                                    if (!activity.isFinishing && !activity.isDestroyed) {
                                        cachedStalkerFavItems.put(fav.id, items)
                                    }
                                }
                            }
                        }
                    }
                }
            }

        val sectionTypes = arrayOf(StalkerMediaType.ITV, StalkerMediaType.VOD, StalkerMediaType.SERIES)

        val portalJobs = portals.map { initialPortal ->
            async(Dispatchers.IO) {
                if (!prefetchInFlightPortals.add(initialPortal.id)) return@async
                try {
                    val missing = sectionTypes.filter { mt ->
                        val ck = "cat_v2:${initialPortal.id}:${mt.apiType}"
                        db.playlistCache.getStalkerCache(ck) == null
                    }
                    val favIds = db.getStalkerFavoriteIds(initialPortal.id)
                    val fetchedPortalMap = HashMap<StalkerMediaType, Pair<StalkerPortal, String>>()
                    var latestPortal = initialPortal

                    // Prime session once before parallelizing missing section fetches so unauthenticated portals
                    // never trigger 3 concurrent handshakes.
                    val missingIterator = missing.iterator()
                    if (latestPortal.lastToken.isNullOrBlank() && missingIterator.hasNext()) {
                        val firstType = missingIterator.next()
                        runCatching {
                            val fetchedPair = withTimeoutOrNull(perRequestTimeoutMs) {
                                stalkerClient.fetchCategoriesRaw(latestPortal, firstType) { hs ->
                                    db.updateStalkerPortalSession(initialPortal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                                }
                            }
                            if (fetchedPair != null) {
                                latestPortal = fetchedPair.first
                                fetchedPortalMap[firstType] = fetchedPair
                                db.playlistCache.putStalkerCache("cat_v2:${initialPortal.id}:${firstType.apiType}", initialPortal.id, fetchedPair.second)
                            }
                        }
                    }

                    val remainingMissing = missing.filterNot { fetchedPortalMap.containsKey(it) }
                    if (remainingMissing.isNotEmpty() && !StalkerPortalClient.isHostRateLimited(latestPortal)) {
                        val remSem = Semaphore(2)
                        remainingMissing.map { mt ->
                            async(Dispatchers.IO) {
                                remSem.withPermit {
                                    runCatching {
                                        val fetchedPair = withTimeoutOrNull(perRequestTimeoutMs) {
                                            stalkerClient.fetchCategoriesRaw(latestPortal, mt) { hs ->
                                                db.updateStalkerPortalSession(initialPortal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                                            }
                                        }
                                        if (fetchedPair != null) {
                                            db.playlistCache.putStalkerCache("cat_v2:${initialPortal.id}:${mt.apiType}", initialPortal.id, fetchedPair.second)
                                            mt to fetchedPair
                                        } else null
                                    }.getOrNull()
                                }
                            }
                        }.awaitAll().filterNotNull().forEach { (mt, pair) ->
                            latestPortal = pair.first
                            fetchedPortalMap[mt] = pair
                        }
                    } else {
                        for (mt in remainingMissing) {
                            runCatching {
                                val fetchedPair = withTimeoutOrNull(perRequestTimeoutMs) {
                                    stalkerClient.fetchCategoriesRaw(latestPortal, mt) { hs ->
                                        db.updateStalkerPortalSession(initialPortal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                                    }
                                }
                                if (fetchedPair != null) {
                                    latestPortal = fetchedPair.first
                                    fetchedPortalMap[mt] = fetchedPair
                                    db.playlistCache.putStalkerCache("cat_v2:${initialPortal.id}:${mt.apiType}", initialPortal.id, fetchedPair.second)
                                }
                            }
                        }
                    }

                    for (mediaType in sectionTypes) {
                        val cacheKey = "cat_v2:${initialPortal.id}:${mediaType.apiType}"
                        val rawJson = fetchedPortalMap[mediaType]?.second
                            ?: db.playlistCache.getStalkerCache(cacheKey)
                            ?: continue
                        runCatching {
                            val allCategoryLabel = getAllCategoryTitle(mediaType)
                            val rawCats = StalkerPortalClient.parseCategoriesJson(rawJson, mediaType)
                            val allCatId = db.buildStalkerFavoriteId(initialPortal.id, mediaType, StalkerItemKind.CATEGORY, "*")
                            val combined = ArrayList<StalkerCategory>(rawCats.size + 1)
                            if (rawCats.none { it.isAllCategory }) {
                                combined.add(
                                    StalkerCategory(
                                        id = "*",
                                        title = allCategoryLabel,
                                        mediaType = mediaType,
                                        isAllCategory = true,
                                        isFavorite = favIds.contains(allCatId)
                                    )
                                )
                            }
                            for (cat in rawCats) {
                                val favId = db.buildStalkerFavoriteId(initialPortal.id, mediaType, StalkerItemKind.CATEGORY, cat.id)
                                val displayTitle = if (cat.isAllCategory) allCategoryLabel else cat.title
                                combined.add(cat.copy(title = displayTitle, isFavorite = favIds.contains(favId)))
                            }
                            withContext(Dispatchers.Main) {
                                if (!activity.isFinishing && !activity.isDestroyed) {
                                    portalFavoriteIdsCache[initialPortal.id] = HashSet(favIds)
                                    cachedPortalsById[latestPortal.id] = latestPortal
                                    cachedSectionCategories.put(cacheKey, combined)
                                }
                            }
                        }
                    }
                } finally {
                    prefetchInFlightPortals.remove(initialPortal.id)
                }
            }
        }

        favCatJobs.awaitAll()
        portalJobs.awaitAll()
    }
    private var nextPage = 1
    private var hasMore = false
    private var loadingMore = false
    private var totalItems = 0
    private var activeSearchQuery = ""
    private var pendingDrillForward: Boolean? = null
    private var fetchJob: Job? = null
    private var pageJob: Job? = null
    private var searchFilterJob: Job? = null
    private var catalogBgJob: Job? = null
    private var catalogBgCancelHandle: StalkerPortalClient.CancellationHandle? = null
    private var hybridSearchJob: Job? = null
    private var hybridSearchCancelHandle: StalkerPortalClient.CancellationHandle? = null
    private var serverSearchNextPage: Int = 0
    private var serverSearchHasMore: Boolean = false
    private var serverSearchQuery: String = ""
    private var serverSearchTotal: Int = 0
    private var serverSearchContextKey: String = ""
    private var catalogPersistJob: Job? = null
    private var warmFastCatalogJob: Job? = null
    private var openFavoriteJob: Job? = null
    private var playMediaJob: Job? = null
    private var activeFastCatalog: StalkerFastCatalog? = null
    private var catalogBackedActive: Boolean = false
    private var catalogContextKey: String = ""
    private var catalogWindowOffset: Int = 0
    private var catalogHasMoreLocal: Boolean = false
    private var catalogServerHasMore: Boolean = false
    private var catalogNextServerPage: Int = 1
    private var loadGeneration: Int = 0
    private var latestConfig: Configuration? = null
    private var progressShowRunnable: Runnable? = null

    private fun cancelBackgroundCatalogIndexer() {
        catalogBgCancelHandle?.cancel()
        catalogBgCancelHandle = null
        catalogBgJob?.cancel()
        catalogBgJob = null
    }

    private fun cancelHybridSearch() {
        hybridSearchCancelHandle?.cancel()
        hybridSearchCancelHandle = null
        hybridSearchJob?.cancel()
        hybridSearchJob = null
    }

    private fun resetServerSearchState() {
        cancelHybridSearch()
        serverSearchNextPage = 0
        serverSearchHasMore = false
        serverSearchQuery = ""
        serverSearchTotal = 0
        serverSearchContextKey = ""
    }

    private val prefetchInFlightPortals = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun prefetchPortalCategoriesAndExpiration(portal: StalkerPortal) {
        val pid = portal.id
        if (!prefetchInFlightPortals.add(pid)) return
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                var currentPortal = cachedPortalsById[pid] ?: portal
                val sectionTypes = arrayOf(StalkerMediaType.ITV, StalkerMediaType.VOD, StalkerMediaType.SERIES)
                val missing = sectionTypes.filter { mt ->
                    val ck = "cat_v2:$pid:${mt.apiType}"
                    cachedSectionCategories.get(ck) == null && db.playlistCache.getStalkerCache(ck) == null
                }

                // Helper to fetch and cache a single missing section
                suspend fun fetchAndCacheSection(targetPortal: StalkerPortal, mediaType: StalkerMediaType): StalkerPortal? {
                    return runCatching {
                        val ck = "cat_v2:$pid:${mediaType.apiType}"
                        val (up, rawJson) = stalkerClient.fetchCategoriesRaw(targetPortal, mediaType) { hs ->
                            db.updateStalkerPortalSession(pid, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                        }
                        if (rawJson.isBlank()) return@runCatching up
                        db.playlistCache.putStalkerCache(ck, pid, rawJson)
                        val allLabel = getAllCategoryTitle(mediaType)
                        val rawCats = StalkerPortalClient.parseCategoriesJson(rawJson, mediaType)
                        if (rawCats.isEmpty()) return@runCatching up
                        val favIds = db.getStalkerFavoriteIds(pid)
                        val allCatId = db.buildStalkerFavoriteId(pid, mediaType, StalkerItemKind.CATEGORY, "*")
                        val combined = ArrayList<StalkerCategory>(rawCats.size + 1)
                        if (rawCats.none { it.isAllCategory }) {
                            combined.add(
                                StalkerCategory(
                                    id = "*",
                                    title = allLabel,
                                    mediaType = mediaType,
                                    isAllCategory = true,
                                    isFavorite = favIds.contains(allCatId)
                                )
                            )
                        }
                        for (cat in rawCats) {
                            val favId = db.buildStalkerFavoriteId(pid, mediaType, StalkerItemKind.CATEGORY, cat.id)
                            val displayTitle = if (cat.isAllCategory) allLabel else cat.title
                            combined.add(cat.copy(title = displayTitle, isFavorite = favIds.contains(favId)))
                        }
                        withContext(Dispatchers.Main) {
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                portalFavoriteIdsCache[pid] = HashSet(favIds)
                                cachedPortalsById[up.id] = up
                                cachedSectionCategories.put(ck, combined)
                            }
                        }
                        up
                    }.getOrNull()
                }

                // Prime session once before parallelizing remaining fetches when token is missing
                val toFetch = if (currentPortal.lastToken.isNullOrBlank() && missing.isNotEmpty()) {
                    fetchAndCacheSection(currentPortal, missing.first())?.let { currentPortal = it }
                    missing.drop(1)
                } else {
                    missing
                }

                if (toFetch.isNotEmpty()) {
                    val rateLimited = StalkerPortalClient.isHostRateLimited(currentPortal)
                    val sem = Semaphore(if (rateLimited) 1 else 2)
                    toFetch.map { mediaType ->
                        async(Dispatchers.IO) {
                            sem.withPermit { fetchAndCacheSection(currentPortal, mediaType) }
                        }
                    }.awaitAll().filterNotNull().lastOrNull()?.let { currentPortal = it }
                }

                if (currentPortal.expirationDate.isNullOrBlank() && !currentPortal.endpointUrl.isNullOrBlank()) {
                    runCatching {
                        val exp = stalkerClient.fetchPortalExpirationDate(currentPortal) { hs ->
                            db.updateStalkerPortalSession(pid, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                        }
                        if (!exp.isNullOrBlank()) {
                            db.updateStalkerPortalExpiration(pid, exp)
                            val updated = (cachedPortalsById[pid] ?: currentPortal).copy(expirationDate = exp)
                            withContext(Dispatchers.Main) {
                                cachedPortalsById[pid] = updated
                                cachedPortals = null
                                if (activePortal?.id == pid) activePortal = updated
                            }
                        }
                    }
                }
            } finally {
                prefetchInFlightPortals.remove(pid)
            }
        }
    }

    private fun scheduleProgressLoading(expectedGen: Int, delayMs: Long = 260L) {
        cancelPendingProgressLoading()
        val r = Runnable {
            progressShowRunnable = null
            if (expectedGen == loadGeneration && !activity.isFinishing && !activity.isDestroyed) {
                progressLoading.visibility = View.VISIBLE
            }
        }
        progressShowRunnable = r
        progressLoading.postDelayed(r, delayMs)
    }

    private fun cancelPendingProgressLoading() {
        progressShowRunnable?.let {
            progressLoading.removeCallbacks(it)
            progressShowRunnable = null
        }
    }

    private fun hideProgressLoading() {
        cancelPendingProgressLoading()
        if (progressLoading.visibility != View.GONE) {
            progressLoading.visibility = View.GONE
        }
    }

    private val isTvDevice: Boolean = MobileScreenHelper.isTelevisionDevice(activity)
    private val spanByViewType = IntArray(6) { 6 }
    internal var posterColumnsCount: Int = 2
        private set
    private var preloadedFrontierItemIdx: Int = -1
    private var restoreFocusGeneration: Long = 0L
    private var activeRestoreFocusCleanup: (() -> Unit)? = null
    private var currentImageHeaders: Map<String, String> = emptyMap()

    companion object {
        const val INITIAL_PRELOAD_ROWS = 9
        const val LOOKAHEAD_ROWS_FROM_LAST_VISIBLE = 6
        const val DISPLAY_WINDOW_SIZE = 120
        const val APPEND_WINDOW_SIZE = 80
        private const val BG_MAX_PAGES = 4000
        private const val BG_MAX_ITEMS = 60_000
        private const val HUGE_CATALOG_THRESHOLD = 2_000
        private const val BG_HUGE_VOD_PREFETCH_PAGES = 30
        private const val BG_HUGE_VOD_PREFETCH_ITEMS = 420
        private const val SERVER_SEARCH_DEBOUNCE_MS = 180L
        private const val SERVER_SEARCH_EAGER_MAX_PAGE = 6
        private const val RESTORE_FOCUS_PATIENCE_MS = 8000L
        private const val RESTORE_FOCUS_POLL_INTERVAL_MS = 80L

        internal fun isStaleTruncatedMeta(
            isAllCategory: Boolean,
            meta: com.example.data.db.PlaylistCacheHelper.StalkerCatalogMeta?
        ): Boolean {
            if (meta == null || !isAllCategory || !meta.isComplete) return false
            return (meta.maxPage in 195..205 && meta.cachedCount >= 2600) ||
                (meta.cachedCount in 3100..3300) ||
                (meta.totalItems > meta.cachedCount + 14)
        }

        internal fun computeTargetFrontierRow(
            lastVisiblePos: Int,
            columns: Int,
            isInitial: Boolean
        ): Int {
            val safeCols = columns.coerceAtLeast(1)
            if (isInitial) {
                return INITIAL_PRELOAD_ROWS - 1
            }
            if (lastVisiblePos < 0) return -1
            val lastVisibleRow = lastVisiblePos / safeCols
            return lastVisibleRow + LOOKAHEAD_ROWS_FROM_LAST_VISIBLE
        }
    }

    private var lastPortalPos: Int = RecyclerView.NO_POSITION
    private var lastPortalId: String? = null
    private var lastSectionType: StalkerMediaType? = null
    private var lastCategoryPos: Int = RecyclerView.NO_POSITION
    private var lastCategoryId: String? = null
    private var lastShowPos: Int = RecyclerView.NO_POSITION
    private var lastShowId: String? = null
    private var lastSeasonPos: Int = RecyclerView.NO_POSITION
    private var lastSeasonId: String? = null

    val adapter: StalkerBrowseAdapter = StalkerBrowseAdapter(
        onPortalClick = { portal -> openPortal(portal) },
        onPortalLongClick = { portal -> showPortalOptionsMenu(portal) },
        onSectionClick = { mediaType -> openSection(mediaType) },
        onCategoryClick = { category -> openCategory(category) },
        onCategoryLongClick = { category, pos -> toggleCategoryFavorite(category, pos) },
        onMediaClick = { item, pos -> onMediaItemActivated(item, pos) },
        onMediaLongClick = { item, pos -> toggleMediaFavorite(item, pos) },
        onNearEndReached = {
            if (level >= 3 && hasMore && !loadingMore && showingCachedFavCategoryId == null) {
                loadNextPage()
            }
        },
        onMediaFocused = { pos ->
            if (level >= 3 && activeMediaType != StalkerMediaType.ITV) {
                val safeCols = posterColumnsCount.coerceAtLeast(1)
                val focusedTargetRow = pos / safeCols + LOOKAHEAD_ROWS_FROM_LAST_VISIBLE
                val lastVisible = (rvStalker.layoutManager as? GridLayoutManager)
                    ?.findLastVisibleItemPosition()
                    ?.takeIf { it != RecyclerView.NO_POSITION }
                    ?: pos
                val visibleTargetRow = computeTargetFrontierRow(lastVisible, safeCols, isInitial = false)
                preloadPosterRowsUpTo(maxOf(focusedTargetRow, visibleTargetRow))
            }
        }
    )

    init {
        recomputeSpanSizes(activity.resources.configuration)
        val gridLm = TvGridLayoutManager(activity, 12, sidebarProvider, topBarTargetProvider).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    if (position !in 0 until adapter.itemCount) return 12
                    val type = adapter.getItemViewType(position)
                    return if (type in spanByViewType.indices) spanByViewType[type] else 6
                }
            }.apply {
                isSpanIndexCacheEnabled = true
                isSpanGroupIndexCacheEnabled = true
            }
        }
        rvStalker.layoutManager = gridLm
        rvStalker.adapter = adapter
        rvStalker.setHasFixedSize(false)
        rvStalker.setItemViewCacheSize(if (isLowRamDevice) 3 else 8)
        rvStalker.recycledViewPool.setMaxRecycledViews(StalkerBrowseAdapter.VIEW_TYPE_CATEGORY, if (isLowRamDevice) 10 else 20)
        rvStalker.recycledViewPool.setMaxRecycledViews(StalkerBrowseAdapter.VIEW_TYPE_CHANNEL, if (isLowRamDevice) 8 else 14)
        rvStalker.recycledViewPool.setMaxRecycledViews(StalkerBrowseAdapter.VIEW_TYPE_FAV_CHANNEL, if (isLowRamDevice) 8 else 14)
        rvStalker.recycledViewPool.setMaxRecycledViews(StalkerBrowseAdapter.VIEW_TYPE_MEDIA_POSTER, if (isLowRamDevice) 12 else 24)
        rvStalker.itemAnimator = null

        rvStalker.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                val fastFling = newState == RecyclerView.SCROLL_STATE_SETTLING
                adapter.setScrolling(fastFling)
                TvImageLoader.get(activity).setPreloadsPaused(fastFling)
                if (newState == RecyclerView.SCROLL_STATE_IDLE &&
                    level >= 3 &&
                    activeMediaType != StalkerMediaType.ITV
                ) {
                    sweepPosterPreloadsIfVisible()
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val lastVisible = gridLm.findLastVisibleItemPosition()
                if (lastVisible != RecyclerView.NO_POSITION) {
                    if (level >= 3 && activeMediaType != StalkerMediaType.ITV &&
                        recyclerView.scrollState != RecyclerView.SCROLL_STATE_SETTLING
                    ) {
                        val targetRow = computeTargetFrontierRow(lastVisible, posterColumnsCount, isInitial = false)
                        preloadPosterRowsUpTo(targetRow)
                    }
                    if (level >= 3 && hasMore && !loadingMore && showingCachedFavCategoryId == null &&
                        lastVisible >= adapter.itemCount - 8
                    ) {
                        loadNextPage()
                    }
                }
            }
        })
    }

    private fun recomputeSpanSizes(config: Configuration) {
        if (isTvDevice) {
            val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
            if (!isLandscape) {
                for (i in spanByViewType.indices) spanByViewType[i] = 12
                posterColumnsCount = 1
                return
            }
            val wideTv = config.screenWidthDp >= 700
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_PORTAL] = 6
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_SECTION] = 4
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_CATEGORY] = 6
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_CHANNEL] = if (wideTv) 4 else 6
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_FAV_CHANNEL] = if (wideTv) 4 else 6
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_MEDIA_POSTER] = if (wideTv) 3 else 6
            posterColumnsCount = 12 / spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_MEDIA_POSTER]
            return
        }

        val contentW = MobileScreenHelper.getEffectiveContentWidthDp(activity, config)
        if (MobileScreenHelper.isPortrait(activity, config)) {
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_PORTAL] = 12
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_SECTION] = 12
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_CATEGORY] = 12
            val twoCol = if (contentW >= 280) 6 else 12
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_CHANNEL] = twoCol
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_FAV_CHANNEL] = twoCol
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_MEDIA_POSTER] = twoCol
        } else {
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_PORTAL] = if (contentW >= 500) 6 else 12
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_CATEGORY] = if (contentW >= 500) 6 else 12
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_SECTION] = if (contentW >= 460) 4 else 6
            val chSpan = if (contentW >= 520) 4 else 6
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_CHANNEL] = chSpan
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_FAV_CHANNEL] = chSpan
            spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_MEDIA_POSTER] = when {
                contentW >= 620 -> 3
                contentW >= 420 -> 4
                else -> 6
            }
        }
        posterColumnsCount = 12 / spanByViewType[StalkerBrowseAdapter.VIEW_TYPE_MEDIA_POSTER]
    }

    private fun updateAdapterImageHeaders(headers: Map<String, String>) {
        currentImageHeaders = headers
        adapter.setImageHeaders(headers)
    }

    private var deferredPosterPreloadGen: Int = -1
    private val deferredPosterPreloadRunnable = Runnable {
        if (deferredPosterPreloadGen == loadGeneration &&
            !activity.isFinishing &&
            !activity.isDestroyed &&
            rvStalker.isAttachedToWindow
        ) {
            resetAndTriggerInitialPosterPreload()
        }
    }

    fun preWarmFavoriteViewHolders() {
        if (activity.isFinishing || activity.isDestroyed) return
        val pool = rvStalker.recycledViewPool
        val favTarget = if (isLowRamDevice) 4 else 6
        val posterTarget = if (isLowRamDevice) 4 else 6
        runCatching {
            val missingFav = (favTarget - pool.getRecycledViewCount(StalkerBrowseAdapter.VIEW_TYPE_FAV_CHANNEL)).coerceAtLeast(0)
            repeat(missingFav) {
                pool.putRecycledView(adapter.createViewHolder(rvStalker, StalkerBrowseAdapter.VIEW_TYPE_FAV_CHANNEL))
            }
            val missingPoster = (posterTarget - pool.getRecycledViewCount(StalkerBrowseAdapter.VIEW_TYPE_MEDIA_POSTER)).coerceAtLeast(0)
            repeat(missingPoster) {
                pool.putRecycledView(adapter.createViewHolder(rvStalker, StalkerBrowseAdapter.VIEW_TYPE_MEDIA_POSTER))
            }
        }
    }

    private fun scheduleDeferredPosterPreload(expectedGen: Int) {
        rvStalker.removeCallbacks(deferredPosterPreloadRunnable)
        deferredPosterPreloadGen = expectedGen
        rvStalker.postDelayed(deferredPosterPreloadRunnable, 260L)
    }

    private fun resetAndTriggerInitialPosterPreload() {
        rvStalker.removeCallbacks(deferredPosterPreloadRunnable)
        preloadedFrontierItemIdx = -1
        if (level >= 3 && activeMediaType != StalkerMediaType.ITV) {
            val lastVisible = (rvStalker.layoutManager as? GridLayoutManager)
                ?.findLastVisibleItemPosition()
                ?.takeIf { it != RecyclerView.NO_POSITION }
                ?: -1
            val targetRow = if (lastVisible > 0) {
                computeTargetFrontierRow(lastVisible, posterColumnsCount, isInitial = false)
            } else {
                computeTargetFrontierRow(0, posterColumnsCount, isInitial = true)
            }
            preloadPosterRowsUpTo(targetRow)
        }
    }

    fun sweepPosterPreloadsIfVisible() {
        if (level < 3 || activeMediaType == StalkerMediaType.ITV) return
        if (rvStalker.visibility != View.VISIBLE || adapter.itemCount == 0) return
        val lastVisible = (rvStalker.layoutManager as? GridLayoutManager)
            ?.findLastVisibleItemPosition()
            ?.takeIf { it != RecyclerView.NO_POSITION }
            ?: 0
        val focusedChildPos = rvStalker.focusedChild?.let { child ->
            rvStalker.getChildAdapterPosition(child).takeIf { it != RecyclerView.NO_POSITION }
        } ?: -1
        val anchorPos = maxOf(lastVisible, focusedChildPos)
        val targetRow = computeTargetFrontierRow(anchorPos, posterColumnsCount, isInitial = anchorPos == 0)
        preloadPosterRowsUpTo(targetRow)
    }

    private fun preloadPosterRowsUpTo(targetRow: Int) {
        val loader = TvImageLoader.get(activity)
        if (loader.arePreloadsPaused()) return
        val rows = adapter.currentList
        if (rows.isEmpty() || targetRow < 0) return
        val cols = posterColumnsCount.coerceAtLeast(1)
        val endIdx = ((targetRow + 1) * cols - 1).coerceAtMost(rows.lastIndex)
        if (endIdx <= preloadedFrontierItemIdx) return
        val startIdx = (preloadedFrontierItemIdx + 1).coerceAtLeast(0)
        preloadedFrontierItemIdx = endIdx
        for (idx in startIdx..endIdx) {
            val row = rows[idx] as? StalkerListItem.MediaRow ?: continue
            if (row.item.kind == StalkerItemKind.CHANNEL) continue
            loader.preloadPoster(
                context = activity,
                url = row.item.logoUrl,
                headers = currentImageHeaders,
                persistInStorage = row.item.isFavorite
            )
        }
    }

    private fun getAllCategoryTitle(mediaType: StalkerMediaType = activeMediaType): String {
        return when (mediaType) {
            StalkerMediaType.ITV -> runCatching { activity.getString(R.string.category_all) }.getOrDefault("All Channels")
            StalkerMediaType.VOD -> runCatching { activity.getString(R.string.category_all_movies) }.getOrDefault("All Movies")
            StalkerMediaType.SERIES -> runCatching { activity.getString(R.string.category_all_shows) }.getOrDefault("All Shows")
        }
    }

    private fun normalizeAllCategoryTitle(cat: StalkerCategory): StalkerCategory {
        if (!cat.isAllCategory && !StalkerPortalClient.isAllCategoryId(cat.id)) return cat
        val targetTitle = getAllCategoryTitle(cat.mediaType)
        return if (cat.title == targetTitle && cat.isAllCategory) {
            cat
        } else {
            cat.copy(title = targetTitle, isAllCategory = true)
        }
    }

    fun getTopBarTitle(): String {
        val portalName = activePortal?.name ?: ""
        return when (level) {
            0 -> activity.getString(if (unifiedHomeMode) R.string.nav_home else R.string.nav_stalker)
            1 -> portalName
            2 -> ""
            3 -> activeCategory?.let { normalizeAllCategoryTitle(it).title } ?: getAllCategoryTitle()
            4 -> activeShow?.name ?: portalName
            else -> activeSeason?.name ?: activeShow?.name ?: portalName
        }
    }

    fun getBreadcrumbLabel(): String {
        if (returnToFavoritesOnBack && ((level == 3 && activeShow == null) || level == 4)) {
            return activity.getString(R.string.nav_favorites)
        }
        return when (level) {
            1 -> activity.getString(if (unifiedHomeMode) R.string.nav_home else R.string.nav_stalker)
            2 -> activePortal?.name ?: "Portal"
            3 -> activeMediaType.label
            4 -> activeCategory?.title ?: activeMediaType.label
            else -> activeShow?.name ?: "Seasons"
        }
    }

    private fun buildLevel3ContextKey(): String =
        "${activePortal?.id}|${activeMediaType.name}|${activeCategory?.id}"

    private fun buildLevel3CatalogKey(
        portalId: String = activePortal?.id.orEmpty(),
        mediaType: StalkerMediaType = activeMediaType,
        catId: String = activeCategory?.id ?: "*"
    ): String = "cat_v3:$portalId:${mediaType.apiType}:$catId"

    private fun buildContainerContextKey(): String =
        "$level|${activePortal?.id}|${activeMediaType.name}|${activeShow?.id}|${activeSeason?.id}"

    private fun resetSearchForNavigation() {
        searchFilterJob?.cancel()
        if (activeSearchQuery.isNotEmpty()) {
            activeSearchQuery = ""
        }
        onClearSearchForNavigation?.invoke()
    }

    fun syncSearchQuerySilently(query: String) {
        activeSearchQuery = query.trim()
    }

    fun hasActiveFastCatalog(): Boolean =
        level == 3 && activeFastCatalog?.let { it.contextKey == catalogContextKey && it.size > 0 } == true

    private fun getOrCreateFastCatalog(
        catCtxKey: String,
        portalId: String,
        mediaType: StalkerMediaType,
        catId: String,
        isAllCategory: Boolean
    ): StalkerFastCatalog {
        val existing = activeFastCatalog
        if (existing != null && existing.contextKey == catCtxKey) {
            return existing
        }
        val created = StalkerFastCatalog(
            contextKey = catCtxKey,
            portalId = portalId,
            mediaType = mediaType,
            categoryId = catId,
            isAllCategory = isAllCategory
        )
        activeFastCatalog = created
        return created
    }

    private fun clearFastCatalogState() {
        warmFastCatalogJob?.cancel()
        warmFastCatalogJob = null
        activeFastCatalog?.clear()
        activeFastCatalog = null
    }

    private fun startWarmFastCatalogHydration(
        catalog: StalkerFastCatalog,
        catCtxKey: String,
        expectedGen: Int,
        startOffset: Int = 0
    ) {
        warmFastCatalogJob?.cancel()
        warmFastCatalogJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                var offset = startOffset.coerceAtLeast(0)
                val chunk = 1500
                while (expectedGen == loadGeneration && level == 3 && catalogContextKey == catCtxKey) {
                    val rows = db.playlistCache.getStalkerCatalogWindow(
                        contextKey = catCtxKey,
                        offset = offset,
                        limit = chunk
                    )
                    if (rows.isEmpty()) break
                    catalog.ingestBatch(rows)
                    offset += rows.size
                    if (rows.size < chunk) break
                    kotlinx.coroutines.yield()
                }
                if (expectedGen == loadGeneration && level == 3 && catalogContextKey == catCtxKey) {
                    val meta = db.playlistCache.getStalkerCatalogMeta(catCtxKey)
                    if (meta != null && meta.isComplete && !isStaleTruncatedMeta(catalog.isAllCategory, meta)) {
                        catalog.markCompleted(meta.totalItems, meta.maxPage)
                    } else if (meta != null) {
                        catalog.totalReported = maxOf(catalog.totalReported, meta.totalItems, catalog.size)
                        catalog.maxPage = maxOf(catalog.maxPage, meta.maxPage)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Best effort hydration
            }
        }
    }

    fun resetToRoot() {
        loadGeneration++
        fetchJob?.cancel()
        pageJob?.cancel()
        searchFilterJob?.cancel()
        cancelBackgroundCatalogIndexer()
        resetServerSearchState()
        openFavoriteJob?.cancel()
        playMediaJob?.cancel()
        playMediaJob = null
        clearFastCatalogState()
        catalogBackedActive = false
        catalogContextKey = ""
        catalogWindowOffset = 0
        catalogHasMoreLocal = false
        level = 0
        showingCachedFavCategoryId = null
        adapter.showCachedChannelLogos = false
        adapter.hideFavoriteStars = false
        returnToFavoritesOnBack = false
        activePortal = null
        activeCategory = null
        activeShow = null
        activeSeason = null
        hasMore = false
        loadingMore = false
        pendingDrillForward = null
        ZenMotion.cancelPendingPreDrawAnim(rvStalker)
        ZenMotion.cancelViewZeroScale(rvStalker)
        rvStalker.animate().cancel()
        rvStalker.alpha = 1f
        rvStalker.translationX = 0f
        rvStalker.scaleX = 1f
        rvStalker.scaleY = 1f
        rvStalker.visibility = View.GONE
        onBadgeUpdate(null)
    }

    private fun restorePortalUiFocus() {
        if (activity.isFinishing || activity.isDestroyed) return
        when {
            rvStalker.visibility == View.VISIBLE && adapter.itemCount > 0 -> rvStalker.requestFocus()
            else -> topBarTargetProvider?.invoke()?.requestFocus()
        }
    }

    fun showAddPortalDialog(
        initialUrl: String = "",
        initialMac: String = "",
        initialName: String = "",
        hostDialog: android.app.Dialog? = null,
        hostContainer: ViewGroup? = null
    ) {
        AddStalkerPortalDialog(
            context = activity,
            initialUrl = initialUrl,
            initialMac = initialMac,
            initialName = initialName,
            hostDialog = hostDialog,
            hostContainer = hostContainer,
            onCancelledOrDismissed = { restorePortalUiFocus() }
        ) { name, portalUrl, macAddress ->
            connectAndSavePortal(name, portalUrl, macAddress)
        }.show()
    }

    private fun connectAndSavePortal(name: String, portalUrl: String, macAddress: String) {
        val tempPortal = StalkerPortal(
            id = UUID.randomUUID().toString(),
            name = name,
            portalUrl = portalUrl,
            endpointUrl = null,
            macAddress = macAddress,
            serialNumber = StalkerPortalClient.deriveSerialNumber(macAddress),
            deviceId = StalkerPortalClient.deriveDeviceId(macAddress, "DEV1"),
            lastToken = null
        )

        progressLoading.visibility = View.VISIBLE
        activity.lifecycleScope.launch {
            try {
                val hs = withContext(Dispatchers.IO) {
                    stalkerClient.connectAndHandshake(tempPortal)
                }
                val verified = tempPortal.copy(
                    endpointUrl = hs.endpointUrl,
                    lastToken = hs.token,
                    stbModel = hs.stbModel,
                    expirationDate = hs.expirationDate
                )
                val savedPortal = withContext(Dispatchers.IO) {
                    db.insertStalkerPortal(verified)
                }
                cachedPortals = null
                cachedPortalsById[savedPortal.id] = savedPortal
                progressLoading.visibility = View.GONE
                returnToFavoritesOnBack = false
                if (unifiedHomeMode) {
                    onPortalsChanged?.invoke(savedPortal.id)
                } else {
                    loadPortals(focusGrid = true)
                }
                // Warm expiration date and all 3 section category lists right after saving
                prefetchPortalCategoriesAndExpiration(savedPortal)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                progressLoading.visibility = View.GONE
                val errDialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
                    .setTitle(activity.getString(R.string.stalker_portal_error_title))
                    .setMessage(
                        "Couldn't connect to $portalUrl (${e.message ?: "unreachable"}). You can still save it or edit your details."
                    )
                    .setPositiveButton("Save Anyway") { d, _ ->
                        d.dismiss()
                        activity.lifecycleScope.launch {
                            val savedPortal = withContext(Dispatchers.IO) { db.insertStalkerPortal(tempPortal) }
                            cachedPortals = null
                            cachedPortalsById[savedPortal.id] = savedPortal
                            returnToFavoritesOnBack = false
                            if (unifiedHomeMode) {
                                onPortalsChanged?.invoke(savedPortal.id)
                            } else {
                                loadPortals(focusGrid = true)
                            }
                        }
                    }
                    .setNegativeButton("Edit") { d, _ ->
                        d.dismiss()
                        showAddPortalDialog(portalUrl, macAddress, name)
                    }
                    .setNeutralButton("Cancel") { d, _ ->
                        d.dismiss()
                        restorePortalUiFocus()
                    }
                    .setOnCancelListener { restorePortalUiFocus() }
                    .create()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    val unregister = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(errDialog) { newConfig ->
                        errDialog.window?.let { win ->
                            val (screenW, _) = com.example.ui.dialog.ZenDialogSpec.effectiveDisplaySizePx(activity, newConfig)
                            val dm = activity.resources.displayMetrics
                            val targetW = minOf((440 * dm.density).toInt(), (screenW * 0.88f).toInt())
                            win.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
                        }
                    }
                    errDialog.setOnDismissListener { unregister() }
                    errDialog.show()
                    errDialog.window?.let { win ->
                        win.setBackgroundDrawableResource(R.drawable.bg_dialog)
                        MobileScreenHelper.applyImmersiveFullscreen(win, activity)
                        val dm = activity.resources.displayMetrics
                        val targetW = minOf((440 * dm.density).toInt(), (dm.widthPixels * 0.88f).toInt())
                        win.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
                    }
                    errDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
                        ContextCompat.getColor(activity, R.color.zen_gold)
                    )
                    val secColor = ContextCompat.getColor(activity, R.color.zen_text_secondary)
                    errDialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(secColor)
                    errDialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(secColor)
                }
            }
        }
    }

    fun loadPortals(
        focusGrid: Boolean = true,
        restorePortalId: String? = null,
        restorePortalPos: Int = RecyclerView.NO_POSITION
    ) {
        loadGeneration++
        fetchJob?.cancel()
        pageJob?.cancel()
        level = 0
        showingCachedFavCategoryId = null
        adapter.showCachedChannelLogos = false
        adapter.hideFavoriteStars = false
        returnToFavoritesOnBack = false
        activePortal = null
        activeCategory = null
        activeShow = null
        activeSeason = null
        hasMore = false
        loadingMore = false
        (rvStalker.layoutManager as? GridLayoutManager)?.spanSizeLookup?.invalidateSpanIndexCache()
        onBadgeUpdate(null)
        onTopBarUpdate()
        onStateChanged?.invoke()

        val expectedGen = loadGeneration
        activity.lifecycleScope.launch {
            val portals = cachedPortals ?: withContext(Dispatchers.IO) {
                db.getStalkerPortals()
            }.also { list ->
                cachedPortals = list
                list.forEach { cachedPortalsById[it.id] = it }
            }
            if (expectedGen != loadGeneration) return@launch

            unfilteredPortals = portals
            val displayPortals = SearchMatcher.filterAndRank(portals, activeSearchQuery) {
                "${it.name} ${it.portalUrl}"
            }

            if (displayPortals.isEmpty()) {
                layoutEmpty.visibility = View.VISIBLE
                rvStalker.visibility = View.GONE
                onTopBarUpdate()
                if (focusGrid && activeSearchQuery.isEmpty()) topBarTargetProvider?.invoke()?.requestFocus()
            } else {
                layoutEmpty.visibility = View.GONE
                rvStalker.visibility = View.VISIBLE
                onTopBarUpdate()
                adapter.submitList(displayPortals.map { StalkerListItem.PortalRow(it) }) {
                    if (expectedGen == loadGeneration &&
                        !activity.isFinishing &&
                        !activity.isDestroyed &&
                        rvStalker.isAttachedToWindow
                    ) {
                        val targetPos = when {
                            restorePortalId != null -> adapter.findPositionByItemId(restorePortalId)
                                .takeIf { it >= 0 } ?: restorePortalPos
                            else -> restorePortalPos
                        }
                        if (targetPos in displayPortals.indices) {
                            restoreFocus(targetPos, restorePortalId)
                        } else if (focusGrid) {
                            rvStalker.requestFocus()
                        }
                    }
                }
            }
        }
    }

    fun openPortal(
        portal: StalkerPortal,
        restoreSectionType: StalkerMediaType? = null,
        preserveSearch: Boolean = false,
        animateOpen: Boolean = true
    ) {
        if (!preserveSearch) {
            resetSearchForNavigation()
        }
        lastPortalId = portal.id
        if (level == 0 && !unifiedHomeMode) {
            val pos = adapter.findPositionByItemId(portal.id)
            if (pos >= 0) lastPortalPos = pos
        }
        loadGeneration++
        fetchJob?.cancel()
        pageJob?.cancel()
        searchFilterJob?.cancel()
        cancelBackgroundCatalogIndexer()
        resetServerSearchState()
        clearFastCatalogState()
        catalogBackedActive = false
        catalogContextKey = ""
        showingCachedFavCategoryId = null
        adapter.showCachedChannelLogos = false
        adapter.hideFavoriteStars = false
        returnToFavoritesOnBack = false
        cachedPortalsById[portal.id] = portal
        activePortal = portal
        activeCategory = null
        activeShow = null
        activeSeason = null
        level = 1
        hasMore = false
        loadingMore = false
        (rvStalker.layoutManager as? GridLayoutManager)?.spanSizeLookup?.invalidateSpanIndexCache()
        onBadgeUpdate(null)
        updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(portal))
        prefetchPortalCategoriesAndExpiration(portal)

        val sections = listOf(
            StalkerListItem.SectionRow(StalkerMediaType.ITV, activity.getString(R.string.stalker_section_live_sub)),
            StalkerListItem.SectionRow(StalkerMediaType.VOD, activity.getString(R.string.stalker_section_vod_sub)),
            StalkerListItem.SectionRow(StalkerMediaType.SERIES, activity.getString(R.string.stalker_section_series_sub))
        )
        unfilteredSections = sections
        val isBackToPortal = restoreSectionType != null
        if (animateOpen) {
            prepareDrillTransition(forward = !isBackToPortal)
        } else {
            pendingDrillForward = null
            ZenMotion.cancelPendingPreDrawAnim(rvStalker)
            ZenMotion.cancelViewZeroScale(rvStalker)
            rvStalker.animate().cancel()
            rvStalker.translationX = 0f
            rvStalker.translationY = 0f
            rvStalker.scaleX = 1f
            rvStalker.scaleY = 1f
            rvStalker.alpha = 1f
            rvStalker.itemAnimator = null
        }
        onContentFocusLockStart?.invoke()
        val displaySections = sections
        layoutEmpty.visibility = View.GONE
        rvStalker.visibility = View.VISIBLE
        onTopBarUpdate()
        onStateChanged?.invoke()
        adapter.submitList(displaySections) {
            if (!activity.isFinishing && !activity.isDestroyed && rvStalker.isAttachedToWindow) {
                val targetPos = restoreSectionType?.let { adapter.findPositionBySection(it) } ?: 0
                val safePos = if (targetPos in displaySections.indices) targetPos else 0
                rvStalker.scrollToPosition(safePos)
                consumeDrillAnimation()
                rvStalker.post {
                    if (!activity.isFinishing && !activity.isDestroyed && rvStalker.isAttachedToWindow) {
                        onBeforeTargetFocusRequest?.invoke()
                        rvStalker.findViewHolderForAdapterPosition(safePos)?.itemView?.requestFocus()
                            ?: rvStalker.requestFocus()
                    }
                    onContentFocusReady?.invoke()
                }
            } else {
                consumeDrillAnimation()
                onContentFocusReady?.invoke()
            }
        }
    }

    private fun prepareDrillTransition(forward: Boolean) {
        pendingDrillForward = forward
        ZenMotion.cancelPendingPreDrawAnim(rvStalker)
        ZenMotion.cancelViewZeroScale(rvStalker)
        rvStalker.animate().cancel()
        rvStalker.alpha = 0f
    }

    private fun consumeDrillAnimation() {
        val dir = pendingDrillForward ?: return
        pendingDrillForward = null
        if (!activity.isFinishing && !activity.isDestroyed) {
            ZenMotion.animateDrillWhenReady(rvStalker, MobileScreenHelper.isTelevisionDevice(activity), forward = dir)
        } else {
            rvStalker.alpha = 1f
            rvStalker.translationX = 0f
        }
    }

    fun openSection(
        mediaType: StalkerMediaType,
        restoreCategoryId: String? = null,
        restoreCategoryPos: Int = RecyclerView.NO_POSITION,
        preserveSearch: Boolean = false,
        animateOpen: Boolean = true
    ) {
        val portal = activePortal ?: return
        if (!preserveSearch) {
            resetSearchForNavigation()
        }
        if (level == 1) {
            lastSectionType = mediaType
        }
        loadGeneration++
        fetchJob?.cancel()
        pageJob?.cancel()
        searchFilterJob?.cancel()
        cancelBackgroundCatalogIndexer()
        resetServerSearchState()
        clearFastCatalogState()
        catalogBackedActive = false
        catalogContextKey = ""
        showingCachedFavCategoryId = null
        adapter.showCachedChannelLogos = false
        adapter.hideFavoriteStars = false
        activeMediaType = mediaType
        activeCategory = null
        activeShow = null
        activeSeason = null
        level = 2
        hasMore = false
        loadingMore = false
        (rvStalker.layoutManager as? GridLayoutManager)?.spanSizeLookup?.invalidateSpanIndexCache()
        val isBackToSection = restoreCategoryId != null || restoreCategoryPos != RecyclerView.NO_POSITION
        if (animateOpen) {
            prepareDrillTransition(forward = !isBackToSection)
        } else {
            pendingDrillForward = null
            ZenMotion.cancelPendingPreDrawAnim(rvStalker)
            ZenMotion.cancelViewZeroScale(rvStalker)
            rvStalker.animate().cancel()
            rvStalker.translationX = 0f
            rvStalker.translationY = 0f
            rvStalker.scaleX = 1f
            rvStalker.scaleY = 1f
            rvStalker.alpha = 1f
            rvStalker.itemAnimator = null
        }
        onBadgeUpdate(null)
        onTopBarUpdate()
        onStateChanged?.invoke()

        val expectedGen = loadGeneration
        onContentFocusLockStart?.invoke()
        val cacheKey = "cat_v2:${portal.id}:${mediaType.apiType}"
        val ramCached = cachedSectionCategories.get(cacheKey)
        if (ramCached != null) {
            hideProgressLoading()
            val favSet = portalFavoriteIdsCache[portal.id]
            val allLabel = getAllCategoryTitle(mediaType)
            var changed = false
            val synced = ramCached.map { cat ->
                val targetTitle = if (cat.isAllCategory) allLabel else cat.title
                val isFavNow = if (favSet != null) {
                    val favId = db.buildStalkerFavoriteId(portal.id, mediaType, StalkerItemKind.CATEGORY, cat.id)
                    favSet.contains(favId)
                } else {
                    cat.isFavorite
                }
                if (cat.isFavorite == isFavNow && cat.title == targetTitle) {
                    cat
                } else {
                    changed = true
                    cat.copy(title = targetTitle, isFavorite = isFavNow)
                }
            }.also { if (changed) cachedSectionCategories.put(cacheKey, it) }
            renderSectionCategories(
                parsed = synced,
                latestPortal = portal,
                expectedGen = expectedGen,
                restoreCategoryId = restoreCategoryId,
                restoreCategoryPos = restoreCategoryPos
            )
            return
        }

        scheduleProgressLoading(expectedGen)
        fetchJob = activity.lifecycleScope.launch {
            try {
                var latestPortal = portal
                var rawJson = withContext(Dispatchers.IO) {
                    db.playlistCache.getStalkerCache(cacheKey)
                }

                if (rawJson == null) {
                    val (updatedPortal, fetched) = withContext(Dispatchers.IO) {
                        try {
                            stalkerClient.fetchCategoriesRaw(portal, mediaType) { hs ->
                                db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                            }
                        } catch (firstErr: Exception) {
                            if (firstErr is CancellationException) throw firstErr
                            kotlinx.coroutines.delay(220L)
                            stalkerClient.fetchCategoriesRaw(portal, mediaType) { hs ->
                                db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                            }
                        }
                    }
                    latestPortal = updatedPortal
                    activePortal = updatedPortal
                    cachedPortals = null
                    cachedPortalsById[updatedPortal.id] = updatedPortal
                    rawJson = fetched
                    withContext(Dispatchers.IO) {
                        db.playlistCache.putStalkerCache(cacheKey, portal.id, fetched)
                    }
                }

                val parsed = withContext(Dispatchers.IO) {
                    val allLabel = getAllCategoryTitle(mediaType)
                    val rawCats = StalkerPortalClient.parseCategoriesJson(rawJson, mediaType)
                    val favIds = db.getStalkerFavoriteIds(portal.id)
                    portalFavoriteIdsCache[portal.id] = HashSet(favIds)
                    val allCatId = db.buildStalkerFavoriteId(portal.id, mediaType, StalkerItemKind.CATEGORY, "*")
                    val combined = ArrayList<StalkerCategory>(rawCats.size + 1)
                    if (rawCats.none { it.isAllCategory }) {
                        combined.add(
                            StalkerCategory(
                                id = "*",
                                title = allLabel,
                                mediaType = mediaType,
                                isAllCategory = true,
                                isFavorite = favIds.contains(allCatId)
                            )
                        )
                    }
                    for (cat in rawCats) {
                        val favId = db.buildStalkerFavoriteId(portal.id, mediaType, StalkerItemKind.CATEGORY, cat.id)
                        val displayTitle = if (cat.isAllCategory) allLabel else cat.title
                        combined.add(cat.copy(title = displayTitle, isFavorite = favIds.contains(favId)))
                    }
                    combined
                }

                if (expectedGen != loadGeneration) return@launch
                cachedSectionCategories.put(cacheKey, parsed)
                cachedPortalsById[latestPortal.id] = latestPortal
                renderSectionCategories(
                    parsed = parsed,
                    latestPortal = latestPortal,
                    expectedGen = expectedGen,
                    restoreCategoryId = restoreCategoryId,
                    restoreCategoryPos = restoreCategoryPos
                )
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (expectedGen == loadGeneration) {
                    pendingDrillForward = null
                    rvStalker.alpha = 1f
                    hideProgressLoading()
                    onContentFocusReady?.invoke()
                    Log.w("StalkerController", "Failed to load ${mediaType.label}: ${e.message ?: "Error"}")
                }
            }
        }
    }

    private fun renderSectionCategories(
        parsed: List<StalkerCategory>,
        latestPortal: StalkerPortal,
        expectedGen: Int,
        restoreCategoryId: String?,
        restoreCategoryPos: Int
    ) {
        hideProgressLoading()
        unfilteredCategories = parsed
        val displayCats = SearchMatcher.filterAndRank(parsed, activeSearchQuery) {
            "${it.title} ${it.alias}".trim()
        }
        onBadgeUpdate(null)
        updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(latestPortal))
        if (displayCats.isEmpty()) {
            pendingDrillForward = null
            rvStalker.alpha = 1f
            layoutEmpty.visibility = View.VISIBLE
            rvStalker.visibility = View.GONE
            adapter.submitList(emptyList())
            ZenMotion.animateEmptyStateFadeIn(layoutEmpty)
            onContentFocusReady?.invoke()
        } else {
            layoutEmpty.visibility = View.GONE
            rvStalker.visibility = View.VISIBLE
            adapter.submitList(displayCats.map { StalkerListItem.CategoryRow(it) }) {
                if (expectedGen == loadGeneration &&
                    !activity.isFinishing &&
                    !activity.isDestroyed &&
                    rvStalker.isAttachedToWindow &&
                    activeSearchQuery.isEmpty()
                ) {
                    val targetPos = when {
                        restoreCategoryId != null -> adapter.findPositionByCategoryId(restoreCategoryId)
                            .takeIf { it >= 0 }
                            ?: restoreCategoryPos.takeIf { it in displayCats.indices }
                            ?: 0
                        restoreCategoryPos in displayCats.indices -> restoreCategoryPos
                        else -> 0
                    }
                    rvStalker.scrollToPosition(targetPos)
                    consumeDrillAnimation()
                    rvStalker.post {
                        if (expectedGen == loadGeneration &&
                            !activity.isFinishing &&
                            !activity.isDestroyed &&
                            rvStalker.isAttachedToWindow
                        ) {
                            onBeforeTargetFocusRequest?.invoke()
                            rvStalker.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                                ?: rvStalker.requestFocus()
                        }
                        onContentFocusReady?.invoke()
                    }
                } else {
                    consumeDrillAnimation()
                    onContentFocusReady?.invoke()
                }
            }
        }
    }

    fun openCategory(
        category: StalkerCategory,
        focusGrid: Boolean = true,
        cachedMode: Boolean = false
    ) {
        resetSearchForNavigation()
        if (level == 2) {
            lastCategoryId = category.id
            val catPos = adapter.findPositionByCategoryId(category.id)
            if (catPos >= 0) lastCategoryPos = catPos
        }
        val portalId = activePortal?.id ?: ""
        onContentFocusLockStart?.invoke()

        val knownFavId = if (portalId.isNotEmpty()) {
            db.buildStalkerFavoriteId(portalId, category.mediaType, StalkerItemKind.CATEGORY, category.id)
        } else null
        // Only Favorites tab (cachedMode = true) displays the editable cached favorite category copy.
        // Opening a category directly inside a Stalker portal ALWAYS renders the original portal catalog
        // so removing/moving/adding channels in Favorites never affects the portal itself.
        if (cachedMode && knownFavId != null && cachedStalkerFavItems.get(knownFavId) != null) {
            showingCachedFavCategoryId = knownFavId
            adapter.showCachedChannelLogos = (category.mediaType == StalkerMediaType.ITV)
            adapter.hideFavoriteStars = true
            val normalizedCat = normalizeAllCategoryTitle(category)
            activeCategory = if (normalizedCat.isFavorite) normalizedCat else normalizedCat.copy(isFavorite = true)
            activeShow = null
            activeSeason = null
            preloadedFrontierItemIdx = -1
            level = 3
            unfilteredLevel3Items.clear()
            unfilteredLevel3HasMore = false
            unfilteredLevel3TotalItems = 0
            unfilteredLevel3ContextKey = ""
            (rvStalker.layoutManager as? GridLayoutManager)?.spanSizeLookup?.invalidateSpanIndexCache()
            prepareDrillTransition(forward = true)
            onTopBarUpdate()
            onStateChanged?.invoke()
            displayCachedFavoriteCategory(knownFavId, focusGrid = focusGrid)
            return
        }

        activity.lifecycleScope.launch {
            val (isFav, hasLocalCatItems, favId) = withContext(Dispatchers.IO) {
                val favFlag = category.isFavorite ||
                    (portalId.isNotEmpty() && db.isStalkerFavorite(portalId, category.mediaType, StalkerItemKind.CATEGORY, category.id))
                val fId = knownFavId
                val hasLocal = cachedMode && fId != null &&
                    (db.hasCachedFavoriteCategoryItems(fId) || db.isFavoriteCategoryMaterialized(fId))
                Triple(favFlag, hasLocal, fId)
            }
            if (activity.isFinishing || activity.isDestroyed) {
                onContentFocusReady?.invoke()
                return@launch
            }

            val useCachedCategoryMode = cachedMode &&
                (category.mediaType == StalkerMediaType.ITV || hasLocalCatItems)
            showingCachedFavCategoryId = if (useCachedCategoryMode) favId else null
            adapter.showCachedChannelLogos = useCachedCategoryMode && category.mediaType == StalkerMediaType.ITV
            adapter.hideFavoriteStars = useCachedCategoryMode
            val normalizedCat = normalizeAllCategoryTitle(category)
            activeCategory = if (normalizedCat.isFavorite == isFav) normalizedCat else normalizedCat.copy(isFavorite = isFav)
            activeShow = null
            activeSeason = null
            preloadedFrontierItemIdx = -1
            level = 3
            unfilteredLevel3Items.clear()
            unfilteredLevel3HasMore = false
            unfilteredLevel3TotalItems = 0
            unfilteredLevel3ContextKey = ""
            (rvStalker.layoutManager as? GridLayoutManager)?.spanSizeLookup?.invalidateSpanIndexCache()
            prepareDrillTransition(forward = true)
            onTopBarUpdate()
            onStateChanged?.invoke()

            if (useCachedCategoryMode && favId != null && hasLocalCatItems) {
                displayCachedFavoriteCategory(favId, focusGrid = focusGrid)
                return@launch
            }

            openLevel3Catalog(focusGrid = focusGrid)
        }
    }

    private fun openLevel3Catalog(
        focusGrid: Boolean = true,
        restoreId: String? = null,
        restoreScrollPos: Int = RecyclerView.NO_POSITION
    ) {
        val portal = activePortal ?: return
        val catId = activeCategory?.id ?: "*"
        val catCtxKey = buildLevel3CatalogKey(portal.id, activeMediaType, catId)
        val isAllCategory = activeCategory?.isAllCategory == true || StalkerPortalClient.isAllCategoryId(catId)

        loadGeneration++
        fetchJob?.cancel()
        pageJob?.cancel()
        searchFilterJob?.cancel()
        cancelBackgroundCatalogIndexer()
        resetServerSearchState()
        warmFastCatalogJob?.cancel()
        catalogBackedActive = true
        catalogContextKey = catCtxKey
        catalogWindowOffset = 0
        catalogHasMoreLocal = false
        catalogServerHasMore = false
        catalogNextServerPage = 1
        hasMore = false
        loadingMore = false

        val expectedGen = loadGeneration
        val initialQuery = activeSearchQuery

        // 0. Ultra-fast path: already hydrated in memory for this exact category!
        val readyCatalog = activeFastCatalog
        if (readyCatalog != null && readyCatalog.contextKey == catCtxKey && readyCatalog.size > 0) {
            hideProgressLoading()
            fetchJob = activity.lifecycleScope.launch {
                val (matchedTotal, windowItems) = withContext(Dispatchers.Default) {
                    val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id).also {
                        portalFavoriteIdsCache[portal.id] = HashSet(it)
                    }
                    val insideFav = activeCategory?.isFavorite == true
                    if (initialQuery.isBlank()) {
                        readyCatalog.totalReported.coerceAtLeast(readyCatalog.size) to readyCatalog.getWindow(
                            offset = 0,
                            limit = DISPLAY_WINDOW_SIZE,
                            favoriteIds = favIds,
                            forceFavorite = insideFav
                        )
                    } else {
                        readyCatalog.searchWindow(
                            query = initialQuery,
                            offset = 0,
                            limit = DISPLAY_WINDOW_SIZE,
                            favoriteIds = favIds,
                            forceFavorite = insideFav
                        )
                    }
                }
                if (expectedGen != loadGeneration) return@launch
                updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(portal))
                loadedItems.clear()
                loadedItemKeys.clear()
                loadedItems.addAll(windowItems)
                for (it in windowItems) {
                    loadedItemKeys.add("${it.kind.name}:${it.id}:${it.seriesNumber}")
                }
                catalogWindowOffset = windowItems.size
                catalogServerHasMore = !readyCatalog.isComplete
                catalogHasMoreLocal = if (initialQuery.isBlank()) {
                    windowItems.size < readyCatalog.size
                } else {
                    windowItems.size < matchedTotal
                }
                totalItems = if (initialQuery.isBlank()) {
                    readyCatalog.totalReported.coerceAtLeast(readyCatalog.size)
                } else {
                    matchedTotal
                }
                hasMore = catalogHasMoreLocal || (initialQuery.isBlank() && catalogServerHasMore)
                onBadgeUpdate(null)
                submitLevel3Window(windowItems, expectedGen, focusGrid, restoreId, restoreScrollPos)

                if (!readyCatalog.isComplete) {
                    if (initialQuery.isBlank() && catalogBgJob?.isActive != true) {
                        startBackgroundCatalogIndexer(
                            portal = portal,
                            mediaType = activeMediaType,
                            categoryId = catId,
                            catCtxKey = catCtxKey,
                            startPage = (readyCatalog.maxPage + 1).coerceAtLeast(2),
                            initialCachedCount = readyCatalog.size,
                            knownTotal = readyCatalog.totalReported,
                            expectedGen = expectedGen,
                            appendFirstBatchToUi = windowItems.size < DISPLAY_WINDOW_SIZE
                        )
                    } else if (initialQuery.length >= 2) {
                        triggerHybridPortalSearchMerge(portal, catId, catCtxKey, initialQuery, expectedGen, focusGrid)
                    }
                }
            }
            return
        }

        scheduleProgressLoading(expectedGen)

        fetchJob = activity.lifecycleScope.launch {
            try {
                // Never stall UI loading on prior SQLite write transactions
                val meta = withContext(Dispatchers.IO) {
                    db.playlistCache.getStalkerCatalogMeta(catCtxKey)
                }

                if (meta != null && meta.cachedCount > 0) {
                    if (expectedGen != loadGeneration) return@launch
                    val effectiveComplete = meta.isComplete && !isStaleTruncatedMeta(isAllCategory, meta)
                    val neededLimit = if (restoreScrollPos >= DISPLAY_WINDOW_SIZE) {
                        minOf(restoreScrollPos + APPEND_WINDOW_SIZE, 600)
                    } else {
                        DISPLAY_WINDOW_SIZE
                    }
                    val (matchedTotal, windowItems) = withContext(Dispatchers.IO) {
                        val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id).also {
                            portalFavoriteIdsCache[portal.id] = HashSet(it)
                        }
                        val insideFavCategory = activeCategory?.isFavorite == true
                        if (initialQuery.isBlank()) {
                            meta.totalItems.coerceAtLeast(meta.cachedCount) to db.playlistCache.getStalkerCatalogWindow(
                                contextKey = catCtxKey,
                                offset = 0,
                                limit = neededLimit,
                                favoriteIds = favIds,
                                forceFavorite = insideFavCategory
                            )
                        } else {
                            db.playlistCache.searchStalkerCatalogWindow(
                                contextKey = catCtxKey,
                                searchQuery = initialQuery,
                                offset = 0,
                                limit = DISPLAY_WINDOW_SIZE,
                                favoriteIds = favIds,
                                forceFavorite = insideFavCategory
                            )
                        }
                    }
                    if (expectedGen != loadGeneration) return@launch

                    val fastCatalog = getOrCreateFastCatalog(catCtxKey, portal.id, activeMediaType, catId, isAllCategory)
                    if (initialQuery.isBlank() && windowItems.isNotEmpty()) {
                        fastCatalog.ingestBatch(windowItems)
                    }
                    fastCatalog.totalReported = meta.totalItems.coerceAtLeast(meta.cachedCount)
                    fastCatalog.maxPage = maxOf(fastCatalog.maxPage, meta.maxPage)
                    if (effectiveComplete && meta.cachedCount <= windowItems.size && initialQuery.isBlank()) {
                        fastCatalog.markCompleted(meta.totalItems, meta.maxPage)
                    }

                    hideProgressLoading()
                    updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(portal))
                    loadedItems.clear()
                    loadedItemKeys.clear()
                    loadedItems.addAll(windowItems)
                    for (it in windowItems) {
                        loadedItemKeys.add("${it.kind.name}:${it.id}:${it.seriesNumber}")
                    }
                    catalogWindowOffset = windowItems.size
                    catalogServerHasMore = !effectiveComplete
                    catalogNextServerPage = meta.maxPage + 1
                    catalogHasMoreLocal = if (initialQuery.isBlank()) {
                        windowItems.size < meta.cachedCount
                    } else {
                        windowItems.size < matchedTotal
                    }
                    totalItems = if (initialQuery.isBlank()) {
                        meta.totalItems.coerceAtLeast(meta.cachedCount)
                    } else {
                        matchedTotal
                    }
                    hasMore = catalogHasMoreLocal || (initialQuery.isBlank() && catalogServerHasMore)

                    onBadgeUpdate(null)
                    submitLevel3Window(windowItems, expectedGen, focusGrid, restoreId, restoreScrollPos)

                    // Hydrate full SQLite catalog into fast in-memory search index in non-blocking 1,500-row chunks
                    if (!fastCatalog.isComplete) {
                        startWarmFastCatalogHydration(
                            catalog = fastCatalog,
                            catCtxKey = catCtxKey,
                            expectedGen = expectedGen,
                            startOffset = if (initialQuery.isBlank()) windowItems.size else 0
                        )
                    }

                    if (!effectiveComplete && initialQuery.isBlank()) {
                        startBackgroundCatalogIndexer(
                            portal = portal,
                            mediaType = activeMediaType,
                            categoryId = catId,
                            catCtxKey = catCtxKey,
                            startPage = meta.maxPage + 1,
                            initialCachedCount = meta.cachedCount,
                            knownTotal = meta.totalItems,
                            expectedGen = expectedGen,
                            appendFirstBatchToUi = windowItems.size < DISPLAY_WINDOW_SIZE
                        )
                    } else if (!effectiveComplete && initialQuery.length >= 2) {
                        triggerHybridPortalSearchMerge(portal, catId, catCtxKey, initialQuery, expectedGen, focusGrid)
                    }
                    return@launch
                }

                // Cold miss in SQLite: stream JSON straight from HTTP socket so the first 90 channels display immediately!
                val fastCatalog = getOrCreateFastCatalog(catCtxKey, portal.id, activeMediaType, catId, isAllCategory)
                fastCatalog.clear()

                val favIds = withContext(Dispatchers.IO) {
                    portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id).also {
                        portalFavoriteIdsCache[portal.id] = HashSet(it)
                    }
                }
                if (expectedGen != loadGeneration) return@launch

                val insideFavCategory = activeCategory?.isFavorite == true
                val persistChannel = Channel<Pair<List<StalkerMediaItem>, Boolean>>(Channel.UNLIMITED)
                val previousPersist = catalogPersistJob
                catalogPersistJob = activity.lifecycleScope.launch(Dispatchers.IO) {
                    previousPersist?.join()
                    try {
                        for ((chunk, replaceFirst) in persistChannel) {
                            runCatching {
                                db.playlistCache.saveStalkerCatalogBatch(
                                    contextKey = catCtxKey,
                                    portalId = portal.id,
                                    totalItems = fastCatalog.totalReported.coerceAtLeast(fastCatalog.size),
                                    maxPage = 1,
                                    isComplete = false,
                                    items = chunk,
                                    replaceExisting = replaceFirst
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {}
                }

                var isFirstPersistChunk = true
                var uiRenderedFirstBatch = false
                var nonAllCategoryDetected = false

                val streamRes = withContext(Dispatchers.IO) {
                    val runStream = {
                        stalkerClient.streamOrderedListPage(
                            portal = portal,
                            mediaType = activeMediaType,
                            categoryId = catId,
                            page = 1,
                            searchQuery = "",
                            firstBatchSize = 90,
                            chunkBatchSize = 2_000,
                            onSessionUpdated = { hs ->
                                db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                            }
                        ) { rawBatch, isFirst, activePortalNow, _ ->
                        if (expectedGen != loadGeneration) return@streamOrderedListPage
                        var filteredBatch = rawBatch
                        if (activeMediaType == StalkerMediaType.ITV && !isAllCategory) {
                            if (!nonAllCategoryDetected && rawBatch.any { it.categoryId == catId }) {
                                nonAllCategoryDetected = true
                            }
                            if (nonAllCategoryDetected) {
                                filteredBatch = rawBatch.filter { it.categoryId == catId }
                            }
                        }
                        if (filteredBatch.isEmpty()) return@streamOrderedListPage

                        val added = fastCatalog.ingestBatch(filteredBatch)
                        if (added.isNotEmpty()) {
                            val replaceNow = isFirstPersistChunk
                            isFirstPersistChunk = false
                            persistChannel.trySend(added to replaceNow)
                        }

                        if (!uiRenderedFirstBatch && (isFirst || fastCatalog.size >= 90)) {
                            val currentQueryNow = activeSearchQuery
                            val firstWindow = if (currentQueryNow.isBlank()) {
                                fastCatalog.getWindow(0, DISPLAY_WINDOW_SIZE, favIds, insideFavCategory)
                            } else {
                                fastCatalog.searchWindow(currentQueryNow, 0, DISPLAY_WINDOW_SIZE, favIds, insideFavCategory).second
                            }
                            if (firstWindow.isNotEmpty() || (isFirst && currentQueryNow.isBlank())) {
                                uiRenderedFirstBatch = true
                                launch(Dispatchers.Main) {
                                    if (expectedGen != loadGeneration || level != 3 || catalogContextKey != catCtxKey) {
                                        return@launch
                                    }
                                    activePortal = activePortalNow
                                    cachedPortals = null
                                    cachedPortalsById[activePortalNow.id] = activePortalNow
                                    updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(activePortalNow))
                                    progressLoading.visibility = View.GONE
                                    loadedItems.clear()
                                    loadedItemKeys.clear()
                                    loadedItems.addAll(firstWindow)
                                    for (it in firstWindow) {
                                        loadedItemKeys.add("${it.kind.name}:${it.id}:${it.seriesNumber}")
                                    }
                                    catalogWindowOffset = firstWindow.size
                                    catalogServerHasMore = true
                                    catalogNextServerPage = 2
                                    catalogHasMoreLocal = fastCatalog.size > firstWindow.size
                                    totalItems = fastCatalog.size
                                    hasMore = true
                                    onBadgeUpdate(null)
                                    submitLevel3Window(firstWindow, expectedGen, focusGrid, restoreId, restoreScrollPos)
                                }
                            }
                        }
                    }
                    }
                    val firstAttempt = runStream()
                    if (firstAttempt.totalItems <= 0 && !uiRenderedFirstBatch && expectedGen == loadGeneration) {
                        kotlinx.coroutines.delay(220L)
                        runStream()
                    } else {
                        firstAttempt
                    }
                }

                persistChannel.close()
                if (expectedGen != loadGeneration) return@launch

                activePortal = streamRes.portal
                cachedPortals = null
                cachedPortalsById[streamRes.portal.id] = streamRes.portal
                updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(streamRes.portal))

                val reportedTotal = streamRes.totalItems.coerceAtLeast(fastCatalog.size)
                val serverHasMore = streamRes.hasMore && fastCatalog.size > 0
                fastCatalog.totalReported = reportedTotal
                if (!serverHasMore) {
                    fastCatalog.markCompleted(reportedTotal, 1)
                }

                // Finalize catalog metadata once background persistence finishes the queued chunks
                val finalizePersist = catalogPersistJob
                catalogPersistJob = activity.lifecycleScope.launch(Dispatchers.IO) {
                    finalizePersist?.join()
                    if (fastCatalog.size > 0) {
                        runCatching {
                            db.playlistCache.saveStalkerCatalogBatch(
                                contextKey = catCtxKey,
                                portalId = portal.id,
                                totalItems = reportedTotal,
                                maxPage = 1,
                                isComplete = !serverHasMore,
                                items = emptyList(),
                                replaceExisting = false
                            )
                        }
                    }
                }

                val finalQuery = activeSearchQuery
                val refreshWindow: Pair<Int, List<StalkerMediaItem>>? = when {
                    !uiRenderedFirstBatch || finalQuery.isNotBlank() -> withContext(Dispatchers.Default) {
                        if (finalQuery.isBlank()) {
                            fastCatalog.totalReported.coerceAtLeast(fastCatalog.size) to
                                fastCatalog.getWindow(0, DISPLAY_WINDOW_SIZE, favIds, insideFavCategory)
                        } else {
                            fastCatalog.searchWindow(finalQuery, 0, DISPLAY_WINDOW_SIZE, favIds, insideFavCategory)
                        }
                    }
                    else -> null
                }

                if (expectedGen != loadGeneration) return@launch
                hideProgressLoading()

                if (refreshWindow != null) {
                    val (matchedTotal, finalItems) = refreshWindow
                    loadedItems.clear()
                    loadedItemKeys.clear()
                    loadedItems.addAll(finalItems)
                    for (it in finalItems) {
                        loadedItemKeys.add("${it.kind.name}:${it.id}:${it.seriesNumber}")
                    }
                    catalogWindowOffset = finalItems.size
                    catalogServerHasMore = serverHasMore
                    catalogNextServerPage = 2
                    catalogHasMoreLocal = if (finalQuery.isBlank()) {
                        finalItems.size < fastCatalog.size
                    } else {
                        finalItems.size < matchedTotal
                    }
                    totalItems = if (finalQuery.isBlank()) reportedTotal else matchedTotal
                    hasMore = catalogHasMoreLocal || (finalQuery.isBlank() && serverHasMore)
                    onBadgeUpdate(null)
                    submitLevel3Window(
                        finalItems,
                        expectedGen,
                        if (!uiRenderedFirstBatch) focusGrid else false,
                        restoreId,
                        restoreScrollPos
                    )
                } else {
                    catalogServerHasMore = serverHasMore
                    catalogNextServerPage = 2
                    catalogHasMoreLocal = catalogWindowOffset < fastCatalog.size
                    totalItems = reportedTotal
                    hasMore = catalogHasMoreLocal || (finalQuery.isBlank() && serverHasMore)
                }

                if (serverHasMore) {
                    val isUnpaginatedBigBatch = fastCatalog.size > DISPLAY_WINDOW_SIZE
                    startBackgroundCatalogIndexer(
                        portal = streamRes.portal,
                        mediaType = activeMediaType,
                        categoryId = catId,
                        catCtxKey = catCtxKey,
                        startPage = 2,
                        initialCachedCount = fastCatalog.size,
                        knownTotal = reportedTotal,
                        expectedGen = expectedGen,
                        appendFirstBatchToUi = finalQuery.isBlank() && !isUnpaginatedBigBatch
                    )
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (expectedGen == loadGeneration) {
                    hideProgressLoading()
                    loadingMore = false
                    pendingDrillForward = null
                    rvStalker.alpha = 1f
                    onContentFocusReady?.invoke()
                    Log.w("StalkerController", "Error loading Level 3 catalog: ${e.message}")
                }
            }
        }
    }

    private fun submitLevel3Window(
        windowItems: List<StalkerMediaItem>,
        expectedGen: Int,
        focusGrid: Boolean,
        restoreId: String? = null,
        restoreScrollPos: Int = RecyclerView.NO_POSITION
    ) {
        if (windowItems.isEmpty()) {
            pendingDrillForward = null
            rvStalker.alpha = 1f
            layoutEmpty.visibility = View.VISIBLE
            rvStalker.visibility = View.GONE
            adapter.submitList(emptyList())
            ZenMotion.animateEmptyStateFadeIn(layoutEmpty)
            if (focusGrid) {
                topBarTargetProvider?.invoke()?.requestFocus()
            }
            onContentFocusReady?.invoke()
            return
        }
        layoutEmpty.visibility = View.GONE
        rvStalker.visibility = View.VISIBLE
        val rows = windowItems.map { StalkerListItem.MediaRow(it) }
        adapter.submitList(rows) {
            if (expectedGen != loadGeneration || activity.isFinishing || activity.isDestroyed) {
                consumeDrillAnimation()
                onContentFocusReady?.invoke()
                return@submitList
            }
            val targetPos = when {
                restoreId != null -> adapter.findPositionByItemId(restoreId).takeIf { it >= 0 }
                    ?: restoreScrollPos.takeIf { it in rows.indices }
                    ?: 0
                restoreScrollPos in rows.indices -> restoreScrollPos
                else -> 0
            }
            if ((focusGrid || restoreId != null || restoreScrollPos >= 0) && rvStalker.isAttachedToWindow) {
                rvStalker.scrollToPosition(targetPos)
                consumeDrillAnimation()
                resetAndTriggerInitialPosterPreload()
                rvStalker.post {
                    if (expectedGen == loadGeneration &&
                        !activity.isFinishing &&
                        !activity.isDestroyed &&
                        rvStalker.isAttachedToWindow
                    ) {
                        onBeforeTargetFocusRequest?.invoke()
                        rvStalker.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                            ?: rvStalker.requestFocus()
                    }
                    onContentFocusReady?.invoke()
                }
            } else {
                consumeDrillAnimation()
                resetAndTriggerInitialPosterPreload()
                onContentFocusReady?.invoke()
            }
        }
    }

    private fun startBackgroundCatalogIndexer(
        portal: StalkerPortal,
        mediaType: StalkerMediaType,
        categoryId: String,
        catCtxKey: String,
        startPage: Int,
        initialCachedCount: Int,
        knownTotal: Int,
        expectedGen: Int,
        appendFirstBatchToUi: Boolean = false
    ) {
        cancelBackgroundCatalogIndexer()
        val cancelHandle = StalkerPortalClient.CancellationHandle()
        catalogBgCancelHandle = cancelHandle
        catalogBgJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                catalogPersistJob?.join()
                var currentPortal = portal
                val origin = StalkerPortalClient.extractPortalOrigin(currentPortal.endpointUrl ?: currentPortal.portalUrl)
                var page = startPage.coerceAtLeast(2)
                var totalCached = initialCachedCount
                var maxTotal = knownTotal
                var reachedEnd = false
                var highestPageCommitted = (page - 1).coerceAtLeast(1)
                val sem = Semaphore(if (isLowRamDevice) 2 else 3)
                val retryDelaysMs = longArrayOf(180L, 450L)
                var hadAnyGap = false
                var consecutiveFailedPages = 0
                val isAllCatNow = StalkerPortalClient.isAllCategoryId(categoryId) || activeCategory?.isAllCategory == true
                val isHugeVodOrSeries = mediaType != StalkerMediaType.ITV && isAllCatNow && maxTotal > HUGE_CATALOG_THRESHOLD
                val effectiveMaxPage = if (isHugeVodOrSeries) {
                    minOf(BG_MAX_PAGES, page + BG_HUGE_VOD_PREFETCH_PAGES - 1)
                } else {
                    BG_MAX_PAGES
                }
                val effectiveMaxItems = if (isHugeVodOrSeries) {
                    minOf(BG_MAX_ITEMS, maxOf(initialCachedCount + BG_HUGE_VOD_PREFETCH_ITEMS, BG_HUGE_VOD_PREFETCH_ITEMS))
                } else {
                    BG_MAX_ITEMS
                }

                suspend fun fetchPageOnce(pg: Int, basePortal: StalkerPortal): Triple<Int, StalkerPortal, StalkerPageResult>? {
                    if (cancelHandle.isCancelled) return null
                    return runCatching {
                        val (up, body) = StalkerPortalClient.withCancellationHandle(cancelHandle) {
                            stalkerClient.fetchOrderedListRaw(
                                portal = basePortal,
                                mediaType = mediaType,
                                categoryId = categoryId,
                                page = pg,
                                searchQuery = ""
                            ) { hs ->
                                db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                            }
                        }
                        val parsed = StalkerPortalClient.parseOrderedListJson(
                            jsonText = body,
                            portalId = portal.id,
                            portalOrigin = origin,
                            mediaType = mediaType,
                            categoryId = categoryId,
                            requestedPage = pg
                        )
                        Triple(pg, up, parsed)
                    }.getOrNull()
                }

                suspend fun fetchPageWithRetry(pg: Int, basePortal: StalkerPortal, initial: Triple<Int, StalkerPortal, StalkerPageResult>?): Triple<Int, StalkerPortal, StalkerPageResult>? {
                    var entry = initial
                    if (entry != null && (entry.third.items.isNotEmpty() || maxTotal <= 0)) {
                        return entry
                    }
                    for (delayMs in retryDelaysMs) {
                        if (cancelHandle.isCancelled) return entry
                        kotlinx.coroutines.delay(delayMs)
                        val attempt = sem.withPermit { fetchPageOnce(pg, entry?.second ?: basePortal) }
                        if (attempt != null) {
                            entry = attempt
                            if (attempt.third.totalItems > maxTotal) maxTotal = attempt.third.totalItems
                            if (attempt.third.items.isNotEmpty()) return attempt
                        }
                    }
                    return entry
                }

                while (page <= effectiveMaxPage && totalCached < effectiveMaxItems && !reachedEnd && !cancelHandle.isCancelled) {
                    if (level != 3 || catalogContextKey != catCtxKey) break

                    val batchSize = if (isLowRamDevice) 2 else 3
                    val batchEnd = minOf(page + batchSize - 1, effectiveMaxPage)
                    val batchPages = (page..batchEnd).toList()
                    val resultByPage = batchPages.map { pg ->
                        async {
                            sem.withPermit {
                                fetchPageOnce(pg, currentPortal)
                            }
                        }
                    }.awaitAll().filterNotNull().associateBy { it.first }

                    val batchItems = ArrayList<StalkerMediaItem>(batchPages.size * 16)
                    var highestPageDone = page - 1

                    for (pg in batchPages) {
                        val initial = resultByPage[pg]
                        val entry = if (initial == null || (initial.third.items.isEmpty() && maxTotal > 0 && (totalCached + batchItems.size) < maxTotal)) {
                            fetchPageWithRetry(pg, currentPortal, initial)
                        } else {
                            initial
                        }
                        if (entry == null) {
                            hadAnyGap = true
                            consecutiveFailedPages++
                            highestPageDone = pg
                            if (consecutiveFailedPages >= 3) break
                            continue
                        }
                        currentPortal = entry.second
                        val parsed = entry.third
                        if (parsed.totalItems > maxTotal) maxTotal = parsed.totalItems
                        if (parsed.items.isEmpty()) {
                            if (maxTotal > 0 && (totalCached + batchItems.size + 28) < maxTotal) {
                                hadAnyGap = true
                                consecutiveFailedPages++
                                highestPageDone = pg
                                if (consecutiveFailedPages >= 3) break
                                continue
                            }
                            reachedEnd = true
                            break
                        }
                        consecutiveFailedPages = 0
                        batchItems.addAll(parsed.items)
                        highestPageDone = pg
                        if (!parsed.hasMore) {
                            reachedEnd = true
                            break
                        }
                    }

                    if (batchItems.isEmpty()) {
                        if (reachedEnd && !hadAnyGap && (maxTotal <= 0 || totalCached + 28 >= maxTotal)) {
                            activeFastCatalog?.takeIf { it.contextKey == catCtxKey }?.let { fc ->
                                fc.markCompleted(maxTotal.coerceAtLeast(fc.size), highestPageCommitted)
                            }
                            db.playlistCache.saveStalkerCatalogBatch(
                                contextKey = catCtxKey,
                                portalId = portal.id,
                                totalItems = maxTotal.coerceAtLeast(totalCached),
                                maxPage = highestPageCommitted,
                                isComplete = true,
                                items = emptyList(),
                                replaceExisting = false
                            )
                        }
                        if (reachedEnd || consecutiveFailedPages >= 3) break
                        page = (highestPageDone + 1).coerceAtLeast(page + 1)
                        continue
                    }

                    highestPageCommitted = maxOf(highestPageCommitted, highestPageDone)
                    val fastCatRef = activeFastCatalog?.takeIf { it.contextKey == catCtxKey }
                    val uniqueAddedCount: Int
                    if (fastCatRef != null) {
                        val added = fastCatRef.ingestBatch(batchItems)
                        uniqueAddedCount = added.size
                        fastCatRef.maxPage = maxOf(fastCatRef.maxPage, highestPageCommitted)
                        totalCached = fastCatRef.size
                    } else {
                        uniqueAddedCount = batchItems.size
                        totalCached += uniqueAddedCount
                    }

                    val trulyComplete = reachedEnd && !hadAnyGap && (maxTotal <= 0 || totalCached + 28 >= maxTotal)
                    if (fastCatRef != null) {
                        if (trulyComplete) {
                            fastCatRef.markCompleted(maxTotal.coerceAtLeast(totalCached), highestPageCommitted)
                        } else {
                            fastCatRef.totalReported = maxOf(fastCatRef.totalReported, maxTotal, totalCached)
                        }
                    }

                    db.playlistCache.saveStalkerCatalogBatch(
                        contextKey = catCtxKey,
                        portalId = portal.id,
                        totalItems = maxTotal.coerceAtLeast(totalCached),
                        maxPage = highestPageCommitted,
                        isComplete = trulyComplete,
                        items = batchItems,
                        replaceExisting = false
                    )

                    if (appendFirstBatchToUi &&
                        loadedItems.size < DISPLAY_WINDOW_SIZE &&
                        activeSearchQuery.isBlank() &&
                        level == 3 &&
                        catalogContextKey == catCtxKey
                    ) {
                        val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id)
                        val insideFav = activeCategory?.isFavorite == true
                        val toAppend = ArrayList<StalkerMediaItem>()
                        withContext(Dispatchers.Main) {
                            if (expectedGen == loadGeneration && level == 3 && catalogContextKey == catCtxKey && activeSearchQuery.isBlank()) {
                                val spaceLeft = (DISPLAY_WINDOW_SIZE - loadedItems.size).coerceAtLeast(0)
                                for (rawItem in batchItems) {
                                    if (toAppend.size >= spaceLeft) break
                                    val dedup = "${rawItem.kind.name}:${rawItem.id}:${rawItem.seriesNumber}"
                                    if (loadedItemKeys.add(dedup)) {
                                        val favId = db.buildStalkerFavoriteId(portal.id, rawItem.mediaType, rawItem.kind, rawItem.id)
                                        val marked = rawItem.copy(isFavorite = favIds.contains(favId) || insideFav)
                                        loadedItems.add(marked)
                                        toAppend.add(marked)
                                    }
                                }
                                if (toAppend.isNotEmpty()) {
                                    catalogWindowOffset += toAppend.size
                                    catalogHasMoreLocal = totalCached > catalogWindowOffset
                                    catalogNextServerPage = highestPageCommitted + 1
                                    catalogServerHasMore = !trulyComplete
                                    totalItems = maxOf(totalItems, maxTotal, totalCached)
                                    hasMore = catalogHasMoreLocal || catalogServerHasMore
                                    adapter.appendRows(toAppend.map { StalkerListItem.MediaRow(it) })
                                    sweepPosterPreloadsIfVisible()
                                }
                            }
                        }
                    } else if (level == 3 && catalogContextKey == catCtxKey && activeSearchQuery.isBlank()) {
                        withContext(Dispatchers.Main) {
                            if (expectedGen == loadGeneration && level == 3 && catalogContextKey == catCtxKey) {
                                catalogHasMoreLocal = totalCached > catalogWindowOffset
                                catalogNextServerPage = highestPageCommitted + 1
                                catalogServerHasMore = !trulyComplete
                                totalItems = maxOf(totalItems, maxTotal, totalCached)
                                hasMore = catalogHasMoreLocal || catalogServerHasMore
                            }
                        }
                    } else if (trulyComplete && activeSearchQuery.isNotBlank() && level == 3 && catalogContextKey == catCtxKey && fastCatRef != null) {
                        val qSnap = activeSearchQuery
                        val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id)
                        val insideFav = activeCategory?.isFavorite == true
                        val (matchedTotal, mergedWindow) = fastCatRef.searchWindow(
                            query = qSnap,
                            offset = 0,
                            limit = DISPLAY_WINDOW_SIZE,
                            favoriteIds = favIds,
                            forceFavorite = insideFav
                        )
                        withContext(Dispatchers.Main) {
                            if (expectedGen == loadGeneration &&
                                level == 3 &&
                                catalogContextKey == catCtxKey &&
                                activeSearchQuery == qSnap &&
                                rvStalker.computeVerticalScrollOffset() == 0 &&
                                mergedWindow.size > loadedItems.size
                            ) {
                                loadedItems.clear()
                                loadedItemKeys.clear()
                                loadedItems.addAll(mergedWindow)
                                for (it in mergedWindow) {
                                    loadedItemKeys.add("${it.kind.name}:${it.id}:${it.seriesNumber}")
                                }
                                catalogWindowOffset = mergedWindow.size
                                catalogHasMoreLocal = mergedWindow.size < matchedTotal
                                catalogServerHasMore = false
                                totalItems = matchedTotal
                                hasMore = catalogHasMoreLocal
                                submitLevel3Window(mergedWindow, expectedGen, focusGrid = false)
                            }
                        }
                    }

                    if (consecutiveFailedPages >= 3) break
                    page = (highestPageDone + 1).coerceAtLeast(page + 1)
                    kotlinx.coroutines.yield()
                }

                // Backfill categories omitted by portal's get_all_channels / category=* endpoint.
                // Skip completely for huge VOD/Series catalogs (e.g. 175k movies / 49k shows) so we never
                // flood the portal with hundreds of parallel category crawls.
                val isAllCat = categoryId == "*" || categoryId == "0" || activeCategory?.isAllCategory == true
                val skipBackfillForHugeCatalog = mediaType != StalkerMediaType.ITV && maxTotal > HUGE_CATALOG_THRESHOLD
                val fastCatFinal = activeFastCatalog?.takeIf { it.contextKey == catCtxKey }
                if (isAllCat && !skipBackfillForHugeCatalog && !cancelHandle.isCancelled &&
                    fastCatFinal != null && level == 3 && catalogContextKey == catCtxKey && totalCached < BG_MAX_ITEMS
                ) {
                    val sectionKey = "cat_v2:${portal.id}:${mediaType.apiType}"
                    val allSectionCats = cachedSectionCategories.get(sectionKey)
                        ?: runCatching {
                            val (up, rawCatsJson) = StalkerPortalClient.withCancellationHandle(cancelHandle) {
                                stalkerClient.fetchCategoriesRaw(portal, mediaType) { hs ->
                                    db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                                }
                            }
                            currentPortal = up
                            StalkerPortalClient.parseCategoriesJson(rawCatsJson, mediaType)
                        }.getOrDefault(emptyList())
                    val presentCatIds = fastCatFinal.distinctCategoryIds()
                    val missingCats = allSectionCats.filter { cat ->
                        val cid = cat.id.trim()
                        !cat.isAllCategory && !cat.isFavorite && cid.isNotEmpty() && cid != "*" && cid != "0" && cid !in presentCatIds
                    }.take(40)
                    if (missingCats.isNotEmpty()) {
                        val backfilled = ArrayList<StalkerMediaItem>()
                        val backfillResults = missingCats.map { missingCat ->
                            async {
                                sem.withPermit {
                                    runCatching {
                                        val collected = ArrayList<StalkerMediaItem>()
                                        var pNum = 1
                                        var pPortal = currentPortal
                                        while (pNum <= 10 && !cancelHandle.isCancelled) {
                                            if (level != 3 || catalogContextKey != catCtxKey) break
                                            val (up, body) = StalkerPortalClient.withCancellationHandle(cancelHandle) {
                                                stalkerClient.fetchOrderedListRaw(
                                                    portal = pPortal,
                                                    mediaType = mediaType,
                                                    categoryId = missingCat.id,
                                                    page = pNum,
                                                    searchQuery = ""
                                                ) { hs ->
                                                    db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                                                }
                                            }
                                            pPortal = up
                                            val parsed = StalkerPortalClient.parseOrderedListJson(
                                                jsonText = body,
                                                portalId = portal.id,
                                                portalOrigin = origin,
                                                mediaType = mediaType,
                                                categoryId = missingCat.id,
                                                requestedPage = pNum
                                            )
                                            if (parsed.items.isEmpty()) break
                                            collected.addAll(parsed.items)
                                            if (!parsed.hasMore) break
                                            pNum++
                                        }
                                        collected
                                    }.getOrDefault(emptyList())
                                }
                            }
                        }.awaitAll()
                        for (list in backfillResults) {
                            if (list.isNotEmpty()) {
                                val added = fastCatFinal.ingestBatch(list)
                                if (added.isNotEmpty()) {
                                    backfilled.addAll(added)
                                }
                            }
                        }
                        if (backfilled.isNotEmpty()) {
                            totalCached = fastCatFinal.size
                            maxTotal = maxOf(maxTotal, totalCached)
                            val markFinalComplete = !hadAnyGap && totalCached >= maxTotal
                            if (markFinalComplete) {
                                fastCatFinal.markCompleted(maxTotal, highestPageCommitted)
                            } else {
                                fastCatFinal.totalReported = maxOf(fastCatFinal.totalReported, maxTotal)
                            }
                            db.playlistCache.saveStalkerCatalogBatch(
                                contextKey = catCtxKey,
                                portalId = portal.id,
                                totalItems = maxTotal,
                                maxPage = highestPageCommitted,
                                isComplete = markFinalComplete,
                                items = backfilled,
                                replaceExisting = false
                            )
                            if (level == 3 && catalogContextKey == catCtxKey) {
                                withContext(Dispatchers.Main) {
                                    if (expectedGen == loadGeneration && level == 3 && catalogContextKey == catCtxKey) {
                                        totalItems = maxOf(totalItems, totalCached)
                                        catalogHasMoreLocal = totalCached > catalogWindowOffset
                                        hasMore = catalogHasMoreLocal || catalogServerHasMore
                                        if (activeSearchQuery.isBlank() && loadedItems.size < DISPLAY_WINDOW_SIZE) {
                                            val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id)
                                            val insideFav = activeCategory?.isFavorite == true
                                            val spaceLeft = (DISPLAY_WINDOW_SIZE - loadedItems.size).coerceAtLeast(0)
                                            val extra = ArrayList<StalkerMediaItem>(minOf(spaceLeft, backfilled.size))
                                            for (it in backfilled) {
                                                if (extra.size >= spaceLeft) break
                                                if (loadedItemKeys.add("${it.kind.name}:${it.id}:${it.seriesNumber}")) {
                                                    val favId = db.buildStalkerFavoriteId(portal.id, it.mediaType, it.kind, it.id)
                                                    val marked = it.copy(isFavorite = favIds.contains(favId) || insideFav)
                                                    loadedItems.add(marked)
                                                    extra.add(marked)
                                                }
                                            }
                                            if (extra.isNotEmpty()) {
                                                catalogWindowOffset += extra.size
                                                adapter.appendRows(extra.map { StalkerListItem.MediaRow(it) })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Best effort background indexing
            }
        }
    }

    private fun triggerHybridPortalSearchMerge(
        portal: StalkerPortal,
        catId: String,
        catCtxKey: String,
        query: String,
        expectedGen: Int,
        focusGrid: Boolean,
        emptyShownWhenStarted: Boolean = false
    ) {
        cancelHybridSearch()
        val searchGen = expectedGen
        val cancelHandle = StalkerPortalClient.CancellationHandle()
        hybridSearchCancelHandle = cancelHandle
        serverSearchQuery = query
        serverSearchContextKey = catCtxKey
        serverSearchHasMore = false
        serverSearchNextPage = 0
        serverSearchTotal = 0

        hybridSearchJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Short typing debounce so rapid keystrokes cancel before hitting the portal
                kotlinx.coroutines.delay(SERVER_SEARCH_DEBOUNCE_MS)
                if (cancelHandle.isCancelled || searchGen != loadGeneration || activeSearchQuery != query || level != 3) {
                    return@launch
                }

                var currentPortal = portal
                val origin = StalkerPortalClient.extractPortalOrigin(currentPortal.endpointUrl ?: currentPortal.portalUrl)
                val serverRaw = ArrayList<StalkerMediaItem>(56)
                val seenServer = HashSet<String>()
                var reportedServerTotal = 0
                var highestPageFetched = 1
                var serverPageHasMore = false

                suspend fun fetchSearchPage(sp: Int): Pair<StalkerPortal, StalkerPageResult>? {
                    if (cancelHandle.isCancelled || searchGen != loadGeneration || activeSearchQuery != query || level != 3) {
                        return null
                    }
                    return runCatching {
                        val (up, body) = StalkerPortalClient.withCancellationHandle(cancelHandle) {
                            stalkerClient.fetchOrderedListRaw(
                                portal = currentPortal,
                                mediaType = activeMediaType,
                                categoryId = catId,
                                page = sp,
                                searchQuery = query
                            ) { hs ->
                                db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                            }
                        }
                        up to StalkerPortalClient.parseOrderedListJson(
                            jsonText = body,
                            portalId = portal.id,
                            portalOrigin = origin,
                            mediaType = activeMediaType,
                            categoryId = catId,
                            requestedPage = sp
                        )
                    }.getOrNull()
                }

                suspend fun renderMerged(isFinalStep: Boolean) {
                    val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id)
                    val insideFav = activeCategory?.isFavorite == true
                    if (serverRaw.isNotEmpty()) {
                        activeFastCatalog?.takeIf { it.contextKey == catCtxKey }?.ingestBatch(serverRaw)
                    }
                    val serverMarked = serverRaw.map { item ->
                        val favId = db.buildStalkerFavoriteId(portal.id, item.mediaType, item.kind, item.id)
                        item.copy(isFavorite = favIds.contains(favId) || insideFav)
                    }
                    val fastLocalMatches = activeFastCatalog?.takeIf { it.contextKey == catCtxKey }?.searchWindow(
                        query = query,
                        offset = 0,
                        limit = DISPLAY_WINDOW_SIZE,
                        favoriteIds = favIds,
                        forceFavorite = insideFav
                    )?.second ?: emptyList()

                    val ranked = withContext(Dispatchers.Default) {
                        val combined = ArrayList<StalkerMediaItem>(fastLocalMatches.size + serverMarked.size)
                        val seen = HashSet<String>()
                        for (it in serverMarked) {
                            if (seen.add("${it.kind.name}:${it.id}:${it.seriesNumber}")) combined.add(it)
                        }
                        for (it in fastLocalMatches) {
                            if (seen.add("${it.kind.name}:${it.id}:${it.seriesNumber}")) combined.add(it)
                        }
                        SearchMatcher.filterAndRank(combined, query) { it.name }.take(DISPLAY_WINDOW_SIZE)
                    }
                    withContext(Dispatchers.Main) {
                        if (cancelHandle.isCancelled || searchGen != loadGeneration || level != 3 ||
                            activeSearchQuery != query || catalogContextKey != catCtxKey
                        ) {
                            return@withContext
                        }
                        hideProgressLoading()
                        val totalFound = maxOf(ranked.size, reportedServerTotal)
                        serverSearchQuery = query
                        serverSearchContextKey = catCtxKey
                        serverSearchTotal = totalFound
                        serverSearchNextPage = highestPageFetched + 1
                        serverSearchHasMore = serverPageHasMore && reportedServerTotal > serverRaw.size

                        if (ranked.isNotEmpty()) {
                            loadedItems.clear()
                            loadedItemKeys.clear()
                            loadedItems.addAll(ranked)
                            for (it in ranked) {
                                loadedItemKeys.add("${it.kind.name}:${it.id}:${it.seriesNumber}")
                            }
                            catalogWindowOffset = ranked.size
                            totalItems = totalFound
                            hasMore = serverSearchHasMore || (ranked.size < totalFound)
                            onBadgeUpdate(null)
                            submitLevel3Window(ranked, searchGen, focusGrid)
                        } else if (isFinalStep && emptyShownWhenStarted) {
                            loadedItems.clear()
                            loadedItemKeys.clear()
                            totalItems = 0
                            hasMore = false
                            onBadgeUpdate(null)
                            submitLevel3Window(emptyList(), searchGen, focusGrid)
                        }
                    }
                }

                // Step 1: fetch page 1 first (~300-430ms) and display immediately
                val page1 = fetchSearchPage(1)
                if (page1 == null) {
                    withContext(Dispatchers.Main) {
                        if (searchGen == loadGeneration && activeSearchQuery == query && level == 3) {
                            hideProgressLoading()
                            if (emptyShownWhenStarted && loadedItems.isEmpty()) {
                                submitLevel3Window(emptyList(), searchGen, focusGrid)
                            }
                        }
                    }
                    return@launch
                }

                currentPortal = page1.first
                val parsed1 = page1.second
                reportedServerTotal = parsed1.totalItems
                serverPageHasMore = parsed1.hasMore
                highestPageFetched = 1
                for (it in parsed1.items) {
                    if (seenServer.add("${it.kind.name}:${it.id}:${it.seriesNumber}")) {
                        serverRaw.add(it)
                    }
                }

                // Only fetch extra pages when page 1 reports more matches
                val itemsPerPage = parsed1.items.size.coerceAtLeast(14)
                val totalPages = if (reportedServerTotal > 0) {
                    ((reportedServerTotal + itemsPerPage - 1) / itemsPerPage).coerceAtLeast(1)
                } else {
                    1
                }
                val eagerLastPage = if (parsed1.hasMore && totalPages > 1) {
                    minOf(totalPages, SERVER_SEARCH_EAGER_MAX_PAGE)
                } else {
                    1
                }
                renderMerged(isFinalStep = eagerLastPage <= 1)

                if (eagerLastPage >= 2 && !cancelHandle.isCancelled) {
                    val extraResponses = (2..eagerLastPage).map { sp ->
                        async { fetchSearchPage(sp) }
                    }.awaitAll().filterNotNull()
                    for ((up, parsed) in extraResponses) {
                        currentPortal = up
                        if (parsed.totalItems > reportedServerTotal) reportedServerTotal = parsed.totalItems
                        serverPageHasMore = parsed.hasMore
                        highestPageFetched = maxOf(highestPageFetched, parsed.page)
                        for (it in parsed.items) {
                            if (seenServer.add("${it.kind.name}:${it.id}:${it.seriesNumber}")) {
                                serverRaw.add(it)
                            }
                        }
                    }
                    if (reportedServerTotal <= serverRaw.size || eagerLastPage >= totalPages) {
                        serverPageHasMore = false
                    }
                    renderMerged(isFinalStep = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) {
                    if (searchGen == loadGeneration && activeSearchQuery == query && level == 3) {
                        hideProgressLoading()
                        if (emptyShownWhenStarted && loadedItems.isEmpty()) {
                            submitLevel3Window(emptyList(), searchGen, focusGrid)
                        }
                    }
                }
            }
        }
    }

    private fun applyInMemoryMediaFilter(
        source: List<StalkerMediaItem>,
        query: String,
        focusGrid: Boolean,
        isEpisodeContainer: Boolean,
        totalWhenUnfiltered: Int = source.size,
        hasMoreWhenUnfiltered: Boolean = false
    ) {
        searchFilterJob?.cancel()
        val expectedGen = loadGeneration
        val snapshot = source.toList()
        searchFilterJob = activity.lifecycleScope.launch {
            val filtered = withContext(Dispatchers.Default) {
                SearchMatcher.filterAndRank(snapshot, query) { it.name }
            }
            if (expectedGen != loadGeneration) return@launch
            loadedItems.clear()
            loadedItemKeys.clear()
            loadedItems.addAll(filtered)
            for (item in filtered) {
                loadedItemKeys.add("${item.kind.name}:${item.id}:${item.seriesNumber}")
            }
            hasMore = if (query.isEmpty()) hasMoreWhenUnfiltered else false
            loadingMore = false
            totalItems = if (query.isEmpty()) totalWhenUnfiltered.coerceAtLeast(filtered.size) else filtered.size
            onBadgeUpdate(null)
            if (filtered.isEmpty()) {
                layoutEmpty.visibility = View.VISIBLE
                rvStalker.visibility = View.GONE
                adapter.submitList(emptyList())
                onContentFocusReady?.invoke()
            } else {
                layoutEmpty.visibility = View.GONE
                rvStalker.visibility = View.VISIBLE
                (rvStalker.layoutManager as? GridLayoutManager)?.spanSizeLookup?.invalidateSpanIndexCache()
                adapter.submitList(filtered.map { StalkerListItem.MediaRow(it) }) {
                    resetAndTriggerInitialPosterPreload()
                    if (expectedGen == loadGeneration && !activity.isFinishing && !activity.isDestroyed && rvStalker.isAttachedToWindow) {
                        rvStalker.scrollToPosition(0)
                        if (focusGrid) {
                            rvStalker.requestFocus()
                        }
                    }
                    onContentFocusReady?.invoke()
                }
            }
        }
    }

    fun handleSearch(query: String, focusGrid: Boolean) {
        val clean = query.trim()
        if (clean == activeSearchQuery && level >= 3) return
        activeSearchQuery = clean
        searchFilterJob?.cancel()
        resetServerSearchState()
        val expectedGen = loadGeneration

        when (level) {
            0 -> {
                val snapshot = unfilteredPortals.toList()
                searchFilterJob = activity.lifecycleScope.launch {
                    val filtered = withContext(Dispatchers.Default) {
                        SearchMatcher.filterAndRank(snapshot, clean) { "${it.name} ${it.portalUrl}" }
                    }
                    if (expectedGen != loadGeneration || level != 0) return@launch
                    if (filtered.isEmpty()) {
                        layoutEmpty.visibility = View.VISIBLE
                        rvStalker.visibility = View.GONE
                        adapter.submitList(emptyList())
                    } else {
                        layoutEmpty.visibility = View.GONE
                        rvStalker.visibility = View.VISIBLE
                        adapter.submitList(filtered.map { StalkerListItem.PortalRow(it) }) {
                            if (focusGrid && expectedGen == loadGeneration && !activity.isFinishing && !activity.isDestroyed && rvStalker.isAttachedToWindow) {
                                rvStalker.scrollToPosition(0)
                                rvStalker.requestFocus()
                            }
                        }
                    }
                }
                return
            }
            1 -> {
                if (unfilteredSections.isNotEmpty() && adapter.currentList.size != unfilteredSections.size) {
                    layoutEmpty.visibility = View.GONE
                    rvStalker.visibility = View.VISIBLE
                    adapter.submitList(unfilteredSections.toList())
                }
                return
            }
            2 -> {
                val snapshot = unfilteredCategories.toList()
                searchFilterJob = activity.lifecycleScope.launch {
                    val filtered = withContext(Dispatchers.Default) {
                        SearchMatcher.filterAndRank(snapshot, clean) { "${it.title} ${it.alias}".trim() }
                    }
                    if (expectedGen != loadGeneration || level != 2) return@launch
                    onBadgeUpdate(null)
                    if (filtered.isEmpty()) {
                        layoutEmpty.visibility = View.VISIBLE
                        rvStalker.visibility = View.GONE
                        adapter.submitList(emptyList())
                    } else {
                        layoutEmpty.visibility = View.GONE
                        rvStalker.visibility = View.VISIBLE
                        adapter.submitList(filtered.map { StalkerListItem.CategoryRow(it) }) {
                            if (focusGrid && expectedGen == loadGeneration && !activity.isFinishing && !activity.isDestroyed && rvStalker.isAttachedToWindow) {
                                rvStalker.scrollToPosition(0)
                                rvStalker.requestFocus()
                            }
                        }
                    }
                }
                return
            }
            4, 5 -> {
                val key = buildContainerContextKey()
                if (unfilteredContainerContextKey == key &&
                    (!unfilteredContainerHasMore || clean.isEmpty()) &&
                    unfilteredContainerItems.isNotEmpty()
                ) {
                    applyInMemoryMediaFilter(
                        source = unfilteredContainerItems,
                        query = clean,
                        focusGrid = focusGrid,
                        isEpisodeContainer = true,
                        totalWhenUnfiltered = unfilteredContainerTotalItems,
                        hasMoreWhenUnfiltered = unfilteredContainerHasMore
                    )
                    return
                }
                loadItemsPage(page = 1, append = false, focusGrid = focusGrid)
                return
            }
        }

        // level == 3 (Active Category items)
        val cachedFavId = showingCachedFavCategoryId
        if (cachedFavId != null) {
            displayCachedFavoriteCategory(cachedFavId, focusGrid = focusGrid)
            return
        }

        val portal = activePortal ?: return
        val catId = activeCategory?.id ?: "*"
        val catCtxKey = buildLevel3CatalogKey(portal.id, activeMediaType, catId)

        val fastCat = activeFastCatalog
        if (fastCat != null && fastCat.contextKey == catCtxKey && fastCat.size > 0) {
            searchFilterJob = activity.lifecycleScope.launch {
                val (matchedTotal, windowItems) = withContext(Dispatchers.Default) {
                    val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id).also {
                        portalFavoriteIdsCache[portal.id] = HashSet(it)
                    }
                    val insideFav = activeCategory?.isFavorite == true
                    if (clean.isEmpty()) {
                        fastCat.totalReported.coerceAtLeast(fastCat.size) to fastCat.getWindow(
                            offset = 0,
                            limit = DISPLAY_WINDOW_SIZE,
                            favoriteIds = favIds,
                            forceFavorite = insideFav
                        )
                    } else {
                        fastCat.searchWindow(
                            query = clean,
                            offset = 0,
                            limit = DISPLAY_WINDOW_SIZE,
                            favoriteIds = favIds,
                            forceFavorite = insideFav
                        )
                    }
                }
                if (expectedGen != loadGeneration || level != 3 || clean != activeSearchQuery) return@launch

                loadedItems.clear()
                loadedItemKeys.clear()
                loadedItems.addAll(windowItems)
                for (it in windowItems) {
                    loadedItemKeys.add("${it.kind.name}:${it.id}:${it.seriesNumber}")
                }
                catalogBackedActive = true
                catalogContextKey = catCtxKey
                catalogWindowOffset = windowItems.size
                catalogServerHasMore = !fastCat.isComplete
                catalogHasMoreLocal = if (clean.isEmpty()) {
                    windowItems.size < fastCat.size
                } else {
                    windowItems.size < matchedTotal
                }
                totalItems = if (clean.isEmpty()) {
                    fastCat.totalReported.coerceAtLeast(fastCat.size)
                } else {
                    matchedTotal
                }
                hasMore = catalogHasMoreLocal || (clean.isEmpty() && catalogServerHasMore)
                loadingMore = false

                onBadgeUpdate(null)
                val waitForServerSearch = clean.length >= 2 && !fastCat.isComplete
                if (windowItems.isEmpty() && waitForServerSearch) {
                    // Don't flash empty state while server search is still running on an incomplete catalog
                    layoutEmpty.visibility = View.GONE
                    progressLoading.visibility = View.VISIBLE
                    triggerHybridPortalSearchMerge(
                        portal = portal,
                        catId = catId,
                        catCtxKey = catCtxKey,
                        query = clean,
                        expectedGen = expectedGen,
                        focusGrid = focusGrid,
                        emptyShownWhenStarted = true
                    )
                } else {
                    submitLevel3Window(windowItems, expectedGen, focusGrid)
                    if (waitForServerSearch) {
                        triggerHybridPortalSearchMerge(
                            portal = portal,
                            catId = catId,
                            catCtxKey = catCtxKey,
                            query = clean,
                            expectedGen = expectedGen,
                            focusGrid = focusGrid,
                            emptyShownWhenStarted = false
                        )
                    } else if (clean.isEmpty() && !fastCat.isComplete && catalogBgJob?.isActive != true) {
                        startBackgroundCatalogIndexer(
                            portal = portal,
                            mediaType = activeMediaType,
                            categoryId = catId,
                            catCtxKey = catCtxKey,
                            startPage = (fastCat.maxPage + 1).coerceAtLeast(2),
                            initialCachedCount = fastCat.size,
                            knownTotal = fastCat.totalReported,
                            expectedGen = expectedGen,
                            appendFirstBatchToUi = windowItems.size < DISPLAY_WINDOW_SIZE
                        )
                    }
                }
            }
            return
        }

        searchFilterJob = activity.lifecycleScope.launch {
            val meta = withContext(Dispatchers.IO) {
                db.playlistCache.getStalkerCatalogMeta(catCtxKey)
            }
            if (expectedGen != loadGeneration || level != 3) return@launch

            if (meta != null && meta.cachedCount > 0) {
                val isAllCat = activeCategory?.isAllCategory == true || StalkerPortalClient.isAllCategoryId(catId)
                val effectiveComplete = meta.isComplete && !isStaleTruncatedMeta(isAllCat, meta)
                val (matchedTotal, windowItems) = withContext(Dispatchers.IO) {
                    val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id).also {
                        portalFavoriteIdsCache[portal.id] = HashSet(it)
                    }
                    val insideFav = activeCategory?.isFavorite == true
                    if (clean.isEmpty()) {
                        meta.totalItems.coerceAtLeast(meta.cachedCount) to db.playlistCache.getStalkerCatalogWindow(
                            contextKey = catCtxKey,
                            offset = 0,
                            limit = DISPLAY_WINDOW_SIZE,
                            favoriteIds = favIds,
                            forceFavorite = insideFav
                        )
                    } else {
                        db.playlistCache.searchStalkerCatalogWindow(
                            contextKey = catCtxKey,
                            searchQuery = clean,
                            offset = 0,
                            limit = DISPLAY_WINDOW_SIZE,
                            favoriteIds = favIds,
                            forceFavorite = insideFav
                        )
                    }
                }
                if (expectedGen != loadGeneration || level != 3 || clean != activeSearchQuery) return@launch

                loadedItems.clear()
                loadedItemKeys.clear()
                loadedItems.addAll(windowItems)
                for (it in windowItems) {
                    loadedItemKeys.add("${it.kind.name}:${it.id}:${it.seriesNumber}")
                }
                catalogBackedActive = true
                catalogContextKey = catCtxKey
                catalogWindowOffset = windowItems.size
                catalogServerHasMore = !effectiveComplete
                catalogNextServerPage = meta.maxPage + 1
                catalogHasMoreLocal = if (clean.isEmpty()) {
                    windowItems.size < meta.cachedCount
                } else {
                    windowItems.size < matchedTotal
                }
                totalItems = if (clean.isEmpty()) {
                    meta.totalItems.coerceAtLeast(meta.cachedCount)
                } else {
                    matchedTotal
                }
                hasMore = catalogHasMoreLocal || (clean.isEmpty() && catalogServerHasMore)
                loadingMore = false

                onBadgeUpdate(null)
                submitLevel3Window(windowItems, expectedGen, focusGrid)

                if (clean.length >= 2 && !effectiveComplete) {
                    triggerHybridPortalSearchMerge(portal, catId, catCtxKey, clean, expectedGen, focusGrid)
                }
                return@launch
            }

            // Fallback when SQLite catalog isn't populated yet
            openLevel3Catalog(focusGrid = focusGrid)
        }
    }

    private fun loadItemsPage(
        page: Int,
        append: Boolean,
        focusGrid: Boolean = false,
        movieIdOverride: String = "",
        seasonIdOverride: String = "",
        restoreId: String? = null,
        restoreScrollPos: Int = RecyclerView.NO_POSITION
    ) {
        val portal = activePortal ?: return
        val catId = activeCategory?.id ?: "*"
        val effectiveMovieId = when {
            movieIdOverride.isNotBlank() -> movieIdOverride
            level == 5 -> activeShow?.movieId?.ifBlank { activeShow?.id ?: "" } ?: ""
            level == 4 -> activeShow?.movieId?.ifBlank { activeShow?.id ?: "" } ?: ""
            else -> ""
        }
        val effectiveSeasonId = when {
            seasonIdOverride.isNotBlank() -> seasonIdOverride
            level == 5 -> activeSeason?.id ?: ""
            else -> ""
        }
        val query = if (level == 3 && showingCachedFavCategoryId == null) activeSearchQuery else ""

        if (append) {
            if (loadingMore || !hasMore) return
            loadingMore = true
        } else {
            loadGeneration++
            fetchJob?.cancel()
            pageJob?.cancel()
            nextPage = 1
            hasMore = false
            loadingMore = false
            scheduleProgressLoading(loadGeneration)
        }

        val expectedGen = loadGeneration
        val job = activity.lifecycleScope.launch {
            try {
                val origin = StalkerPortalClient.extractPortalOrigin(portal.endpointUrl ?: portal.portalUrl)
                val cacheKey =
                    "list_v2:${portal.id}:${activeMediaType.apiType}:$catId:$effectiveMovieId:$effectiveSeasonId:$query:p$page"

                var latestPortal = portal
                var rawJson = withContext(Dispatchers.IO) {
                    db.playlistCache.getStalkerCache(cacheKey)?.takeIf { cachedStr ->
                        StalkerPortalClient.parseOrderedListJson(
                            jsonText = cachedStr,
                            portalId = portal.id,
                            portalOrigin = origin,
                            mediaType = activeMediaType,
                            categoryId = catId,
                            fallbackParentCmd = activeSeason?.cmd?.ifBlank { activeShow?.cmd } ?: activeShow?.cmd ?: "",
                            movieIdContext = effectiveMovieId,
                            seasonIdContext = effectiveSeasonId,
                            requestedPage = page
                        ).items.isNotEmpty()
                    }
                }
                if (rawJson == null) {
                    val (updatedPortal, fetched) = withContext(Dispatchers.IO) {
                        stalkerClient.fetchOrderedListRaw(
                            portal = portal,
                            mediaType = activeMediaType,
                            categoryId = catId,
                            page = page,
                            searchQuery = query,
                            movieId = effectiveMovieId,
                            seasonId = effectiveSeasonId
                        ) { hs ->
                            db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                        }
                    }
                    latestPortal = updatedPortal
                    activePortal = updatedPortal
                    cachedPortals = null
                    cachedPortalsById[updatedPortal.id] = updatedPortal
                    rawJson = fetched
                    withContext(Dispatchers.IO) {
                        val quickCheck = StalkerPortalClient.parseOrderedListJson(
                            jsonText = fetched,
                            portalId = portal.id,
                            portalOrigin = origin,
                            mediaType = activeMediaType,
                            categoryId = catId,
                            fallbackParentCmd = activeSeason?.cmd?.ifBlank { activeShow?.cmd } ?: activeShow?.cmd ?: "",
                            movieIdContext = effectiveMovieId,
                            seasonIdContext = effectiveSeasonId,
                            requestedPage = page
                        )
                        if (quickCheck.items.isNotEmpty()) {
                            db.playlistCache.putStalkerCache(cacheKey, portal.id, fetched)
                        }
                    }
                }

                val parsedAndMarked = withContext(Dispatchers.IO) {
                    val pageResult = StalkerPortalClient.parseOrderedListJson(
                        jsonText = rawJson,
                        portalId = portal.id,
                        portalOrigin = origin,
                        mediaType = activeMediaType,
                        categoryId = catId,
                        fallbackParentCmd = activeSeason?.cmd?.ifBlank { activeShow?.cmd } ?: activeShow?.cmd ?: "",
                        movieIdContext = effectiveMovieId,
                        seasonIdContext = effectiveSeasonId,
                        requestedPage = page
                    )
                    var items = pageResult.items
                    if (items.isEmpty() && level >= 4 && !append) {
                        val fallbackContainer = activeSeason ?: activeShow
                        if (fallbackContainer != null && fallbackContainer.seriesNumbers.isNotEmpty()) {
                            items = StalkerPortalClient.expandSeriesEpisodesFromNumbers(
                                fallbackContainer,
                                fallbackContainer.seriesNumbers
                            )
                        }
                    }
                    // Handle portals where get_all_channels returns every channel regardless of categoryId
                    val isAllCategory = activeCategory?.isAllCategory == true ||
                        StalkerPortalClient.isAllCategoryId(catId)
                    if (activeMediaType == StalkerMediaType.ITV &&
                        !isAllCategory &&
                        page == 1 &&
                        items.any { it.categoryId == catId }
                    ) {
                        items = items.filter { it.categoryId == catId }
                    }
                    // Apply fuzzy + variant-insensitive local search filter (merging already-loaded cached items on page 1)
                    val activeFilterQuery = if (level >= 4) activeSearchQuery else query
                    if (activeFilterQuery.isNotBlank()) {
                        val serverMatched = SearchMatcher.filterAndRank(items, activeFilterQuery) { it.name }
                        items = if (!append && level == 3 && unfilteredLevel3ContextKey == buildLevel3ContextKey() && unfilteredLevel3Items.isNotEmpty()) {
                            val localMatched = SearchMatcher.filterAndRank(unfilteredLevel3Items, activeFilterQuery) { it.name }
                            val merged = ArrayList<StalkerMediaItem>(serverMatched.size + localMatched.size)
                            val seen = HashSet<String>()
                            for (it in serverMatched) {
                                if (seen.add("${it.kind.name}:${it.id}:${it.seriesNumber}")) merged.add(it)
                            }
                            for (it in localMatched) {
                                if (seen.add("${it.kind.name}:${it.id}:${it.seriesNumber}")) merged.add(it)
                            }
                            SearchMatcher.filterAndRank(merged, activeFilterQuery) { it.name }
                        } else {
                            serverMatched
                        }
                    }

                    val cachedFavs = if (append) {
                        portalFavoriteIdsCache[portal.id]
                    } else {
                        null
                    }
                    val favIds: Set<String> = cachedFavs ?: db.getStalkerFavoriteIds(portal.id).also {
                        portalFavoriteIdsCache[portal.id] = HashSet(it)
                    }
                    val insideFavCategory = showingCachedFavCategoryId != null ||
                        (activeCategory?.isFavorite == true && level == 3)
                    val marked = items.map { item ->
                        val favId = db.buildStalkerFavoriteId(portal.id, item.mediaType, item.kind, item.id)
                        item.copy(isFavorite = favIds.contains(favId) || insideFavCategory)
                    }
                    pageResult.copy(items = marked)
                }

                if (expectedGen != loadGeneration) return@launch

                hideProgressLoading()
                loadingMore = false
                updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(latestPortal))

                if (!append) {
                    loadedItems.clear()
                    loadedItemKeys.clear()
                }
                val newlyAdded = ArrayList<StalkerMediaItem>(parsedAndMarked.items.size)
                for (item in parsedAndMarked.items) {
                    val dedupKey = "${item.kind.name}:${item.id}:${item.seriesNumber}"
                    if (loadedItemKeys.add(dedupKey)) {
                        loadedItems.add(item)
                        newlyAdded.add(item)
                    }
                }
                nextPage = page + 1
                totalItems = parsedAndMarked.totalItems.coerceAtLeast(loadedItems.size)
                hasMore = parsedAndMarked.hasMore && parsedAndMarked.items.isNotEmpty()

                if (query.isBlank() && level == 3) {
                    val l3Key = buildLevel3ContextKey()
                    if (!append || unfilteredLevel3ContextKey != l3Key) {
                        unfilteredLevel3Items.clear()
                        unfilteredLevel3ContextKey = l3Key
                    }
                    val existing = unfilteredLevel3Items.mapTo(HashSet()) { "${it.kind.name}:${it.id}:${it.seriesNumber}" }
                    for (item in newlyAdded) {
                        if (existing.add("${item.kind.name}:${item.id}:${item.seriesNumber}")) {
                            unfilteredLevel3Items.add(item)
                        }
                    }
                    unfilteredLevel3HasMore = hasMore
                    unfilteredLevel3TotalItems = totalItems
                } else if (activeSearchQuery.isBlank() && level >= 4) {
                    val cKey = buildContainerContextKey()
                    if (!append || unfilteredContainerContextKey != cKey) {
                        unfilteredContainerItems.clear()
                        unfilteredContainerContextKey = cKey
                    }
                    val existing = unfilteredContainerItems.mapTo(HashSet()) { "${it.kind.name}:${it.id}:${it.seriesNumber}" }
                    for (item in newlyAdded) {
                        if (existing.add("${item.kind.name}:${item.id}:${item.seriesNumber}")) {
                            unfilteredContainerItems.add(item)
                        }
                    }
                    unfilteredContainerHasMore = hasMore
                    unfilteredContainerTotalItems = totalItems
                }

                onBadgeUpdate(null)

                if (loadedItems.isEmpty()) {
                    pendingDrillForward = null
                    rvStalker.alpha = 1f
                    layoutEmpty.visibility = View.VISIBLE
                    rvStalker.visibility = View.GONE
                    adapter.submitList(emptyList())
                    ZenMotion.animateEmptyStateFadeIn(layoutEmpty)
                } else {
                    layoutEmpty.visibility = View.GONE
                    rvStalker.visibility = View.VISIBLE
                    if (append) {
                        adapter.appendRows(newlyAdded.map { StalkerListItem.MediaRow(it) })
                        sweepPosterPreloadsIfVisible()
                    } else {
                        val rows = loadedItems.map { StalkerListItem.MediaRow(it) }
                        (rvStalker.layoutManager as? GridLayoutManager)?.spanSizeLookup?.invalidateSpanIndexCache()
                        adapter.submitList(rows) {
                            consumeDrillAnimation()
                            resetAndTriggerInitialPosterPreload()
                            if (expectedGen != loadGeneration || activity.isFinishing || activity.isDestroyed) {
                                return@submitList
                            }
                            val targetPos = when {
                                restoreId != null -> {
                                    adapter.findPositionByItemId(restoreId).takeIf { it >= 0 }
                                        ?: restoreScrollPos.takeIf { it in 0 until rows.size }
                                        ?: 0
                                }
                                restoreScrollPos in 0 until rows.size -> restoreScrollPos
                                else -> 0
                            }
                            if ((focusGrid || restoreId != null || restoreScrollPos >= 0) && rvStalker.isAttachedToWindow) {
                                restoreFocus(targetPos, restoreId)
                            }
                        }
                    }
                    if (hasMore &&
                        newlyAdded.isNotEmpty() &&
                        loadedItems.size < 42 &&
                        level == 3 &&
                        showingCachedFavCategoryId == null &&
                        query.isBlank()
                    ) {
                        loadNextPage()
                    }
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (expectedGen == loadGeneration) {
                    hideProgressLoading()
                    loadingMore = false
                    pendingDrillForward = null
                    rvStalker.alpha = 1f
                    onContentFocusReady?.invoke()
                    Log.w("StalkerController", "Error loading Stalker list: ${e.message}")
                }
            }
        }

        if (append) pageJob = job else fetchJob = job
    }

    private fun loadNextPage() {
        if (level == 3 && showingCachedFavCategoryId == null && catalogBackedActive) {
            if (loadingMore || !hasMore) return
            val portal = activePortal ?: return
            val catId = activeCategory?.id ?: "*"
            val catCtxKey = catalogContextKey.ifBlank { buildLevel3CatalogKey(portal.id, activeMediaType, catId) }
            val query = activeSearchQuery
            val expectedGen = loadGeneration
            loadingMore = true

            val fastCat = activeFastCatalog?.takeIf { it.contextKey == catCtxKey && it.size > 0 }
            pageJob = activity.lifecycleScope.launch {
                try {
                    if (fastCat != null) {
                        val (nextRows, moreLocal, moreServer) = withContext(Dispatchers.Default) {
                            val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id).also {
                                portalFavoriteIdsCache[portal.id] = HashSet(it)
                            }
                            val insideFav = activeCategory?.isFavorite == true
                            if (query.isBlank()) {
                                val slice = fastCat.getWindow(catalogWindowOffset, APPEND_WINDOW_SIZE, favIds, insideFav)
                                val localLeft = (catalogWindowOffset + slice.size) < fastCat.size
                                Triple(slice, localLeft, !fastCat.isComplete)
                            } else {
                                val (matchedTotal, slice) = fastCat.searchWindow(query, catalogWindowOffset, APPEND_WINDOW_SIZE, favIds, insideFav)
                                val localLeft = (catalogWindowOffset + slice.size) < matchedTotal
                                Triple(slice, localLeft, !fastCat.isComplete)
                            }
                        }
                        if (expectedGen != loadGeneration || level != 3 || query != activeSearchQuery) {
                            loadingMore = false
                            return@launch
                        }
                        if (nextRows.isNotEmpty()) {
                            loadingMore = false
                            catalogWindowOffset += nextRows.size
                            val toAppend = ArrayList<StalkerMediaItem>(nextRows.size)
                            for (item in nextRows) {
                                val key = "${item.kind.name}:${item.id}:${item.seriesNumber}"
                                if (loadedItemKeys.add(key)) {
                                    loadedItems.add(item)
                                    toAppend.add(item)
                                }
                            }
                            catalogHasMoreLocal = moreLocal
                            catalogServerHasMore = moreServer
                            hasMore = moreLocal || (query.isBlank() && moreServer)
                            if (toAppend.isNotEmpty()) {
                                adapter.appendRows(toAppend.map { StalkerListItem.MediaRow(it) })
                                sweepPosterPreloadsIfVisible()
                            }
                            return@launch
                        }
                        if (fastCat.isComplete && query.isBlank()) {
                            loadingMore = false
                            catalogHasMoreLocal = false
                            catalogServerHasMore = false
                            hasMore = false
                            return@launch
                        }
                        // Server-side search pagination when user scrolls past eager search pages
                        if (query.isNotBlank() &&
                            serverSearchHasMore &&
                            serverSearchQuery == query &&
                            serverSearchContextKey == catCtxKey &&
                            serverSearchNextPage > 0
                        ) {
                            val nextSp = serverSearchNextPage
                            val (spRows, stillMoreSearch, nextAfter) = withContext(Dispatchers.IO) {
                                val origin = StalkerPortalClient.extractPortalOrigin(portal.endpointUrl ?: portal.portalUrl)
                                val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id)
                                val insideFav = activeCategory?.isFavorite == true
                                val collected = ArrayList<StalkerMediaItem>(28)
                                var moreFlag = false
                                var maxPg = nextSp - 1
                                val pages = (nextSp..(nextSp + 1)).map { sp ->
                                    async {
                                        runCatching {
                                            val (_, body) = stalkerClient.fetchOrderedListRaw(
                                                portal = portal,
                                                mediaType = activeMediaType,
                                                categoryId = catId,
                                                page = sp,
                                                searchQuery = query
                                            ) { hs ->
                                                db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                                            }
                                            StalkerPortalClient.parseOrderedListJson(
                                                jsonText = body,
                                                portalId = portal.id,
                                                portalOrigin = origin,
                                                mediaType = activeMediaType,
                                                categoryId = catId,
                                                requestedPage = sp
                                            )
                                        }.getOrNull()
                                    }
                                }.awaitAll().filterNotNull()
                                for (parsed in pages) {
                                    maxPg = maxOf(maxPg, parsed.page)
                                    moreFlag = parsed.hasMore
                                    collected.addAll(parsed.items)
                                }
                                if (collected.isNotEmpty()) {
                                    fastCat.ingestBatch(collected)
                                }
                                val marked = collected.map { item ->
                                    val favId = db.buildStalkerFavoriteId(portal.id, item.mediaType, item.kind, item.id)
                                    item.copy(isFavorite = favIds.contains(favId) || insideFav)
                                }
                                Triple(marked, moreFlag && collected.isNotEmpty(), maxPg + 1)
                            }
                            if (expectedGen != loadGeneration || level != 3 || query != activeSearchQuery) {
                                loadingMore = false
                                return@launch
                            }
                            loadingMore = false
                            serverSearchNextPage = nextAfter
                            serverSearchHasMore = stillMoreSearch
                            val toAppend = ArrayList<StalkerMediaItem>(spRows.size)
                            for (item in spRows) {
                                val key = "${item.kind.name}:${item.id}:${item.seriesNumber}"
                                if (loadedItemKeys.add(key)) {
                                    loadedItems.add(item)
                                    toAppend.add(item)
                                }
                            }
                            catalogWindowOffset += toAppend.size
                            hasMore = stillMoreSearch && spRows.isNotEmpty()
                            if (toAppend.isNotEmpty()) {
                                adapter.appendRows(toAppend.map { StalkerListItem.MediaRow(it) })
                                sweepPosterPreloadsIfVisible()
                            }
                            return@launch
                        }
                        if (query.isNotBlank()) {
                            loadingMore = false
                            catalogHasMoreLocal = false
                            hasMore = false
                            return@launch
                        }
                    }

                    val (nextRows, moreLocal, moreServer) = withContext(Dispatchers.IO) {
                        val favIds = portalFavoriteIdsCache[portal.id] ?: db.getStalkerFavoriteIds(portal.id).also {
                            portalFavoriteIdsCache[portal.id] = HashSet(it)
                        }
                        val insideFav = activeCategory?.isFavorite == true
                        val meta = db.playlistCache.getStalkerCatalogMeta(catCtxKey)
                        var rows = if (query.isBlank()) {
                            db.playlistCache.getStalkerCatalogWindow(
                                contextKey = catCtxKey,
                                offset = catalogWindowOffset,
                                limit = APPEND_WINDOW_SIZE,
                                favoriteIds = favIds,
                                forceFavorite = insideFav
                            )
                        } else {
                            db.playlistCache.searchStalkerCatalogWindow(
                                contextKey = catCtxKey,
                                searchQuery = query,
                                offset = catalogWindowOffset,
                                limit = APPEND_WINDOW_SIZE,
                                favoriteIds = favIds,
                                forceFavorite = insideFav
                            ).second
                        }

                        var localLeft = if (meta != null && query.isBlank()) {
                            (catalogWindowOffset + rows.size) < meta.cachedCount
                        } else {
                            rows.size >= APPEND_WINDOW_SIZE
                        }
                        var srvMore = (meta?.isComplete == false)

                        // If user scrolled past the prefetched buffer, fetch next 3 pages in parallel on demand
                        if (rows.isEmpty() && query.isBlank() && srvMore && meta != null) {
                            val nextPg = (meta.maxPage + 1).coerceAtLeast(catalogNextServerPage)
                            val origin = StalkerPortalClient.extractPortalOrigin(portal.endpointUrl ?: portal.portalUrl)
                            val pageBatch = (nextPg..(nextPg + 2)).map { pg ->
                                async {
                                    runCatching {
                                        val (up, body) = stalkerClient.fetchOrderedListRaw(
                                            portal = portal,
                                            mediaType = activeMediaType,
                                            categoryId = catId,
                                            page = pg,
                                            searchQuery = ""
                                        ) { hs ->
                                            db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
                                        }
                                        up to StalkerPortalClient.parseOrderedListJson(
                                            jsonText = body,
                                            portalId = portal.id,
                                            portalOrigin = origin,
                                            mediaType = activeMediaType,
                                            categoryId = catId,
                                            requestedPage = pg
                                        )
                                    }.getOrNull()
                                }
                            }.awaitAll().filterNotNull().sortedBy { it.second.page }

                            val collected = ArrayList<StalkerMediaItem>(pageBatch.size * 14)
                            var highestPg = nextPg - 1
                            var latestTotal = meta.totalItems
                            var stillMore = false
                            for ((up, parsed) in pageBatch) {
                                activePortal = up
                                if (parsed.items.isNotEmpty()) {
                                    collected.addAll(parsed.items)
                                    highestPg = maxOf(highestPg, parsed.page)
                                    latestTotal = maxOf(latestTotal, parsed.totalItems)
                                    stillMore = parsed.hasMore
                                }
                            }
                            if (collected.isNotEmpty()) {
                                catalogNextServerPage = highestPg + 1
                                activeFastCatalog?.takeIf { it.contextKey == catCtxKey }?.let { fc ->
                                    fc.ingestBatch(collected)
                                    fc.maxPage = maxOf(fc.maxPage, highestPg)
                                    if (!stillMore) {
                                        fc.markCompleted(latestTotal, highestPg)
                                    }
                                }
                                db.playlistCache.saveStalkerCatalogBatch(
                                    contextKey = catCtxKey,
                                    portalId = portal.id,
                                    totalItems = latestTotal,
                                    maxPage = highestPg,
                                    isComplete = !stillMore,
                                    items = collected,
                                    replaceExisting = false
                                )
                                rows = collected.map { item ->
                                    val favId = db.buildStalkerFavoriteId(portal.id, item.mediaType, item.kind, item.id)
                                    item.copy(isFavorite = favIds.contains(favId) || insideFav)
                                }
                                srvMore = stillMore
                                localLeft = false
                            } else {
                                srvMore = false
                                localLeft = false
                            }
                        }
                        Triple(rows, localLeft, srvMore)
                    }

                    if (expectedGen != loadGeneration || level != 3 || query != activeSearchQuery) {
                        loadingMore = false
                        return@launch
                    }
                    loadingMore = false
                    catalogWindowOffset += nextRows.size
                    val toAppend = ArrayList<StalkerMediaItem>(nextRows.size)
                    for (item in nextRows) {
                        val key = "${item.kind.name}:${item.id}:${item.seriesNumber}"
                        if (loadedItemKeys.add(key)) {
                            loadedItems.add(item)
                            toAppend.add(item)
                        }
                    }
                    catalogHasMoreLocal = moreLocal
                    catalogServerHasMore = moreServer
                    hasMore = (moreLocal || (query.isBlank() && moreServer)) && nextRows.isNotEmpty()
                    if (toAppend.isNotEmpty()) {
                        adapter.appendRows(toAppend.map { StalkerListItem.MediaRow(it) })
                        sweepPosterPreloadsIfVisible()
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    loadingMore = false
                }
            }
            return
        }
        loadItemsPage(page = nextPage, append = true, focusGrid = false)
    }

    private fun onMediaItemActivated(item: StalkerMediaItem, position: Int) {
        when (item.kind) {
            StalkerItemKind.SHOW, StalkerItemKind.FOLDER -> openContainerItem(item)
            StalkerItemKind.CHANNEL, StalkerItemKind.MOVIE, StalkerItemKind.EPISODE -> {
                playMediaItem(item, position, fromFavorites = returnToFavoritesOnBack)
            }
            StalkerItemKind.CATEGORY -> {}
        }
    }

    private fun openContainerItem(item: StalkerMediaItem, fromFavorites: Boolean = false) {
        resetSearchForNavigation()
        if (fromFavorites) {
            returnToFavoritesOnBack = true
        } else {
            val pos = adapter.findPositionByItemId(item.id)
            if (level <= 3) {
                lastShowId = item.id
                if (pos >= 0) lastShowPos = pos
            } else {
                lastSeasonId = item.id
                if (pos >= 0) lastSeasonPos = pos
            }
        }
        val portal = activePortal ?: return
        adapter.hideFavoriteStars = fromFavorites || showingCachedFavCategoryId != null || (activeCategory?.isFavorite == true)
        updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(portal))

        // Fast local expansion when portal embedded "series": [1,2,3...] directly on the item
        if (item.seriesNumbers.isNotEmpty() &&
            item.cmd.isNotBlank() &&
            !item.cmd.equals("null", ignoreCase = true)
        ) {
            loadGeneration++
            fetchJob?.cancel()
            pageJob?.cancel()
            if (level <= 3 || fromFavorites) {
                level = 4
                activeShow = item
                activeSeason = null
            } else {
                level = 5
                activeSeason = item
            }
            loadedItems.clear()
            loadedItemKeys.clear()
            val episodes = StalkerPortalClient.expandSeriesEpisodesFromNumbers(item, item.seriesNumbers)
            loadedItems.addAll(episodes)
            unfilteredContainerItems.clear()
            unfilteredContainerItems.addAll(episodes)
            unfilteredContainerHasMore = false
            unfilteredContainerTotalItems = episodes.size
            unfilteredContainerContextKey = buildContainerContextKey()
            hasMore = false
            loadingMore = false
            prepareDrillTransition(forward = true)
            onBadgeUpdate(null)
            onTopBarUpdate()
            onStateChanged?.invoke()
            layoutEmpty.visibility = View.GONE
            rvStalker.visibility = View.VISIBLE
            onContentFocusLockStart?.invoke()
            adapter.submitList(episodes.map { StalkerListItem.MediaRow(it) }) {
                consumeDrillAnimation()
                resetAndTriggerInitialPosterPreload()
                if (!activity.isFinishing && !activity.isDestroyed && rvStalker.isAttachedToWindow) {
                    onBeforeTargetFocusRequest?.invoke()
                    rvStalker.scrollToPosition(0)
                    rvStalker.requestFocus()
                }
                onContentFocusReady?.invoke()
            }
            return
        }

        onContentFocusLockStart?.invoke()
        if (level <= 3 || fromFavorites) {
            level = 4
            activeShow = item
            activeSeason = null
            prepareDrillTransition(forward = true)
            onTopBarUpdate()
            onStateChanged?.invoke()
            loadItemsPage(
                page = 1,
                append = false,
                focusGrid = true,
                movieIdOverride = item.movieId.ifBlank { item.id },
                seasonIdOverride = if (item.kind == StalkerItemKind.FOLDER) item.seasonId.ifBlank { item.id } else "0"
            )
        } else {
            level = 5
            activeSeason = item
            onTopBarUpdate()
            onStateChanged?.invoke()
            loadItemsPage(
                page = 1,
                append = false,
                focusGrid = true,
                movieIdOverride = item.movieId.ifBlank { activeShow?.movieId ?: activeShow?.id ?: "" },
                seasonIdOverride = item.seasonId.ifBlank { item.id }
            )
        }
    }

    fun playCachedRowFromExternal(portalId: String, item: StalkerMediaItem, fromFavorites: Boolean) {
        activity.lifecycleScope.launch {
            val portal = withContext(Dispatchers.IO) { db.getStalkerPortalById(portalId) }
            if (portal != null) {
                playMediaItem(item, 0, fromFavorites = fromFavorites, portalOverride = portal)
            }
        }
    }

    private fun playMediaItem(
        item: StalkerMediaItem,
        position: Int,
        fromFavorites: Boolean,
        portalOverride: StalkerPortal? = null
    ) {
        val isVod = item.kind == StalkerItemKind.MOVIE ||
            item.kind == StalkerItemKind.EPISODE ||
            item.mediaType != StalkerMediaType.ITV
        val openDeadlineElapsedMs = if (isVod) {
            0L
        } else {
            android.os.SystemClock.elapsedRealtime() + com.example.player.PlayerActivity.CHANNEL_OPEN_TIMEOUT_MS
        }
        if (item.portalId.startsWith(ZenDatabaseHelper.ENC_M3U_PORTAL_PREFIX)) {
            val url = item.cmd
            if (url.isBlank()) return
            playMediaJob?.cancel()
            playMediaJob = null
            onLaunchPlayback(
                url,
                emptyMap(),
                item.name,
                item.id,
                position,
                fromFavorites,
                isVod,
                item.subtitleUrl,
                null,
                openDeadlineElapsedMs
            )
            return
        }
        val customDirectUrl = ZenDatabaseHelper.decodeCustomStreamUrl(item.cmd)
        if (customDirectUrl != null) {
            playMediaJob?.cancel()
            playMediaJob = null
            onLaunchPlayback(
                customDirectUrl,
                emptyMap(),
                item.name,
                item.id,
                position,
                fromFavorites,
                isVod,
                item.subtitleUrl,
                null,
                openDeadlineElapsedMs
            )
            return
        }
        val portal = portalOverride ?: activePortal ?: return
        cancelBackgroundCatalogIndexer()
        cancelHybridSearch()
        playMediaJob?.cancel()
        progressLoading.visibility = View.VISIBLE
        playMediaJob = activity.lifecycleScope.launch {
            val cancelHandle = StalkerPortalClient.CancellationHandle()
            var createdProxySessionId: String? = null
            var launched = false
            val completionHook = coroutineContext[Job]?.invokeOnCompletion {
                cancelHandle.cancel()
            }
            try {
                val uiSettings = com.example.data.settings.SettingsManager(activity)
                val fullHlsEnabled = uiSettings.isFullHlsModeEnabled()
                val tokenHandlingEnabled = uiSettings.isTokenHandlingEnabled()
                val resolveStep: suspend () -> Triple<StalkerPortal, String, com.example.player.StalkerHlsProxyManager.ProxiedStream?>? = {
                    val (updatedPortal, streamUrl) = withContext(Dispatchers.IO) {
                        StalkerPortalClient.withCancellationHandle(cancelHandle) {
                            stalkerClient.resolvePlaybackUrl(
                                portal = portal,
                                item = item,
                                preferLiveM3u8 = fullHlsEnabled
                            ) { hs ->
                                db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                            }
                        }
                    }
                    if (activePortal?.id == updatedPortal.id) {
                        activePortal = updatedPortal
                        updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(updatedPortal))
                    }
                    if (streamUrl.isNullOrBlank() || !StalkerPortalClient.isValidPlayableUrl(streamUrl)) {
                        null
                    } else {
                        val seedHeaders = StalkerPortalClient.buildStreamPlaybackHeaders(
                            portal = updatedPortal,
                            streamUrl = streamUrl,
                            includeLiveSessionAuth = !isVod && tokenHandlingEnabled
                        )
                        val skipHlsProbe = isVod ||
                            !fullHlsEnabled ||
                            com.example.player.LiveHlsUrlResolver.isProbablyHlsUrl(streamUrl)
                        val effectiveUpstreamUrl = if (!skipHlsProbe) {
                            val probeBudget = (openDeadlineElapsedMs - android.os.SystemClock.elapsedRealtime() - 1_500L)
                                .coerceIn(300L, 2_000L)
                            withContext(Dispatchers.IO) {
                                com.example.player.LiveHlsUrlResolver.resolveWithTsFallback(
                                    originalUrl = streamUrl,
                                    headers = seedHeaders,
                                    fullHlsEnabled = true,
                                    totalBudgetMs = probeBudget
                                ).url
                            }
                        } else {
                            streamUrl
                        }
                        val headers = if (effectiveUpstreamUrl == streamUrl) {
                            seedHeaders
                        } else {
                            StalkerPortalClient.buildStreamPlaybackHeaders(
                                portal = updatedPortal,
                                streamUrl = effectiveUpstreamUrl,
                                includeLiveSessionAuth = !isVod && tokenHandlingEnabled
                            )
                        }
                        val proxied = if (!isVod && tokenHandlingEnabled) {
                            withContext(Dispatchers.IO) {
                                com.example.player.StalkerHlsProxyManager.prepareLiveStream(
                                    context = activity.applicationContext,
                                    portal = updatedPortal,
                                    item = item,
                                    resolvedUrl = effectiveUpstreamUrl,
                                    headers = headers
                                )
                            }?.also { created ->
                                createdProxySessionId = created.sessionId
                            }
                        } else {
                            null
                        }
                        Triple(updatedPortal, effectiveUpstreamUrl, proxied)
                    }
                }

                var timedOut = false
                val prepared = if (!isVod) {
                    val remainingPrelaunch = (openDeadlineElapsedMs - android.os.SystemClock.elapsedRealtime() - 400L)
                        .coerceAtLeast(200L)
                    val res = withTimeoutOrNull(remainingPrelaunch) { resolveStep() }
                    if (res == null && android.os.SystemClock.elapsedRealtime() >= openDeadlineElapsedMs - 500L) {
                        timedOut = true
                    }
                    res
                } else {
                    resolveStep()
                }

                if (prepared == null) {
                    cancelHandle.cancel()
                    com.example.player.StalkerHlsProxyManager.stopSession(createdProxySessionId)
                    progressLoading.visibility = View.GONE
                    if (timedOut && !activity.isFinishing && !activity.isDestroyed) {
                        com.example.ui.util.ZenToast.show(
                            activity,
                            R.string.channel_open_timeout_toast,
                            com.example.ui.util.ZenToast.LENGTH_SHORT
                        )
                    }
                    Log.w("StalkerController", "Could not resolve stream link for '${item.name}' (timedOut=$timedOut)")
                    return@launch
                }

                val (updatedPortal, effectiveUpstreamUrl, proxied) = prepared
                progressLoading.visibility = View.GONE
                val launchUrl = proxied?.proxyUrl ?: effectiveUpstreamUrl
                val launchHeaders = if (proxied != null) {
                    emptyMap()
                } else {
                    StalkerPortalClient.buildStreamPlaybackHeaders(
                        portal = updatedPortal,
                        streamUrl = effectiveUpstreamUrl,
                        includeLiveSessionAuth = !isVod && tokenHandlingEnabled
                    )
                }
                val showTitle = activeShow?.name?.trim().orEmpty()
                val displayTitle = if (item.kind == StalkerItemKind.EPISODE &&
                    showTitle.isNotEmpty() &&
                    !item.name.contains(showTitle, ignoreCase = true)
                ) {
                    "$showTitle - ${item.name}"
                } else {
                    item.name
                }
                val playbackCtx = com.example.data.stalker.StalkerPlaybackContext.from(
                    portal = updatedPortal,
                    item = item,
                    watchdogTimeoutSec = StalkerPortalClient.getWatchdogTimeoutSec(updatedPortal.id),
                    proxySessionId = proxied?.sessionId,
                    upstreamUrl = if (!isVod) effectiveUpstreamUrl else null
                )
                launched = true
                onLaunchPlayback(
                    launchUrl,
                    launchHeaders,
                    displayTitle,
                    item.id,
                    position,
                    fromFavorites,
                    isVod,
                    item.subtitleUrl,
                    playbackCtx,
                    openDeadlineElapsedMs
                )
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                progressLoading.visibility = View.GONE
                Log.w("StalkerController", "Playback error: ${e.message ?: "Failed"}")
            } finally {
                completionHook?.dispose()
                if (!launched) {
                    cancelHandle.cancel()
                    com.example.player.StalkerHlsProxyManager.stopSession(createdProxySessionId)
                    progressLoading.visibility = View.GONE
                }
            }
        }
    }

    fun openFavorite(fav: StalkerFavorite, position: Int) {
        openFavoriteJob?.cancel()
        val expectedGen = ++loadGeneration
        val ramPortal = activePortal?.takeIf { it.id == fav.portalId } ?: cachedPortalsById[fav.portalId]
        if (ramPortal != null &&
            fav.itemKind == StalkerItemKind.CATEGORY &&
            cachedStalkerFavItems.get(fav.id) != null
        ) {
            returnToFavoritesOnBack = true
            activePortal = ramPortal
            activeMediaType = fav.mediaType
            updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(ramPortal))
            val cat = StalkerCategory(
                id = fav.categoryId.ifBlank { "*" },
                title = fav.name,
                mediaType = fav.mediaType,
                isAllCategory = fav.categoryId == "*",
                isFavorite = true
            )
            activeCategory = cat
            activeShow = null
            activeSeason = null
            level = 3
            showingCachedFavCategoryId = fav.id
            adapter.showCachedChannelLogos = (fav.mediaType == StalkerMediaType.ITV)
            adapter.hideFavoriteStars = true
            pendingDrillForward = true
            onOpenFromFavorites()
            displayCachedFavoriteCategory(fav.id, focusGrid = true)
            return
        }

        if (fav.itemKind == StalkerItemKind.CATEGORY ||
            fav.itemKind == StalkerItemKind.FOLDER ||
            fav.itemKind == StalkerItemKind.SHOW
        ) {
            onContentFocusLockStart?.invoke()
        }
        openFavoriteJob = activity.lifecycleScope.launch {
            val portal = ramPortal ?: withContext(Dispatchers.IO) {
                db.getStalkerPortalById(fav.portalId)
            }?.also { cachedPortalsById[it.id] = it }
            if (expectedGen != loadGeneration || activity.isFinishing || activity.isDestroyed) {
                onContentFocusReady?.invoke()
                return@launch
            }
            if (portal == null) {
                withContext(Dispatchers.IO) { db.removeStalkerFavorite(fav.id) }
                onFavoritesDirty()
                onContentFocusReady?.invoke()
                return@launch
            }

            when (fav.itemKind) {
                StalkerItemKind.CATEGORY -> {
                    returnToFavoritesOnBack = true
                    activePortal = portal
                    activeMediaType = fav.mediaType
                    updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(portal))
                    val cat = StalkerCategory(
                        id = fav.categoryId.ifBlank { "*" },
                        title = fav.name,
                        mediaType = fav.mediaType,
                        isAllCategory = fav.categoryId == "*",
                        isFavorite = true
                    )
                    activeCategory = cat
                    activeShow = null
                    activeSeason = null
                    level = 3
                    showingCachedFavCategoryId = fav.id
                    adapter.showCachedChannelLogos = (fav.mediaType == StalkerMediaType.ITV)
                    adapter.hideFavoriteStars = true
                    onOpenFromFavorites()

                    val (hasCached, isMaterialized) = withContext(Dispatchers.IO) {
                        db.hasCachedFavoriteCategoryItems(fav.id) to db.isFavoriteCategoryMaterialized(fav.id)
                    }

                    if (hasCached || isMaterialized) {
                        displayCachedFavoriteCategory(fav.id, focusGrid = true)
                    } else {
                        val hasNow = withContext(Dispatchers.IO) {
                            val origin = StalkerPortalClient.extractPortalOrigin(portal.endpointUrl ?: portal.portalUrl)
                            val cacheKey = "list_v2:${portal.id}:${cat.mediaType.apiType}:${cat.id}:::p1"
                            val rawJson = db.playlistCache.getStalkerCache(cacheKey)
                            if (rawJson != null) {
                                val parsed = StalkerPortalClient.parseOrderedListJson(
                                    jsonText = rawJson,
                                    portalId = portal.id,
                                    portalOrigin = origin,
                                    mediaType = cat.mediaType,
                                    categoryId = cat.id
                                )
                                if (parsed.items.isNotEmpty()) {
                                    db.saveCachedFavoriteCategoryStalkerItems(fav.id, portal, parsed.items, overwriteExisting = false)
                                }
                            }
                            db.hasCachedFavoriteCategoryItems(fav.id) || db.isFavoriteCategoryMaterialized(fav.id)
                        }
                        if (hasNow) {
                            displayCachedFavoriteCategory(fav.id, focusGrid = true)
                        } else {
                            openCategory(cat, focusGrid = true, cachedMode = true)
                        }
                        cacheStalkerFavoriteCategoryInBackground(fav.id, portal, cat)
                    }
                }
                StalkerItemKind.FOLDER, StalkerItemKind.SHOW -> {
                    returnToFavoritesOnBack = true
                    showingCachedFavCategoryId = null
                    adapter.showCachedChannelLogos = false
                    adapter.hideFavoriteStars = true
                    activePortal = portal
                    activeMediaType = fav.mediaType
                    activeCategory = null
                    updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(portal))
                    val container = StalkerMediaItem(
                        id = fav.itemId,
                        portalId = portal.id,
                        mediaType = fav.mediaType,
                        kind = fav.itemKind,
                        name = fav.name,
                        cmd = fav.cmd,
                        parentCmd = fav.parentCmd,
                        logoUrl = fav.logoUrl,
                        categoryId = fav.categoryId,
                        movieId = fav.parentId.ifBlank { fav.itemId },
                        seasonId = if (fav.itemKind == StalkerItemKind.FOLDER) fav.itemId else "",
                        seriesNumber = fav.seriesNumber,
                        isFavorite = true
                    )
                    onOpenFromFavorites()
                    openContainerItem(container, fromFavorites = true)
                }
                StalkerItemKind.CHANNEL, StalkerItemKind.MOVIE, StalkerItemKind.EPISODE -> {
                    val media = StalkerMediaItem(
                        id = fav.itemId,
                        portalId = portal.id,
                        mediaType = fav.mediaType,
                        kind = fav.itemKind,
                        name = fav.name,
                        cmd = fav.cmd,
                        parentCmd = fav.parentCmd,
                        logoUrl = fav.logoUrl,
                        categoryId = fav.categoryId,
                        movieId = fav.parentId,
                        seriesNumber = fav.seriesNumber,
                        isFavorite = true
                    )
                    playMediaItem(media, position, fromFavorites = true, portalOverride = portal)
                }
            }
        }
    }

    private fun displayCachedFavoriteCategory(
        favCatId: String,
        focusGrid: Boolean,
        restoreId: String? = null,
        restoreScrollPos: Int = RecyclerView.NO_POSITION
    ) {
        val expectedGen = ++loadGeneration
        fetchJob?.cancel()
        pageJob?.cancel()
        hasMore = false
        loadingMore = false
        val query = activeSearchQuery.ifBlank { null }
        // Local cached favorite category reads are near-instant; never flash the loading line on TV
        hideProgressLoading()
        if (query == null) {
            val ramItems = cachedStalkerFavItems.get(favCatId)
            if (ramItems != null) {
                renderCachedFavoriteCategory(
                    cached = ramItems,
                    focusGrid = focusGrid,
                    restoreId = restoreId,
                    restoreScrollPos = restoreScrollPos,
                    expectedGen = expectedGen
                )
                return
            }
        }
        fetchJob = activity.lifecycleScope.launch {
            val cached = withContext(Dispatchers.IO) {
                db.getCachedFavoriteCategoryStalkerItems(favCatId, query)
            }
            if (expectedGen != loadGeneration) return@launch
            if (query == null && cached.isNotEmpty()) {
                cachedStalkerFavItems.put(favCatId, cached)
            }
            renderCachedFavoriteCategory(
                cached = cached,
                focusGrid = focusGrid,
                restoreId = restoreId,
                restoreScrollPos = restoreScrollPos,
                expectedGen = expectedGen
            )
        }
    }

    private fun renderCachedFavoriteCategory(
        cached: List<StalkerMediaItem>,
        focusGrid: Boolean,
        restoreId: String?,
        restoreScrollPos: Int,
        expectedGen: Int
    ) {
        hideProgressLoading()
        loadedItems.clear()
        loadedItemKeys.clear()
        loadedItems.addAll(cached)
        for (item in cached) {
            loadedItemKeys.add("${item.kind.name}:${item.id}:${item.seriesNumber}")
        }
        totalItems = cached.size
        onBadgeUpdate(null)
        onTopBarUpdate()
        onStateChanged?.invoke()

        if (cached.isEmpty()) {
            pendingDrillForward = null
            rvStalker.alpha = 1f
            layoutEmpty.visibility = View.VISIBLE
            rvStalker.visibility = View.GONE
            adapter.submitList(emptyList())
            ZenMotion.animateEmptyStateFadeIn(layoutEmpty)
            if (focusGrid) {
                topBarTargetProvider?.invoke()?.requestFocus()
            }
            onContentFocusReady?.invoke()
        } else {
            layoutEmpty.visibility = View.GONE
            rvStalker.visibility = View.VISIBLE
            (rvStalker.layoutManager as? GridLayoutManager)?.spanSizeLookup?.invalidateSpanIndexCache()
            val isInPlaceRestore = (restoreId != null || restoreScrollPos != RecyclerView.NO_POSITION)
            if (isInPlaceRestore) {
                pendingDrillForward = null
                ZenMotion.cancelPendingPreDrawAnim(rvStalker)
                ZenMotion.cancelViewZeroScale(rvStalker)
                rvStalker.animate().cancel()
                rvStalker.alpha = 1f
                rvStalker.translationX = 0f
                rvStalker.scaleX = 1f
                rvStalker.scaleY = 1f
            } else if (pendingDrillForward == null) {
                pendingDrillForward = true
            }
            val isDrillOpen = pendingDrillForward != null
            if (isDrillOpen) {
                rvStalker.alpha = 0f
            }
            adapter.submitList(cached.map { StalkerListItem.MediaRow(it) }) {
                if (expectedGen == loadGeneration &&
                    !activity.isFinishing &&
                    !activity.isDestroyed &&
                    rvStalker.isAttachedToWindow
                ) {
                    val targetPos = when {
                        restoreId != null -> adapter.findPositionByItemId(restoreId)
                            .takeIf { it >= 0 }
                            ?: restoreScrollPos.takeIf { it >= 0 }?.coerceAtMost(cached.lastIndex)
                            ?: 0
                        restoreScrollPos >= 0 -> restoreScrollPos.coerceAtMost(cached.lastIndex)
                        else -> 0
                    }
                    if (focusGrid || restoreId != null || restoreScrollPos >= 0) {
                        rvStalker.scrollToPosition(targetPos)
                        consumeDrillAnimation()
                        if (isDrillOpen) {
                            scheduleDeferredPosterPreload(expectedGen)
                        } else {
                            resetAndTriggerInitialPosterPreload()
                        }
                        rvStalker.post {
                            if (expectedGen == loadGeneration &&
                                !activity.isFinishing &&
                                !activity.isDestroyed &&
                                rvStalker.isAttachedToWindow
                            ) {
                                onBeforeTargetFocusRequest?.invoke()
                                rvStalker.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                                    ?: rvStalker.requestFocus()
                            }
                            onContentFocusReady?.invoke()
                        }
                    } else {
                        consumeDrillAnimation()
                        if (isDrillOpen) {
                            scheduleDeferredPosterPreload(expectedGen)
                        } else {
                            resetAndTriggerInitialPosterPreload()
                        }
                        onContentFocusReady?.invoke()
                    }
                } else {
                    consumeDrillAnimation()
                    resetAndTriggerInitialPosterPreload()
                    onContentFocusReady?.invoke()
                }
            }
        }
    }

    fun refreshVisibleCachedCategoryLogos() {
        val favCatId = showingCachedFavCategoryId ?: return
        cachedStalkerFavItems.remove(favCatId)
        if (level != 3 || rvStalker.visibility != View.VISIBLE) return
        displayCachedFavoriteCategory(favCatId, focusGrid = false)
    }

    private fun cacheStalkerFavoriteCategoryInBackground(
        favKey: String,
        portal: StalkerPortal,
        category: StalkerCategory
    ) {
        categoryCacheJobs[favKey]?.cancel()
        categoryCacheJobs[favKey] = activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val origin = StalkerPortalClient.extractPortalOrigin(portal.endpointUrl ?: portal.portalUrl)
                val collected = ArrayList<StalkerMediaItem>(128)
                val seenKeys = HashSet<String>()
                var currentPortal = portal
                var page = 1
                val maxPages = 10
                val maxItems = 1000

                while (page <= maxPages && collected.size < maxItems) {
                    val cacheKey = "list_v2:${portal.id}:${category.mediaType.apiType}:${category.id}:::p$page"
                    var rawJson = db.playlistCache.getStalkerCache(cacheKey)
                    if (rawJson == null) {
                        val (updated, fetched) = stalkerClient.fetchOrderedListRaw(
                            portal = currentPortal,
                            mediaType = category.mediaType,
                            categoryId = category.id,
                            page = page
                        ) { hs ->
                            db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                        }
                        currentPortal = updated
                        rawJson = fetched
                        val quickCheck = StalkerPortalClient.parseOrderedListJson(
                            jsonText = fetched,
                            portalId = portal.id,
                            portalOrigin = origin,
                            mediaType = category.mediaType,
                            categoryId = category.id,
                            requestedPage = page
                        )
                        if (quickCheck.items.isNotEmpty()) {
                            db.playlistCache.putStalkerCache(cacheKey, portal.id, fetched)
                        }
                    }
                    val parsed = StalkerPortalClient.parseOrderedListJson(
                        jsonText = rawJson,
                        portalId = portal.id,
                        portalOrigin = origin,
                        mediaType = category.mediaType,
                        categoryId = category.id,
                        requestedPage = page
                    )
                    var pageItems = parsed.items
                    if (category.mediaType == StalkerMediaType.ITV &&
                        !category.isAllCategory &&
                        !StalkerPortalClient.isAllCategoryId(category.id) &&
                        page == 1 &&
                        pageItems.any { it.categoryId == category.id }
                    ) {
                        pageItems = pageItems.filter { it.categoryId == category.id }
                    }
                    if (pageItems.isEmpty()) break
                    var addedInPage = 0
                    for (item in pageItems) {
                        if (collected.size >= maxItems) break
                        val key = "${item.kind.name}:${item.id}:${item.seriesNumber}"
                        if (seenKeys.add(key)) {
                            collected.add(item)
                            addedInPage++
                        }
                    }
                    if (!parsed.hasMore || addedInPage == 0) break
                    page++
                }

                if (collected.isNotEmpty()) {
                    db.saveCachedFavoriteCategoryStalkerItems(favKey, currentPortal, collected)
                    launch(Dispatchers.Main) {
                        cachedStalkerFavItems.remove(favKey)
                    }
                    val loader = TvImageLoader.get(activity)
                    val headers = StalkerPortalClient.buildImageHeaders(currentPortal)
                    val sem = Semaphore(4)
                    collected.mapNotNull { it.logoUrl?.trim()?.takeIf { u -> u.isNotEmpty() } }
                        .distinct()
                        .map { logoUrl ->
                            async {
                                sem.withPermit {
                                    runCatching {
                                        loader.cacheFavoriteLogoPermanently(activity, logoUrl, headers)
                                    }
                                }
                            }
                        }
                        .awaitAll()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Best-effort offline cache
            }
        }
    }

    private fun toggleCategoryFavorite(category: StalkerCategory, position: Int) {
        val portal = activePortal ?: return
        val favKey = db.buildStalkerFavoriteId(portal.id, category.mediaType, StalkerItemKind.CATEGORY, category.id)
        if (!inFlightFavKeys.add(favKey)) return

        activity.lifecycleScope.launch {
            try {
                val (result, oldLogos) = withContext(Dispatchers.IO) {
                    val cachedLogosBefore = db.getCachedCategoryLogoUrls(favKey)
                    val toggleRes = db.toggleStalkerFavorite(
                        portal = portal,
                        mediaType = category.mediaType,
                        itemKind = StalkerItemKind.CATEGORY,
                        itemId = category.id,
                        categoryId = category.id,
                        parentId = "",
                        name = category.title,
                        cmd = "",
                        parentCmd = "",
                        seriesNumber = 0,
                        logoUrl = null
                    )
                    val cachedSet = portalFavoriteIdsCache.getOrPut(portal.id) { HashSet() }
                    if (toggleRes.isFavorite) cachedSet.add(favKey) else cachedSet.remove(favKey)
                    toggleRes to cachedLogosBefore
                }
                adapter.updateCategoryFavorite(position, result.isFavorite, categoryId = category.id)
                onFavoritesDirty()

                if (result.isFavorite) {
                    cacheStalkerFavoriteCategoryInBackground(favKey, portal, category)
                } else {
                    categoryCacheJobs.remove(favKey)?.cancel()
                    cachedStalkerFavItems.remove(favKey)
                    if (oldLogos.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            val loader = TvImageLoader.get(activity)
                            for (logo in oldLogos) {
                                if (!db.isLogoUrlStillReferencedInFavorites(logo)) {
                                    loader.evictLogo(logo, deletePermanent = true, context = activity)
                                }
                            }
                        }
                    }
                }

            } finally {
                inFlightFavKeys.remove(favKey)
            }
        }
    }

    fun cancelCategoryCacheJob(favKey: String) {
        categoryCacheJobs.remove(favKey)?.cancel()
    }

    suspend fun ensureCategoryMaterializedBeforeMutation(favId: String) {
        withContext(Dispatchers.IO) {
            if (db.hasCachedFavoriteCategoryItems(favId) || db.isFavoriteCategoryMaterialized(favId)) {
                return@withContext
            }
            val stkCat = db.getStalkerFavorites().firstOrNull {
                it.id == favId && it.itemKind == StalkerItemKind.CATEGORY
            } ?: return@withContext
            val portal = db.getStalkerPortalById(stkCat.portalId) ?: return@withContext
            val origin = StalkerPortalClient.extractPortalOrigin(portal.endpointUrl ?: portal.portalUrl)
            val collected = ArrayList<StalkerMediaItem>(128)
            val seenKeys = HashSet<String>()
            var currentPortal = portal
            var page = 1
            val maxPages = 10
            val maxItems = 1000
            val isAllCat = StalkerPortalClient.isAllCategoryId(stkCat.categoryId)

            while (page <= maxPages && collected.size < maxItems) {
                val cacheKey = "list_v2:${portal.id}:${stkCat.mediaType.apiType}:${stkCat.categoryId}:::p$page"
                var rawJson = db.playlistCache.getStalkerCache(cacheKey)
                if (rawJson == null) {
                    val (updated, fetched) = stalkerClient.fetchOrderedListRaw(
                        portal = currentPortal,
                        mediaType = stkCat.mediaType,
                        categoryId = stkCat.categoryId,
                        page = page
                    ) { hs ->
                        db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                    }
                    currentPortal = updated
                    rawJson = fetched
                    val quickCheck = StalkerPortalClient.parseOrderedListJson(
                        jsonText = fetched,
                        portalId = portal.id,
                        portalOrigin = origin,
                        mediaType = stkCat.mediaType,
                        categoryId = stkCat.categoryId,
                        requestedPage = page
                    )
                    if (quickCheck.items.isNotEmpty()) {
                        db.playlistCache.putStalkerCache(cacheKey, portal.id, fetched)
                    }
                }
                val parsed = StalkerPortalClient.parseOrderedListJson(
                    jsonText = rawJson,
                    portalId = portal.id,
                    portalOrigin = origin,
                    mediaType = stkCat.mediaType,
                    categoryId = stkCat.categoryId,
                    requestedPage = page
                )
                var pageItems = parsed.items
                if (stkCat.mediaType == StalkerMediaType.ITV &&
                    !isAllCat &&
                    page == 1 &&
                    pageItems.any { it.categoryId == stkCat.categoryId }
                ) {
                    pageItems = pageItems.filter { it.categoryId == stkCat.categoryId }
                }
                if (pageItems.isEmpty()) break
                var addedInPage = 0
                for (item in pageItems) {
                    if (collected.size >= maxItems) break
                    val key = "${item.kind.name}:${item.id}:${item.seriesNumber}"
                    if (seenKeys.add(key)) {
                        collected.add(item)
                        addedInPage++
                    }
                }
                if (!parsed.hasMore || addedInPage == 0) break
                page++
            }
            if (collected.isNotEmpty()) {
                db.saveCachedFavoriteCategoryStalkerItems(favId, currentPortal, collected, overwriteExisting = false)
            }
        }
    }

    private fun toggleMediaFavorite(item: StalkerMediaItem, position: Int) {
        val cachedFavId = showingCachedFavCategoryId
        if (cachedFavId != null) {
            showCachedStalkerCategoryChannelOptionsMenu(cachedFavId, item, position)
            return
        }
        val portal = activePortal ?: return
        activity.lifecycleScope.launch {
            val isFavNow = withContext(Dispatchers.IO) {
                db.isStalkerFavorite(portal.id, item.mediaType, item.kind, item.id)
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val canCopyLink = item.kind == StalkerItemKind.CHANNEL ||
                item.kind == StalkerItemKind.MOVIE ||
                item.kind == StalkerItemKind.EPISODE
            com.example.ui.FavoriteMenuDialogs.showAddToFavoriteMenu(
                activity = activity,
                itemTitle = item.name,
                itemSubtitle = "",
                isAlreadyFavorite = isFavNow,
                onToggleDirectFavorite = {
                    performToggleMediaFavorite(portal, item, position)
                },
                onAddToFavoriteCategory = {
                    showChooseFavoriteCategoryForStalkerItem(portal, item)
                },
                onCopyLink = if (!canCopyLink) null else {
                    {
                        copyStalkerItemLink(portal, item)
                    }
                }
            )
        }
    }

    private fun copyStalkerItemLink(portalOverride: StalkerPortal?, item: StalkerMediaItem) {
        if (item.portalId.startsWith(ZenDatabaseHelper.ENC_M3U_PORTAL_PREFIX)) {
            com.example.ui.FavoriteMenuDialogs.copyLinkToClipboard(activity, item.cmd)
            return
        }
        val customDirectUrl = ZenDatabaseHelper.decodeCustomStreamUrl(item.cmd)
        if (customDirectUrl != null) {
            com.example.ui.FavoriteMenuDialogs.copyLinkToClipboard(activity, customDirectUrl)
            return
        }
        val portal = portalOverride ?: activePortal ?: db.getStalkerPortalById(item.portalId)
        activity.lifecycleScope.launch {
            val resolvedUrl = withContext(Dispatchers.IO) {
                val p = portal ?: db.getStalkerPortalById(item.portalId)
                if (p != null) {
                    val (updatedPortal, url) = stalkerClient.resolvePlaybackUrl(
                        portal = p,
                        item = item,
                        preferLiveM3u8 = false
                    ) { hs ->
                        db.updateStalkerPortalSession(p.id, hs.endpointUrl, hs.token, hs.stbModel)
                    }
                    if (activePortal?.id == updatedPortal.id) {
                        activePortal = updatedPortal
                    }
                    if (!url.isNullOrBlank()) url else StalkerPortalClient.cleanCommandPrefix(item.cmd)
                } else {
                    StalkerPortalClient.cleanCommandPrefix(item.cmd)
                }
            }
            if (!activity.isFinishing && !activity.isDestroyed) {
                com.example.ui.FavoriteMenuDialogs.copyLinkToClipboard(activity, resolvedUrl)
            }
        }
    }

    private fun performToggleMediaFavorite(
        portal: StalkerPortal,
        item: StalkerMediaItem,
        position: Int
    ) {
        val favKey = db.buildStalkerFavoriteId(portal.id, item.mediaType, item.kind, item.id)
        if (!inFlightFavKeys.add(favKey)) return

        activity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val toggleRes = db.toggleStalkerFavorite(
                        portal = portal,
                        mediaType = item.mediaType,
                        itemKind = item.kind,
                        itemId = item.id,
                        categoryId = item.categoryId,
                        parentId = item.movieId,
                        name = item.name,
                        cmd = item.cmd,
                        parentCmd = item.parentCmd,
                        seriesNumber = item.seriesNumber,
                        logoUrl = item.logoUrl
                    )
                    val cachedSet = portalFavoriteIdsCache.getOrPut(portal.id) { HashSet() }
                    if (toggleRes.isFavorite) cachedSet.add(favKey) else cachedSet.remove(favKey)
                    toggleRes
                }
                item.isFavorite = result.isFavorite
                activeFastCatalog?.updateFavorite(item.id, result.isFavorite)
                adapter.updateMediaFavorite(position, item.id, result.isFavorite)
                onFavoritesDirty()

                val loader = TvImageLoader.get(activity)
                if (result.isFavorite) {
                    loader.cacheFavoriteLogo(activity, result.logoUrl)
                    val imgHeaders = StalkerPortalClient.buildImageHeaders(portal)
                    activity.lifecycleScope.launch(Dispatchers.IO) {
                        loader.cacheFavoriteLogoPermanently(activity, result.logoUrl, imgHeaders)
                    }
                } else {
                    withContext(Dispatchers.IO) {
                        val logo = result.logoUrl
                        if (!logo.isNullOrBlank() && !db.isLogoUrlStillReferencedInFavorites(logo)) {
                            loader.evictLogo(logo, deletePermanent = true, context = activity)
                        }
                    }
                }
            } finally {
                inFlightFavKeys.remove(favKey)
            }
        }
    }

    private fun showChooseFavoriteCategoryForStalkerItem(
        portal: StalkerPortal,
        item: StalkerMediaItem
    ) {
        activity.lifecycleScope.launch {
            val destinations = withContext(Dispatchers.IO) {
                db.getFavoriteCategoryDestinations("", activity.getString(R.string.category_all))
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            com.example.ui.FavoriteMenuDialogs.showChooseFavoriteCategoryDialog(
                activity = activity,
                channelName = item.name,
                destinations = destinations
            ) { dest ->
                activity.lifecycleScope.launch {
                    if (dest.sourceType == "STALKER") {
                        cancelCategoryCacheJob(dest.favCategoryId)
                        ensureCategoryMaterializedBeforeMutation(dest.favCategoryId)
                    }
                    val addRes = withContext(Dispatchers.IO) {
                        db.addStalkerItemToFavoriteCategory(dest.favCategoryId, portal, item)
                    }
                    if (addRes.alreadyExists) {
                        com.example.ui.util.ZenToast.show(
                            activity,
                            activity.getString(R.string.fav_already_in_category_toast, dest.title),
                            com.example.ui.util.ZenToast.LENGTH_SHORT
                        )
                        return@launch
                    }
                    if (addRes.added) {
                        invalidateMemoryCaches(favCatId = dest.favCategoryId)
                        onFavoritesDirty()
                        com.example.ui.util.ZenToast.show(
                            activity,
                            activity.getString(R.string.fav_added_to_category_toast, dest.title),
                            com.example.ui.util.ZenToast.LENGTH_SHORT
                        )
                        val loader = TvImageLoader.get(activity)
                        val headers = StalkerPortalClient.buildImageHeaders(portal)
                        loader.cacheFavoriteLogo(activity, addRes.logoUrl)
                        activity.lifecycleScope.launch(Dispatchers.IO) {
                            loader.cacheFavoriteLogoPermanently(activity, addRes.logoUrl, headers)
                        }
                    }
                }
            }
        }
    }

    private fun showCachedStalkerCategoryChannelOptionsMenu(
        favCatId: String,
        item: StalkerMediaItem,
        position: Int
    ) {
        val portalSnapshot = activePortal
        activity.lifecycleScope.launch {
            val destinations = withContext(Dispatchers.IO) {
                if (!db.isFavoriteCategoryMaterialized(favCatId) && loadedItems.isNotEmpty() && portalSnapshot != null) {
                    db.saveCachedFavoriteCategoryStalkerItems(
                        favCategoryId = favCatId,
                        portal = portalSnapshot,
                        items = loadedItems.toList(),
                        overwriteExisting = false
                    )
                }
                db.getFavoriteCategoryDestinations(favCatId, activity.getString(R.string.category_all))
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val itemKey = item.id
            com.example.ui.FavoriteMenuDialogs.showOptionsMenu(
                activity = activity,
                title = item.name,
                subtitle = "",
                isCategory = false,
                onChangeImage = {
                    com.example.ui.FavoriteMenuDialogs.showChangeImageDialog(
                        activity = activity,
                        channelName = item.name,
                        currentLogoUrl = item.logoUrl
                    ) { newUrl ->
                        val oldUrl = item.logoUrl
                        activity.lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                db.updateCachedFavoriteCategoryItemLogo(favCatId, itemKey, newUrl)
                                val loader = TvImageLoader.get(activity)
                                if (!oldUrl.isNullOrBlank() && oldUrl != newUrl && !db.isLogoUrlStillReferencedInFavorites(oldUrl)) {
                                    loader.evictLogo(oldUrl, deletePermanent = true, context = activity)
                                }
                                loader.evictLogo(newUrl, deletePermanent = false, context = activity)
                                val hdrs = if (!item.portalId.startsWith(ZenDatabaseHelper.ENC_M3U_PORTAL_PREFIX)) {
                                    (portalSnapshot ?: db.getStalkerPortalById(item.portalId))
                                        ?.let { StalkerPortalClient.buildImageHeaders(it) } ?: emptyMap()
                                } else {
                                    emptyMap()
                                }
                                loader.cacheFavoriteLogoPermanently(activity, newUrl, hdrs)
                            }
                            invalidateMemoryCaches(favCatId = favCatId)
                            onFavoritesDirty()
                            displayCachedFavoriteCategory(
                                favCatId = favCatId,
                                focusGrid = true,
                                restoreId = item.id,
                                restoreScrollPos = position
                            )
                        }
                    }
                },
                onRename = {
                    com.example.ui.FavoriteMenuDialogs.showRenameDialog(
                        activity = activity,
                        dialogTitle = activity.getString(R.string.fav_opt_rename_channel),
                        inputLabel = "Channel Name",
                        currentName = item.name
                    ) { newName ->
                        activity.lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                db.renameCachedFavoriteCategoryItem(favCatId, itemKey, newName)
                            }
                            invalidateMemoryCaches(favCatId = favCatId)
                            onFavoritesDirty()
                            displayCachedFavoriteCategory(
                                favCatId = favCatId,
                                focusGrid = true,
                                restoreId = item.id,
                                restoreScrollPos = position
                            )
                        }
                    }
                },
                onCopyLink = if (item.kind == StalkerItemKind.CHANNEL || item.kind == StalkerItemKind.MOVIE || item.kind == StalkerItemKind.EPISODE) {
                    {
                        copyStalkerItemLink(portalSnapshot, item)
                    }
                } else {
                    null
                },
                onChangeUrl = if (item.kind == StalkerItemKind.CHANNEL || item.kind == StalkerItemKind.MOVIE || item.kind == StalkerItemKind.EPISODE) {
                    {
                        com.example.ui.FavoriteMenuDialogs.showChangeStreamUrlDialog(
                            activity = activity,
                            channelName = item.name,
                            currentStreamUrl = item.cmd
                        ) { newUrl ->
                            activity.lifecycleScope.launch {
                                val updated = withContext(Dispatchers.IO) {
                                    db.updateCachedFavoriteCategoryItemStreamUrl(favCatId, itemKey, newUrl)
                                }
                                if (updated) {
                                    invalidateMemoryCaches(favCatId = favCatId)
                                    onFavoritesDirty()
                                    com.example.ui.util.ZenToast.show(
                                        activity,
                                        R.string.fav_url_updated_toast,
                                        com.example.ui.util.ZenToast.LENGTH_SHORT
                                    )
                                    displayCachedFavoriteCategory(
                                        favCatId = favCatId,
                                        focusGrid = true,
                                        restoreId = item.id,
                                        restoreScrollPos = position
                                    )
                                }
                            }
                        }
                    }
                } else {
                    null
                },
                onMove = {
                    com.example.ui.FavoriteMenuDialogs.showMoveToCategoryDialog(
                        activity = activity,
                        channelName = item.name,
                        destinations = destinations,
                        onMoveOut = {
                            activity.lifecycleScope.launch {
                                val moved = withContext(Dispatchers.IO) {
                                    db.moveCachedFavoriteCategoryItemOutToFavorites(favCatId, itemKey)
                                }
                                if (moved) {
                                    invalidateMemoryCaches(favCatId = favCatId)
                                    onFavoritesDirty()
                                    com.example.ui.util.ZenToast.show(
                                        activity,
                                        R.string.fav_moved_out_toast,
                                        com.example.ui.util.ZenToast.LENGTH_SHORT
                                    )
                                    displayCachedFavoriteCategory(
                                        favCatId = favCatId,
                                        focusGrid = true,
                                        restoreScrollPos = position
                                    )
                                }
                            }
                        }
                    ) { target ->
                        activity.lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                db.moveCachedFavoriteCategoryItem(favCatId, target.favCategoryId, itemKey)
                            }
                            invalidateMemoryCaches(favCatId = favCatId)
                            invalidateMemoryCaches(favCatId = target.favCategoryId)
                            onFavoritesDirty()
                            displayCachedFavoriteCategory(
                                favCatId = favCatId,
                                focusGrid = true,
                                restoreScrollPos = position
                            )
                        }
                    }
                },
                removeLabelRes = R.string.fav_opt_remove_from_category,
                onRemove = {
                    activity.lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            val oldLogo = db.removeCachedFavoriteCategoryItem(favCatId, itemKey)
                            if (!oldLogo.isNullOrBlank() && !db.isLogoUrlStillReferencedInFavorites(oldLogo)) {
                                TvImageLoader.get(activity)
                                    .evictLogo(oldLogo, deletePermanent = true, context = activity)
                            }
                        }
                        invalidateMemoryCaches(favCatId = favCatId)
                        onFavoritesDirty()
                        displayCachedFavoriteCategory(
                            favCatId = favCatId,
                            focusGrid = true,
                            restoreScrollPos = position
                        )
                    }
                }
            )
        }
    }

    fun deletePortalPublic(portal: StalkerPortal, onFinished: (() -> Unit)? = null) =
        deletePortal(portal, notifyReload = (onFinished == null), onFinished = onFinished)

    fun showRenamePortalDialogPublic(portal: StalkerPortal) = showRenamePortalDialog(portal)

    fun showPortalOptionsMenuPublic(
        portal: StalkerPortal,
        onDeleteOverride: (() -> Unit)? = null
    ) = showPortalOptionsMenu(portal, onDeleteOverride)

    private fun showPortalOptionsMenu(
        portal: StalkerPortal,
        onDeleteOverride: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val latestPortal = cachedPortalsById[portal.id] ?: portal
        val dialog = com.example.ui.dialog.SourceMenuDialogs.showStalkerPortalOptionsMenu(
            activity = activity,
            portal = latestPortal,
            onRename = { showRenamePortalDialog(latestPortal) },
            onChangeUrl = {
                com.example.ui.dialog.SourceMenuDialogs.showChangePortalUrlDialog(
                    activity = activity,
                    portal = latestPortal
                ) { newUrl ->
                    updatePortalUrl(latestPortal, newUrl)
                }
            },
            onChangeMac = {
                com.example.ui.dialog.SourceMenuDialogs.showChangePortalMacDialog(
                    activity = activity,
                    portal = latestPortal
                ) { newMac ->
                    updatePortalMac(latestPortal, newMac)
                }
            },
            onDelete = {
                if (onDeleteOverride != null) {
                    onDeleteOverride()
                } else {
                    deletePortal(latestPortal)
                }
            }
        )
        // Fetch & cache expiration date in background and update the open dialog immediately
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val exp = stalkerClient.fetchPortalExpirationDate(latestPortal) { hs ->
                db.updateStalkerPortalSession(latestPortal.id, hs.endpointUrl, hs.token, hs.stbModel, hs.expirationDate)
            } ?: return@launch
            if (exp == latestPortal.expirationDate) return@launch
            db.updateStalkerPortalExpiration(latestPortal.id, exp)
            val refreshed = (cachedPortalsById[latestPortal.id] ?: latestPortal).copy(expirationDate = exp)
            withContext(Dispatchers.Main) {
                cachedPortalsById[refreshed.id] = refreshed
                cachedPortals = null
                if (activePortal?.id == refreshed.id) activePortal = refreshed
                if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                    com.example.ui.dialog.SourceMenuDialogs.updatePortalOptionsSubtitle(dialog, refreshed)
                }
            }
        }
    }

    private fun updatePortalUrl(portal: StalkerPortal, newUrl: String) {
        activity.lifecycleScope.launch {
            val updated = withContext(Dispatchers.IO) {
                db.updateStalkerPortalUrl(portal.id, newUrl)
            }
            if (!updated) return@launch
            invalidateMemoryCaches(portalId = portal.id)
            if (activePortal?.id == portal.id) {
                activePortal = withContext(Dispatchers.IO) { db.getStalkerPortalById(portal.id) }
            }
            onFavoritesDirty()
            com.example.ui.util.ZenToast.show(
                activity,
                R.string.portal_url_updated_toast,
                com.example.ui.util.ZenToast.LENGTH_SHORT
            )
            if (unifiedHomeMode) {
                onPortalsChanged?.invoke(portal.id)
            } else {
                loadPortals(focusGrid = true, restorePortalId = portal.id)
            }
        }
    }

    private fun updatePortalMac(portal: StalkerPortal, newMac: String) {
        activity.lifecycleScope.launch {
            val updated = withContext(Dispatchers.IO) {
                db.updateStalkerPortalMac(portal.id, newMac)
            }
            if (!updated) return@launch
            invalidateMemoryCaches(portalId = portal.id)
            if (activePortal?.id == portal.id) {
                activePortal = withContext(Dispatchers.IO) { db.getStalkerPortalById(portal.id) }
            }
            onFavoritesDirty()
            com.example.ui.util.ZenToast.show(
                activity,
                R.string.portal_mac_updated_toast,
                com.example.ui.util.ZenToast.LENGTH_SHORT
            )
            if (unifiedHomeMode) {
                onPortalsChanged?.invoke(portal.id)
            } else {
                loadPortals(focusGrid = true, restorePortalId = portal.id)
            }
        }
    }

    private fun deletePortal(
        portal: StalkerPortal,
        notifyReload: Boolean = true,
        onFinished: (() -> Unit)? = null
    ) {
        activity.lifecycleScope.launch {
            try {
                val removedLogos = withContext(Dispatchers.IO) {
                    db.deleteStalkerPortal(portal.id)
                }
                invalidateMemoryCaches(portalId = portal.id)
                withContext(Dispatchers.IO) {
                    val loader = TvImageLoader.get(activity)
                    for (logo in removedLogos) {
                        if (!db.isLogoUrlStillReferencedInFavorites(logo)) {
                            loader.evictLogo(logo, deletePermanent = true, context = activity)
                        }
                    }
                }
                onFavoritesDirty()
                if (notifyReload) {
                    if (unifiedHomeMode) {
                        onPortalsChanged?.invoke(null)
                    } else {
                        loadPortals(focusGrid = true)
                    }
                }
            } finally {
                onFinished?.invoke()
            }
        }
    }

    private fun showRenamePortalDialog(portal: StalkerPortal) {
        if (activity.isFinishing || activity.isDestroyed) return
        com.example.ui.FavoriteMenuDialogs.showRenameDialog(
            activity = activity,
            dialogTitle = activity.getString(R.string.portal_rename_dialog_title),
            inputLabel = activity.getString(R.string.portal_rename_input_label),
            currentName = portal.name
        ) { newName ->
            activity.lifecycleScope.launch {
                val finalName = withContext(Dispatchers.IO) { db.renameStalkerPortal(portal.id, newName) }
                invalidateMemoryCaches(portalId = portal.id)
                onFavoritesDirty()
                if (unifiedHomeMode) {
                    onPortalsChanged?.invoke(portal.id)
                } else {
                    loadPortals(focusGrid = true, restorePortalId = portal.id)
                }
                if (finalName.isNotBlank() && finalName != newName.trim()) {
                    com.example.ui.util.ZenToast.show(
                        activity,
                        com.example.ui.util.ArabicTypography.formatLatin(
                            activity,
                            R.string.source_renamed_unique_toast,
                            finalName
                        )
                    )
                }
            }
        }
    }

    fun handleBack(): Boolean {
        if (level == 0) return false
        resetSearchForNavigation()
        loadGeneration++
        fetchJob?.cancel()
        pageJob?.cancel()
        searchFilterJob?.cancel()
        cancelBackgroundCatalogIndexer()
        resetServerSearchState()
        playMediaJob?.cancel()
        playMediaJob = null
        hideProgressLoading()

        if (returnToFavoritesOnBack && ((level <= 3 && activeShow == null) || (level == 4 && activeCategory == null))) {
            returnToFavoritesOnBack = false
            catalogBackedActive = false
            catalogContextKey = ""
            showingCachedFavCategoryId = null
            adapter.showCachedChannelLogos = false
            adapter.hideFavoriteStars = false
            level = 0
            activePortal = null
            activeCategory = null
            activeShow = null
            activeSeason = null
            onBadgeUpdate(null)
            onReturnToFavorites()
            return true
        }

        when (level) {
            5 -> {
                level = 4
                val restoreId = activeSeason?.id ?: lastSeasonId
                val restorePos = lastSeasonPos
                activeSeason = null
                val show = activeShow
                prepareDrillTransition(forward = false)
                onTopBarUpdate()
                if (show != null) {
                    loadItemsPage(
                        page = 1,
                        append = false,
                        focusGrid = true,
                        movieIdOverride = show.movieId.ifBlank { show.id },
                        seasonIdOverride = "0",
                        restoreId = restoreId,
                        restoreScrollPos = restorePos
                    )
                }
            }
            4 -> {
                val restoreId = activeShow?.id ?: lastShowId
                val restorePos = lastShowPos
                activeShow = null
                activeSeason = null
                level = 3
                prepareDrillTransition(forward = false)
                onTopBarUpdate()
                val cachedFavId = showingCachedFavCategoryId
                adapter.hideFavoriteStars = cachedFavId != null || (activeCategory?.isFavorite == true)
                if (cachedFavId != null) {
                    displayCachedFavoriteCategory(
                        favCatId = cachedFavId,
                        focusGrid = true,
                        restoreId = restoreId,
                        restoreScrollPos = restorePos
                    )
                } else {
                    openLevel3Catalog(
                        focusGrid = true,
                        restoreId = restoreId,
                        restoreScrollPos = restorePos
                    )
                }
            }
            3 -> {
                showingCachedFavCategoryId = null
                adapter.showCachedChannelLogos = false
                adapter.hideFavoriteStars = false
                val mediaType = activeMediaType
                val prevCatId = activeCategory?.id ?: lastCategoryId
                activeCategory = null
                openSection(
                    mediaType = mediaType,
                    restoreCategoryId = prevCatId,
                    restoreCategoryPos = lastCategoryPos
                )
            }
            2 -> {
                val portal = activePortal
                val prevSection = lastSectionType ?: activeMediaType
                if (portal != null) {
                    openPortal(portal, restoreSectionType = prevSection)
                } else {
                    loadPortals(
                        focusGrid = true,
                        restorePortalId = lastPortalId,
                        restorePortalPos = lastPortalPos
                    )
                }
            }
            1 -> {
                val exitId = activePortal?.id ?: lastPortalId
                if (unifiedHomeMode && onExitPortalToRoot != null) {
                    resetToRoot()
                    onExitPortalToRoot.invoke(exitId)
                } else {
                    loadPortals(
                        focusGrid = true,
                        restorePortalId = exitId,
                        restorePortalPos = lastPortalPos
                    )
                }
            }
        }
        onStateChanged?.invoke()
        return true
    }

    fun exportStateJson(): String {
        val obj = org.json.JSONObject()
        obj.put("level", level)
        obj.put("portalId", activePortal?.id ?: "")
        obj.put("mediaType", activeMediaType.name)
        obj.put("returnToFavoritesOnBack", returnToFavoritesOnBack)
        obj.put("showingCachedFavCategoryId", showingCachedFavCategoryId ?: "")
        obj.put("searchQuery", activeSearchQuery)
        obj.put("lastPortalPos", lastPortalPos)
        obj.put("lastPortalId", lastPortalId ?: "")
        obj.put("lastSectionType", lastSectionType?.name ?: "")
        obj.put("lastCategoryPos", lastCategoryPos)
        obj.put("lastCategoryId", lastCategoryId ?: "")
        obj.put("lastShowPos", lastShowPos)
        obj.put("lastShowId", lastShowId ?: "")
        obj.put("lastSeasonPos", lastSeasonPos)
        obj.put("lastSeasonId", lastSeasonId ?: "")

        val lm = rvStalker.layoutManager as? GridLayoutManager
        val focusedChild = rvStalker.focusedChild
        val focusedPos = if (focusedChild != null) rvStalker.getChildAdapterPosition(focusedChild) else RecyclerView.NO_POSITION
        val scrollPos = if (focusedPos >= 0) focusedPos else (lm?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION)
        obj.put("scrollPos", scrollPos)

        activeCategory?.let { cat ->
            obj.put(
                "category",
                org.json.JSONObject().apply {
                    put("id", cat.id)
                    put("title", cat.title)
                    put("alias", cat.alias)
                    put("censored", cat.censored)
                    put("mediaType", cat.mediaType.name)
                    put("isAllCategory", cat.isAllCategory)
                    put("isFavorite", cat.isFavorite)
                }
            )
        }
        activeShow?.let { obj.put("show", mediaItemToJson(it)) }
        activeSeason?.let { obj.put("season", mediaItemToJson(it)) }
        return obj.toString()
    }

    fun restoreStateFromJson(
        jsonText: String?,
        focusGrid: Boolean = true,
        fallbackPos: Int = RecyclerView.NO_POSITION,
        fallbackId: String? = null,
        forceFavoritesScope: Boolean = false
    ) {
        val fallbackExit: () -> Unit = {
            resetToRoot()
            if (forceFavoritesScope) {
                onReturnToFavorites()
            } else if (unifiedHomeMode && onExitPortalToRoot != null) {
                onExitPortalToRoot.invoke(null)
            } else {
                loadPortals(focusGrid = focusGrid)
            }
        }
        if (jsonText.isNullOrBlank()) {
            fallbackExit()
            return
        }
        val obj = runCatching { org.json.JSONObject(jsonText) }.getOrNull()
        if (obj == null) {
            fallbackExit()
            return
        }

        val targetLevel = obj.optInt("level", 0)
        val portalId = obj.optString("portalId", "")
        val returnFavRaw = obj.optBoolean("returnToFavoritesOnBack", false)
        val effectiveReturnFav = forceFavoritesScope || returnFavRaw
        val restoredCachedFavId = obj.optString("showingCachedFavCategoryId", "").takeIf { it.isNotBlank() }

        if (targetLevel <= 0 || portalId.isBlank() ||
            (effectiveReturnFav && targetLevel < 3) ||
            (effectiveReturnFav && targetLevel == 3 && restoredCachedFavId == null)
        ) {
            if (effectiveReturnFav) {
                resetToRoot()
                onReturnToFavorites()
            } else {
                fallbackExit()
            }
            return
        }

        lastPortalPos = obj.optInt("lastPortalPos", RecyclerView.NO_POSITION)
        lastPortalId = obj.optString("lastPortalId", "").takeIf { it.isNotBlank() } ?: portalId
        lastSectionType = obj.optString("lastSectionType", "").takeIf { it.isNotBlank() }?.let {
            runCatching { StalkerMediaType.valueOf(it) }.getOrNull()
        }
        lastCategoryPos = obj.optInt("lastCategoryPos", RecyclerView.NO_POSITION)
        lastCategoryId = obj.optString("lastCategoryId", "").takeIf { it.isNotBlank() }
        lastShowPos = obj.optInt("lastShowPos", RecyclerView.NO_POSITION)
        lastShowId = obj.optString("lastShowId", "").takeIf { it.isNotBlank() }
        lastSeasonPos = obj.optInt("lastSeasonPos", RecyclerView.NO_POSITION)
        lastSeasonId = obj.optString("lastSeasonId", "").takeIf { it.isNotBlank() }

        val mediaType = runCatching {
            StalkerMediaType.valueOf(obj.optString("mediaType", StalkerMediaType.ITV.name))
        }.getOrDefault(StalkerMediaType.ITV)
        val savedSearch = obj.optString("searchQuery", "")
        val savedScrollPos = obj.optInt("scrollPos", RecyclerView.NO_POSITION)
        val catObj = obj.optJSONObject("category")
        val restoredCategory = catObj?.let {
            val catMediaType = runCatching {
                StalkerMediaType.valueOf(it.optString("mediaType", mediaType.name))
            }.getOrDefault(mediaType)
            val rawId = it.optString("id", "*")
            val isAll = it.optBoolean("isAllCategory", false) || StalkerPortalClient.isAllCategoryId(rawId)
            val rawTitle = it.optString("title", getAllCategoryTitle(catMediaType))
            StalkerCategory(
                id = rawId,
                title = if (isAll) getAllCategoryTitle(catMediaType) else rawTitle,
                alias = it.optString("alias", ""),
                censored = it.optBoolean("censored", false),
                mediaType = catMediaType,
                isAllCategory = isAll,
                isFavorite = it.optBoolean("isFavorite", false)
            )
        }
        if (lastCategoryId == null && restoredCategory != null) {
            lastCategoryId = restoredCategory.id
        }
        val restoredShow = obj.optJSONObject("show")?.let { jsonToMediaItem(it) }
        val restoredSeason = obj.optJSONObject("season")?.let { jsonToMediaItem(it) }

        returnToFavoritesOnBack = effectiveReturnFav
        showingCachedFavCategoryId = restoredCachedFavId
        adapter.showCachedChannelLogos = restoredCachedFavId != null && mediaType == StalkerMediaType.ITV
        adapter.hideFavoriteStars = restoredCachedFavId != null || (restoredCategory?.isFavorite == true)

        val effectivePos = if (fallbackPos >= 0) fallbackPos else savedScrollPos
        val expectedGen = ++loadGeneration
        fetchJob?.cancel()
        pageJob?.cancel()

        activity.lifecycleScope.launch {
            val portal = cachedPortalsById[portalId] ?: withContext(Dispatchers.IO) {
                db.getStalkerPortals().also { list ->
                    cachedPortals = list
                    list.forEach { cachedPortalsById[it.id] = it }
                }.firstOrNull { it.id == portalId }
            }
            if (expectedGen != loadGeneration) return@launch
            if (portal == null) {
                if (effectiveReturnFav) {
                    resetToRoot()
                    onReturnToFavorites()
                } else {
                    fallbackExit()
                }
                return@launch
            }

            activePortal = portal
            activeMediaType = mediaType
            activeCategory = restoredCategory
            activeShow = restoredShow
            activeSeason = restoredSeason
            returnToFavoritesOnBack = effectiveReturnFav
            showingCachedFavCategoryId = restoredCachedFavId
            adapter.showCachedChannelLogos = restoredCachedFavId != null && mediaType == StalkerMediaType.ITV
            adapter.hideFavoriteStars = restoredCachedFavId != null || (restoredCategory?.isFavorite == true)
            activeSearchQuery = savedSearch
            updateAdapterImageHeaders(StalkerPortalClient.buildImageHeaders(portal))

            when (targetLevel) {
                1 -> if (effectiveReturnFav) {
                    resetToRoot()
                    onReturnToFavorites()
                } else {
                    openPortal(portal, restoreSectionType = lastSectionType, preserveSearch = true, animateOpen = false)
                }
                2 -> if (effectiveReturnFav) {
                    resetToRoot()
                    onReturnToFavorites()
                } else {
                    openSection(
                        mediaType = mediaType,
                        restoreCategoryId = lastCategoryId,
                        restoreCategoryPos = if (lastCategoryPos >= 0) lastCategoryPos else effectivePos,
                        preserveSearch = true,
                        animateOpen = false
                    )
                }
                3 -> {
                    level = 3
                    onTopBarUpdate()
                    if (restoredCachedFavId != null) {
                        displayCachedFavoriteCategory(
                            favCatId = restoredCachedFavId,
                            focusGrid = focusGrid,
                            restoreId = fallbackId,
                            restoreScrollPos = effectivePos
                        )
                    } else if (effectiveReturnFav) {
                        resetToRoot()
                        onReturnToFavorites()
                    } else {
                        openLevel3Catalog(
                            focusGrid = focusGrid,
                            restoreId = fallbackId,
                            restoreScrollPos = effectivePos
                        )
                    }
                }
                4 -> {
                    val show = restoredShow
                    if (show == null) {
                        level = 3
                        onTopBarUpdate()
                        loadItemsPage(page = 1, append = false, focusGrid = focusGrid)
                    } else if (show.seriesNumbers.isNotEmpty() && show.cmd.isNotBlank() && !show.cmd.equals("null", ignoreCase = true)) {
                        level = 4
                        loadedItems.clear()
                        loadedItemKeys.clear()
                        val episodes = StalkerPortalClient.expandSeriesEpisodesFromNumbers(show, show.seriesNumbers)
                        unfilteredContainerItems.clear()
                        unfilteredContainerItems.addAll(episodes)
                        unfilteredContainerHasMore = false
                        unfilteredContainerTotalItems = episodes.size
                        unfilteredContainerContextKey = buildContainerContextKey()
                        val visibleEpisodes = SearchMatcher.filterAndRank(episodes, savedSearch) { it.name }
                        loadedItems.addAll(visibleEpisodes)
                        hasMore = false
                        loadingMore = false
                        onBadgeUpdate(null)
                        onTopBarUpdate()
                        layoutEmpty.visibility = if (visibleEpisodes.isEmpty()) View.VISIBLE else View.GONE
                        rvStalker.visibility = if (visibleEpisodes.isEmpty()) View.GONE else View.VISIBLE
                        adapter.submitList(visibleEpisodes.map { StalkerListItem.MediaRow(it) }) {
                            restoreFocus(effectivePos, fallbackId)
                        }
                    } else {
                        level = 4
                        onTopBarUpdate()
                        loadItemsPage(
                            page = 1,
                            append = false,
                            focusGrid = focusGrid,
                            movieIdOverride = show.movieId.ifBlank { show.id },
                            seasonIdOverride = if (show.kind == StalkerItemKind.FOLDER) show.seasonId.ifBlank { show.id } else "0",
                            restoreId = fallbackId,
                            restoreScrollPos = effectivePos
                        )
                    }
                }
                else -> {
                    val season = restoredSeason
                    val show = restoredShow
                    if (season == null) {
                        level = 3
                        onTopBarUpdate()
                        loadItemsPage(page = 1, append = false, focusGrid = focusGrid)
                    } else if (season.seriesNumbers.isNotEmpty() && season.cmd.isNotBlank() && !season.cmd.equals("null", ignoreCase = true)) {
                        level = 5
                        loadedItems.clear()
                        loadedItemKeys.clear()
                        val episodes = StalkerPortalClient.expandSeriesEpisodesFromNumbers(season, season.seriesNumbers)
                        loadedItems.addAll(episodes)
                        hasMore = false
                        loadingMore = false
                        onBadgeUpdate(null)
                        onTopBarUpdate()
                        layoutEmpty.visibility = View.GONE
                        rvStalker.visibility = View.VISIBLE
                        adapter.submitList(episodes.map { StalkerListItem.MediaRow(it) }) {
                            restoreFocus(effectivePos, fallbackId)
                        }
                    } else {
                        level = 5
                        onTopBarUpdate()
                        loadItemsPage(
                            page = 1,
                            append = false,
                            focusGrid = focusGrid,
                            movieIdOverride = season.movieId.ifBlank { show?.movieId ?: show?.id ?: "" },
                            seasonIdOverride = season.seasonId.ifBlank { season.id },
                            restoreId = fallbackId,
                            restoreScrollPos = effectivePos
                        )
                    }
                }
            }
        }
    }

    private fun mediaItemToJson(item: StalkerMediaItem): org.json.JSONObject {
        return org.json.JSONObject().apply {
            put("id", item.id)
            put("portalId", item.portalId)
            put("mediaType", item.mediaType.name)
            put("kind", item.kind.name)
            put("name", item.name)
            put("cmd", item.cmd)
            put("parentCmd", item.parentCmd)
            put("logoUrl", item.logoUrl ?: "")
            put("categoryId", item.categoryId)
            put("year", item.year)
            put("rating", item.rating)
            put("description", item.description)
            put("movieId", item.movieId)
            put("seasonId", item.seasonId)
            put("seriesNumber", item.seriesNumber)
            put("hasFiles", item.hasFiles)
            put("streamId", item.streamId)
            put("containerExtension", item.containerExtension)
            put("isFavorite", item.isFavorite)
            val arr = org.json.JSONArray()
            item.seriesNumbers.forEach { arr.put(it) }
            put("seriesNumbers", arr)
        }
    }

    private fun jsonToMediaItem(obj: org.json.JSONObject): StalkerMediaItem {
        val nums = ArrayList<Int>()
        val arr = obj.optJSONArray("seriesNumbers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                nums.add(arr.optInt(i))
            }
        }
        return StalkerMediaItem(
            id = obj.optString("id", ""),
            portalId = obj.optString("portalId", ""),
            mediaType = runCatching {
                StalkerMediaType.valueOf(obj.optString("mediaType", StalkerMediaType.VOD.name))
            }.getOrDefault(StalkerMediaType.VOD),
            kind = runCatching {
                StalkerItemKind.valueOf(obj.optString("kind", StalkerItemKind.SHOW.name))
            }.getOrDefault(StalkerItemKind.SHOW),
            name = obj.optString("name", ""),
            cmd = obj.optString("cmd", ""),
            parentCmd = obj.optString("parentCmd", ""),
            logoUrl = obj.optString("logoUrl", "").takeIf { it.isNotBlank() },
            categoryId = obj.optString("categoryId", ""),
            year = obj.optString("year", ""),
            rating = obj.optString("rating", ""),
            description = obj.optString("description", ""),
            movieId = obj.optString("movieId", ""),
            seasonId = obj.optString("seasonId", ""),
            seriesNumbers = nums,
            seriesNumber = obj.optInt("seriesNumber", 0),
            hasFiles = obj.optBoolean("hasFiles", false),
            streamId = obj.optString("streamId", ""),
            containerExtension = obj.optString("containerExtension", ""),
            isFavorite = obj.optBoolean("isFavorite", false)
        )
    }

    fun findAttachedTargetView(fallbackPos: Int, itemId: String?): View? {
        if (!rvStalker.isAttachedToWindow) return null
        val pos = if (itemId != null) {
            val found = adapter.findPositionByItemId(itemId)
            if (found != RecyclerView.NO_POSITION) found else fallbackPos
        } else {
            fallbackPos
        }
        return if (pos in 0 until adapter.itemCount) {
            rvStalker.findViewHolderForAdapterPosition(pos)?.itemView
        } else {
            null
        }
    }

    fun restoreFocus(fallbackPos: Int, itemId: String?) {
        val resolveTargetPos: () -> Int = {
            val candidate = if (itemId != null) {
                val found = adapter.findPositionByItemId(itemId)
                if (found != RecyclerView.NO_POSITION) found else fallbackPos
            } else {
                fallbackPos
            }
            if (candidate in 0 until adapter.itemCount) candidate else RecyclerView.NO_POSITION
        }

        val initialPos = resolveTargetPos()
        if (initialPos == RecyclerView.NO_POSITION && fallbackPos < 0 && itemId == null) {
            onContentFocusReady?.invoke()
            return
        }
        if (initialPos != RecyclerView.NO_POSITION && rvStalker.isAttachedToWindow) {
            val existingView = rvStalker.findViewHolderForAdapterPosition(initialPos)?.itemView
            if (existingView != null && existingView.isFocusable) {
                onBeforeTargetFocusRequest?.invoke()
                if (existingView.hasFocus() || existingView.requestFocus()) {
                    rvStalker.post {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            onContentFocusReady?.invoke()
                        }
                    }
                    return
                }
            }
            rvStalker.scrollToPosition(initialPos)
        }

        val tryFocusAndUnlock: (Boolean) -> Boolean = { allowFallback ->
            if (activity.isFinishing || activity.isDestroyed || !rvStalker.isAttachedToWindow) {
                onContentFocusReady?.invoke()
                true
            } else {
                val pos = resolveTargetPos()
                val targetView = if (pos != RecyclerView.NO_POSITION) {
                    rvStalker.findViewHolderForAdapterPosition(pos)?.itemView
                } else {
                    null
                }
                if (targetView != null && targetView.isFocusable) {
                    onBeforeTargetFocusRequest?.invoke()
                    val touchModeCannotFocus = targetView.isInTouchMode && !targetView.isFocusableInTouchMode
                    val focused = if (touchModeCannotFocus) true else (targetView.hasFocus() || targetView.requestFocus())
                    if (focused || allowFallback) {
                        if (!focused) rvStalker.requestFocus()
                        onContentFocusReady?.invoke()
                        true
                    } else {
                        false
                    }
                } else if (allowFallback) {
                    onBeforeTargetFocusRequest?.invoke()
                    if (adapter.itemCount > 0) {
                        if (pos != RecyclerView.NO_POSITION) {
                            rvStalker.scrollToPosition(pos)
                        }
                        val firstFocusable = (0 until rvStalker.childCount)
                            .asSequence()
                            .mapNotNull { rvStalker.getChildAt(it) }
                            .firstOrNull { it.visibility == View.VISIBLE && it.isFocusable }
                        if (firstFocusable == null || !firstFocusable.requestFocus()) {
                            rvStalker.requestFocus()
                        }
                    }
                    onContentFocusReady?.invoke()
                    true
                } else {
                    false
                }
            }
        }

        activeRestoreFocusCleanup?.invoke()
        activeRestoreFocusCleanup = null
        val waitToken = ++restoreFocusGeneration
        rvStalker.post {
            if (waitToken != restoreFocusGeneration) return@post
            if (tryFocusAndUnlock(false)) return@post
            val posNow = resolveTargetPos()
            if (posNow != RecyclerView.NO_POSITION) {
                rvStalker.layoutManager?.scrollToPosition(posNow)
            }
            var finished = false
            lateinit var layoutListener: View.OnLayoutChangeListener
            lateinit var pollRunnable: Runnable
            lateinit var timeoutRunnable: Runnable
            val cleanup = {
                rvStalker.removeOnLayoutChangeListener(layoutListener)
                rvStalker.removeCallbacks(pollRunnable)
                rvStalker.removeCallbacks(timeoutRunnable)
                if (waitToken == restoreFocusGeneration) {
                    activeRestoreFocusCleanup = null
                }
            }
            activeRestoreFocusCleanup = cleanup
            timeoutRunnable = Runnable {
                if (finished || waitToken != restoreFocusGeneration) return@Runnable
                finished = true
                cleanup()
                tryFocusAndUnlock(true)
            }
            pollRunnable = Runnable {
                if (finished || waitToken != restoreFocusGeneration) return@Runnable
                val nextPos = resolveTargetPos()
                if (nextPos != RecyclerView.NO_POSITION) {
                    rvStalker.layoutManager?.scrollToPosition(nextPos)
                }
                if (tryFocusAndUnlock(false)) {
                    finished = true
                    cleanup()
                } else {
                    rvStalker.postDelayed(pollRunnable, RESTORE_FOCUS_POLL_INTERVAL_MS)
                }
            }
            layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (finished || waitToken != restoreFocusGeneration) return@OnLayoutChangeListener
                if (tryFocusAndUnlock(false)) {
                    finished = true
                    cleanup()
                }
            }
            rvStalker.addOnLayoutChangeListener(layoutListener)
            rvStalker.postDelayed(pollRunnable, RESTORE_FOCUS_POLL_INTERVAL_MS)
            rvStalker.postDelayed(timeoutRunnable, RESTORE_FOCUS_PATIENCE_MS)
        }
    }

    fun onDestroy() {
        restoreFocusGeneration++
        activeRestoreFocusCleanup?.invoke()
        activeRestoreFocusCleanup = null
        progressShowRunnable?.let { rvStalker.removeCallbacks(it) }
        progressShowRunnable = null
        fetchJob?.cancel()
        fetchJob = null
        pageJob?.cancel()
        pageJob = null
        searchFilterJob?.cancel()
        searchFilterJob = null
        catalogPersistJob?.cancel()
        catalogPersistJob = null
        warmFastCatalogJob?.cancel()
        warmFastCatalogJob = null
        openFavoriteJob?.cancel()
        openFavoriteJob = null
        playMediaJob?.cancel()
        playMediaJob = null
        cancelBackgroundCatalogIndexer()
        cancelHybridSearch()
    }

    fun onConfigurationChanged(config: Configuration = activity.resources.configuration) {
        val copy = Configuration(config)
        latestConfig = copy
        recomputeSpanSizes(copy)
        (rvStalker.layoutManager as? GridLayoutManager)?.let { lm ->
            lm.spanSizeLookup.invalidateSpanIndexCache()
            lm.requestLayout()
        }
    }

    fun clearPoolOnTrim(fullHide: Boolean) {
        if (fullHide) {
            cancelBackgroundCatalogIndexer()
            cancelHybridSearch()
            cachedSectionCategories.evictAll()
            cachedPortals = null
            unfilteredPortals = emptyList()
            unfilteredSections = emptyList()
            unfilteredCategories = emptyList()
            if (level == 0) {
                cachedStalkerFavItems.evictAll()
                unfilteredLevel3Items.clear()
                unfilteredContainerItems.clear()
                loadedItems.clear()
                loadedItemKeys.clear()
                activeFastCatalog?.clear()
                activeFastCatalog = null
            } else {
                val activeFav = showingCachedFavCategoryId
                cachedStalkerFavItems.snapshot().keys.forEach { key ->
                    if (key != activeFav) cachedStalkerFavItems.remove(key)
                }
                activeFastCatalog?.trimCaches()
            }
            val activePid = activePortal?.id
            if (activePid == null) {
                portalFavoriteIdsCache.clear()
            } else {
                portalFavoriteIdsCache.keys.removeAll { it != activePid }
            }
        } else {
            cachedSectionCategories.trimToSize(1)
            activeFastCatalog?.trimCaches()
        }
        if (fullHide || rvStalker.visibility != View.VISIBLE) {
            rvStalker.recycledViewPool.clear()
        }
    }
}
