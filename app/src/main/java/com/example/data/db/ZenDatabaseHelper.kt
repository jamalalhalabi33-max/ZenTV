package com.example.data.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.data.model.CategorySummary
import com.example.data.model.Channel
import com.example.data.model.FavoriteCategory
import com.example.data.model.Playlist
import com.example.data.model.SourceNameResolver
import com.example.data.search.SearchMatcher
import com.example.data.stalker.StalkerFavorite
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaType
import com.example.data.stalker.StalkerPortal
import java.io.InputStream

data class FavoriteToggleResult(
    val isFavorite: Boolean,
    val logoUrl: String?
)

data class LogoEnrichmentCandidate(
    val sourceTable: String,
    val rowId: String,
    val channelName: String,
    val categoryTitle: String?,
    val portalOrPlaylistName: String?
)

data class CachedAiLogoEntry(
    val normalizedName: String,
    val resolvedLogoUrl: String?,
    val status: Int,
    val updatedAt: Long
)

data class FavoriteCategoryDestination(
    val favCategoryId: String,
    val title: String,
    val subtitle: String,
    val sourceType: String
)

data class FavoriteCategoryAddResult(
    val added: Boolean,
    val alreadyExists: Boolean,
    val logoUrl: String?
)

/**
 * Persistent app registry & Favorites store (`zentv.db`) paired with App-Cache playlist storage
 * ([PlaylistCacheHelper] in `cacheDir/zentv_playlist_cache.db`).
 *
 * - Full playlists, categories, and FTS4 search index are cached inside `cacheDir`.
 * - Favorite channels (and their logo URLs), favorite categories, and channels+logos inside favorite
 *   categories remain permanently saved in `zentv.db`.
 */
class ZenDatabaseHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {

    private val appContext = context.applicationContext
    val playlistCache: PlaylistCacheHelper = PlaylistCacheHelper(appContext)

    @Volatile
    private var legacyChannelsChecked = false

    companion object {
        private const val DATABASE_NAME = "zentv.db"
        private const val DATABASE_VERSION = 14

        const val TABLE_PLAYLISTS = "playlists"
        const val TABLE_FAVORITE_CHANNELS = "favorite_channels"
        const val TABLE_FAVORITE_CATEGORIES = "favorite_categories"
        const val TABLE_STALKER_PORTALS = "stalker_portals"
        const val TABLE_STALKER_FAVORITES = "stalker_favorites"
        const val TABLE_CACHED_FAV_CAT_ITEMS = "cached_favorite_category_items"
        const val TABLE_CHANNEL_LOGO_AI_CACHE = "channel_logo_ai_cache"
        private const val LEGACY_TABLE_CHANNELS = "channels"

        const val LOGO_STATUS_UNCHECKED = 0
        const val LOGO_STATUS_RESOLVED = 1
        const val LOGO_STATUS_NOT_FOUND = 2

        const val ENC_STK_ROW_PREFIX = "__STK_ROW__:"
        const val ENC_M3U_PORTAL_PREFIX = "__M3U_SRC__:"
        const val CUSTOM_STREAM_URL_PREFIX = "__ZEN_URL__:"

        fun encodeCustomStreamUrl(url: String): String = "$CUSTOM_STREAM_URL_PREFIX${url.trim()}"

        fun decodeCustomStreamUrl(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            if (!raw.startsWith(CUSTOM_STREAM_URL_PREFIX)) return null
            return raw.removePrefix(CUSTOM_STREAM_URL_PREFIX).trim().takeIf { it.isNotEmpty() }
        }

        fun isPlayableStreamUrl(raw: String?): Boolean {
            val cleaned = com.example.data.stalker.StalkerPortalClient
                .cleanCommandPrefix(raw.orEmpty())
                .trim()
            return cleaned.isNotBlank() && (
                cleaned.startsWith("http://", ignoreCase = true) ||
                    cleaned.startsWith("https://", ignoreCase = true) ||
                    cleaned.startsWith("rtsp://", ignoreCase = true) ||
                    cleaned.startsWith("rtmp://", ignoreCase = true) ||
                    cleaned.startsWith("udp://", ignoreCase = true) ||
                    cleaned.startsWith("rtp://", ignoreCase = true) ||
                    cleaned.startsWith("mms://", ignoreCase = true)
                )
        }

        private const val PREF_FAV_CAT_META = "zentv_fav_cat_meta"

        private const val COL_P_ID = "id"
        private const val COL_P_NAME = "name"
        private const val COL_P_SOURCE_TYPE = "source_type"
        private const val COL_P_SOURCE_PATH = "source_path"
        private const val COL_P_CHANNEL_COUNT = "channel_count"
        private const val COL_P_CREATED_AT = "created_at"

        private const val COL_C_ID = "id"
        private const val COL_C_PLAYLIST_ID = "playlist_id"
        private const val COL_C_PLAYLIST_NAME = "playlist_name"
        private const val COL_C_CHANNEL_NUMBER = "channel_number"
        private const val COL_C_NAME = "name"
        private const val COL_C_LOGO_URL = "logo_url"
        private const val COL_C_GROUP_TITLE = "group_title"
        private const val COL_C_STREAM_URL = "stream_url"
        private const val COL_C_CREATED_AT = "created_at"

        private const val COL_FC_ID = "id"
        private const val COL_FC_PLAYLIST_ID = "playlist_id"
        private const val COL_FC_PLAYLIST_NAME = "playlist_name"
        private const val COL_FC_CATEGORY_NAME = "category_name"
        private const val COL_FC_DISPLAY_NAME = "display_name"
        private const val COL_FC_IS_ALL_CHANNELS = "is_all_channels"
        private const val COL_FC_CHANNEL_COUNT = "channel_count"
        private const val COL_FC_CREATED_AT = "created_at"
        private const val COL_FC_COLOR_KEY = "color_key"

        @Volatile
        private var instance: ZenDatabaseHelper? = null

        fun getInstance(context: Context): ZenDatabaseHelper {
            return instance ?: synchronized(this) {
                instance ?: ZenDatabaseHelper(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Builds a safe FTS4 prefix query string like `bein* sports*`.
         * Returns null when there are zero searchable alphanumeric tokens (falls back to LIKE safely).
         */
        fun buildFtsMatchQuery(rawQuery: String): String? {
            val sb = StringBuilder(rawQuery.length + 8)
            var inToken = false
            for (i in rawQuery.indices) {
                val c = rawQuery[i]
                if (c.isLetterOrDigit()) {
                    sb.append(c.lowercaseChar())
                    inToken = true
                } else if (inToken) {
                    sb.append("* ")
                    inToken = false
                }
            }
            if (inToken) {
                sb.append('*')
            } else if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
                sb.setLength(sb.length - 1)
            }
            return if (sb.isEmpty()) null else sb.toString()
        }

        private val REGEX_4K_8K = Regex(
            "(?:^|[^A-Za-z0-9]|(?<=UHD|FHD|HD|SD|TV|VIP|RAW))[48][kK](?=$|[^A-Za-z0-9]|UHD|FHD|HD|SD|TV)"
        )

        fun is4kOr8kChannelName(rawName: String): Boolean {
            if (rawName.isBlank()) return false
            return REGEX_4K_8K.containsMatchIn(rawName)
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        try {
            db.rawQuery("PRAGMA synchronous = NORMAL", null).close()
            db.rawQuery("PRAGMA cache_size = -512", null).close()
            db.rawQuery("PRAGMA mmap_size = 0", null).close()
            db.rawQuery("PRAGMA temp_store = MEMORY", null).close()
        } catch (_: Exception) {}
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_PLAYLISTS (
                $COL_P_ID TEXT PRIMARY KEY,
                $COL_P_NAME TEXT NOT NULL,
                $COL_P_SOURCE_TYPE TEXT NOT NULL,
                $COL_P_SOURCE_PATH TEXT NOT NULL,
                $COL_P_CHANNEL_COUNT INTEGER NOT NULL DEFAULT 0,
                $COL_P_CREATED_AT INTEGER NOT NULL
            )
            """.trimIndent()
        )
        createFavoriteChannelsTable(db)
        createFavoriteCategoriesTable(db)
        createStalkerPortalsTable(db)
        createStalkerFavoritesTable(db)
        createCachedFavoriteCategoryItemsTable(db)
        createChannelLogoAiCacheTable(db)
        legacyChannelsChecked = true
    }

    private fun createFavoriteChannelsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_FAVORITE_CHANNELS (
                $COL_C_ID TEXT PRIMARY KEY,
                $COL_C_PLAYLIST_ID TEXT NOT NULL,
                $COL_C_PLAYLIST_NAME TEXT NOT NULL,
                $COL_C_CHANNEL_NUMBER INTEGER NOT NULL DEFAULT 0,
                $COL_C_NAME TEXT NOT NULL,
                $COL_C_LOGO_URL TEXT,
                has_provider_logo INTEGER NOT NULL DEFAULT 0,
                ai_logo_status INTEGER NOT NULL DEFAULT 0,
                $COL_C_GROUP_TITLE TEXT NOT NULL DEFAULT '',
                $COL_C_STREAM_URL TEXT NOT NULL,
                $COL_C_CREATED_AT INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_fav_ch_order ON $TABLE_FAVORITE_CHANNELS ($COL_C_CHANNEL_NUMBER, $COL_C_PLAYLIST_NAME)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_fav_ch_playlist ON $TABLE_FAVORITE_CHANNELS ($COL_C_PLAYLIST_ID)")
    }

    private fun createFavoriteCategoriesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_FAVORITE_CATEGORIES (
                $COL_FC_ID TEXT PRIMARY KEY,
                $COL_FC_PLAYLIST_ID TEXT NOT NULL,
                $COL_FC_PLAYLIST_NAME TEXT NOT NULL,
                $COL_FC_CATEGORY_NAME TEXT NOT NULL,
                $COL_FC_DISPLAY_NAME TEXT,
                $COL_FC_IS_ALL_CHANNELS INTEGER NOT NULL DEFAULT 0,
                $COL_FC_CHANNEL_COUNT INTEGER NOT NULL DEFAULT 0,
                $COL_FC_CREATED_AT INTEGER NOT NULL,
                $COL_FC_COLOR_KEY TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_fc_playlist ON $TABLE_FAVORITE_CATEGORIES ($COL_FC_PLAYLIST_ID)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) {
            createFavoriteCategoriesTable(db)
        }
        if (oldVersion < 7) {
            createFavoriteChannelsTable(db)
            if (tableExists(db, LEGACY_TABLE_CHANNELS)) {
                db.execSQL(
                    """
                    INSERT OR REPLACE INTO $TABLE_FAVORITE_CHANNELS (
                        $COL_C_ID, $COL_C_PLAYLIST_ID, $COL_C_PLAYLIST_NAME,
                        $COL_C_CHANNEL_NUMBER, $COL_C_NAME, $COL_C_LOGO_URL,
                        $COL_C_GROUP_TITLE, $COL_C_STREAM_URL, $COL_C_CREATED_AT
                    )
                    SELECT $COL_C_ID, $COL_C_PLAYLIST_ID, $COL_C_PLAYLIST_NAME,
                           $COL_C_CHANNEL_NUMBER, $COL_C_NAME, $COL_C_LOGO_URL,
                           $COL_C_GROUP_TITLE, $COL_C_STREAM_URL, 0
                    FROM $LEGACY_TABLE_CHANNELS
                    WHERE is_favorite = 1
                    """.trimIndent()
                )
            }
        }
        if (oldVersion < 8) {
            createStalkerPortalsTable(db)
            createStalkerFavoritesTable(db)
        }
        if (oldVersion < 9) {
            ensureColumnExists(db, TABLE_FAVORITE_CHANNELS, "has_provider_logo", "INTEGER NOT NULL DEFAULT 0")
            ensureColumnExists(db, TABLE_FAVORITE_CHANNELS, "ai_logo_status", "INTEGER NOT NULL DEFAULT 0")
            ensureColumnExists(db, TABLE_STALKER_FAVORITES, "has_provider_logo", "INTEGER NOT NULL DEFAULT 0")
            ensureColumnExists(db, TABLE_STALKER_FAVORITES, "ai_logo_status", "INTEGER NOT NULL DEFAULT 0")
            db.execSQL(
                "UPDATE $TABLE_FAVORITE_CHANNELS SET has_provider_logo = 1, ai_logo_status = 1 WHERE $COL_C_LOGO_URL IS NOT NULL AND TRIM($COL_C_LOGO_URL) != ''"
            )
            db.execSQL(
                "UPDATE $TABLE_STALKER_FAVORITES SET has_provider_logo = 1, ai_logo_status = 1 WHERE logo_url IS NOT NULL AND TRIM(logo_url) != ''"
            )
            createCachedFavoriteCategoryItemsTable(db)
            createChannelLogoAiCacheTable(db)
        }
        if (oldVersion < 10) {
            ensureColumnExists(db, TABLE_FAVORITE_CATEGORIES, COL_FC_DISPLAY_NAME, "TEXT")
        }
        if (oldVersion < 11) {
            ensureColumnExists(db, TABLE_STALKER_PORTALS, "stb_model", "TEXT NOT NULL DEFAULT 'MAG420'")
        }
        if (oldVersion < 12) {
            ensureColumnExists(db, TABLE_FAVORITE_CATEGORIES, COL_FC_COLOR_KEY, "TEXT")
            ensureColumnExists(db, TABLE_STALKER_FAVORITES, "color_key", "TEXT")
        }
        if (oldVersion < 13) {
            db.execSQL(
                "UPDATE $TABLE_STALKER_PORTALS SET stb_model = 'MAG420' WHERE stb_model IS NULL OR TRIM(stb_model) = '' OR UPPER(REPLACE(stb_model, ' ', '')) = 'MAG424'"
            )
        }
        if (oldVersion < 14) {
            ensureColumnExists(db, TABLE_STALKER_PORTALS, "expiration_date", "TEXT")
        }
    }

    private fun ensureColumnExists(db: SQLiteDatabase, table: String, column: String, definition: String) {
        val cursor = db.rawQuery("PRAGMA table_info($table)", null)
        var exists = false
        cursor.use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx).equals(column, ignoreCase = true)) {
                    exists = true
                    break
                }
            }
        }
        if (!exists) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
        }
    }

    private fun createStalkerPortalsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_STALKER_PORTALS (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                portal_url TEXT NOT NULL,
                endpoint_url TEXT,
                mac_address TEXT NOT NULL,
                serial_number TEXT NOT NULL,
                device_id TEXT NOT NULL,
                last_token TEXT,
                created_at INTEGER NOT NULL,
                stb_model TEXT NOT NULL DEFAULT 'MAG420',
                expiration_date TEXT
            )
            """.trimIndent()
        )
    }

    private fun createStalkerFavoritesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_STALKER_FAVORITES (
                id TEXT PRIMARY KEY,
                portal_id TEXT NOT NULL,
                portal_name TEXT NOT NULL,
                media_type TEXT NOT NULL,
                item_kind TEXT NOT NULL,
                item_id TEXT NOT NULL,
                category_id TEXT NOT NULL DEFAULT '',
                parent_id TEXT NOT NULL DEFAULT '',
                name TEXT NOT NULL,
                cmd TEXT NOT NULL DEFAULT '',
                parent_cmd TEXT NOT NULL DEFAULT '',
                series_number INTEGER NOT NULL DEFAULT 0,
                logo_url TEXT,
                has_provider_logo INTEGER NOT NULL DEFAULT 0,
                ai_logo_status INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                color_key TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sf_portal ON $TABLE_STALKER_FAVORITES (portal_id)")
    }

    private fun createCachedFavoriteCategoryItemsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_CACHED_FAV_CAT_ITEMS (
                id TEXT PRIMARY KEY,
                fav_category_id TEXT NOT NULL,
                source_type TEXT NOT NULL,
                portal_or_playlist_id TEXT NOT NULL,
                portal_or_playlist_name TEXT NOT NULL DEFAULT '',
                media_type TEXT NOT NULL DEFAULT 'ITV',
                item_kind TEXT NOT NULL DEFAULT 'CHANNEL',
                item_id TEXT NOT NULL,
                category_id TEXT NOT NULL DEFAULT '',
                parent_id TEXT NOT NULL DEFAULT '',
                sort_order INTEGER NOT NULL DEFAULT 0,
                name TEXT NOT NULL,
                logo_url TEXT,
                has_provider_logo INTEGER NOT NULL DEFAULT 0,
                ai_logo_status INTEGER NOT NULL DEFAULT 0,
                group_title TEXT NOT NULL DEFAULT '',
                stream_url TEXT NOT NULL DEFAULT '',
                cmd TEXT NOT NULL DEFAULT '',
                parent_cmd TEXT NOT NULL DEFAULT '',
                year TEXT NOT NULL DEFAULT '',
                rating TEXT NOT NULL DEFAULT '',
                description TEXT NOT NULL DEFAULT '',
                movie_id TEXT NOT NULL DEFAULT '',
                season_id TEXT NOT NULL DEFAULT '',
                series_number INTEGER NOT NULL DEFAULT 0,
                has_files INTEGER NOT NULL DEFAULT 0,
                stream_id TEXT NOT NULL DEFAULT '',
                container_extension TEXT NOT NULL DEFAULT '',
                subtitle_url TEXT,
                series_numbers_json TEXT NOT NULL DEFAULT '[]',
                created_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cfci_cat_order ON $TABLE_CACHED_FAV_CAT_ITEMS (fav_category_id, sort_order)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cfci_source ON $TABLE_CACHED_FAV_CAT_ITEMS (portal_or_playlist_id)")
    }

    private fun createChannelLogoAiCacheTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_CHANNEL_LOGO_AI_CACHE (
                normalized_name TEXT PRIMARY KEY,
                resolved_logo_url TEXT,
                status INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    private fun ensureLegacyChannelsMigrated() {
        if (legacyChannelsChecked) return
        synchronized(this) {
            if (legacyChannelsChecked) return
            val db = writableDatabase
            if (tableExists(db, LEGACY_TABLE_CHANNELS)) {
                val favIds = getFavoriteChannelIdsLocked(db)
                playlistCache.migrateLegacyChannelsChunked(db, favIds)
                db.execSQL("DROP TABLE IF EXISTS channels_fts")
                db.execSQL("DROP TABLE IF EXISTS playlist_categories")
                db.execSQL("DROP TABLE IF EXISTS $LEGACY_TABLE_CHANNELS")
                try {
                    db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).close()
                } catch (_: Exception) {}
            }
            legacyChannelsChecked = true
        }
    }

    private fun tableExists(db: SQLiteDatabase, tableName: String): Boolean {
        val cursor = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
            arrayOf(tableName)
        )
        return cursor.use { it.moveToFirst() }
    }

    /**
     * Collects all existing playlist and Stalker portal names (lowercased, trimmed) so new/renamed
     * sources never share duplicate names.
     */
    fun getAllSourceNamesLower(
        excludePlaylistId: String? = null,
        excludePortalId: String? = null
    ): MutableSet<String> {
        ensureLegacyChannelsMigrated()
        val names = HashSet<String>(64)
        val db = readableDatabase
        val playlistQuery = if (excludePlaylistId != null) {
            db.rawQuery("SELECT $COL_P_NAME FROM $TABLE_PLAYLISTS WHERE $COL_P_ID != ?", arrayOf(excludePlaylistId))
        } else {
            db.rawQuery("SELECT $COL_P_NAME FROM $TABLE_PLAYLISTS", null)
        }
        playlistQuery.use { c ->
            while (c.moveToNext()) {
                val n = c.getString(0)
                if (!n.isNullOrBlank()) names.add(SourceNameResolver.normalizeKey(n))
            }
        }
        val portalQuery = if (excludePortalId != null) {
            db.rawQuery("SELECT name FROM $TABLE_STALKER_PORTALS WHERE id != ?", arrayOf(excludePortalId))
        } else {
            db.rawQuery("SELECT name FROM $TABLE_STALKER_PORTALS", null)
        }
        portalQuery.use { c ->
            while (c.moveToNext()) {
                val n = c.getString(0)
                if (!n.isNullOrBlank()) names.add(SourceNameResolver.normalizeKey(n))
            }
        }
        return names
    }

    fun resolveUniqueSourceName(
        desiredName: String,
        excludePlaylistId: String? = null,
        excludePortalId: String? = null,
        fallback: String = "Source"
    ): String {
        val existing = getAllSourceNamesLower(
            excludePlaylistId = excludePlaylistId,
            excludePortalId = excludePortalId
        )
        return SourceNameResolver.resolveUniqueName(desiredName, existing, fallback)
    }

    /**
     * Streams an M3U InputStream directly into App-Cache SQLite (`cacheDir/zentv_playlist_cache.db`)
     * without caching any channel logos, and registers the playlist in `zentv.db`.
     */
    fun insertPlaylistStreaming(
        playlistId: String,
        name: String,
        sourceType: String,
        sourcePath: String,
        inputStream: InputStream,
        alreadyUniqueName: Boolean = false
    ): Playlist {
        ensureLegacyChannelsMigrated()
        val finalName = if (alreadyUniqueName) {
            name.trim().ifEmpty { "Playlist" }
        } else {
            resolveUniqueSourceName(
                desiredName = name,
                excludePlaylistId = playlistId,
                fallback = "Playlist"
            )
        }
        val createdAt = System.currentTimeMillis()
        val db = writableDatabase
        val existingFavIds = getFavoriteChannelIdsLocked(db)

        val totalInserted = playlistCache.cachePlaylistStreaming(
            playlistId = playlistId,
            playlistName = finalName,
            inputStream = inputStream,
            existingFavoriteIds = existingFavIds
        )

        val cv = ContentValues().apply {
            put(COL_P_ID, playlistId)
            put(COL_P_NAME, finalName)
            put(COL_P_SOURCE_TYPE, sourceType)
            put(COL_P_SOURCE_PATH, sourcePath)
            put(COL_P_CHANNEL_COUNT, totalInserted)
            put(COL_P_CREATED_AT, createdAt)
        }
        db.insertWithOnConflict(TABLE_PLAYLISTS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)

        return Playlist(
            id = playlistId,
            name = finalName,
            sourceType = sourceType,
            sourcePath = sourcePath,
            channelCount = totalInserted,
            createdAt = createdAt
        )
    }

    fun insertPlaylist(playlist: Playlist, channels: List<Channel>) {
        ensureLegacyChannelsMigrated()
        val finalName = resolveUniqueSourceName(
            desiredName = playlist.name,
            excludePlaylistId = playlist.id,
            fallback = "Playlist"
        )
        val normalizedChannels = if (finalName == playlist.name) {
            channels
        } else {
            channels.map { it.copy(playlistName = finalName) }
        }
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val cv = ContentValues().apply {
                put(COL_P_ID, playlist.id)
                put(COL_P_NAME, finalName)
                put(COL_P_SOURCE_TYPE, playlist.sourceType)
                put(COL_P_SOURCE_PATH, playlist.sourcePath)
                put(COL_P_CHANNEL_COUNT, normalizedChannels.size)
                put(COL_P_CREATED_AT, playlist.createdAt)
            }
            db.insertWithOnConflict(TABLE_PLAYLISTS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)

            db.delete(TABLE_FAVORITE_CHANNELS, "$COL_C_PLAYLIST_ID = ?", arrayOf(playlist.id))
            for ((index, ch) in normalizedChannels.withIndex()) {
                if (ch.isFavorite) {
                    val order = if (ch.sortOrder > 0L) ch.sortOrder else (index + 1L)
                    insertFavoriteChannelLocked(db, ch.copy(sortOrder = order))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        playlistCache.cachePlaylistChannels(playlist.id, normalizedChannels)
    }

    fun getPlaylists(): List<Playlist> {
        ensureLegacyChannelsMigrated()
        val list = mutableListOf<Playlist>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_PLAYLISTS,
            null,
            null,
            null,
            null,
            null,
            "$COL_P_CREATED_AT DESC"
        )
        cursor.use {
            val idIdx = it.getColumnIndexOrThrow(COL_P_ID)
            val nameIdx = it.getColumnIndexOrThrow(COL_P_NAME)
            val typeIdx = it.getColumnIndexOrThrow(COL_P_SOURCE_TYPE)
            val pathIdx = it.getColumnIndexOrThrow(COL_P_SOURCE_PATH)
            val countIdx = it.getColumnIndexOrThrow(COL_P_CHANNEL_COUNT)
            val timeIdx = it.getColumnIndexOrThrow(COL_P_CREATED_AT)

            while (it.moveToNext()) {
                list.add(
                    Playlist(
                        id = it.getString(idIdx),
                        name = it.getString(nameIdx),
                        sourceType = it.getString(typeIdx),
                        sourcePath = it.getString(pathIdx),
                        channelCount = it.getInt(countIdx),
                        createdAt = it.getLong(timeIdx)
                    )
                )
            }
        }
        return list
    }

    fun getPlaylistById(playlistId: String): Playlist? {
        ensureLegacyChannelsMigrated()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_PLAYLISTS,
            null,
            "$COL_P_ID = ?",
            arrayOf(playlistId),
            null,
            null,
            null,
            "1"
        )
        cursor.use {
            if (!it.moveToFirst()) return null
            return Playlist(
                id = it.getString(it.getColumnIndexOrThrow(COL_P_ID)),
                name = it.getString(it.getColumnIndexOrThrow(COL_P_NAME)),
                sourceType = it.getString(it.getColumnIndexOrThrow(COL_P_SOURCE_TYPE)),
                sourcePath = it.getString(it.getColumnIndexOrThrow(COL_P_SOURCE_PATH)),
                channelCount = it.getInt(it.getColumnIndexOrThrow(COL_P_CHANNEL_COUNT)),
                createdAt = it.getLong(it.getColumnIndexOrThrow(COL_P_CREATED_AT))
            )
        }
    }

    /**
     * Deletes playlist metadata, cached categories/channels, and returns any removed favorite logo URLs
     * so callers can evict their cached logo files cleanly.
     */
    fun deletePlaylist(playlistId: String): List<String> {
        ensureLegacyChannelsMigrated()
        val removedLogos = mutableListOf<String>()
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val logoCursor = db.query(
                TABLE_FAVORITE_CHANNELS,
                arrayOf(COL_C_LOGO_URL),
                "$COL_C_PLAYLIST_ID = ? AND $COL_C_LOGO_URL IS NOT NULL",
                arrayOf(playlistId),
                null,
                null,
                null
            )
            logoCursor.use { c ->
                while (c.moveToNext()) {
                    val u = c.getString(0)
                    if (!u.isNullOrBlank()) removedLogos.add(u)
                }
            }
            val cachedCatLogos = db.query(
                TABLE_CACHED_FAV_CAT_ITEMS,
                arrayOf("logo_url"),
                "portal_or_playlist_id = ? AND logo_url IS NOT NULL",
                arrayOf(playlistId),
                null,
                null,
                null
            )
            cachedCatLogos.use { c ->
                while (c.moveToNext()) {
                    val u = c.getString(0)
                    if (!u.isNullOrBlank()) removedLogos.add(u)
                }
            }
            db.delete(TABLE_FAVORITE_CHANNELS, "$COL_C_PLAYLIST_ID = ?", arrayOf(playlistId))
            db.delete(TABLE_PLAYLISTS, "$COL_P_ID = ?", arrayOf(playlistId))
            db.delete(TABLE_FAVORITE_CATEGORIES, "$COL_FC_PLAYLIST_ID = ?", arrayOf(playlistId))
            db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "portal_or_playlist_id = ?", arrayOf(playlistId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        playlistCache.deletePlaylistCache(playlistId)
        return removedLogos.distinct()
    }

    fun renamePlaylist(playlistId: String, newName: String): String {
        ensureLegacyChannelsMigrated()
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return ""
        val finalName = resolveUniqueSourceName(
            desiredName = trimmed,
            excludePlaylistId = playlistId,
            fallback = "Playlist"
        )
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val cv = ContentValues().apply { put(COL_P_NAME, finalName) }
            db.update(TABLE_PLAYLISTS, cv, "$COL_P_ID = ?", arrayOf(playlistId))

            val cvFavCh = ContentValues().apply { put(COL_C_PLAYLIST_NAME, finalName) }
            db.update(TABLE_FAVORITE_CHANNELS, cvFavCh, "$COL_C_PLAYLIST_ID = ?", arrayOf(playlistId))

            val cvFc = ContentValues().apply { put(COL_FC_PLAYLIST_NAME, finalName) }
            db.update(TABLE_FAVORITE_CATEGORIES, cvFc, "$COL_FC_PLAYLIST_ID = ?", arrayOf(playlistId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        playlistCache.renamePlaylistInCache(playlistId, finalName)
        return finalName
    }

    fun hasCachedPlaylist(playlistId: String): Boolean {
        ensureLegacyChannelsMigrated()
        return playlistCache.hasCachedChannels(playlistId)
    }

    fun getCategories(playlistId: String): List<CategorySummary> {
        ensureLegacyChannelsMigrated()
        return playlistCache.getCategories(playlistId)
    }

    fun getChannelCount(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null
    ): Int {
        ensureLegacyChannelsMigrated()
        return playlistCache.getChannelCount(playlistId, category, searchQuery)
    }

    fun getChannelCountCapped(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null,
        cap: Int = 10000
    ): Int {
        ensureLegacyChannelsMigrated()
        return playlistCache.getChannelCountCapped(playlistId, category, searchQuery, cap)
    }

    fun getChannelsAfterKey(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null,
        afterSortOrder: Long,
        limit: Int
    ): List<Channel> {
        ensureLegacyChannelsMigrated()
        return playlistCache.getChannelsAfterKey(playlistId, category, searchQuery, afterSortOrder, limit)
    }

    fun getChannelsBeforeKey(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null,
        beforeSortOrder: Long,
        limit: Int
    ): List<Channel> {
        ensureLegacyChannelsMigrated()
        return playlistCache.getChannelsBeforeKey(playlistId, category, searchQuery, beforeSortOrder, limit)
    }

    fun getChannelsPage(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null,
        limit: Int,
        offset: Int
    ): List<Channel> {
        ensureLegacyChannelsMigrated()
        return playlistCache.getChannelsPage(playlistId, category, searchQuery, limit, offset)
    }

    fun getChannels(
        playlistId: String,
        category: String? = null,
        searchQuery: String? = null
    ): List<Channel> {
        ensureLegacyChannelsMigrated()
        return playlistCache.getChannels(playlistId, category, searchQuery)
    }

    fun getFavorites(): List<Channel> {
        ensureLegacyChannelsMigrated()
        val list = mutableListOf<Channel>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_FAVORITE_CHANNELS,
            arrayOf(
                COL_C_ID,
                COL_C_PLAYLIST_ID,
                COL_C_PLAYLIST_NAME,
                COL_C_CHANNEL_NUMBER,
                COL_C_NAME,
                COL_C_LOGO_URL,
                COL_C_GROUP_TITLE,
                COL_C_STREAM_URL
            ),
            null,
            null,
            null,
            null,
            "$COL_C_CHANNEL_NUMBER ASC, $COL_C_PLAYLIST_NAME ASC"
        )
        cursor.use { c ->
            readFavoriteChannelsFromCursor(c, list)
        }
        return list
    }

    fun toggleFavorite(channelId: String): Boolean = toggleFavoriteWithLogo(channelId).isFavorite

    /**
     * Toggles favorite state and returns both the new boolean state and the channel's logo URL
     * so callers can load & cache the logo exclusively when added to Favorites (and evict on removal).
     */
    fun toggleFavoriteWithLogo(channelId: String): FavoriteToggleResult {
        ensureLegacyChannelsMigrated()
        val db = writableDatabase
        var existingLogo: String? = null
        var wasFavorite = false

        val favCursor = db.query(
            TABLE_FAVORITE_CHANNELS,
            arrayOf(COL_C_LOGO_URL),
            "$COL_C_ID = ?",
            arrayOf(channelId),
            null,
            null,
            null,
            "1"
        )
        favCursor.use {
            if (it.moveToFirst()) {
                wasFavorite = true
                existingLogo = it.getString(0)
            }
        }

        val newState = !wasFavorite
        if (newState) {
            val fullChannel = playlistCache.getChannelByIdFull(channelId)
            existingLogo = fullChannel?.logoUrl
            if (fullChannel != null) {
                db.beginTransaction()
                try {
                    insertFavoriteChannelLocked(db, fullChannel.copy(isFavorite = true))
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        } else {
            db.delete(TABLE_FAVORITE_CHANNELS, "$COL_C_ID = ?", arrayOf(channelId))
        }

        playlistCache.setFavoriteInCache(channelId, newState)
        return FavoriteToggleResult(newState, existingLogo)
    }

    fun setFavorite(channelId: String, isFavorite: Boolean) {
        ensureLegacyChannelsMigrated()
        val db = writableDatabase
        if (isFavorite) {
            val fullChannel = playlistCache.getChannelByIdFull(channelId)
            if (fullChannel != null) {
                insertFavoriteChannelLocked(db, fullChannel.copy(isFavorite = true))
            }
        } else {
            db.delete(TABLE_FAVORITE_CHANNELS, "$COL_C_ID = ?", arrayOf(channelId))
        }
        playlistCache.setFavoriteInCache(channelId, isFavorite)
    }

    private fun insertFavoriteChannelLocked(db: SQLiteDatabase, channel: Channel) {
        val cleanLogo = channel.logoUrl?.trim()?.takeIf { it.isNotEmpty() }
        val cv = ContentValues().apply {
            put(COL_C_ID, channel.id)
            put(COL_C_PLAYLIST_ID, channel.playlistId)
            put(COL_C_PLAYLIST_NAME, channel.playlistName)
            put(COL_C_CHANNEL_NUMBER, channel.sortOrder)
            put(COL_C_NAME, channel.name)
            if (cleanLogo != null) put(COL_C_LOGO_URL, cleanLogo) else putNull(COL_C_LOGO_URL)
            put("has_provider_logo", if (cleanLogo != null) 1 else 0)
            put("ai_logo_status", if (cleanLogo != null) LOGO_STATUS_RESOLVED else LOGO_STATUS_UNCHECKED)
            put(COL_C_GROUP_TITLE, channel.groupTitle)
            put(COL_C_STREAM_URL, channel.streamUrl)
            put(COL_C_CREATED_AT, System.currentTimeMillis())
        }
        db.insertWithOnConflict(TABLE_FAVORITE_CHANNELS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun getFavoriteChannelIdsLocked(db: SQLiteDatabase): Set<String> {
        val ids = HashSet<String>()
        val cursor = db.query(
            TABLE_FAVORITE_CHANNELS,
            arrayOf(COL_C_ID),
            null,
            null,
            null,
            null,
            null
        )
        cursor.use {
            while (it.moveToNext()) {
                ids.add(it.getString(0))
            }
        }
        return ids
    }

    fun isChannelFavorite(channelId: String): Boolean {
        if (channelId.isBlank()) return false
        return readableDatabase.rawQuery(
            "SELECT 1 FROM $TABLE_FAVORITE_CHANNELS WHERE $COL_C_ID = ? LIMIT 1",
            arrayOf(channelId)
        ).use { it.moveToFirst() }
    }

    fun buildFavoriteCategoryId(playlistId: String, categoryName: String, isAllChannels: Boolean): String {
        return if (isAllChannels) "${playlistId}::__ALL__" else "${playlistId}::$categoryName"
    }

    fun toggleFavoriteCategory(
        playlistId: String,
        playlistName: String,
        categoryName: String,
        isAllChannels: Boolean,
        channelCount: Int
    ): Boolean {
        val id = buildFavoriteCategoryId(playlistId, categoryName, isAllChannels)
        val db = writableDatabase
        var isNowFavorite = false
        db.beginTransaction()
        try {
            val cursor = db.query(
                TABLE_FAVORITE_CATEGORIES,
                arrayOf(COL_FC_ID),
                "$COL_FC_ID = ?",
                arrayOf(id),
                null,
                null,
                null
            )
            val exists = cursor.use { it.moveToFirst() }
            if (exists) {
                db.delete(TABLE_FAVORITE_CATEGORIES, "$COL_FC_ID = ?", arrayOf(id))
                db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "fav_category_id = ?", arrayOf(id))
                clearCategoryMaterializedFlag(id)
                isNowFavorite = false
            } else {
                val cv = ContentValues().apply {
                    put(COL_FC_ID, id)
                    put(COL_FC_PLAYLIST_ID, playlistId)
                    put(COL_FC_PLAYLIST_NAME, playlistName)
                    put(COL_FC_CATEGORY_NAME, if (isAllChannels) "" else categoryName)
                    put(COL_FC_IS_ALL_CHANNELS, if (isAllChannels) 1 else 0)
                    put(COL_FC_CHANNEL_COUNT, channelCount)
                    put(COL_FC_CREATED_AT, System.currentTimeMillis())
                }
                db.insertWithOnConflict(TABLE_FAVORITE_CATEGORIES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                clearCategoryMaterializedFlag(id)
                isNowFavorite = true
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return isNowFavorite
    }

    fun getCachedCategoryLogoUrls(favCategoryId: String): List<String> {
        val logos = ArrayList<String>()
        val db = readableDatabase
        val c = db.query(
            TABLE_CACHED_FAV_CAT_ITEMS,
            arrayOf("logo_url"),
            "fav_category_id = ? AND logo_url IS NOT NULL",
            arrayOf(favCategoryId),
            null,
            null,
            null
        )
        c.use {
            while (it.moveToNext()) {
                it.getString(0)?.takeIf { u -> u.isNotBlank() }?.let { u -> logos.add(u) }
            }
        }
        return logos.distinct()
    }

    fun removeFavoriteCategory(favoriteCategoryId: String): List<String> {
        val removedLogos = getCachedCategoryLogoUrls(favoriteCategoryId)
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.delete(TABLE_FAVORITE_CATEGORIES, "$COL_FC_ID = ?", arrayOf(favoriteCategoryId))
            db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "fav_category_id = ?", arrayOf(favoriteCategoryId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        clearCategoryMaterializedFlag(favoriteCategoryId)
        return removedLogos
    }

    fun getFavoriteCategoryIds(playlistId: String): Set<String> {
        val ids = HashSet<String>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_FAVORITE_CATEGORIES,
            arrayOf(COL_FC_ID),
            "$COL_FC_PLAYLIST_ID = ?",
            arrayOf(playlistId),
            null,
            null,
            null
        )
        cursor.use {
            while (it.moveToNext()) {
                ids.add(it.getString(0))
            }
        }
        return ids
    }

    fun getFavoriteCategories(): List<FavoriteCategory> {
        val list = mutableListOf<FavoriteCategory>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_FAVORITE_CATEGORIES,
            null,
            null,
            null,
            null,
            null,
            "$COL_FC_CREATED_AT DESC"
        )
        cursor.use {
            val idIdx = it.getColumnIndexOrThrow(COL_FC_ID)
            val pIdIdx = it.getColumnIndexOrThrow(COL_FC_PLAYLIST_ID)
            val pNameIdx = it.getColumnIndexOrThrow(COL_FC_PLAYLIST_NAME)
            val catIdx = it.getColumnIndexOrThrow(COL_FC_CATEGORY_NAME)
            val dispIdx = it.getColumnIndex(COL_FC_DISPLAY_NAME)
            val allIdx = it.getColumnIndexOrThrow(COL_FC_IS_ALL_CHANNELS)
            val countIdx = it.getColumnIndexOrThrow(COL_FC_CHANNEL_COUNT)
            val timeIdx = it.getColumnIndexOrThrow(COL_FC_CREATED_AT)
            val colorIdx = it.getColumnIndex(COL_FC_COLOR_KEY)

            while (it.moveToNext()) {
                list.add(
                    FavoriteCategory(
                        id = it.getString(idIdx),
                        playlistId = it.getString(pIdIdx),
                        playlistName = it.getString(pNameIdx),
                        categoryName = it.getString(catIdx),
                        isAllChannels = it.getInt(allIdx) == 1,
                        channelCount = it.getInt(countIdx),
                        createdAt = it.getLong(timeIdx),
                        displayName = if (dispIdx >= 0) it.getString(dispIdx) else null,
                        colorKey = if (colorIdx >= 0 && !it.isNull(colorIdx)) it.getString(colorIdx) else null
                    )
                )
            }
        }
        return list
    }

    fun renameFavoriteCategory(favoriteCategoryId: String, newName: String): Boolean {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return false
        val db = writableDatabase
        val cv = ContentValues().apply { put(COL_FC_DISPLAY_NAME, trimmed) }
        return db.update(TABLE_FAVORITE_CATEGORIES, cv, "$COL_FC_ID = ?", arrayOf(favoriteCategoryId)) > 0
    }

    fun updateFavoriteCategoryColor(favoriteCategoryId: String, colorKey: String?): Boolean {
        val clean = colorKey?.trim()?.takeIf { it.isNotEmpty() }
        val db = writableDatabase
        val cv = ContentValues().apply {
            if (clean != null) put(COL_FC_COLOR_KEY, clean) else putNull(COL_FC_COLOR_KEY)
        }
        return db.update(TABLE_FAVORITE_CATEGORIES, cv, "$COL_FC_ID = ?", arrayOf(favoriteCategoryId)) > 0
    }

    fun renameFavoriteChannel(channelId: String, newName: String): Boolean {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return false
        val db = writableDatabase
        val cv = ContentValues().apply { put(COL_C_NAME, trimmed) }
        return db.update(TABLE_FAVORITE_CHANNELS, cv, "$COL_C_ID = ?", arrayOf(channelId)) > 0
    }

    fun updateFavoriteChannelLogo(channelId: String, newLogoUrl: String?): Boolean {
        val clean = newLogoUrl?.trim()?.takeIf { it.isNotEmpty() }
        val db = writableDatabase
        val cv = ContentValues().apply {
            if (clean != null) {
                put(COL_C_LOGO_URL, clean)
                put("has_provider_logo", 1)
                put("ai_logo_status", LOGO_STATUS_RESOLVED)
            } else {
                putNull(COL_C_LOGO_URL)
                put("has_provider_logo", 0)
                put("ai_logo_status", LOGO_STATUS_UNCHECKED)
            }
        }
        return db.update(TABLE_FAVORITE_CHANNELS, cv, "$COL_C_ID = ?", arrayOf(channelId)) > 0
    }

    fun updateFavoriteChannelStreamUrl(channelId: String, newUrl: String): Boolean {
        val clean = newUrl.trim()
        if (!isPlayableStreamUrl(clean)) return false
        val db = writableDatabase
        val cv = ContentValues().apply { put(COL_C_STREAM_URL, clean) }
        return db.update(TABLE_FAVORITE_CHANNELS, cv, "$COL_C_ID = ?", arrayOf(channelId)) > 0
    }

    fun renameStalkerFavorite(favoriteId: String, newName: String): Boolean {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return false
        val db = writableDatabase
        val cv = ContentValues().apply { put("name", trimmed) }
        return db.update(TABLE_STALKER_FAVORITES, cv, "id = ?", arrayOf(favoriteId)) > 0
    }

    fun updateStalkerFavoriteColor(favoriteId: String, colorKey: String?): Boolean {
        val clean = colorKey?.trim()?.takeIf { it.isNotEmpty() }
        val db = writableDatabase
        val cv = ContentValues().apply {
            if (clean != null) put("color_key", clean) else putNull("color_key")
        }
        return db.update(TABLE_STALKER_FAVORITES, cv, "id = ?", arrayOf(favoriteId)) > 0
    }

    fun updateStalkerFavoriteLogo(favoriteId: String, newLogoUrl: String?): Boolean {
        val clean = newLogoUrl?.trim()?.takeIf { it.isNotEmpty() }
        val db = writableDatabase
        val cv = ContentValues().apply {
            if (clean != null) {
                put("logo_url", clean)
                put("has_provider_logo", 1)
                put("ai_logo_status", LOGO_STATUS_RESOLVED)
            } else {
                putNull("logo_url")
                put("has_provider_logo", 0)
                put("ai_logo_status", LOGO_STATUS_UNCHECKED)
            }
        }
        return db.update(TABLE_STALKER_FAVORITES, cv, "id = ?", arrayOf(favoriteId)) > 0
    }

    fun updateStalkerFavoriteStreamUrl(favoriteId: String, newUrl: String): Boolean {
        val clean = newUrl.trim()
        if (!isPlayableStreamUrl(clean)) return false
        val db = writableDatabase
        val cv = ContentValues().apply { put("cmd", encodeCustomStreamUrl(clean)) }
        return db.update(TABLE_STALKER_FAVORITES, cv, "id = ?", arrayOf(favoriteId)) > 0
    }

    private fun readFavoriteChannelsFromCursor(cursor: Cursor, outList: MutableList<Channel>) {
        val idIdx = cursor.getColumnIndexOrThrow(COL_C_ID)
        val pIdIdx = cursor.getColumnIndexOrThrow(COL_C_PLAYLIST_ID)
        val pNameIdx = cursor.getColumnIndexOrThrow(COL_C_PLAYLIST_NAME)
        val orderIdx = cursor.getColumnIndexOrThrow(COL_C_CHANNEL_NUMBER)
        val nameIdx = cursor.getColumnIndexOrThrow(COL_C_NAME)
        val logoIdx = cursor.getColumnIndexOrThrow(COL_C_LOGO_URL)
        val groupIdx = cursor.getColumnIndexOrThrow(COL_C_GROUP_TITLE)
        val urlIdx = cursor.getColumnIndexOrThrow(COL_C_STREAM_URL)

        while (cursor.moveToNext()) {
            outList.add(
                Channel(
                    id = cursor.getString(idIdx),
                    playlistId = cursor.getString(pIdIdx),
                    playlistName = cursor.getString(pNameIdx),
                    name = cursor.getString(nameIdx),
                    logoUrl = cursor.getString(logoIdx),
                    groupTitle = cursor.getString(groupIdx),
                    streamUrl = cursor.getString(urlIdx),
                    isFavorite = true,
                    sortOrder = cursor.getLong(orderIdx)
                )
            )
        }
    }

    // ==========================================
    // STALKER PORTALS & STALKER FAVORITES
    // ==========================================

    fun insertStalkerPortal(portal: StalkerPortal, alreadyUniqueName: Boolean = false): StalkerPortal {
        val finalName = if (alreadyUniqueName) {
            portal.name.trim().ifEmpty { "Stalker Portal" }
        } else {
            resolveUniqueSourceName(
                desiredName = portal.name,
                excludePortalId = portal.id,
                fallback = "Stalker Portal"
            )
        }
        val finalPortal = if (finalName == portal.name) portal else portal.copy(name = finalName)
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("id", finalPortal.id)
            put("name", finalPortal.name)
            put("portal_url", finalPortal.portalUrl)
            if (finalPortal.endpointUrl != null) put("endpoint_url", finalPortal.endpointUrl) else putNull("endpoint_url")
            put("mac_address", finalPortal.macAddress)
            put("serial_number", finalPortal.serialNumber)
            put("device_id", finalPortal.deviceId)
            if (finalPortal.lastToken != null) put("last_token", finalPortal.lastToken) else putNull("last_token")
            put("created_at", finalPortal.createdAt)
            put("stb_model", com.example.data.stalker.StbDeviceProfile.resolve(finalPortal.stbModel).model)
            if (!finalPortal.expirationDate.isNullOrBlank()) put("expiration_date", finalPortal.expirationDate) else putNull("expiration_date")
        }
        db.insertWithOnConflict(TABLE_STALKER_PORTALS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return finalPortal
    }

    fun updateStalkerPortalSession(
        portalId: String,
        endpointUrl: String?,
        token: String?,
        stbModel: String? = null,
        expirationDate: String? = null
    ) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            if (!endpointUrl.isNullOrBlank()) put("endpoint_url", endpointUrl)
            if (token != null) put("last_token", token)
            if (!stbModel.isNullOrBlank()) {
                put("stb_model", com.example.data.stalker.StbDeviceProfile.resolve(stbModel).model)
            }
            if (!expirationDate.isNullOrBlank()) {
                put("expiration_date", expirationDate)
            }
        }
        if (cv.size() > 0) {
            db.update(TABLE_STALKER_PORTALS, cv, "id = ?", arrayOf(portalId))
        }
    }

    fun updateStalkerPortalExpiration(portalId: String, expirationDate: String?) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            if (!expirationDate.isNullOrBlank()) {
                put("expiration_date", expirationDate.trim())
            } else {
                putNull("expiration_date")
            }
        }
        db.update(TABLE_STALKER_PORTALS, cv, "id = ?", arrayOf(portalId))
    }

    fun renameStalkerPortal(portalId: String, newName: String): String {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return ""
        val finalName = resolveUniqueSourceName(
            desiredName = trimmed,
            excludePortalId = portalId,
            fallback = "Stalker Portal"
        )
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val cv = ContentValues().apply { put("name", finalName) }
            db.update(TABLE_STALKER_PORTALS, cv, "id = ?", arrayOf(portalId))
            val cvFav = ContentValues().apply { put("portal_name", finalName) }
            db.update(TABLE_STALKER_FAVORITES, cvFav, "portal_id = ?", arrayOf(portalId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return finalName
    }

    fun updateStalkerPortalUrl(portalId: String, newPortalUrl: String): Boolean {
        val normalized = com.example.data.stalker.StalkerPortalClient.normalizePortalInput(newPortalUrl)
        val origin = com.example.data.stalker.StalkerPortalClient.extractPortalOrigin(normalized)
        if (normalized.isBlank() || origin.isBlank()) return false

        val existing = getStalkerPortalById(portalId) ?: return false
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("portal_url", normalized)
            putNull("endpoint_url")
            putNull("last_token")
            putNull("expiration_date")
        }
        val rows = db.update(TABLE_STALKER_PORTALS, cv, "id = ?", arrayOf(portalId))
        if (rows > 0) {
            playlistCache.clearStalkerPortalCache(portalId)
            com.example.data.stalker.StalkerPortalClient.clearPortalSessionCache(
                portalId,
                existing.portalUrl,
                existing.endpointUrl,
                normalized
            )
            return true
        }
        return false
    }

    fun updateStalkerPortalMac(portalId: String, newMacAddress: String): Boolean {
        val normMac = com.example.data.stalker.StalkerPortalClient.normalizeMac(newMacAddress) ?: return false
        val existing = getStalkerPortalById(portalId) ?: return false
        val newSerial = com.example.data.stalker.StalkerPortalClient.deriveSerialNumber(normMac)
        val newDeviceId = com.example.data.stalker.StalkerPortalClient.deriveDeviceId(normMac, "DEV1")

        val db = writableDatabase
        val cv = ContentValues().apply {
            put("mac_address", normMac)
            put("serial_number", newSerial)
            put("device_id", newDeviceId)
            putNull("endpoint_url")
            putNull("last_token")
            putNull("expiration_date")
        }
        val rows = db.update(TABLE_STALKER_PORTALS, cv, "id = ?", arrayOf(portalId))
        if (rows > 0) {
            playlistCache.clearStalkerPortalCache(portalId)
            com.example.data.stalker.StalkerPortalClient.clearPortalSessionCache(
                portalId,
                existing.portalUrl,
                existing.endpointUrl
            )
            return true
        }
        return false
    }

    fun deleteStalkerPortal(portalId: String): List<String> {
        val removedLogos = mutableListOf<String>()
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val cursor = db.query(
                TABLE_STALKER_FAVORITES,
                arrayOf("logo_url"),
                "portal_id = ? AND logo_url IS NOT NULL",
                arrayOf(portalId),
                null,
                null,
                null
            )
            cursor.use {
                while (it.moveToNext()) {
                    it.getString(0)?.takeIf { u -> u.isNotBlank() }?.let { u -> removedLogos.add(u) }
                }
            }
            val cachedLogos = db.query(
                TABLE_CACHED_FAV_CAT_ITEMS,
                arrayOf("logo_url"),
                "portal_or_playlist_id = ? AND logo_url IS NOT NULL",
                arrayOf(portalId),
                null,
                null,
                null
            )
            cachedLogos.use {
                while (it.moveToNext()) {
                    it.getString(0)?.takeIf { u -> u.isNotBlank() }?.let { u -> removedLogos.add(u) }
                }
            }
            db.delete(TABLE_STALKER_FAVORITES, "portal_id = ?", arrayOf(portalId))
            db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "portal_or_playlist_id = ?", arrayOf(portalId))
            db.delete(TABLE_STALKER_PORTALS, "id = ?", arrayOf(portalId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        playlistCache.clearStalkerPortalCache(portalId)
        return removedLogos.distinct()
    }

    fun getStalkerPortals(): List<StalkerPortal> {
        val list = mutableListOf<StalkerPortal>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_STALKER_PORTALS,
            null,
            null,
            null,
            null,
            null,
            "created_at DESC"
        )
        cursor.use {
            while (it.moveToNext()) {
                list.add(readStalkerPortal(it))
            }
        }
        return list
    }

    fun getStalkerPortalById(portalId: String): StalkerPortal? {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_STALKER_PORTALS,
            null,
            "id = ?",
            arrayOf(portalId),
            null,
            null,
            null,
            "1"
        )
        return cursor.use {
            if (it.moveToFirst()) readStalkerPortal(it) else null
        }
    }

    private fun readStalkerPortal(c: Cursor): StalkerPortal {
        val stbIdx = c.getColumnIndex("stb_model")
        val rawModel = if (stbIdx >= 0 && !c.isNull(stbIdx)) c.getString(stbIdx) else null
        val expIdx = c.getColumnIndex("expiration_date")
        val rawExp = if (expIdx >= 0 && !c.isNull(expIdx)) c.getString(expIdx)?.takeIf { it.isNotBlank() } else null
        return StalkerPortal(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            name = c.getString(c.getColumnIndexOrThrow("name")),
            portalUrl = c.getString(c.getColumnIndexOrThrow("portal_url")),
            endpointUrl = c.getString(c.getColumnIndexOrThrow("endpoint_url")),
            macAddress = c.getString(c.getColumnIndexOrThrow("mac_address")),
            serialNumber = c.getString(c.getColumnIndexOrThrow("serial_number")),
            deviceId = c.getString(c.getColumnIndexOrThrow("device_id")),
            lastToken = c.getString(c.getColumnIndexOrThrow("last_token")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            stbModel = com.example.data.stalker.StbDeviceProfile.resolve(rawModel).model,
            expirationDate = rawExp
        )
    }

    fun buildStalkerFavoriteId(
        portalId: String,
        mediaType: StalkerMediaType,
        itemKind: StalkerItemKind,
        itemId: String
    ): String = "stk::${portalId}::${mediaType.name}::${itemKind.name}::$itemId"

    fun isStalkerFavorite(
        portalId: String,
        mediaType: StalkerMediaType,
        itemKind: StalkerItemKind,
        itemId: String
    ): Boolean {
        val favId = buildStalkerFavoriteId(portalId, mediaType, itemKind, itemId)
        val db = readableDatabase
        val c = db.rawQuery("SELECT 1 FROM $TABLE_STALKER_FAVORITES WHERE id = ? LIMIT 1", arrayOf(favId))
        return c.use { it.moveToFirst() }
    }

    fun toggleStalkerFavorite(
        portal: StalkerPortal,
        mediaType: StalkerMediaType,
        itemKind: StalkerItemKind,
        itemId: String,
        categoryId: String,
        parentId: String,
        name: String,
        cmd: String,
        parentCmd: String,
        seriesNumber: Int,
        logoUrl: String?
    ): FavoriteToggleResult {
        val favId = buildStalkerFavoriteId(portal.id, mediaType, itemKind, itemId)
        val db = writableDatabase
        var wasFav = false
        var existingLogo: String? = logoUrl

        val cursor = db.query(
            TABLE_STALKER_FAVORITES,
            arrayOf("logo_url"),
            "id = ?",
            arrayOf(favId),
            null,
            null,
            null,
            "1"
        )
        cursor.use {
            if (it.moveToFirst()) {
                wasFav = true
                existingLogo = it.getString(0) ?: logoUrl
            }
        }

        val nowFav = !wasFav
        if (nowFav) {
            val cleanLogo = logoUrl?.trim()?.takeIf { it.isNotEmpty() }
            val cv = ContentValues().apply {
                put("id", favId)
                put("portal_id", portal.id)
                put("portal_name", portal.name)
                put("media_type", mediaType.name)
                put("item_kind", itemKind.name)
                put("item_id", itemId)
                put("category_id", categoryId)
                put("parent_id", parentId)
                put("name", name)
                put("cmd", cmd)
                put("parent_cmd", parentCmd)
                put("series_number", seriesNumber)
                if (cleanLogo != null) put("logo_url", cleanLogo) else putNull("logo_url")
                put("has_provider_logo", if (cleanLogo != null) 1 else 0)
                put("ai_logo_status", if (cleanLogo != null) LOGO_STATUS_RESOLVED else LOGO_STATUS_UNCHECKED)
                put("created_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict(TABLE_STALKER_FAVORITES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } else {
            db.delete(TABLE_STALKER_FAVORITES, "id = ?", arrayOf(favId))
            db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "fav_category_id = ?", arrayOf(favId))
            clearCategoryMaterializedFlag(favId)
        }
        return FavoriteToggleResult(nowFav, existingLogo)
    }

    fun removeStalkerFavorite(favoriteId: String): String? {
        val db = writableDatabase
        var logo: String? = null
        val cursor = db.query(
            TABLE_STALKER_FAVORITES,
            arrayOf("logo_url"),
            "id = ?",
            arrayOf(favoriteId),
            null,
            null,
            null,
            "1"
        )
        cursor.use {
            if (it.moveToFirst()) {
                logo = it.getString(0)
            }
        }
        db.delete(TABLE_STALKER_FAVORITES, "id = ?", arrayOf(favoriteId))
        db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "fav_category_id = ?", arrayOf(favoriteId))
        clearCategoryMaterializedFlag(favoriteId)
        return logo
    }

    fun getStalkerFavoriteIds(portalId: String): Set<String> {
        val ids = HashSet<String>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_STALKER_FAVORITES,
            arrayOf("id"),
            "portal_id = ?",
            arrayOf(portalId),
            null,
            null,
            null
        )
        cursor.use {
            while (it.moveToNext()) {
                ids.add(it.getString(0))
            }
        }
        return ids
    }

    fun getStalkerFavorites(): List<StalkerFavorite> {
        val list = mutableListOf<StalkerFavorite>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_STALKER_FAVORITES,
            null,
            null,
            null,
            null,
            null,
            "created_at DESC"
        )
        cursor.use {
            val idIdx = it.getColumnIndexOrThrow("id")
            val pIdIdx = it.getColumnIndexOrThrow("portal_id")
            val pNameIdx = it.getColumnIndexOrThrow("portal_name")
            val mtIdx = it.getColumnIndexOrThrow("media_type")
            val kindIdx = it.getColumnIndexOrThrow("item_kind")
            val itemIdIdx = it.getColumnIndexOrThrow("item_id")
            val catIdx = it.getColumnIndexOrThrow("category_id")
            val parentIdx = it.getColumnIndexOrThrow("parent_id")
            val nameIdx = it.getColumnIndexOrThrow("name")
            val cmdIdx = it.getColumnIndexOrThrow("cmd")
            val pCmdIdx = it.getColumnIndexOrThrow("parent_cmd")
            val serIdx = it.getColumnIndexOrThrow("series_number")
            val logoIdx = it.getColumnIndexOrThrow("logo_url")
            val timeIdx = it.getColumnIndexOrThrow("created_at")
            val colorIdx = it.getColumnIndex("color_key")

            while (it.moveToNext()) {
                val mt = try {
                    StalkerMediaType.valueOf(it.getString(mtIdx))
                } catch (_: Exception) {
                    StalkerMediaType.ITV
                }
                val kind = try {
                    StalkerItemKind.valueOf(it.getString(kindIdx))
                } catch (_: Exception) {
                    StalkerItemKind.CHANNEL
                }
                list.add(
                    StalkerFavorite(
                        id = it.getString(idIdx),
                        portalId = it.getString(pIdIdx),
                        portalName = it.getString(pNameIdx),
                        mediaType = mt,
                        itemKind = kind,
                        itemId = it.getString(itemIdIdx),
                        categoryId = it.getString(catIdx),
                        parentId = it.getString(parentIdx),
                        name = it.getString(nameIdx),
                        cmd = it.getString(cmdIdx),
                        parentCmd = it.getString(pCmdIdx),
                        seriesNumber = it.getInt(serIdx),
                        logoUrl = it.getString(logoIdx),
                        createdAt = it.getLong(timeIdx),
                        colorKey = if (colorIdx >= 0 && !it.isNull(colorIdx)) it.getString(colorIdx) else null
                    )
                )
            }
        }
        return list
    }

    // ==========================================
    // CACHED FAVORITE CATEGORY ITEMS & AI LOGO CACHE
    // ==========================================

    private fun markCategoryMaterialized(favCategoryId: String) {
        appContext.getSharedPreferences(PREF_FAV_CAT_META, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("mat_$favCategoryId", true)
            .apply()
    }

    private fun clearCategoryMaterializedFlag(favCategoryId: String) {
        appContext.getSharedPreferences(PREF_FAV_CAT_META, Context.MODE_PRIVATE)
            .edit()
            .remove("mat_$favCategoryId")
            .apply()
    }

    fun isFavoriteCategoryMaterialized(favCategoryId: String): Boolean {
        if (hasCachedFavoriteCategoryItems(favCategoryId)) return true
        return appContext.getSharedPreferences(PREF_FAV_CAT_META, Context.MODE_PRIVATE)
            .getBoolean("mat_$favCategoryId", false)
    }

    fun saveCachedFavoriteCategoryM3uItems(
        favCategoryId: String,
        channels: List<Channel>,
        overwriteExisting: Boolean = false
    ) {
        if (!overwriteExisting && isFavoriteCategoryMaterialized(favCategoryId)) {
            return
        }
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransactionNonExclusive()
        try {
            db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "fav_category_id = ?", arrayOf(favCategoryId))
            val sql = """
                INSERT OR REPLACE INTO $TABLE_CACHED_FAV_CAT_ITEMS (
                    id, fav_category_id, source_type, portal_or_playlist_id, portal_or_playlist_name,
                    media_type, item_kind, item_id, category_id, parent_id, sort_order, name, logo_url,
                    has_provider_logo, ai_logo_status, group_title, stream_url, created_at
                ) VALUES (?, ?, 'M3U', ?, ?, 'ITV', 'CHANNEL', ?, '', '', ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
            val stmt = db.compileStatement(sql)
            val idBuf = StringBuilder(favCategoryId.length + 48)
            try {
                for ((idx, ch) in channels.withIndex()) {
                    val cleanLogo = ch.logoUrl?.trim()?.takeIf { it.isNotEmpty() }
                    val order = if (ch.sortOrder > 0L) ch.sortOrder else (idx + 1L)
                    val hasProv = if (cleanLogo != null) 1L else 0L
                    val status = if (cleanLogo != null) LOGO_STATUS_RESOLVED.toLong() else LOGO_STATUS_UNCHECKED.toLong()
                    idBuf.setLength(0)
                    idBuf.append(favCategoryId).append("::m3u::").append(ch.id)
                    stmt.clearBindings()
                    stmt.bindString(1, idBuf.toString())
                    stmt.bindString(2, favCategoryId)
                    stmt.bindString(3, ch.playlistId)
                    stmt.bindString(4, ch.playlistName)
                    stmt.bindString(5, ch.id)
                    stmt.bindLong(6, order)
                    stmt.bindString(7, ch.name)
                    if (cleanLogo != null) stmt.bindString(8, cleanLogo) else stmt.bindNull(8)
                    stmt.bindLong(9, hasProv)
                    stmt.bindLong(10, status)
                    stmt.bindString(11, ch.groupTitle)
                    stmt.bindString(12, ch.streamUrl)
                    stmt.bindLong(13, now)
                    stmt.executeInsert()
                }
            } finally {
                stmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        markCategoryMaterialized(favCategoryId)
    }

    fun getCachedFavoriteCategoryM3uChannels(
        favCategoryId: String,
        searchQuery: String? = null
    ): List<Channel> {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_CACHED_FAV_CAT_ITEMS,
            arrayOf(
                "id", "source_type", "item_id", "portal_or_playlist_id", "portal_or_playlist_name",
                "sort_order", "name", "logo_url", "group_title", "stream_url", "cmd"
            ),
            "fav_category_id = ?",
            arrayOf(favCategoryId),
            null,
            null,
            "sort_order ASC"
        )
        val list = cursor.use { c ->
            val out = ArrayList<Channel>(c.count.coerceAtLeast(0))
            while (c.moveToNext()) {
                val sourceType = c.getString(1)
                val isStalker = sourceType == "STALKER"
                val channelId = if (isStalker) "$ENC_STK_ROW_PREFIX${c.getString(0)}" else c.getString(2)
                val streamUrl = if (isStalker) c.getString(10).ifBlank { c.getString(9) } else c.getString(9)
                out.add(
                    Channel(
                        id = channelId,
                        playlistId = c.getString(3),
                        playlistName = c.getString(4),
                        name = c.getString(6),
                        logoUrl = c.getString(7),
                        groupTitle = c.getString(8),
                        streamUrl = streamUrl,
                        isFavorite = true,
                        sortOrder = c.getLong(5)
                    )
                )
            }
            out
        }
        return if (searchQuery.isNullOrBlank()) list else SearchMatcher.filterAndRank(list, searchQuery) { it.name }
    }

    fun getCachedFavoriteCategoryStalkerItemByRowId(rowId: String): Pair<String, com.example.data.stalker.StalkerMediaItem>? {
        val cleanRowId = rowId.removePrefix(ENC_STK_ROW_PREFIX)
        val db = readableDatabase
        val cursor = db.query(
            TABLE_CACHED_FAV_CAT_ITEMS,
            arrayOf(
                "portal_or_playlist_id", "media_type", "item_kind", "item_id", "category_id",
                "name", "logo_url", "cmd", "parent_cmd", "year", "rating", "description",
                "movie_id", "season_id", "series_number", "has_files", "stream_id",
                "container_extension", "subtitle_url", "series_numbers_json"
            ),
            "id = ? AND source_type = 'STALKER'",
            arrayOf(cleanRowId),
            null,
            null,
            null,
            "1"
        )
        return cursor.use { c ->
            if (!c.moveToFirst()) return@use null
            val portalId = c.getString(0)
            val mt = runCatching { StalkerMediaType.valueOf(c.getString(1)) }.getOrDefault(StalkerMediaType.ITV)
            val kind = runCatching { StalkerItemKind.valueOf(c.getString(2)) }.getOrDefault(StalkerItemKind.CHANNEL)
            val seriesNums = ArrayList<Int>()
            runCatching {
                val arr = org.json.JSONArray(c.getString(19) ?: "[]")
                for (i in 0 until arr.length()) seriesNums.add(arr.optInt(i))
            }
            portalId to com.example.data.stalker.StalkerMediaItem(
                id = c.getString(3),
                portalId = portalId,
                mediaType = mt,
                kind = kind,
                name = c.getString(5),
                cmd = c.getString(7),
                parentCmd = c.getString(8),
                logoUrl = c.getString(6),
                categoryId = c.getString(4),
                year = c.getString(9),
                rating = c.getString(10),
                description = c.getString(11),
                movieId = c.getString(12),
                seasonId = c.getString(13),
                seriesNumbers = seriesNums,
                seriesNumber = c.getInt(14),
                hasFiles = c.getInt(15) == 1,
                streamId = c.getString(16),
                containerExtension = c.getString(17),
                subtitleUrl = c.getString(18),
                isFavorite = true
            )
        }
    }

    fun hasCachedFavoriteCategoryItems(favCategoryId: String): Boolean {
        val db = readableDatabase
        val c = db.rawQuery(
            "SELECT 1 FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE fav_category_id = ? LIMIT 1",
            arrayOf(favCategoryId)
        )
        return c.use { it.moveToFirst() }
    }

    fun saveCachedFavoriteCategoryStalkerItems(
        favCategoryId: String,
        portal: StalkerPortal,
        items: List<com.example.data.stalker.StalkerMediaItem>,
        overwriteExisting: Boolean = false
    ) {
        if (!overwriteExisting && isFavoriteCategoryMaterialized(favCategoryId)) {
            return
        }
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransactionNonExclusive()
        try {
            db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "fav_category_id = ?", arrayOf(favCategoryId))
            val sql = """
                INSERT OR REPLACE INTO $TABLE_CACHED_FAV_CAT_ITEMS (
                    id, fav_category_id, source_type, portal_or_playlist_id, portal_or_playlist_name,
                    media_type, item_kind, item_id, category_id, parent_id, sort_order, name, logo_url,
                    has_provider_logo, ai_logo_status, group_title, cmd, parent_cmd, year, rating,
                    description, movie_id, season_id, series_number, has_files, stream_id,
                    container_extension, subtitle_url, series_numbers_json, created_at
                ) VALUES (?, ?, 'STALKER', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
            val stmt = db.compileStatement(sql)
            val idBuf = StringBuilder(favCategoryId.length + 64)
            val seriesBuf = StringBuilder(32)
            try {
                for ((idx, item) in items.withIndex()) {
                    val cleanLogo = item.logoUrl?.trim()?.takeIf { it.isNotEmpty() }
                    val hasProv = if (cleanLogo != null) 1L else 0L
                    val status = if (cleanLogo != null) LOGO_STATUS_RESOLVED.toLong() else LOGO_STATUS_UNCHECKED.toLong()
                    val seriesJson = if (item.seriesNumbers.isEmpty()) {
                        "[]"
                    } else {
                        seriesBuf.setLength(0)
                        seriesBuf.append('[')
                        for (sIdx in item.seriesNumbers.indices) {
                            if (sIdx > 0) seriesBuf.append(',')
                            seriesBuf.append(item.seriesNumbers[sIdx])
                        }
                        seriesBuf.append(']')
                        seriesBuf.toString()
                    }
                    idBuf.setLength(0)
                    idBuf.append(favCategoryId)
                        .append("::stk::")
                        .append(item.kind.name)
                        .append("::")
                        .append(item.id)
                        .append("::")
                        .append(item.seriesNumber)
                    stmt.clearBindings()
                    stmt.bindString(1, idBuf.toString())
                    stmt.bindString(2, favCategoryId)
                    stmt.bindString(3, portal.id)
                    stmt.bindString(4, portal.name)
                    stmt.bindString(5, item.mediaType.name)
                    stmt.bindString(6, item.kind.name)
                    stmt.bindString(7, item.id)
                    stmt.bindString(8, item.categoryId)
                    stmt.bindString(9, item.movieId)
                    stmt.bindLong(10, idx + 1L)
                    stmt.bindString(11, item.name)
                    if (cleanLogo != null) stmt.bindString(12, cleanLogo) else stmt.bindNull(12)
                    stmt.bindLong(13, hasProv)
                    stmt.bindLong(14, status)
                    stmt.bindString(15, item.categoryId)
                    stmt.bindString(16, item.cmd)
                    stmt.bindString(17, item.parentCmd)
                    stmt.bindString(18, item.year)
                    stmt.bindString(19, item.rating)
                    stmt.bindString(20, item.description)
                    stmt.bindString(21, item.movieId)
                    stmt.bindString(22, item.seasonId)
                    stmt.bindLong(23, item.seriesNumber.toLong())
                    stmt.bindLong(24, if (item.hasFiles) 1L else 0L)
                    stmt.bindString(25, item.streamId)
                    stmt.bindString(26, item.containerExtension)
                    if (!item.subtitleUrl.isNullOrBlank()) stmt.bindString(27, item.subtitleUrl) else stmt.bindNull(27)
                    stmt.bindString(28, seriesJson)
                    stmt.bindLong(29, now)
                    stmt.executeInsert()
                }
            } finally {
                stmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        markCategoryMaterialized(favCategoryId)
    }

    private fun parseSeriesNumbersFast(raw: String?): List<Int> {
        if (raw == null || raw.length <= 2) return emptyList()
        val out = ArrayList<Int>(4)
        var inNum = false
        var neg = false
        var value = 0
        for (i in raw.indices) {
            val ch = raw[i]
            when {
                ch == '-' && !inNum -> {
                    inNum = true
                    neg = true
                    value = 0
                }
                ch in '0'..'9' -> {
                    if (!inNum) {
                        inNum = true
                        neg = false
                        value = 0
                    }
                    value = value * 10 + (ch - '0')
                }
                else -> if (inNum) {
                    out.add(if (neg) -value else value)
                    inNum = false
                }
            }
        }
        if (inNum) {
            out.add(if (neg) -value else value)
        }
        return if (out.isEmpty()) emptyList() else out
    }

    fun getCachedFavoriteCategoryStalkerItems(
        favCategoryId: String,
        searchQuery: String? = null
    ): List<com.example.data.stalker.StalkerMediaItem> {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_CACHED_FAV_CAT_ITEMS,
            arrayOf(
                "source_type", "portal_or_playlist_id", "media_type", "item_kind", "item_id", "category_id",
                "name", "logo_url", "cmd", "parent_cmd", "year", "rating", "description",
                "movie_id", "season_id", "series_number", "has_files", "stream_id",
                "container_extension", "subtitle_url", "series_numbers_json", "stream_url"
            ),
            "fav_category_id = ?",
            arrayOf(favCategoryId),
            null,
            null,
            "sort_order ASC"
        )
        val list = cursor.use { c ->
            val out = ArrayList<com.example.data.stalker.StalkerMediaItem>(c.count.coerceAtLeast(0))
            while (c.moveToNext()) {
                val sourceType = c.getString(0)
                val rawSourceId = c.getString(1)
                if (sourceType == "M3U") {
                    out.add(
                        com.example.data.stalker.StalkerMediaItem(
                            id = c.getString(4),
                            portalId = "$ENC_M3U_PORTAL_PREFIX$rawSourceId",
                            mediaType = StalkerMediaType.ITV,
                            kind = StalkerItemKind.CHANNEL,
                            name = c.getString(6),
                            cmd = c.getString(21),
                            parentCmd = rawSourceId,
                            logoUrl = c.getString(7),
                            categoryId = c.getString(5),
                            isFavorite = true
                        )
                    )
                } else {
                    val mt = when (c.getString(2)) {
                        "VOD" -> StalkerMediaType.VOD
                        "SERIES" -> StalkerMediaType.SERIES
                        else -> StalkerMediaType.ITV
                    }
                    val kind = when (c.getString(3)) {
                        "MOVIE" -> StalkerItemKind.MOVIE
                        "SHOW" -> StalkerItemKind.SHOW
                        "FOLDER" -> StalkerItemKind.FOLDER
                        "EPISODE" -> StalkerItemKind.EPISODE
                        "CATEGORY" -> StalkerItemKind.CATEGORY
                        else -> StalkerItemKind.CHANNEL
                    }
                    out.add(
                        com.example.data.stalker.StalkerMediaItem(
                            id = c.getString(4),
                            portalId = rawSourceId,
                            mediaType = mt,
                            kind = kind,
                            name = c.getString(6),
                            cmd = c.getString(8),
                            parentCmd = c.getString(9),
                            logoUrl = c.getString(7),
                            categoryId = c.getString(5),
                            year = c.getString(10),
                            rating = c.getString(11),
                            description = c.getString(12),
                            movieId = c.getString(13),
                            seasonId = c.getString(14),
                            seriesNumbers = parseSeriesNumbersFast(c.getString(20)),
                            seriesNumber = c.getInt(15),
                            hasFiles = c.getInt(16) == 1,
                            streamId = c.getString(17),
                            containerExtension = c.getString(18),
                            subtitleUrl = c.getString(19),
                            isFavorite = true
                        )
                    )
                }
            }
            out
        }
        return if (searchQuery.isNullOrBlank()) list else SearchMatcher.filterAndRank(list, searchQuery) { it.name }
    }

    fun getFavoriteCategoryDestinations(
        excludeFavCategoryId: String,
        allLabel: String = "All Channels"
    ): List<FavoriteCategoryDestination> {
        val out = ArrayList<FavoriteCategoryDestination>()
        for (cat in getFavoriteCategories()) {
            if (cat.id != excludeFavCategoryId) {
                out.add(
                    FavoriteCategoryDestination(
                        favCategoryId = cat.id,
                        title = cat.effectiveName(allLabel),
                        subtitle = cat.playlistName,
                        sourceType = "M3U"
                    )
                )
            }
        }
        for (fav in getStalkerFavorites()) {
            if (fav.id != excludeFavCategoryId &&
                fav.itemKind == StalkerItemKind.CATEGORY
            ) {
                out.add(
                    FavoriteCategoryDestination(
                        favCategoryId = fav.id,
                        title = fav.name,
                        subtitle = fav.portalName,
                        sourceType = "STALKER"
                    )
                )
            }
        }
        return out.sortedWith { a, b ->
            com.example.data.model.FavoriteCategorySort.compareTitles(a.title, b.title)
        }
    }

    private fun resolveCachedItemWhereClause(itemKey: String): Pair<String, Array<String>> {
        val cleanKey = itemKey.removePrefix(ENC_STK_ROW_PREFIX)
        return "fav_category_id = ? AND (id = ? OR item_id = ?)" to arrayOf(cleanKey, cleanKey)
    }

    fun renameCachedFavoriteCategoryItem(
        favCategoryId: String,
        itemKey: String,
        newName: String
    ): Boolean {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return false
        val db = writableDatabase
        val (whereTail, tailArgs) = resolveCachedItemWhereClause(itemKey)
        val cv = ContentValues().apply { put("name", trimmed) }
        val updated = db.update(TABLE_CACHED_FAV_CAT_ITEMS, cv, whereTail, arrayOf(favCategoryId, *tailArgs))
        val cleanId = itemKey.removePrefix(ENC_STK_ROW_PREFIX)
        db.update(TABLE_FAVORITE_CHANNELS, ContentValues().apply { put(COL_C_NAME, trimmed) }, "$COL_C_ID = ?", arrayOf(cleanId))
        return updated > 0
    }

    fun updateCachedFavoriteCategoryItemLogo(
        favCategoryId: String,
        itemKey: String,
        newLogoUrl: String?
    ): Boolean {
        val clean = newLogoUrl?.trim()?.takeIf { it.isNotEmpty() }
        val db = writableDatabase
        val (whereTail, tailArgs) = resolveCachedItemWhereClause(itemKey)
        val cv = ContentValues().apply {
            if (clean != null) {
                put("logo_url", clean)
                put("has_provider_logo", 1)
                put("ai_logo_status", LOGO_STATUS_RESOLVED)
            } else {
                putNull("logo_url")
                put("has_provider_logo", 0)
                put("ai_logo_status", LOGO_STATUS_UNCHECKED)
            }
        }
        val updated = db.update(TABLE_CACHED_FAV_CAT_ITEMS, cv, whereTail, arrayOf(favCategoryId, *tailArgs))
        val cleanId = itemKey.removePrefix(ENC_STK_ROW_PREFIX)
        updateFavoriteChannelLogo(cleanId, clean)
        return updated > 0
    }

    fun updateCachedFavoriteCategoryItemStreamUrl(
        favCategoryId: String,
        itemKey: String,
        newUrl: String
    ): Boolean {
        val clean = newUrl.trim()
        if (!isPlayableStreamUrl(clean)) return false
        val db = writableDatabase
        val (whereTail, tailArgs) = resolveCachedItemWhereClause(itemKey)
        var sourceType = "M3U"
        db.query(
            TABLE_CACHED_FAV_CAT_ITEMS,
            arrayOf("source_type"),
            whereTail,
            arrayOf(favCategoryId, *tailArgs),
            null,
            null,
            null,
            "1"
        ).use { c ->
            if (c.moveToFirst()) {
                sourceType = c.getString(0).orEmpty()
            }
        }
        val cmdValue = if (sourceType.equals("STALKER", ignoreCase = true)) {
            encodeCustomStreamUrl(clean)
        } else {
            clean
        }
        val cv = ContentValues().apply {
            put("stream_url", clean)
            put("cmd", cmdValue)
        }
        val updated = db.update(TABLE_CACHED_FAV_CAT_ITEMS, cv, whereTail, arrayOf(favCategoryId, *tailArgs))
        if (!sourceType.equals("STALKER", ignoreCase = true)) {
            val cleanId = itemKey.removePrefix(ENC_STK_ROW_PREFIX)
            updateFavoriteChannelStreamUrl(cleanId, clean)
        }
        return updated > 0
    }

    fun removeCachedFavoriteCategoryItem(
        favCategoryId: String,
        itemKey: String
    ): String? {
        val db = writableDatabase
        val (whereTail, tailArgs) = resolveCachedItemWhereClause(itemKey)
        var oldLogo: String? = null
        db.beginTransactionNonExclusive()
        try {
            db.query(
                TABLE_CACHED_FAV_CAT_ITEMS,
                arrayOf("id", "logo_url"),
                whereTail,
                arrayOf(favCategoryId, *tailArgs),
                null,
                null,
                null,
                "1"
            ).use { c ->
                if (c.moveToFirst()) {
                    val exactId = c.getString(0)
                    oldLogo = c.getString(1)
                    db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "id = ?", arrayOf(exactId))
                }
            }
            updateM3uFavCategoryCountLocked(db, favCategoryId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return oldLogo
    }

    private fun updateM3uFavCategoryCountLocked(db: SQLiteDatabase, favCategoryId: String) {
        db.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE fav_category_id = ?",
            arrayOf(favCategoryId)
        ).use { c ->
            if (c.moveToFirst()) {
                val count = c.getInt(0)
                db.update(
                    TABLE_FAVORITE_CATEGORIES,
                    ContentValues().apply { put(COL_FC_CHANNEL_COUNT, count) },
                    "$COL_FC_ID = ?",
                    arrayOf(favCategoryId)
                )
            }
        }
    }

    private fun materializeDestinationCategoryIfNeeded(targetFavCategoryId: String) {
        if (isFavoriteCategoryMaterialized(targetFavCategoryId)) return
        val m3uCat = getFavoriteCategories().firstOrNull { it.id == targetFavCategoryId }
        if (m3uCat != null) {
            val channels = playlistCache.getChannelsWithLogos(
                playlistId = m3uCat.playlistId,
                category = if (m3uCat.isAllChannels) null else m3uCat.categoryName,
                limit = 2000
            )
            saveCachedFavoriteCategoryM3uItems(targetFavCategoryId, channels, overwriteExisting = false)
            return
        }
        val stkCat = getStalkerFavorites().firstOrNull { it.id == targetFavCategoryId }
        if (stkCat != null) {
            val portal = getStalkerPortalById(stkCat.portalId) ?: return
            val origin = com.example.data.stalker.StalkerPortalClient.extractPortalOrigin(
                portal.endpointUrl ?: portal.portalUrl
            )
            val cacheKey = "list_v2:${portal.id}:${stkCat.mediaType.apiType}:${stkCat.categoryId}:::p1"
            val rawJson = playlistCache.getStalkerCache(cacheKey)
            if (rawJson != null) {
                val parsed = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
                    jsonText = rawJson,
                    portalId = portal.id,
                    portalOrigin = origin,
                    mediaType = stkCat.mediaType,
                    categoryId = stkCat.categoryId
                )
                saveCachedFavoriteCategoryStalkerItems(targetFavCategoryId, portal, parsed.items, overwriteExisting = false)
            }
        }
    }

    fun moveCachedFavoriteCategoryItem(
        sourceFavCategoryId: String,
        targetFavCategoryId: String,
        itemKey: String
    ): Boolean {
        if (sourceFavCategoryId == targetFavCategoryId || sourceFavCategoryId.isBlank() || targetFavCategoryId.isBlank()) {
            return false
        }
        materializeDestinationCategoryIfNeeded(targetFavCategoryId)
        val db = writableDatabase
        val (whereTail, tailArgs) = resolveCachedItemWhereClause(itemKey)
        var movedOrDeduplicated = false

        db.beginTransactionNonExclusive()
        try {
            var sourceRowId = ""
            var sourceType = ""
            var sourceOriginId = ""
            var sourceItemId = ""
            var sourceKind = ""
            var sourceSeriesNum = 0
            var sourceStreamUrl = ""
            var sourceCmd = ""

            db.query(
                TABLE_CACHED_FAV_CAT_ITEMS,
                arrayOf(
                    "id", "source_type", "portal_or_playlist_id", "item_id",
                    "item_kind", "series_number", "stream_url", "cmd"
                ),
                whereTail,
                arrayOf(sourceFavCategoryId, *tailArgs),
                null,
                null,
                null,
                "1"
            ).use { c ->
                if (c.moveToFirst()) {
                    sourceRowId = c.getString(0)
                    sourceType = c.getString(1)
                    sourceOriginId = c.getString(2)
                    sourceItemId = c.getString(3)
                    sourceKind = c.getString(4)
                    sourceSeriesNum = c.getInt(5)
                    sourceStreamUrl = c.getString(6)
                    sourceCmd = c.getString(7)
                }
            }

            if (sourceRowId.isEmpty()) {
                return false
            }

            // Duplicate prevention in destination category
            val dupCheckClauses = ArrayList<String>(3)
            val dupArgs = ArrayList<String>(8)
            dupArgs.add(targetFavCategoryId)
            dupCheckClauses.add("(source_type = ? AND portal_or_playlist_id = ? AND item_id = ? AND item_kind = ? AND series_number = ?)")
            dupArgs.add(sourceType)
            dupArgs.add(sourceOriginId)
            dupArgs.add(sourceItemId)
            dupArgs.add(sourceKind)
            dupArgs.add(sourceSeriesNum.toString())
            if (sourceStreamUrl.isNotBlank()) {
                dupCheckClauses.add("(stream_url != '' AND stream_url = ?)")
                dupArgs.add(sourceStreamUrl)
            }
            if (sourceCmd.isNotBlank()) {
                dupCheckClauses.add("(cmd != '' AND cmd = ?)")
                dupArgs.add(sourceCmd)
            }
            val alreadyExistsInTarget = db.rawQuery(
                "SELECT 1 FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE fav_category_id = ? AND (${dupCheckClauses.joinToString(" OR ")}) LIMIT 1",
                dupArgs.toTypedArray()
            ).use { it.moveToFirst() }

            if (alreadyExistsInTarget) {
                db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "id = ?", arrayOf(sourceRowId))
            } else {
                var nextOrder = 1L
                db.rawQuery(
                    "SELECT COALESCE(MAX(sort_order), 0) FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE fav_category_id = ?",
                    arrayOf(targetFavCategoryId)
                ).use { c ->
                    if (c.moveToFirst()) nextOrder = c.getLong(0) + 1L
                }
                val newRowId = if (sourceType == "M3U") {
                    "${targetFavCategoryId}::m3u::$sourceItemId"
                } else {
                    "${targetFavCategoryId}::stk::${sourceKind}::${sourceItemId}::$sourceSeriesNum"
                }
                val cv = ContentValues().apply {
                    put("id", newRowId)
                    put("fav_category_id", targetFavCategoryId)
                    put("sort_order", nextOrder)
                }
                db.update(TABLE_CACHED_FAV_CAT_ITEMS, cv, "id = ?", arrayOf(sourceRowId))
            }
            updateM3uFavCategoryCountLocked(db, sourceFavCategoryId)
            updateM3uFavCategoryCountLocked(db, targetFavCategoryId)
            db.setTransactionSuccessful()
            movedOrDeduplicated = true
        } finally {
            db.endTransaction()
        }
        if (movedOrDeduplicated) {
            markCategoryMaterialized(targetFavCategoryId)
        }
        return movedOrDeduplicated
    }

    /**
     * Moves a single channel/VOD item out of a cached favorite category directly into top-level
     * Favorites (NOT into any other category), preserving any custom rename or image.
     */
    fun moveCachedFavoriteCategoryItemOutToFavorites(
        favCategoryId: String,
        itemKey: String
    ): Boolean {
        if (favCategoryId.isBlank() || itemKey.isBlank()) return false
        val db = writableDatabase
        val (whereTail, tailArgs) = resolveCachedItemWhereClause(itemKey)
        var moved = false
        var m3uChannelIdToMark: String? = null

        db.beginTransactionNonExclusive()
        try {
            var sourceRowId = ""
            var sourceType = ""
            var portalOrPlaylistId = ""
            var portalOrPlaylistName = ""
            var mediaTypeStr = "ITV"
            var itemKindStr = "CHANNEL"
            var sourceItemId = ""
            var categoryId = ""
            var parentId = ""
            var sortOrder = 0L
            var name = ""
            var logoUrl: String? = null
            var hasProviderLogo = 0
            var aiLogoStatus = LOGO_STATUS_UNCHECKED
            var groupTitle = ""
            var streamUrl = ""
            var cmd = ""
            var parentCmd = ""
            var seriesNumber = 0

            db.query(
                TABLE_CACHED_FAV_CAT_ITEMS,
                arrayOf(
                    "id", "source_type", "portal_or_playlist_id", "portal_or_playlist_name",
                    "media_type", "item_kind", "item_id", "category_id", "parent_id",
                    "sort_order", "name", "logo_url", "has_provider_logo", "ai_logo_status",
                    "group_title", "stream_url", "cmd", "parent_cmd", "series_number"
                ),
                whereTail,
                arrayOf(favCategoryId, *tailArgs),
                null,
                null,
                null,
                "1"
            ).use { c ->
                if (c.moveToFirst()) {
                    sourceRowId = c.getString(0).orEmpty()
                    sourceType = c.getString(1).orEmpty()
                    portalOrPlaylistId = c.getString(2).orEmpty()
                    portalOrPlaylistName = c.getString(3).orEmpty()
                    mediaTypeStr = c.getString(4).orEmpty()
                    itemKindStr = c.getString(5).orEmpty()
                    sourceItemId = c.getString(6).orEmpty()
                    categoryId = c.getString(7).orEmpty()
                    parentId = c.getString(8).orEmpty()
                    sortOrder = c.getLong(9)
                    name = c.getString(10).orEmpty()
                    logoUrl = c.getString(11)
                    hasProviderLogo = c.getInt(12)
                    aiLogoStatus = c.getInt(13)
                    groupTitle = c.getString(14).orEmpty()
                    streamUrl = c.getString(15).orEmpty()
                    cmd = c.getString(16).orEmpty()
                    parentCmd = c.getString(17).orEmpty()
                    seriesNumber = c.getInt(18)
                }
            }

            if (sourceRowId.isEmpty() || sourceItemId.isEmpty()) {
                return false
            }

            if (sourceType == "M3U") {
                val ch = Channel(
                    id = sourceItemId,
                    playlistId = portalOrPlaylistId,
                    playlistName = portalOrPlaylistName,
                    name = name,
                    logoUrl = logoUrl,
                    groupTitle = groupTitle,
                    streamUrl = streamUrl,
                    isFavorite = true,
                    sortOrder = sortOrder
                )
                insertFavoriteChannelLocked(db, ch)
                m3uChannelIdToMark = sourceItemId
            } else {
                val mt = runCatching { StalkerMediaType.valueOf(mediaTypeStr) }.getOrDefault(StalkerMediaType.ITV)
                val kind = runCatching { StalkerItemKind.valueOf(itemKindStr) }.getOrDefault(StalkerItemKind.CHANNEL)
                val favId = buildStalkerFavoriteId(portalOrPlaylistId, mt, kind, sourceItemId)
                val cleanLogo = logoUrl?.trim()?.takeIf { it.isNotEmpty() }
                val cv = ContentValues().apply {
                    put("id", favId)
                    put("portal_id", portalOrPlaylistId)
                    put("portal_name", portalOrPlaylistName)
                    put("media_type", mt.name)
                    put("item_kind", kind.name)
                    put("item_id", sourceItemId)
                    put("category_id", categoryId)
                    put("parent_id", parentId)
                    put("name", name)
                    put("cmd", cmd)
                    put("parent_cmd", parentCmd)
                    put("series_number", seriesNumber)
                    if (cleanLogo != null) put("logo_url", cleanLogo) else putNull("logo_url")
                    put("has_provider_logo", if (cleanLogo != null) hasProviderLogo.coerceAtLeast(1) else 0)
                    put("ai_logo_status", if (cleanLogo != null) aiLogoStatus.coerceAtLeast(LOGO_STATUS_RESOLVED) else LOGO_STATUS_UNCHECKED)
                    put("created_at", System.currentTimeMillis())
                }
                db.insertWithOnConflict(TABLE_STALKER_FAVORITES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "id = ?", arrayOf(sourceRowId))
            updateM3uFavCategoryCountLocked(db, favCategoryId)
            db.setTransactionSuccessful()
            moved = true
        } finally {
            db.endTransaction()
        }
        m3uChannelIdToMark?.let { playlistCache.setFavoriteInCache(it, true) }
        return moved
    }

    fun addM3uChannelToFavoriteCategory(
        targetFavCategoryId: String,
        channel: Channel
    ): FavoriteCategoryAddResult {
        if (targetFavCategoryId.isBlank()) {
            return FavoriteCategoryAddResult(added = false, alreadyExists = false, logoUrl = null)
        }
        materializeDestinationCategoryIfNeeded(targetFavCategoryId)
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val rowId = "${targetFavCategoryId}::m3u::${channel.id}"
        val cleanLogo = channel.logoUrl?.trim()?.takeIf { it.isNotEmpty() }
        val (finalLogo, hasProv, status) = if (cleanLogo != null) {
            Triple(cleanLogo, 1L, LOGO_STATUS_RESOLVED.toLong())
        } else {
            Triple(null, 0L, LOGO_STATUS_UNCHECKED.toLong())
        }

        var inserted = false
        db.beginTransactionNonExclusive()
        try {
            val dupArgs = ArrayList<String>(5)
            val dupClauses = ArrayList<String>(3)
            dupArgs.add(targetFavCategoryId)
            dupClauses.add("id = ?")
            dupArgs.add(rowId)
            dupClauses.add("(source_type = 'M3U' AND item_id = ?)")
            dupArgs.add(channel.id)
            if (channel.streamUrl.isNotBlank()) {
                dupClauses.add("(stream_url != '' AND stream_url = ?)")
                dupArgs.add(channel.streamUrl)
            }
            val alreadyExists = db.rawQuery(
                "SELECT 1 FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE fav_category_id = ? AND (${dupClauses.joinToString(" OR ")}) LIMIT 1",
                dupArgs.toTypedArray()
            ).use { it.moveToFirst() }

            if (alreadyExists) {
                return FavoriteCategoryAddResult(added = false, alreadyExists = true, logoUrl = null)
            }

            var nextOrder = 1L
            db.rawQuery(
                "SELECT COALESCE(MAX(sort_order), 0) FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE fav_category_id = ?",
                arrayOf(targetFavCategoryId)
            ).use { c ->
                if (c.moveToFirst()) nextOrder = c.getLong(0) + 1L
            }

            val cv = ContentValues().apply {
                put("id", rowId)
                put("fav_category_id", targetFavCategoryId)
                put("source_type", "M3U")
                put("portal_or_playlist_id", channel.playlistId)
                put("portal_or_playlist_name", channel.playlistName)
                put("media_type", "ITV")
                put("item_kind", "CHANNEL")
                put("item_id", channel.id)
                put("category_id", "")
                put("parent_id", "")
                put("sort_order", nextOrder)
                put("name", channel.name)
                if (finalLogo != null) put("logo_url", finalLogo) else putNull("logo_url")
                put("has_provider_logo", hasProv)
                put("ai_logo_status", status)
                put("group_title", channel.groupTitle)
                put("stream_url", channel.streamUrl)
                put("created_at", now)
            }
            inserted = db.insert(TABLE_CACHED_FAV_CAT_ITEMS, null, cv) >= 0L
            updateM3uFavCategoryCountLocked(db, targetFavCategoryId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (inserted) {
            markCategoryMaterialized(targetFavCategoryId)
        }
        return FavoriteCategoryAddResult(added = inserted, alreadyExists = false, logoUrl = finalLogo)
    }

    fun addStalkerItemToFavoriteCategory(
        targetFavCategoryId: String,
        portal: StalkerPortal,
        item: com.example.data.stalker.StalkerMediaItem
    ): FavoriteCategoryAddResult {
        if (targetFavCategoryId.isBlank()) {
            return FavoriteCategoryAddResult(added = false, alreadyExists = false, logoUrl = null)
        }
        materializeDestinationCategoryIfNeeded(targetFavCategoryId)
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val rowId = "${targetFavCategoryId}::stk::${item.kind.name}::${item.id}::${item.seriesNumber}"
        val cleanLogo = item.logoUrl?.trim()?.takeIf { it.isNotEmpty() }
        val (finalLogo, hasProv, status) = if (cleanLogo != null) {
            Triple(cleanLogo, 1L, LOGO_STATUS_RESOLVED.toLong())
        } else {
            Triple(null, 0L, LOGO_STATUS_UNCHECKED.toLong())
        }
        val seriesArr = org.json.JSONArray()
        item.seriesNumbers.forEach { seriesArr.put(it) }

        var inserted = false
        db.beginTransactionNonExclusive()
        try {
            val dupArgs = ArrayList<String>(8)
            val dupClauses = ArrayList<String>(3)
            dupArgs.add(targetFavCategoryId)
            dupClauses.add("id = ?")
            dupArgs.add(rowId)
            dupClauses.add("(source_type = 'STALKER' AND portal_or_playlist_id = ? AND item_id = ? AND item_kind = ? AND series_number = ?)")
            dupArgs.add(portal.id)
            dupArgs.add(item.id)
            dupArgs.add(item.kind.name)
            dupArgs.add(item.seriesNumber.toString())
            if (item.cmd.isNotBlank()) {
                dupClauses.add("(cmd != '' AND cmd = ?)")
                dupArgs.add(item.cmd)
            }
            val alreadyExists = db.rawQuery(
                "SELECT 1 FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE fav_category_id = ? AND (${dupClauses.joinToString(" OR ")}) LIMIT 1",
                dupArgs.toTypedArray()
            ).use { it.moveToFirst() }

            if (alreadyExists) {
                return FavoriteCategoryAddResult(added = false, alreadyExists = true, logoUrl = null)
            }

            var nextOrder = 1L
            db.rawQuery(
                "SELECT COALESCE(MAX(sort_order), 0) FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE fav_category_id = ?",
                arrayOf(targetFavCategoryId)
            ).use { c ->
                if (c.moveToFirst()) nextOrder = c.getLong(0) + 1L
            }

            val cv = ContentValues().apply {
                put("id", rowId)
                put("fav_category_id", targetFavCategoryId)
                put("source_type", "STALKER")
                put("portal_or_playlist_id", portal.id)
                put("portal_or_playlist_name", portal.name)
                put("media_type", item.mediaType.name)
                put("item_kind", item.kind.name)
                put("item_id", item.id)
                put("category_id", item.categoryId)
                put("parent_id", item.movieId)
                put("sort_order", nextOrder)
                put("name", item.name)
                if (finalLogo != null) put("logo_url", finalLogo) else putNull("logo_url")
                put("has_provider_logo", hasProv)
                put("ai_logo_status", status)
                put("group_title", item.categoryId)
                put("cmd", item.cmd)
                put("parent_cmd", item.parentCmd)
                put("year", item.year)
                put("rating", item.rating)
                put("description", item.description)
                put("movie_id", item.movieId)
                put("season_id", item.seasonId)
                put("series_number", item.seriesNumber)
                put("has_files", if (item.hasFiles) 1 else 0)
                put("stream_id", item.streamId)
                put("container_extension", item.containerExtension)
                if (!item.subtitleUrl.isNullOrBlank()) put("subtitle_url", item.subtitleUrl) else putNull("subtitle_url")
                put("series_numbers_json", seriesArr.toString())
                put("created_at", now)
            }
            inserted = db.insert(TABLE_CACHED_FAV_CAT_ITEMS, null, cv) >= 0L
            updateM3uFavCategoryCountLocked(db, targetFavCategoryId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (inserted) {
            markCategoryMaterialized(targetFavCategoryId)
        }
        return FavoriteCategoryAddResult(added = inserted, alreadyExists = false, logoUrl = finalLogo)
    }

    fun remove4k8kChannelsFromFavoriteCategory(favCategoryId: String): Pair<Int, List<String>> {
        if (favCategoryId.isBlank()) return 0 to emptyList()
        materializeDestinationCategoryIfNeeded(favCategoryId)
        val db = writableDatabase
        val idsToDelete = ArrayList<String>()
        val removedLogos = ArrayList<String>()
        db.query(
            TABLE_CACHED_FAV_CAT_ITEMS,
            arrayOf("id", "name", "logo_url"),
            "fav_category_id = ?",
            arrayOf(favCategoryId),
            null,
            null,
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: ""
                if (is4kOr8kChannelName(name)) {
                    idsToDelete.add(id)
                    val logo = c.getString(2)?.trim()
                    if (!logo.isNullOrEmpty()) removedLogos.add(logo)
                }
            }
        }
        if (idsToDelete.isEmpty()) return 0 to emptyList()

        db.beginTransactionNonExclusive()
        try {
            val chunkSize = 400
            var offset = 0
            while (offset < idsToDelete.size) {
                val end = (offset + chunkSize).coerceAtMost(idsToDelete.size)
                val chunk = idsToDelete.subList(offset, end)
                val placeholders = chunk.joinToString(",") { "?" }
                db.delete(TABLE_CACHED_FAV_CAT_ITEMS, "id IN ($placeholders)", chunk.toTypedArray())
                offset = end
            }
            updateM3uFavCategoryCountLocked(db, favCategoryId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        markCategoryMaterialized(favCategoryId)
        return idsToDelete.size to removedLogos.distinct()
    }

    /**
     * Returns strictly those cached favorite channels (or channels inside cached favorite categories)
     * that have NO provider logo AND have never had an AI lookup resolved or attempted.
     * When [priorityFavCategoryId] is supplied, channels inside that category are placed first.
     */
    fun getChannelsNeedingAiLogo(
        limit: Int = 200,
        priorityFavCategoryId: String? = null
    ): List<LogoEnrichmentCandidate> {
        val out = ArrayList<LogoEnrichmentCandidate>()
        val db = readableDatabase

        // 0. If a priority favorite category ID is specified (e.g. user currently opened this category),
        // query its missing-logo channels FIRST so they appear at the very front of the AI batch queue!
        if (!priorityFavCategoryId.isNullOrBlank()) {
            db.query(
                TABLE_CACHED_FAV_CAT_ITEMS,
                arrayOf("id", "name", "group_title", "portal_or_playlist_name"),
                "fav_category_id = ? AND item_kind = 'CHANNEL' AND (logo_url IS NULL OR TRIM(logo_url) = '') AND has_provider_logo = 0 AND ai_logo_status = 0",
                arrayOf(priorityFavCategoryId),
                null,
                null,
                "sort_order ASC",
                limit.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        LogoEnrichmentCandidate(
                            sourceTable = TABLE_CACHED_FAV_CAT_ITEMS,
                            rowId = c.getString(0),
                            channelName = c.getString(1),
                            categoryTitle = c.getString(2),
                            portalOrPlaylistName = c.getString(3)
                        )
                    )
                }
            }
        }

        val remaining1 = (limit - out.size).coerceAtLeast(0)
        if (remaining1 > 0) {
            // 1. Direct M3U favorite channels missing logo
            db.query(
                TABLE_FAVORITE_CHANNELS,
                arrayOf(COL_C_ID, COL_C_NAME, COL_C_GROUP_TITLE, COL_C_PLAYLIST_NAME),
                "($COL_C_LOGO_URL IS NULL OR TRIM($COL_C_LOGO_URL) = '') AND has_provider_logo = 0 AND ai_logo_status = 0",
                null,
                null,
                null,
                "$COL_C_CREATED_AT DESC",
                remaining1.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        LogoEnrichmentCandidate(
                            sourceTable = TABLE_FAVORITE_CHANNELS,
                            rowId = c.getString(0),
                            channelName = c.getString(1),
                            categoryTitle = c.getString(2),
                            portalOrPlaylistName = c.getString(3)
                        )
                    )
                }
            }
        }

        val remaining2 = (limit - out.size).coerceAtLeast(0)
        if (remaining2 > 0) {
            // 2. Direct Stalker favorite Live TV channels missing logo
            db.query(
                TABLE_STALKER_FAVORITES,
                arrayOf("id", "name", "category_id", "portal_name"),
                "item_kind = 'CHANNEL' AND (logo_url IS NULL OR TRIM(logo_url) = '') AND has_provider_logo = 0 AND ai_logo_status = 0",
                null,
                null,
                null,
                "created_at DESC",
                remaining2.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        LogoEnrichmentCandidate(
                            sourceTable = TABLE_STALKER_FAVORITES,
                            rowId = c.getString(0),
                            channelName = c.getString(1),
                            categoryTitle = c.getString(2),
                            portalOrPlaylistName = c.getString(3)
                        )
                    )
                }
            }
        }

        val remaining3 = (limit - out.size).coerceAtLeast(0)
        if (remaining3 > 0) {
            // 3. Channels cached inside favorited categories missing logo
            val selection = if (!priorityFavCategoryId.isNullOrBlank()) {
                "fav_category_id != ? AND item_kind = 'CHANNEL' AND (logo_url IS NULL OR TRIM(logo_url) = '') AND has_provider_logo = 0 AND ai_logo_status = 0"
            } else {
                "item_kind = 'CHANNEL' AND (logo_url IS NULL OR TRIM(logo_url) = '') AND has_provider_logo = 0 AND ai_logo_status = 0"
            }
            val args = if (!priorityFavCategoryId.isNullOrBlank()) arrayOf(priorityFavCategoryId) else null
            db.query(
                TABLE_CACHED_FAV_CAT_ITEMS,
                arrayOf("id", "name", "group_title", "portal_or_playlist_name"),
                selection,
                args,
                null,
                null,
                "sort_order ASC",
                remaining3.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        LogoEnrichmentCandidate(
                            sourceTable = TABLE_CACHED_FAV_CAT_ITEMS,
                            rowId = c.getString(0),
                            channelName = c.getString(1),
                            categoryTitle = c.getString(2),
                            portalOrPlaylistName = c.getString(3)
                        )
                    )
                }
            }
        }
        return out
    }

    /**
     * Atomically updates `logo_url` and `ai_logo_status` ONLY if the channel currently has
     * no logo (`logo_url` null/blank), `has_provider_logo = 0`, and `ai_logo_status = 0`.
     * Never overwrites provider logos or previously resolved AI logos.
     */
    fun applyAiResolvedChannelLogo(
        sourceTable: String,
        rowId: String,
        resolvedLogoUrl: String?,
        status: Int
    ): Boolean {
        val safeTable = when (sourceTable) {
            TABLE_FAVORITE_CHANNELS -> TABLE_FAVORITE_CHANNELS
            TABLE_STALKER_FAVORITES -> TABLE_STALKER_FAVORITES
            TABLE_CACHED_FAV_CAT_ITEMS -> TABLE_CACHED_FAV_CAT_ITEMS
            else -> return false
        }
        val cleanUrl = resolvedLogoUrl?.trim()?.takeIf { it.isNotEmpty() }
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("ai_logo_status", status)
            if (cleanUrl != null && status == LOGO_STATUS_RESOLVED) {
                put("logo_url", cleanUrl)
            }
        }
        val updated = db.update(
            safeTable,
            cv,
            "id = ? AND (logo_url IS NULL OR TRIM(logo_url) = '') AND has_provider_logo = 0 AND ai_logo_status = 0",
            arrayOf(rowId)
        )
        return updated > 0
    }

    fun getCachedAiLogoResult(normalizedName: String): CachedAiLogoEntry? {
        if (normalizedName.isBlank()) return null
        val db = readableDatabase
        val c = db.query(
            TABLE_CHANNEL_LOGO_AI_CACHE,
            arrayOf("normalized_name", "resolved_logo_url", "status", "updated_at"),
            "normalized_name = ?",
            arrayOf(normalizedName),
            null,
            null,
            null,
            "1"
        )
        return c.use {
            if (!it.moveToFirst()) return@use null
            CachedAiLogoEntry(
                normalizedName = it.getString(0),
                resolvedLogoUrl = it.getString(1),
                status = it.getInt(2),
                updatedAt = it.getLong(3)
            )
        }
    }

    fun putCachedAiLogoResult(normalizedName: String, resolvedLogoUrl: String?, status: Int) {
        if (normalizedName.isBlank()) return
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("normalized_name", normalizedName)
            val clean = resolvedLogoUrl?.trim()?.takeIf { it.isNotEmpty() }
            if (clean != null) put("resolved_logo_url", clean) else putNull("resolved_logo_url")
            put("status", status)
            put("updated_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict(TABLE_CHANNEL_LOGO_AI_CACHE, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Resets previously failed (NOT_FOUND = 2) AI logo lookups back to UNCHECKED (0) when the user
     * saves or updates their Gemini API key, without ever altering channels that already have a
     * provider logo or resolved AI logo.
     */
    fun resetNotFoundAiLogos() {
        val db = writableDatabase
        val resetCv = ContentValues().apply { put("ai_logo_status", LOGO_STATUS_UNCHECKED) }
        val where = "has_provider_logo = 0 AND ai_logo_status = ? AND (logo_url IS NULL OR TRIM(logo_url) = '')"
        val args = arrayOf(LOGO_STATUS_NOT_FOUND.toString())
        db.update(TABLE_FAVORITE_CHANNELS, resetCv, where, args)
        db.update(TABLE_STALKER_FAVORITES, resetCv, where, args)
        db.update(TABLE_CACHED_FAV_CAT_ITEMS, resetCv, where, args)
        db.delete(TABLE_CHANNEL_LOGO_AI_CACHE, "status = ?", arrayOf(LOGO_STATUS_NOT_FOUND.toString()))
    }

    fun getCachedFavoriteLogoUrlsToPrewarm(limit: Int = 500): List<String> {
        val urls = LinkedHashSet<String>()
        val db = readableDatabase
        db.rawQuery(
            "SELECT $COL_C_LOGO_URL FROM $TABLE_FAVORITE_CHANNELS WHERE $COL_C_LOGO_URL IS NOT NULL AND TRIM($COL_C_LOGO_URL) != '' LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                c.getString(0)?.trim()?.takeIf { it.isNotEmpty() }?.let { urls.add(it) }
            }
        }
        db.rawQuery(
            "SELECT logo_url FROM $TABLE_STALKER_FAVORITES WHERE logo_url IS NOT NULL AND TRIM(logo_url) != '' LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                c.getString(0)?.trim()?.takeIf { it.isNotEmpty() }?.let { urls.add(it) }
            }
        }
        if (urls.size < limit) {
            val rem = (limit - urls.size).coerceAtLeast(1)
            db.rawQuery(
                "SELECT logo_url FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE logo_url IS NOT NULL AND TRIM(logo_url) != '' LIMIT ?",
                arrayOf(rem.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.trim()?.takeIf { it.isNotEmpty() }?.let { urls.add(it) }
                }
            }
        }
        return urls.toList()
    }

    fun isLogoUrlStillReferencedInFavorites(url: String?): Boolean {
        val clean = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val db = readableDatabase
        db.rawQuery(
            "SELECT 1 FROM $TABLE_FAVORITE_CHANNELS WHERE $COL_C_LOGO_URL = ? LIMIT 1",
            arrayOf(clean)
        ).use { if (it.moveToFirst()) return true }
        db.rawQuery(
            "SELECT 1 FROM $TABLE_STALKER_FAVORITES WHERE logo_url = ? LIMIT 1",
            arrayOf(clean)
        ).use { if (it.moveToFirst()) return true }
        db.rawQuery(
            "SELECT 1 FROM $TABLE_CACHED_FAV_CAT_ITEMS WHERE logo_url = ? LIMIT 1",
            arrayOf(clean)
        ).use { if (it.moveToFirst()) return true }
        return false
    }
}
