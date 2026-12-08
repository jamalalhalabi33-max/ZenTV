package com.example.data.db

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.data.model.CategorySummary
import com.example.data.model.Channel
import com.example.data.parser.M3uParser
import com.example.data.search.SearchMatcher
import java.io.File
import java.io.InputStream

/**
 * Dedicated App-Cache SQLite store (`cacheDir/zentv_playlist_cache.db`) holding parsed playlists,
 * categories, and FTS4 search index so added playlists never re-download or re-parse.
 * Does NOT cache channel logo image files—browse queries omit logo URLs to minimize RAM.
 */
class PlaylistCacheHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    getCacheDbPath(context.applicationContext),
    null,
    CACHE_DB_VERSION
) {

    companion object {
        private const val CACHE_DB_FILENAME = "zentv_playlist_cache.db"
        private const val CACHE_DB_VERSION = 2

        private const val TABLE_CHANNELS = "channels"
        private const val TABLE_CHANNELS_FTS = "channels_fts"
        private const val TABLE_PLAYLIST_CATEGORIES = "playlist_categories"
        private const val TABLE_STALKER_CACHE = "stalker_cache"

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

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createStalkerCacheTable(db)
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
        try {
            val db = writableDatabase
            db.delete(TABLE_STALKER_CACHE, "portal_id = ?", arrayOf(portalId))
        } catch (_: Exception) {}
    }

    fun cachePlaylistStreaming(
        playlistId: String,
        playlistName: String,
        inputStream: InputStream,
        existingFavoriteIds: Set<String>
    ): Int {
        val db = writableDatabase
        var totalInserted = 0
        db.beginTransactionNonExclusive()
        try {
            try {
                db.rawQuery("PRAGMA cache_size = -8000", null).close()
            } catch (_: Exception) {}

            clearPlaylistDataLocked(db, playlistId)

            val sql = """
                INSERT INTO $TABLE_CHANNELS (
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
                    statement.bindLong(9, if (existingFavoriteIds.contains(id)) 1L else 0L)
                    statement.executeInsert()

                    if (groupTitle.isNotEmpty()) {
                        categoryCounts[groupTitle] = (categoryCounts[groupTitle] ?: 0) + 1
                    }
                }
            } finally {
                statement.close()
            }

            insertCategoryCountsLocked(db, playlistId, categoryCounts)
            db.execSQL(
                "INSERT INTO $TABLE_CHANNELS_FTS(docid, $COL_C_NAME) SELECT rowid, $COL_C_NAME FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ?",
                arrayOf(playlistId)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            try {
                db.rawQuery("PRAGMA cache_size = -1500", null).close()
            } catch (_: Exception) {}
        }
        return totalInserted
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
        }
        db.execSQL(
            "DELETE FROM $TABLE_CHANNELS_FTS WHERE docid IN (SELECT rowid FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ?)",
            arrayOf(playlistId)
        )
        db.delete(TABLE_CHANNELS, "$COL_C_PLAYLIST_ID = ?", arrayOf(playlistId))
        db.delete(TABLE_PLAYLIST_CATEGORIES, "$COL_PC_PLAYLIST_ID = ?", arrayOf(playlistId))
    }

    private fun insertChannelsBatchLocked(
        db: SQLiteDatabase,
        playlistId: String,
        channels: List<Channel>
    ) {
        val sql = """
            INSERT INTO $TABLE_CHANNELS (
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
        db.execSQL(
            "INSERT INTO $TABLE_CHANNELS_FTS(docid, $COL_C_NAME) SELECT rowid, $COL_C_NAME FROM $TABLE_CHANNELS WHERE $COL_C_PLAYLIST_ID = ?",
            arrayOf(playlistId)
        )
    }

    private fun insertCategoryCountsLocked(
        db: SQLiteDatabase,
        playlistId: String,
        categoryCounts: Map<String, Int>
    ) {
        if (categoryCounts.isEmpty()) return
        val catStmt = db.compileStatement(
            "INSERT INTO $TABLE_PLAYLIST_CATEGORIES($COL_PC_PLAYLIST_ID, $COL_PC_CATEGORY_NAME, $COL_PC_CHANNEL_COUNT) VALUES (?, ?, ?)"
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

        val selection = if (!category.isNullOrEmpty()) {
            "$COL_C_PLAYLIST_ID = ? AND $COL_C_GROUP_TITLE = ?"
        } else {
            "$COL_C_PLAYLIST_ID = ?"
        }
        val args = if (!category.isNullOrEmpty()) {
            arrayOf(playlistId, category)
        } else {
            arrayOf(playlistId)
        }

        var buffer = LongArray(64)
        var count = 0
        val cursor = db.query(
            TABLE_CHANNELS,
            arrayOf(COL_C_CHANNEL_NUMBER, COL_C_NAME),
            selection,
            args,
            null,
            null,
            "$COL_C_CHANNEL_NUMBER ASC"
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                val order = c.getLong(0)
                val name = c.getString(1)
                if (prepared.score(name) > 0) {
                    if (count == buffer.size) {
                        buffer = buffer.copyOf(buffer.size * 2)
                    }
                    buffer[count++] = order
                }
            }
        }

        val result = if (count == buffer.size) buffer else buffer.copyOf(count)
        synchronized(searchCacheLock) {
            if (searchSortOrderCache.size >= 16) {
                val oldestKey = searchSortOrderCache.entries.iterator().next().key
                searchSortOrderCache.remove(oldestKey)
            }
            searchSortOrderCache[cacheKey] = result
        }
        return result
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
        endExclusive: Int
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
            val orders = getMatchingSortOrders(db, playlistId, category, prepared)
            val safeOffset = offset.coerceAtLeast(0)
            val end = minOf(safeOffset + limit, orders.size)
            return fetchChannelsBySortOrders(db, playlistId, category, orders, safeOffset, end)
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

    fun getChannels(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null
    ): List<Channel> {
        val db = readableDatabase
        val prepared = SearchMatcher.prepare(searchQuery)
        if (prepared != null) {
            val orders = getMatchingSortOrders(db, playlistId, category, prepared)
            return fetchChannelsBySortOrders(db, playlistId, category, orders, 0, orders.size)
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
