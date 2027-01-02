package com.example.data.db

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.data.model.CategorySummary
import com.example.data.model.Channel
import com.example.data.parser.M3uParser
import com.example.data.search.SearchMatcher
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import java.io.File
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Dedicated App-Cache SQLite store (`cacheDir/zentv_playlist_cache.db`) holding parsed playlists,
 * categories, Stalker catalogs, and FTS4 search index so added playlists & portals never stall.
 * Does NOT cache channel logo image files—browse queries omit logo URLs to minimize RAM.
 */
class PlaylistCacheHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    getCacheDbPath(context.applicationContext),
    null,
    CACHE_DB_VERSION
) {

    data class StalkerCatalogMeta(
        val totalItems: Int,
        val maxPage: Int,
        val isComplete: Boolean,
        val cachedCount: Int,
        val updatedAt: Long
    )

    companion object {
        private const val CACHE_DB_FILENAME = "zentv_playlist_cache.db"
        private const val CACHE_DB_VERSION = 3

        private const val TABLE_CHANNELS = "channels"
        private const val TABLE_CHANNELS_FTS = "channels_fts"
        private const val TABLE_PLAYLIST_CATEGORIES = "playlist_categories"
        private const val TABLE_STALKER_CACHE = "stalker_cache"
        private const val TABLE_STALKER_CATALOG_META = "stalker_catalog_meta"
        private const val TABLE_STALKER_CATALOG_ITEMS = "stalker_catalog_items"

        private const val COL_C_ID = "id"
        private const val COL_C_PLAYLIST_ID = "playlist_id"
        private const val COL_C_PLAYLIST_NAME = "playlist_name"
        private const val COL_C_CHANNEL_NUMBER = "channel_number"
        private const val COL_C_NAME = "name"
        private const val COL_C_LOGO_URL = "logo_url"
        private const val COL_C_GROUP_TITLE = "group_title"
        private const val COL_C_STREAM_URL = "stream_url"
        private const val COL_C_IS_FAVORITE = "is_favorite"

        private const val COL_PC_PLAYLIST_ID = "playlist_id"
        private const val COL_PC_CATEGORY_NAME = "category_name"
        private const val COL_PC_CHANNEL_COUNT = "channel_count"

        private val CHANNEL_FULL_COLUMNS = arrayOf(
            COL_C_ID,
            COL_C_PLAYLIST_ID,
            COL_C_PLAYLIST_NAME,
            COL_C_CHANNEL_NUMBER,
            COL_C_NAME,
            COL_C_LOGO_URL,
            COL_C_GROUP_TITLE,
            COL_C_STREAM_URL,
            COL_C_IS_FAVORITE
        )

        private val CHANNEL_BROWSE_COLUMNS = arrayOf(
            COL_C_ID,
            COL_C_PLAYLIST_ID,
            COL_C_PLAYLIST_NAME,
            COL_C_CHANNEL_NUMBER,
            COL_C_NAME,
            COL_C_GROUP_TITLE,
            COL_C_STREAM_URL,
            COL_C_IS_FAVORITE
        )

        fun getCacheDbFile(context: Context): File {
            val cacheDir = context.applicationContext.cacheDir
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            return File(cacheDir, CACHE_DB_FILENAME)
        }

        private fun getCacheDbPath(context: Context): String = getCacheDbFile(context).absolutePath
    }

    private val searchCacheLock = Any()
    private val searchSortOrderCache = LinkedHashMap<String, LongArray>(16, 0.75f, true)
    private val rankedSearchCache = LinkedHashMap<String, LongArray>(16, 0.75f, true)
    private val inFlightM3uSearches = ConcurrentHashMap<String, CompletableFuture<LongArray>>()
    private val stalkerSearchCacheLock = Any()
    private val stalkerSearchOrderCache = LinkedHashMap<String, LongArray>(16, 0.75f, true)
    private val inFlightStalkerSearches = ConcurrentHashMap<String, CompletableFuture<LongArray>>()

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        try {
            db.rawQuery("PRAGMA synchronous = NORMAL", null).close()
            db.rawQuery("PRAGMA cache_size = -1500", null).close()
            db.rawQuery("PRAGMA mmap_size = 0", null).close()
            db.rawQuery("PRAGMA temp_store = MEMORY", null).close()
        } catch (_: Exception) {}
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_CHANNELS (
                $COL_C_ID TEXT PRIMARY KEY,
                $COL_C_PLAYLIST_ID TEXT NOT NULL,
                $COL_C_PLAYLIST_NAME TEXT NOT NULL,
                $COL_C_CHANNEL_NUMBER INTEGER NOT NULL,
                $COL_C_NAME TEXT NOT NULL,
                $COL_C_LOGO_URL TEXT,
                $COL_C_GROUP_TITLE TEXT NOT NULL DEFAULT '',
                $COL_C_STREAM_URL TEXT NOT NULL,
                $COL_C_IS_FAVORITE INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_c_playlist ON $TABLE_CHANNELS ($COL_C_PLAYLIST_ID, $COL_C_CHANNEL_NUMBER)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_c_playlist_group_num ON $TABLE_CHANNELS ($COL_C_PLAYLIST_ID, $COL_C_GROUP_TITLE, $COL_C_CHANNEL_NUMBER)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_PLAYLIST_CATEGORIES (
                $COL_PC_PLAYLIST_ID TEXT NOT NULL,
                $COL_PC_CATEGORY_NAME TEXT NOT NULL,
                $COL_PC_CHANNEL_COUNT INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY ($COL_PC_PLAYLIST_ID, $COL_PC_CATEGORY_NAME)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE VIRTUAL TABLE IF NOT EXISTS $TABLE_CHANNELS_FTS USING fts4(tokenize=unicode61, $COL_C_NAME)"
        )
        createStalkerCacheTable(db)
        createStalkerCatalogTables(db)
    }

    private fun createStalkerCacheTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_STALKER_CACHE (
                cache_key TEXT PRIMARY KEY,
                portal_id TEXT NOT NULL,
                payload TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sc_portal ON $TABLE_STALKER_CACHE (portal_id)")
    }

    private fun createStalkerCatalogTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_STALKER_CATALOG_META (
                context_key TEXT PRIMARY KEY,
                portal_id TEXT NOT NULL,
                total_items INTEGER NOT NULL DEFAULT 0,
                max_page INTEGER NOT NULL DEFAULT 1,
                is_complete INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_scm_portal ON $TABLE_STALKER_CATALOG_META (portal_id)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_STALKER_CATALOG_ITEMS (
                id_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                context_key TEXT NOT NULL,
                portal_id TEXT NOT NULL,
                sort_order INTEGER NOT NULL,
                item_id TEXT NOT NULL,
                media_type TEXT NOT NULL,
                kind TEXT NOT NULL,
                name TEXT NOT NULL,
                cmd TEXT NOT NULL,
                parent_cmd TEXT NOT NULL DEFAULT '',
                logo_url TEXT,
                category_id TEXT NOT NULL DEFAULT '',
                year TEXT NOT NULL DEFAULT '',
                rating TEXT NOT NULL DEFAULT '',
                description TEXT NOT NULL DEFAULT '',
                movie_id TEXT NOT NULL DEFAULT '',
                season_id TEXT NOT NULL DEFAULT '',
                series_numbers TEXT NOT NULL DEFAULT '',
                series_number INTEGER NOT NULL DEFAULT 0,
                has_files INTEGER NOT NULL DEFAULT 0,
                stream_id TEXT NOT NULL DEFAULT '',
                container_extension TEXT NOT NULL DEFAULT '',
                subtitle_url TEXT,
                UNIQUE(context_key, kind, item_id, series_number) ON CONFLICT IGNORE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sci_ctx_order ON $TABLE_STALKER_CATALOG_ITEMS (context_key, sort_order, name)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sci_portal ON $TABLE_STALKER_CATALOG_ITEMS (portal_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createStalkerCacheTable(db)
        }
        if (oldVersion < 3) {
            createStalkerCatalogTables(db)
        }
    }

    fun getStalkerCache(cacheKey: String, maxAgeMs: Long = 30L * 60L * 1000L): String? {
        return try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_STALKER_CACHE,
                arrayOf("payload", "updated_at"),
                "cache_key = ?",
                arrayOf(cacheKey),
                null,
                null,
                null,
                "1"
            )
            cursor.use {
                if (!it.moveToFirst()) return null
                val payload = it.getString(0)
                val updatedAt = it.getLong(1)
                if (maxAgeMs > 0L && System.currentTimeMillis() - updatedAt > maxAgeMs) {
                    null
                } else {
                    payload
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun putStalkerCache(cacheKey: String, portalId: String, payload: String) {
        if (payload.length > 512 * 1024) return
        try {
            val db = writableDatabase
            val cv = android.content.ContentValues().apply {
                put("cache_key", cacheKey)
                put("portal_id", portalId)
                put("payload", payload)
                put("updated_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict(TABLE_STALKER_CACHE, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Exception) {}
    }

    fun clearStalkerPortalCache(portalId: String) {
        synchronized(stalkerSearchCacheLock) {
            val iter = stalkerSearchOrderCache.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.contains(":$portalId:")) {
                    iter.remove()
                }
            }
        }
        try {
            val db = writableDatabase
            db.delete(TABLE_STALKER_CACHE, "portal_id = ?", arrayOf(portalId))
            db.delete(TABLE_STALKER_CATALOG_ITEMS, "portal_id = ?", arrayOf(portalId))
            db.delete(TABLE_STALKER_CATALOG_META, "portal_id = ?", arrayOf(portalId))
        } catch (_: Exception) {}
    }

    private fun invalidateStalkerSearchCacheForContext(contextKey: String) {
        synchronized(stalkerSearchCacheLock) {
            val prefix = "$contextKey|"
            val iter = stalkerSearchOrderCache.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.startsWith(prefix)) {
                    iter.remove()
                }
            }
        }
    }

    fun getStalkerCatalogMeta(
        contextKey: String,
        maxAgeMs: Long = 30L * 60L * 1000L
    ): StalkerCatalogMeta? {
        return try {
            val db = readableDatabase
            val metaCursor = db.query(
                TABLE_STALKER_CATALOG_META,
                arrayOf("total_items", "max_page", "is_complete", "updated_at"),
                "context_key = ?",
                arrayOf(contextKey),
                null,
                null,
                null,
                "1"
            )
            var totalItems = 0
            var maxPage = 1
            var isComplete = false
            var updatedAt = 0L
            val found = metaCursor.use { c ->
                if (!c.moveToFirst()) return@use false
                totalItems = c.getInt(0)
                maxPage = c.getInt(1).coerceAtLeast(1)
                isComplete = c.getInt(2) == 1
                updatedAt = c.getLong(3)
                true
            }
            if (!found) return null
            if (maxAgeMs > 0L && System.currentTimeMillis() - updatedAt > maxAgeMs) {
                return null
            }
            val cntCursor = db.rawQuery(
                "SELECT COUNT(*) FROM $TABLE_STALKER_CATALOG_ITEMS WHERE context_key = ?",
                arrayOf(contextKey)
            )
            val cachedCount = cntCursor.use { if (it.moveToFirst()) it.getInt(0) else 0 }
            if (cachedCount <= 0) return null
            StalkerCatalogMeta(
                totalItems = totalItems.coerceAtLeast(cachedCount),
                maxPage = maxPage,
                isComplete = isComplete,
                cachedCount = cachedCount,
                updatedAt = updatedAt
            )
        } catch (_: Exception) {
            null
        }
    }

    fun saveStalkerCatalogBatch(
        contextKey: String,
        portalId: String,
        totalItems: Int,
        maxPage: Int,
        isComplete: Boolean,
        items: List<StalkerMediaItem>,
        replaceExisting: Boolean
    ) {
        if (items.isEmpty() && !replaceExisting) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val chunkSize = 800
        val totalToInsert = items.size
        val insertSql = """
            INSERT OR IGNORE INTO $TABLE_STALKER_CATALOG_ITEMS (
                context_key, portal_id, sort_order, item_id, media_type, kind, name, cmd,
                parent_cmd, logo_url, category_id, year, rating, description, movie_id,
                season_id, series_numbers, series_number, has_files, stream_id,
                container_extension, subtitle_url
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        var nextSortOrder = 1L
        var offset = 0
        var firstChunk = true

        while (firstChunk || offset < totalToInsert) {
            val end = minOf(offset + chunkSize, totalToInsert)
            val isFinalChunk = end >= totalToInsert
            db.beginTransactionNonExclusive()
            try {
                if (firstChunk && replaceExisting) {
                    db.delete(TABLE_STALKER_CATALOG_ITEMS, "context_key = ?", arrayOf(contextKey))
                }
                if (firstChunk && !replaceExisting) {
                    val maxCursor = db.rawQuery(
                        "SELECT COALESCE(MAX(sort_order), 0) FROM $TABLE_STALKER_CATALOG_ITEMS WHERE context_key = ?",
                        arrayOf(contextKey)
                    )
                    nextSortOrder = maxCursor.use {
                        if (it.moveToFirst()) it.getLong(0) + 1L else 1L
                    }
                }

                if (offset < end) {
                    val stmt = db.compileStatement(insertSql)
                    try {
                        for (i in offset until end) {
                            val item = items[i]
                            stmt.clearBindings()
                            stmt.bindString(1, contextKey)
                            stmt.bindString(2, portalId)
                            stmt.bindLong(3, nextSortOrder++)
                            stmt.bindString(4, item.id)
                            stmt.bindString(5, item.mediaType.name)
                            stmt.bindString(6, item.kind.name)
                            stmt.bindString(7, item.name)
                            stmt.bindString(8, item.cmd)
                            stmt.bindString(9, item.parentCmd)
                            if (!item.logoUrl.isNullOrBlank()) stmt.bindString(10, item.logoUrl) else stmt.bindNull(10)
                            stmt.bindString(11, item.categoryId)
                            stmt.bindString(12, item.year)
                            stmt.bindString(13, item.rating)
                            stmt.bindString(14, item.description)
                            stmt.bindString(15, item.movieId)
                            stmt.bindString(16, item.seasonId)
                            stmt.bindString(
                                17,
                                if (item.seriesNumbers.isEmpty()) "" else item.seriesNumbers.joinToString(",")
                            )
                            stmt.bindLong(18, item.seriesNumber.toLong())
                            stmt.bindLong(19, if (item.hasFiles) 1L else 0L)
                            stmt.bindString(20, item.streamId)
                            stmt.bindString(21, item.containerExtension)
                            if (!item.subtitleUrl.isNullOrBlank()) stmt.bindString(22, item.subtitleUrl) else stmt.bindNull(22)
                            stmt.executeInsert()
                        }
                    } finally {
                        stmt.close()
                    }
                }

                val metaCv = android.content.ContentValues().apply {
                    put("context_key", contextKey)
                    put("portal_id", portalId)
                    put("total_items", totalItems)
                    put("max_page", maxPage.coerceAtLeast(1))
                    put("is_complete", if (isFinalChunk && isComplete) 1 else 0)
                    put("updated_at", now)
                }
                db.insertWithOnConflict(
                    TABLE_STALKER_CATALOG_META,
                    null,
                    metaCv,
                    SQLiteDatabase.CONFLICT_REPLACE
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            firstChunk = false
            offset = end
            if (!isFinalChunk) {
                Thread.yield()
            }
        }
        invalidateStalkerSearchCacheForContext(contextKey)
    }

    fun getStalkerCatalogWindow(
        contextKey: String,
        offset: Int,
        limit: Int,
        favoriteIds: Set<String> = emptySet(),
        forceFavorite: Boolean = false
    ): List<StalkerMediaItem> {
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(1)
        val db = readableDatabase
        val out = ArrayList<StalkerMediaItem>(safeLimit.coerceAtMost(128))
        val cursor = db.query(
            TABLE_STALKER_CATALOG_ITEMS,
            STALKER_CATALOG_COLUMNS,
            "context_key = ?",
            arrayOf(contextKey),
            null,
            null,
            "sort_order ASC",
            "$safeOffset, $safeLimit"
        )
        cursor.use { c ->
            readStalkerItemsFromCursor(c, out, favoriteIds, forceFavorite)
        }
        return out
    }

    private fun getMatchingStalkerOrders(
        db: SQLiteDatabase,
        contextKey: String,
        prepared: SearchMatcher.PreparedQuery
    ): LongArray {
        val cacheKey = "$contextKey|${prepared.normQuery}"
        synchronized(stalkerSearchCacheLock) {
            stalkerSearchOrderCache[cacheKey]?.let { return it }
        }

        val mine = CompletableFuture<LongArray>()
        val existing = inFlightStalkerSearches.putIfAbsent(cacheKey, mine)
        if (existing != null) {
            return existing.get()
        }

        try {
            var packedBuf = LongArray(64)
            var count = 0
            val cursor = db.query(
                TABLE_STALKER_CATALOG_ITEMS,
                arrayOf("sort_order", "name"),
                "context_key = ?",
                arrayOf(contextKey),
                null,
                null,
                "sort_order ASC"
            )
            cursor.use { c ->
                while (c.moveToNext()) {
                    val sortOrder = c.getLong(0)
                    val name = c.getString(1)
                    val score = prepared.score(name)
                    if (score > 0) {
                        if (count == packedBuf.size) {
                            packedBuf = packedBuf.copyOf(packedBuf.size * 2)
                        }
                        val rankInv = (10_000L - score.coerceIn(0, 9999))
                        packedBuf[count++] = (rankInv shl 40) or (sortOrder and 0xFFFFFFFFFFL)
                    }
                }
            }
            val packed = if (count == packedBuf.size) packedBuf else packedBuf.copyOf(count)
            if (packed.size > 1) {
                java.util.Arrays.sort(packed)
            }
            // Keep upper bits if sort needed? Packed already sorts by score DESC, sort_order ASC!
            val resultOrders = LongArray(packed.size) { idx ->
                packed[idx] and 0xFFFFFFFFFFL
            }
            synchronized(stalkerSearchCacheLock) {
                if (stalkerSearchOrderCache.size >= 16) {
                    val oldest = stalkerSearchOrderCache.entries.iterator().next().key
                    stalkerSearchOrderCache.remove(oldest)
                }
                stalkerSearchOrderCache[cacheKey] = resultOrders
            }
            mine.complete(resultOrders)
            return resultOrders
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            throw t
        } finally {
            inFlightStalkerSearches.remove(cacheKey, mine)
        }
    }

    fun searchStalkerCatalogWindow(
        contextKey: String,
        searchQuery: String,
        offset: Int,
        limit: Int,
        favoriteIds: Set<String> = emptySet(),
        forceFavorite: Boolean = false
    ): Pair<Int, List<StalkerMediaItem>> {
        val prepared = SearchMatcher.prepare(searchQuery)
        if (prepared == null) {
            val window = getStalkerCatalogWindow(contextKey, offset, limit, favoriteIds, forceFavorite)
            val cnt = readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM $TABLE_STALKER_CATALOG_ITEMS WHERE context_key = ?",
                arrayOf(contextKey)
            ).use { if (it.moveToFirst()) it.getInt(0) else window.size }
            return cnt to window
        }
        val db = readableDatabase
        val rankedOrders = getMatchingStalkerOrders(db, contextKey, prepared)
        val total = rankedOrders.size
        val start = offset.coerceAtLeast(0)
        val end = minOf(start + limit.coerceAtLeast(1), total)
        if (start >= end) {
            return total to emptyList()
        }
        val byOrder = HashMap<Long, StalkerMediaItem>(end - start)
        var idx = start
        while (idx < end) {
            val chunkEnd = minOf(idx + 400, end)
            val chunkLen = chunkEnd - idx
            val placeholders = StringBuilder(chunkLen * 2)
            val args = ArrayList<String>(chunkLen + 1)
            args.add(contextKey)
            for (k in idx until chunkEnd) {
                if (k > idx) placeholders.append(',')
                placeholders.append('?')
                args.add(rankedOrders[k].toString())
            }
            val sql = "context_key = ? AND sort_order IN ($placeholders)"
            val cursor = db.query(
                TABLE_STALKER_CATALOG_ITEMS,
                arrayOf("sort_order") + STALKER_CATALOG_COLUMNS,
                sql,
                args.toTypedArray(),
                null,
                null,
                null
            )
            cursor.use { c ->
                val tmp = ArrayList<StalkerMediaItem>(chunkLen)
                val ordersRead = ArrayList<Long>(chunkLen)
                while (c.moveToNext()) {
                    ordersRead.add(c.getLong(0))
                    tmp.add(readSingleStalkerItemFromCursor(c, colOffset = 1, favoriteIds = favoriteIds, forceFavorite = forceFavorite))
                }
                for (i in tmp.indices) {
                    byOrder[ordersRead[i]] = tmp[i]
                }
            }
            idx = chunkEnd
        }
        val ordered = ArrayList<StalkerMediaItem>(end - start)
        for (k in start until end) {
            byOrder[rankedOrders[k]]?.let { ordered.add(it) }
        }
        return total to ordered
    }

    private fun readStalkerItemsFromCursor(
        c: Cursor,
        out: MutableList<StalkerMediaItem>,
        favoriteIds: Set<String>,
        forceFavorite: Boolean
    ) {
        while (c.moveToNext()) {
            out.add(readSingleStalkerItemFromCursor(c, colOffset = 0, favoriteIds = favoriteIds, forceFavorite = forceFavorite))
        }
    }

    private fun readSingleStalkerItemFromCursor(
        c: Cursor,
        colOffset: Int,
        favoriteIds: Set<String>,
        forceFavorite: Boolean
    ): StalkerMediaItem {
        val portalId = c.getString(colOffset + 0)
        val itemId = c.getString(colOffset + 1)
        val mt = runCatching { StalkerMediaType.valueOf(c.getString(colOffset + 2)) }.getOrDefault(StalkerMediaType.ITV)
        val kind = runCatching { StalkerItemKind.valueOf(c.getString(colOffset + 3)) }.getOrDefault(StalkerItemKind.CHANNEL)
        val rawSeries = c.getString(colOffset + 13)
        val seriesNums = if (rawSeries.isNullOrEmpty()) {
            emptyList()
        } else {
            rawSeries.split(',').mapNotNull { it.toIntOrNull() }
        }
        val isFav = if (forceFavorite) {
            true
        } else if (favoriteIds.isEmpty()) {
            false
        } else {
            favoriteIds.contains("${portalId}::${mt.name}::${kind.name}::$itemId")
        }
        return StalkerMediaItem(
            id = itemId,
            portalId = portalId,
            mediaType = mt,
            kind = kind,
            name = c.getString(colOffset + 4),
            cmd = c.getString(colOffset + 5),
            parentCmd = c.getString(colOffset + 6),
            logoUrl = c.getString(colOffset + 7),
            categoryId = c.getString(colOffset + 8),
            year = c.getString(colOffset + 9),
            rating = c.getString(colOffset + 10),
            description = c.getString(colOffset + 11),
            movieId = c.getString(colOffset + 12),
            seasonId = c.getString(colOffset + 14),
            seriesNumbers = seriesNums,
            seriesNumber = c.getInt(colOffset + 15),
            hasFiles = c.getInt(colOffset + 16) == 1,
            streamId = c.getString(colOffset + 17),
            containerExtension = c.getString(colOffset + 18),
            subtitleUrl = c.getString(colOffset + 19),
            isFavorite = isFav
        )
    }

    private val STALKER_CATALOG_COLUMNS = arrayOf(
        "portal_id", "item_id", "media_type", "kind", "name", "cmd", "parent_cmd", "logo_url",
        "category_id", "year", "rating", "description", "movie_id", "series_numbers",
        "season_id", "series_number", "has_files", "stream_id", "container_extension", "subtitle_url"
    )

    fun cachePlaylistStreaming(
        playlistId: String,
        playlistName: String,
        inputStream: InputStream,
        existingFavoriteIds: Set<String>
    ): Int {
        val db = writableDatabase
        var totalInserted = 0
        val hasExisting = hasCachedChannelsLocked(db, playlistId)
        val hasAnyFavs = existingFavoriteIds.isNotEmpty()
        try {
            db.rawQuery("PRAGMA cache_size = -16000", null).close()
        } catch (_: Exception) {}
        db.beginTransactionNonExclusive()
        try {
            if (hasExisting) {
                clearPlaylistDataLocked(db, playlistId)
            } else {
                synchronized(searchCacheLock) {
                    searchSortOrderCache.clear()
                    rankedSearchCache.clear()
                }
            }

            val sql = """
                INSERT OR REPLACE INTO $TABLE_CHANNELS (
                    $COL_C_ID, $COL_C_PLAYLIST_ID, $COL_C_PLAYLIST_NAME,
                    $COL_C_CHANNEL_NUMBER, $COL_C_NAME, $COL_C_LOGO_URL,
                    $COL_C_GROUP_TITLE, $COL_C_STREAM_URL, $COL_C_IS_FAVORITE
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()

            val categoryCounts = HashMap<String, Int>(128)
            val statement = db.compileStatement(sql)
            try {
                var rowOrder = 1L
                totalInserted = M3uParser.parseStreamingRaw(
                    inputStream = inputStream,
                    playlistId = playlistId
                ) { id, chName, logoUrl, groupTitle, streamUrl ->
                    statement.clearBindings()
                    statement.bindString(1, id)
                    statement.bindString(2, playlistId)
                    statement.bindString(3, playlistName)
                    statement.bindLong(4, rowOrder++)
                    statement.bindString(5, chName)
                    if (logoUrl != null) {
                        statement.bindString(6, logoUrl)
                    } else {
                        statement.bindNull(6)
                    }
                    statement.bindString(7, groupTitle)
                    statement.bindString(8, streamUrl)
                    statement.bindLong(9, if (hasAnyFavs && existingFavoriteIds.contains(id)) 1L else 0L)
                    statement.executeInsert()

                    if (groupTitle.isNotEmpty()) {
                        categoryCounts[groupTitle] = (categoryCounts[groupTitle] ?: 0) + 1
                    }
                }
            } finally {
                statement.close()
            }

            insertCategoryCountsLocked(db, playlistId, categoryCounts)
            runCatching {
                db.execSQL(
                    "INSERT INTO $TABLE_CHANNELS_FTS(docid, $COL_C_NAME) SELECT rowid, $COL_C_NAME FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ?",
                    arrayOf(playlistId)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            try {
                db.rawQuery("PRAGMA cache_size = -1500", null).close()
            } catch (_: Exception) {}
        }
        return totalInserted
    }

    private fun hasCachedChannelsLocked(db: SQLiteDatabase, playlistId: String): Boolean {
        val cursor = db.rawQuery(
            "SELECT 1 FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ? LIMIT 1",
            arrayOf(playlistId)
        )
        return cursor.use { it.moveToFirst() }
    }

    fun cachePlaylistChannels(playlistId: String, channels: List<Channel>) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            clearPlaylistDataLocked(db, playlistId)
            insertChannelsBatchLocked(db, playlistId, channels)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun migrateLegacyChannelsChunked(legacyDb: SQLiteDatabase, favoriteIds: Set<String>) {
        val cursor = legacyDb.rawQuery(
            "SELECT $COL_C_ID, $COL_C_PLAYLIST_ID, $COL_C_PLAYLIST_NAME, $COL_C_CHANNEL_NUMBER, $COL_C_NAME, $COL_C_LOGO_URL, $COL_C_GROUP_TITLE, $COL_C_STREAM_URL, $COL_C_IS_FAVORITE FROM $TABLE_CHANNELS",
            null
        )
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val sql = """
                INSERT OR REPLACE INTO $TABLE_CHANNELS (
                    $COL_C_ID, $COL_C_PLAYLIST_ID, $COL_C_PLAYLIST_NAME,
                    $COL_C_CHANNEL_NUMBER, $COL_C_NAME, $COL_C_LOGO_URL,
                    $COL_C_GROUP_TITLE, $COL_C_STREAM_URL, $COL_C_IS_FAVORITE
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
            val stmt = db.compileStatement(sql)
            val categoriesByPlaylist = HashMap<String, HashMap<String, Int>>()
            val playlistIds = HashSet<String>()
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val pid = c.getString(1)
                    val pName = c.getString(2)
                    val order = c.getLong(3)
                    val name = c.getString(4)
                    val logo = c.getString(5)
                    val grp = c.getString(6)
                    val url = c.getString(7)
                    val isFav = if (c.getInt(8) == 1 || favoriteIds.contains(id)) 1L else 0L

                    playlistIds.add(pid)
                    stmt.clearBindings()
                    stmt.bindString(1, id)
                    stmt.bindString(2, pid)
                    stmt.bindString(3, pName)
                    stmt.bindLong(4, order)
                    stmt.bindString(5, name)
                    if (logo != null) stmt.bindString(6, logo) else stmt.bindNull(6)
                    stmt.bindString(7, grp)
                    stmt.bindString(8, url)
                    stmt.bindLong(9, isFav)
                    stmt.executeInsert()

                    if (grp.isNotEmpty()) {
                        val map = categoriesByPlaylist.getOrPut(pid) { HashMap() }
                        map[grp] = (map[grp] ?: 0) + 1
                    }
                }
            }
            stmt.close()

            for ((pid, counts) in categoriesByPlaylist) {
                db.delete(TABLE_PLAYLIST_CATEGORIES, "$COL_PC_PLAYLIST_ID = ?", arrayOf(pid))
                insertCategoryCountsLocked(db, pid, counts)
            }
            for (pid in playlistIds) {
                db.execSQL(
                    "DELETE FROM $TABLE_CHANNELS_FTS WHERE docid IN (SELECT rowid FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ?)",
                    arrayOf(pid)
                )
                db.execSQL(
                    "INSERT INTO $TABLE_CHANNELS_FTS(docid, $COL_C_NAME) SELECT rowid, $COL_C_NAME FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ?",
                    arrayOf(pid)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun clearPlaylistDataLocked(db: SQLiteDatabase, playlistId: String) {
        synchronized(searchCacheLock) {
            searchSortOrderCache.clear()
            rankedSearchCache.clear()
        }
        runCatching {
            db.execSQL(
                "DELETE FROM $TABLE_CHANNELS_FTS WHERE docid IN (SELECT rowid FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ?)",
                arrayOf(playlistId)
            )
        }
        db.delete(TABLE_CHANNELS, "$COL_C_PLAYLIST_ID = ?", arrayOf(playlistId))
        db.delete(TABLE_PLAYLIST_CATEGORIES, "$COL_PC_PLAYLIST_ID = ?", arrayOf(playlistId))
    }

    private fun insertChannelsBatchLocked(
        db: SQLiteDatabase,
        playlistId: String,
        channels: List<Channel>
    ) {
        val sql = """
            INSERT OR REPLACE INTO $TABLE_CHANNELS (
                $COL_C_ID, $COL_C_PLAYLIST_ID, $COL_C_PLAYLIST_NAME,
                $COL_C_CHANNEL_NUMBER, $COL_C_NAME, $COL_C_LOGO_URL,
                $COL_C_GROUP_TITLE, $COL_C_STREAM_URL, $COL_C_IS_FAVORITE
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        val categoryCounts = HashMap<String, Int>(64)
        val statement = db.compileStatement(sql)
        try {
            var rowOrder = 1L
            for (ch in channels) {
                val order = if (ch.sortOrder > 0L) ch.sortOrder else rowOrder
                rowOrder++
                statement.clearBindings()
                statement.bindString(1, ch.id)
                statement.bindString(2, ch.playlistId)
                statement.bindString(3, ch.playlistName)
                statement.bindLong(4, order)
                statement.bindString(5, ch.name)
                if (ch.logoUrl != null) {
                    statement.bindString(6, ch.logoUrl)
                } else {
                    statement.bindNull(6)
                }
                statement.bindString(7, ch.groupTitle)
                statement.bindString(8, ch.streamUrl)
                statement.bindLong(9, if (ch.isFavorite) 1L else 0L)
                statement.executeInsert()

                if (ch.groupTitle.isNotEmpty()) {
                    categoryCounts[ch.groupTitle] = (categoryCounts[ch.groupTitle] ?: 0) + 1
                }
            }
        } finally {
            statement.close()
        }

        insertCategoryCountsLocked(db, playlistId, categoryCounts)
        runCatching {
            db.execSQL(
                "INSERT INTO $TABLE_CHANNELS_FTS(docid, $COL_C_NAME) SELECT rowid, $COL_C_NAME FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ?",
                arrayOf(playlistId)
            )
        }
    }

    private fun insertCategoryCountsLocked(
        db: SQLiteDatabase,
        playlistId: String,
        categoryCounts: Map<String, Int>
    ) {
        if (categoryCounts.isEmpty()) return
        val catStmt = db.compileStatement(
            "INSERT OR REPLACE INTO $TABLE_PLAYLIST_CATEGORIES($COL_PC_PLAYLIST_ID, $COL_PC_CATEGORY_NAME, $COL_PC_CHANNEL_COUNT) VALUES (?, ?, ?)"
        )
        try {
            for ((catName, cnt) in categoryCounts) {
                catStmt.clearBindings()
                catStmt.bindString(1, playlistId)
                catStmt.bindString(2, catName)
                catStmt.bindLong(3, cnt.toLong())
                catStmt.executeInsert()
            }
        } finally {
            catStmt.close()
        }
    }

    fun deletePlaylistCache(playlistId: String) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            clearPlaylistDataLocked(db, playlistId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        try {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).close()
        } catch (_: Exception) {}
    }

    fun renamePlaylistInCache(playlistId: String, newName: String) {
        val db = writableDatabase
        val cv = android.content.ContentValues().apply {
            put(COL_C_PLAYLIST_NAME, newName)
        }
        db.update(TABLE_CHANNELS, cv, "$COL_C_PLAYLIST_ID = ?", arrayOf(playlistId))
    }

    fun getChannelByIdFull(channelId: String): Channel? {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_CHANNELS,
            CHANNEL_FULL_COLUMNS,
            "$COL_C_ID = ?",
            arrayOf(channelId),
            null,
            null,
            null,
            "1"
        )
        val list = ArrayList<Channel>(1)
        cursor.use { c ->
            readChannelsFromCursor(c, list, includeLogos = true)
        }
        return list.firstOrNull()
    }

    fun setFavoriteInCache(channelId: String, isFavorite: Boolean) {
        val db = writableDatabase
        val cv = android.content.ContentValues().apply {
            put(COL_C_IS_FAVORITE, if (isFavorite) 1 else 0)
        }
        db.update(TABLE_CHANNELS, cv, "$COL_C_ID = ?", arrayOf(channelId))
    }

    fun hasCachedChannels(playlistId: String): Boolean {
        val db = readableDatabase
        val cursor = db.rawQuery(
            "SELECT 1 FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ? LIMIT 1",
            arrayOf(playlistId)
        )
        return cursor.use { it.moveToFirst() }
    }

    fun getCategories(playlistId: String): List<CategorySummary> {
        val list = mutableListOf<CategorySummary>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_PLAYLIST_CATEGORIES,
            arrayOf(COL_PC_CATEGORY_NAME, COL_PC_CHANNEL_COUNT),
            "$COL_PC_PLAYLIST_ID = ?",
            arrayOf(playlistId),
            null,
            null,
            "$COL_PC_CATEGORY_NAME ASC"
        )
        cursor.use {
            val groupIdx = it.getColumnIndexOrThrow(COL_PC_CATEGORY_NAME)
            val cntIdx = it.getColumnIndexOrThrow(COL_PC_CHANNEL_COUNT)
            while (it.moveToNext()) {
                list.add(CategorySummary(it.getString(groupIdx), it.getInt(cntIdx)))
            }
        }
        return list
    }

    private fun getMatchingSortOrders(
        db: SQLiteDatabase,
        playlistId: String,
        category: String?,
        prepared: SearchMatcher.PreparedQuery
    ): LongArray {
        val cacheKey = "$playlistId|${category.orEmpty()}|${prepared.normQuery}"
        synchronized(searchCacheLock) {
            searchSortOrderCache[cacheKey]?.let { return it }
        }

        // Single-flight coalescing: countJob + PagingSource fire concurrently on the same query.
        val mine = CompletableFuture<LongArray>()
        val existing = inFlightM3uSearches.putIfAbsent(cacheKey, mine)
        if (existing != null) {
            return existing.get()
        }

        try {
            val hasCat = !category.isNullOrEmpty()
            val scoredOrders = ArrayList<Long>()
            val scoredValues = ArrayList<Int>()

            fun collectFromCursor(cursor: Cursor) {
                cursor.use { c ->
                    while (c.moveToNext()) {
                        val order = c.getLong(0)
                        val name = c.getString(1)
                        val s = prepared.score(name)
                        if (s > 0) {
                            scoredOrders.add(order)
                            scoredValues.add(s)
                        }
                    }
                }
            }

            // Tier 1: Fast FTS4 prefix query (runs in ~2-12ms even on 200k+ channel playlists)
            val ftsQuery = ZenDatabaseHelper.buildFtsMatchQuery(prepared.rawQuery)
            if (ftsQuery != null) {
                runCatching {
                    val sql = if (hasCat) {
                        "SELECT c.$COL_C_CHANNEL_NUMBER, c.$COL_C_NAME FROM $TABLE_CHANNELS c " +
                            "INNER JOIN $TABLE_CHANNELS_FTS f ON c.rowid = f.docid " +
                            "WHERE f.$TABLE_CHANNELS_FTS MATCH ? AND c.$COL_C_PLAYLIST_ID = ? AND c.$COL_C_GROUP_TITLE = ?"
                    } else {
                        "SELECT c.$COL_C_CHANNEL_NUMBER, c.$COL_C_NAME FROM $TABLE_CHANNELS c " +
                            "INNER JOIN $TABLE_CHANNELS_FTS f ON c.rowid = f.docid " +
                            "WHERE f.$TABLE_CHANNELS_FTS MATCH ? AND c.$COL_C_PLAYLIST_ID = ?"
                    }
                    val args = if (hasCat) arrayOf(ftsQuery, playlistId, category!!) else arrayOf(ftsQuery, playlistId)
                    collectFromCursor(db.rawQuery(sql, args))
                }
            }

            // Tier 2: SQLite C-engine LIKE pre-filter catches mid-word substrings (e.g. "yzw" in "xyzw")
            if (scoredOrders.isEmpty() && prepared.tokens.isNotEmpty()) {
                val sql = StringBuilder("SELECT $COL_C_CHANNEL_NUMBER, $COL_C_NAME FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ?")
                val args = ArrayList<String>(prepared.tokens.size + 2)
                args.add(playlistId)
                if (hasCat) {
                    sql.append(" AND $COL_C_GROUP_TITLE = ?")
                    args.add(category!!)
                }
                for (t in prepared.tokens) {
                    val escaped = t.text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                    sql.append(" AND $COL_C_NAME LIKE ? ESCAPE '\\'")
                    args.add("%$escaped%")
                }
                runCatching {
                    collectFromCursor(db.rawQuery(sql.toString(), args.toTypedArray()))
                }
            }

            // Tier 3: Full normalized/fuzzy fallback (only when FTS4 + LIKE miss Arabic variants or typos)
            if (scoredOrders.isEmpty()) {
                val selection = if (hasCat) {
                    "$COL_C_PLAYLIST_ID = ? AND $COL_C_GROUP_TITLE = ?"
                } else {
                    "$COL_C_PLAYLIST_ID = ?"
                }
                val args = if (hasCat) arrayOf(playlistId, category!!) else arrayOf(playlistId)
                val cursor = db.query(
                    TABLE_CHANNELS,
                    arrayOf(COL_C_CHANNEL_NUMBER, COL_C_NAME),
                    selection,
                    args,
                    null,
                    null,
                    "$COL_C_CHANNEL_NUMBER ASC"
                )
                collectFromCursor(cursor)
            }

            val n = scoredOrders.size
            val sortedByKey = LongArray(n) { scoredOrders[it] }
            java.util.Arrays.sort(sortedByKey)

            val ranked = if (n <= 1) {
                sortedByKey.copyOf()
            } else {
                val indices = Array(n) { it }
                indices.sortWith { a, b ->
                    val cmp = scoredValues[b].compareTo(scoredValues[a])
                    if (cmp != 0) cmp else scoredOrders[a].compareTo(scoredOrders[b])
                }
                LongArray(n) { scoredOrders[indices[it]] }
            }

            synchronized(searchCacheLock) {
                if (searchSortOrderCache.size >= 16) {
                    val oldestKey = searchSortOrderCache.entries.iterator().next().key
                    searchSortOrderCache.remove(oldestKey)
                    rankedSearchCache.remove(oldestKey)
                }
                searchSortOrderCache[cacheKey] = sortedByKey
                rankedSearchCache[cacheKey] = ranked
            }
            mine.complete(sortedByKey)
            return sortedByKey
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            throw t
        } finally {
            inFlightM3uSearches.remove(cacheKey, mine)
        }
    }

    private fun getMatchingSortOrdersRanked(
        db: SQLiteDatabase,
        playlistId: String,
        category: String?,
        prepared: SearchMatcher.PreparedQuery
    ): LongArray {
        val cacheKey = "$playlistId|${category.orEmpty()}|${prepared.normQuery}"
        synchronized(searchCacheLock) {
            rankedSearchCache[cacheKey]?.let { return it }
        }
        getMatchingSortOrders(db, playlistId, category, prepared)
        synchronized(searchCacheLock) {
            return rankedSearchCache[cacheKey] ?: searchSortOrderCache[cacheKey] ?: LongArray(0)
        }
    }

    private fun lowerBound(arr: LongArray, target: Long): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBound(arr: LongArray, target: Long): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] <= target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun fetchChannelsBySortOrders(
        db: SQLiteDatabase,
        playlistId: String,
        category: String?,
        sortOrders: LongArray,
        startIndex: Int,
        endExclusive: Int,
        preserveInputOrder: Boolean = false
    ): List<Channel> {
        if (startIndex >= endExclusive || startIndex < 0 || endExclusive > sortOrders.size) {
            return emptyList()
        }
        val list = ArrayList<Channel>(endExclusive - startIndex)
        val hasCat = !category.isNullOrEmpty()
        var idx = startIndex
        while (idx < endExclusive) {
            val chunkEnd = minOf(idx + 400, endExclusive)
            val chunkLen = chunkEnd - idx
            val placeholders = StringBuilder(chunkLen * 2)
            val args = ArrayList<String>(chunkLen + if (hasCat) 2 else 1)
            args.add(playlistId)
            if (hasCat) args.add(category!!)

            val sql = StringBuilder("$COL_C_PLAYLIST_ID = ?")
            if (hasCat) sql.append(" AND $COL_C_GROUP_TITLE = ?")
            sql.append(" AND $COL_C_CHANNEL_NUMBER IN (")
            for (k in idx until chunkEnd) {
                if (k > idx) placeholders.append(',')
                placeholders.append('?')
                args.add(sortOrders[k].toString())
            }
            sql.append(placeholders).append(')')

            val cursor = db.query(
                TABLE_CHANNELS,
                CHANNEL_BROWSE_COLUMNS,
                sql.toString(),
                args.toTypedArray(),
                null,
                null,
                "$COL_C_CHANNEL_NUMBER ASC"
            )
            cursor.use { c ->
                readChannelsFromCursor(c, list, includeLogos = false)
            }
            idx = chunkEnd
        }
        if (preserveInputOrder && list.size > 1) {
            val byOrder = HashMap<Long, Channel>(list.size * 2)
            for (ch in list) byOrder[ch.sortOrder] = ch
            val ordered = ArrayList<Channel>(endExclusive - startIndex)
            for (k in startIndex until endExclusive) {
                byOrder[sortOrders[k]]?.let { ordered.add(it) }
            }
            return ordered
        }
        return list
    }

    private fun buildFilterClause(
        playlistId: String,
        category: String?,
        searchQuery: String?
    ): Pair<StringBuilder, MutableList<String>> {
        val selection = StringBuilder("$COL_C_PLAYLIST_ID = ?")
        val args = mutableListOf(playlistId)

        if (!category.isNullOrEmpty()) {
            selection.append(" AND $COL_C_GROUP_TITLE = ?")
            args.add(category)
        }

        if (!searchQuery.isNullOrBlank()) {
            val ftsMatch = ZenDatabaseHelper.buildFtsMatchQuery(searchQuery.trim())
            if (ftsMatch != null) {
                selection.append(" AND rowid IN (SELECT docid FROM $TABLE_CHANNELS_FTS WHERE $TABLE_CHANNELS_FTS MATCH ?)")
                args.add(ftsMatch)
            } else {
                selection.append(" AND $COL_C_NAME LIKE ?")
                args.add("%${searchQuery.trim()}%")
            }
        }
        return selection to args
    }

    fun getChannelCount(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null
    ): Int {
        val db = readableDatabase
        val prepared = SearchMatcher.prepare(searchQuery)
        if (prepared != null) {
            return getMatchingSortOrders(db, playlistId, category, prepared).size
        }
        val (selection, args) = buildFilterClause(playlistId, category, null)
        val cursor = db.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_CHANNELS WHERE $selection",
            args.toTypedArray()
        )
        return cursor.use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    fun getChannelCountCapped(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null,
        cap: Int = 10000
    ): Int {
        val db = readableDatabase
        val prepared = SearchMatcher.prepare(searchQuery)
        if (prepared != null) {
            return minOf(getMatchingSortOrders(db, playlistId, category, prepared).size, cap)
        }
        val (selection, args) = buildFilterClause(playlistId, category, null)
        val cursor = db.rawQuery(
            "SELECT COUNT(*) FROM (SELECT 1 FROM $TABLE_CHANNELS WHERE $selection LIMIT $cap)",
            args.toTypedArray()
        )
        return cursor.use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    fun getChannelsAfterKey(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null,
        afterSortOrder: Long,
        limit: Int
    ): List<Channel> {
        val db = readableDatabase
        val prepared = SearchMatcher.prepare(searchQuery)
        if (prepared != null) {
            val orders = getMatchingSortOrders(db, playlistId, category, prepared)
            val start = upperBound(orders, afterSortOrder)
            val end = minOf(start + limit, orders.size)
            return fetchChannelsBySortOrders(db, playlistId, category, orders, start, end)
        }

        val list = ArrayList<Channel>(limit)
        val (selection, args) = buildFilterClause(playlistId, category, null)
        selection.append(" AND $COL_C_CHANNEL_NUMBER > ?")
        args.add(afterSortOrder.toString())

        val cursor = db.query(
            TABLE_CHANNELS,
            CHANNEL_BROWSE_COLUMNS,
            selection.toString(),
            args.toTypedArray(),
            null,
            null,
            "$COL_C_CHANNEL_NUMBER ASC",
            limit.toString()
        )
        cursor.use { c ->
            readChannelsFromCursor(c, list, includeLogos = false)
        }
        return list
    }

    fun getChannelsBeforeKey(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null,
        beforeSortOrder: Long,
        limit: Int
    ): List<Channel> {
        val db = readableDatabase
        val prepared = SearchMatcher.prepare(searchQuery)
        if (prepared != null) {
            val orders = getMatchingSortOrders(db, playlistId, category, prepared)
            val end = lowerBound(orders, beforeSortOrder)
            val start = (end - limit).coerceAtLeast(0)
            return fetchChannelsBySortOrders(db, playlistId, category, orders, start, end)
        }

        val list = ArrayList<Channel>(limit)
        val (selection, args) = buildFilterClause(playlistId, category, null)
        selection.append(" AND $COL_C_CHANNEL_NUMBER < ?")
        args.add(beforeSortOrder.toString())

        val cursor = db.query(
            TABLE_CHANNELS,
            CHANNEL_BROWSE_COLUMNS,
            selection.toString(),
            args.toTypedArray(),
            null,
            null,
            "$COL_C_CHANNEL_NUMBER DESC",
            limit.toString()
        )
        cursor.use { c ->
            readChannelsFromCursor(c, list, includeLogos = false)
        }
        list.reverse()
        return list
    }

    fun getChannelsPage(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null,
        limit: Int,
        offset: Int
    ): List<Channel> {
        val db = readableDatabase
        val prepared = SearchMatcher.prepare(searchQuery)
        if (prepared != null) {
            val orders = getMatchingSortOrdersRanked(db, playlistId, category, prepared)
            val safeOffset = offset.coerceAtLeast(0)
            val end = minOf(safeOffset + limit, orders.size)
            return fetchChannelsBySortOrders(db, playlistId, category, orders, safeOffset, end, preserveInputOrder = true)
        }

        val list = ArrayList<Channel>(limit)
        val (selection, args) = buildFilterClause(playlistId, category, null)

        val cursor = db.query(
            TABLE_CHANNELS,
            CHANNEL_BROWSE_COLUMNS,
            selection.toString(),
            args.toTypedArray(),
            null,
            null,
            "$COL_C_CHANNEL_NUMBER ASC",
            "$offset, $limit"
        )
        cursor.use { c ->
            readChannelsFromCursor(c, list, includeLogos = false)
        }
        return list
    }

    fun getChannelsWithLogos(
        playlistId: String,
        category: String? = null,
        limit: Int = 2000
    ): List<Channel> {
        val list = ArrayList<Channel>(limit.coerceAtMost(256))
        val db = readableDatabase
        val (selection, args) = buildFilterClause(playlistId, category, searchQuery = null)

        val cursor = db.query(
            TABLE_CHANNELS,
            CHANNEL_FULL_COLUMNS,
            selection.toString(),
            args.toTypedArray(),
            null,
            null,
            "$COL_C_CHANNEL_NUMBER ASC",
            limit.coerceAtLeast(1).toString()
        )
        cursor.use { c ->
            readChannelsFromCursor(c, list, includeLogos = true)
        }
        return list
    }

    fun getBeinCandidateChannels(
        playlistId: String,
        category: String? = null
    ): List<Channel> {
        val db = readableDatabase
        val selection = StringBuilder("$COL_C_PLAYLIST_ID = ?")
        val args = ArrayList<String>(2)
        args.add(playlistId)
        if (!category.isNullOrEmpty()) {
            selection.append(" AND $COL_C_GROUP_TITLE = ?")
            args.add(category)
        }
        selection.append(
            " AND (LOWER($COL_C_NAME) LIKE '%bein%' OR $COL_C_NAME LIKE '%بين%' OR $COL_C_NAME LIKE '%بي ان%' OR $COL_C_NAME LIKE '%بي إن%' OR LOWER($COL_C_NAME) LIKE '%b.e.i.n%')"
        )
        val list = ArrayList<Channel>(64)
        val cursor = db.query(
            TABLE_CHANNELS,
            CHANNEL_BROWSE_COLUMNS,
            selection.toString(),
            args.toTypedArray(),
            null,
            null,
            "$COL_C_CHANNEL_NUMBER ASC"
        )
        cursor.use { c ->
            readChannelsFromCursor(c, list, includeLogos = false)
        }
        return list
    }

    fun getChannels(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null
    ): List<Channel> {
        val db = readableDatabase
        val prepared = SearchMatcher.prepare(searchQuery)
        if (prepared != null) {
            val orders = getMatchingSortOrdersRanked(db, playlistId, category, prepared)
            return fetchChannelsBySortOrders(db, playlistId, category, orders, 0, orders.size, preserveInputOrder = true)
        }

        val list = mutableListOf<Channel>()
        val (selection, args) = buildFilterClause(playlistId, category, null)

        val cursor = db.query(
            TABLE_CHANNELS,
            CHANNEL_BROWSE_COLUMNS,
            selection.toString(),
            args.toTypedArray(),
            null,
            null,
            "$COL_C_CHANNEL_NUMBER ASC"
        )
        cursor.use { c ->
            readChannelsFromCursor(c, list, includeLogos = false)
        }
        return list
    }

    private fun readChannelsFromCursor(
        cursor: Cursor,
        outList: MutableList<Channel>,
        includeLogos: Boolean
    ) {
        val idIdx = cursor.getColumnIndexOrThrow(COL_C_ID)
        val pIdIdx = cursor.getColumnIndexOrThrow(COL_C_PLAYLIST_ID)
        val pNameIdx = cursor.getColumnIndexOrThrow(COL_C_PLAYLIST_NAME)
        val orderIdx = cursor.getColumnIndexOrThrow(COL_C_CHANNEL_NUMBER)
        val nameIdx = cursor.getColumnIndexOrThrow(COL_C_NAME)
        val logoIdx = if (includeLogos) cursor.getColumnIndex(COL_C_LOGO_URL) else -1
        val groupIdx = cursor.getColumnIndexOrThrow(COL_C_GROUP_TITLE)
        val urlIdx = cursor.getColumnIndexOrThrow(COL_C_STREAM_URL)
        val favIdx = cursor.getColumnIndexOrThrow(COL_C_IS_FAVORITE)

        val playlistIdPool = HashMap<String, String>(4)
        val playlistNamePool = HashMap<String, String>(4)
        val groupPool = HashMap<String, String>(32)

        while (cursor.moveToNext()) {
            val rawPid = cursor.getString(pIdIdx)
            val rawPName = cursor.getString(pNameIdx)
            val rawGroup = cursor.getString(groupIdx)
            outList.add(
                Channel(
                    id = cursor.getString(idIdx),
                    playlistId = playlistIdPool.getOrPut(rawPid) { rawPid },
                    playlistName = playlistNamePool.getOrPut(rawPName) { rawPName },
                    name = cursor.getString(nameIdx),
                    logoUrl = if (logoIdx >= 0) cursor.getString(logoIdx) else null,
                    groupTitle = if (rawGroup.isEmpty()) "" else groupPool.getOrPut(rawGroup) { rawGroup },
                    streamUrl = cursor.getString(urlIdx),
                    isFavorite = cursor.getInt(favIdx) == 1,
                    sortOrder = cursor.getLong(orderIdx)
                )
            )
        }
    }
}
