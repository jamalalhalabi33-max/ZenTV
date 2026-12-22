package com.example.ui.stalker

import com.example.data.search.SearchMatcher
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import java.util.Arrays

/**
 * Ultra-fast, zero-blocking in-memory catalog & pre-normalized search index for an active
 * Stalker Level 3 category (especially massive Live TV "All Channels" catalogs with 10k-100k+ items).
 *
 * Precomputes folded ASCII/Arabic/Latin search strings + 64-bit character bitmasks once per item
 * off the main thread so real-time typing scans tens of thousands of channels in ~1ms with zero UI
 * stutter, zero SQLite lock contention, and zero OOM copies.
 */
class StalkerFastCatalog(
    val contextKey: String,
    val portalId: String,
    val mediaType: StalkerMediaType,
    val categoryId: String,
    val isAllCategory: Boolean
) {
    private val lock = Any()
    private val items = ArrayList<StalkerMediaItem>(256)
    private val normNames = ArrayList<String>(256)
    private var masks = LongArray(256)
    private val seenKeys = HashSet<String>(256)
    private val queryIndexCache = object : LinkedHashMap<String, IntArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IntArray>?): Boolean {
            return size > 6
        }
    }

    @Volatile
    var totalReported: Int = 0

    @Volatile
    var maxPage: Int = 1

    @Volatile
    var isComplete: Boolean = false

    val size: Int
        get() = synchronized(lock) { items.size }

    private fun dedupKey(item: StalkerMediaItem): String {
        return "${item.kind.name}:${item.id}:${item.seriesNumber}"
    }

    private fun ensureMaskCapacityLocked(needed: Int) {
        if (masks.size >= needed) return
        var newCap = masks.size.coerceAtLeast(256)
        while (newCap < needed) {
            newCap = newCap shl 1
        }
        masks = masks.copyOf(newCap)
    }

    /**
     * Normalizes [batch] off-lock and appends unique items atomically into the index.
     * Returns the newly inserted items (preserving original order).
     */
    fun ingestBatch(batch: List<StalkerMediaItem>): List<StalkerMediaItem> {
        if (batch.isEmpty()) return emptyList()
        val n = batch.size
        val localNorms = ArrayList<String>(n)
        val localMasks = LongArray(n)
        for (i in 0 until n) {
            localNorms.add(SearchMatcher.normalizeAndMask(batch[i].name, localMasks, i))
        }

        val added = ArrayList<StalkerMediaItem>(n)
        synchronized(lock) {
            ensureMaskCapacityLocked(items.size + n)
            for (i in 0 until n) {
                val item = batch[i]
                if (seenKeys.add(dedupKey(item))) {
                    val idx = items.size
                    items.add(item)
                    normNames.add(localNorms[i])
                    masks[idx] = localMasks[i]
                    added.add(item)
                }
            }
            if (added.isNotEmpty()) {
                queryIndexCache.clear()
            }
        }
        return added
    }

    fun markCompleted(reportedTotal: Int, finalMaxPage: Int) {
        totalReported = maxOf(totalReported, reportedTotal, size)
        maxPage = maxOf(maxPage, finalMaxPage)
        isComplete = true
    }

    fun updateFavorite(itemId: String, isFavorite: Boolean) {
        synchronized(lock) {
            for (i in items.indices) {
                if (items[i].id == itemId) {
                    items[i].isFavorite = isFavorite
                }
            }
        }
    }

    fun getWindow(
        offset: Int,
        limit: Int,
        favoriteIds: Set<String>,
        forceFavorite: Boolean
    ): List<StalkerMediaItem> {
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(1)
        val slice: List<StalkerMediaItem>
        synchronized(lock) {
            if (safeOffset >= items.size) return emptyList()
            val end = minOf(safeOffset + safeLimit, items.size)
            slice = ArrayList<StalkerMediaItem>(end - safeOffset).apply {
                for (i in safeOffset until end) {
                    add(items[i])
                }
            }
        }
        return markWindowFavorites(slice, favoriteIds, forceFavorite)
    }

    fun searchWindow(
        query: String,
        offset: Int,
        limit: Int,
        favoriteIds: Set<String>,
        forceFavorite: Boolean
    ): Pair<Int, List<StalkerMediaItem>> {
        val prepared = SearchMatcher.prepare(query)
            ?: return size to getWindow(offset, limit, favoriteIds, forceFavorite)

        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(1)

        val itemCountSnapshot: Int
        val normSnapshot: Array<String>
        val maskSnapshot: LongArray

        synchronized(lock) {
            val cached = queryIndexCache[prepared.normQuery]
            if (cached != null) {
                val total = cached.size
                if (safeOffset >= total) return total to emptyList()
                val end = minOf(safeOffset + safeLimit, total)
                val out = ArrayList<StalkerMediaItem>(end - safeOffset)
                for (k in safeOffset until end) {
                    out.add(items[cached[k]])
                }
                return total to markWindowFavorites(out, favoriteIds, forceFavorite)
            }
            itemCountSnapshot = items.size
            if (itemCountSnapshot == 0) return 0 to emptyList()
            normSnapshot = normNames.toTypedArray()
            maskSnapshot = masks.copyOf(itemCountSnapshot)
        }

        // Lock-free tight primitive scan over pre-normalized strings + 64-bit masks.
        val initialBufSize = (itemCountSnapshot / 8).coerceIn(16, 128)
        var packedBuf = LongArray(initialBufSize)
        var count = 0
        for (i in 0 until itemCountSnapshot) {
            val score = prepared.scorePreNormalized(normSnapshot[i], maskSnapshot[i])
            if (score > 0) {
                if (count == packedBuf.size) {
                    packedBuf = packedBuf.copyOf(packedBuf.size shl 1)
                }
                val rankInv = (10_000L - score.coerceIn(0, 9999))
                packedBuf[count++] = (rankInv shl 32) or (i.toLong() and 0xFFFFFFFFL)
            }
        }
        val packed = if (count == packedBuf.size) packedBuf else packedBuf.copyOf(count)
        if (packed.size > 1) {
            Arrays.sort(packed)
        }
        val rankedIndices = IntArray(packed.size) { k -> packed[k].toInt() }

        val out: List<StalkerMediaItem>
        synchronized(lock) {
            // Only cache if no new items shifted/invalidated since snapshot started
            if (items.size == itemCountSnapshot) {
                queryIndexCache[prepared.normQuery] = rankedIndices
            }
            val total = rankedIndices.size
            if (safeOffset >= total) return total to emptyList()
            val end = minOf(safeOffset + safeLimit, total)
            out = ArrayList<StalkerMediaItem>(end - safeOffset)
            for (k in safeOffset until end) {
                val idx = rankedIndices[k]
                if (idx in items.indices) {
                    out.add(items[idx])
                }
            }
        }
        return rankedIndices.size to markWindowFavorites(out, favoriteIds, forceFavorite)
    }

    private fun markWindowFavorites(
        window: List<StalkerMediaItem>,
        favoriteIds: Set<String>,
        forceFavorite: Boolean
    ): List<StalkerMediaItem> {
        if (window.isEmpty()) return window
        // Fast path: avoid allocating a duplicate list when every item already matches
        var needsCopy = false
        for (item in window) {
            val isFav = if (forceFavorite) {
                true
            } else if (favoriteIds.isEmpty()) {
                false
            } else {
                favoriteIds.contains("${portalId}::${item.mediaType.name}::${item.kind.name}::${item.id}")
            }
            if (item.isFavorite != isFav) {
                needsCopy = true
                break
            }
        }
        if (!needsCopy) return window
        val out = ArrayList<StalkerMediaItem>(window.size)
        for (item in window) {
            val isFav = if (forceFavorite) {
                true
            } else if (favoriteIds.isEmpty()) {
                false
            } else {
                favoriteIds.contains("${portalId}::${item.mediaType.name}::${item.kind.name}::${item.id}")
            }
            out.add(if (item.isFavorite == isFav) item else item.copy(isFavorite = isFav))
        }
        return out
    }

    fun distinctCategoryIds(): Set<String> {
        synchronized(lock) {
            val out = HashSet<String>()
            for (i in items.indices) {
                val cid = items[i].categoryId.trim()
                if (cid.isNotEmpty() && cid != "*" && cid != "0") {
                    out.add(cid)
                }
            }
            return out
        }
    }

    fun trimCaches() {
        synchronized(lock) {
            queryIndexCache.clear()
            if (items.size < masks.size / 2 && items.isNotEmpty()) {
                masks = masks.copyOf(items.size)
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            items.clear()
            normNames.clear()
            masks = LongArray(0)
            seenKeys.clear()
            queryIndexCache.clear()
            isComplete = false
            totalReported = 0
            maxPage = 1
        }
    }
}
